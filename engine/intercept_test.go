package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/quic-go/quic-go/http3"
)

type queueState struct {
	Enabled   bool   `json:"enabled"`
	Pending   []Flow `json:"pending"`
	Forwarded int    `json:"forwarded"`
}

func queueAPI(t *testing.T, e *Engine, path, body string) queueState {
	t.Helper()
	method := http.MethodGet
	if body != "" {
		method = http.MethodPost
	}
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.Header.Set("Authorization", "Bearer "+e.cfg.Token)
	w := httptest.NewRecorder()
	e.api(w, r)
	if w.Code != 200 {
		t.Fatalf("%s: %d %s", path, w.Code, w.Body.String())
	}
	var state queueState
	if err := json.Unmarshal(w.Body.Bytes(), &state); err != nil {
		t.Fatal(err)
	}
	return state
}

func waitPending(t *testing.T, e *Engine, n int) []Flow {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		s := queueAPI(t, e, "/intercept", "")
		if len(s.Pending) == n {
			return s.Pending
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("wanted %d pending requests", n)
	return nil
}

// Exercise real HTTP/1, HTTP/2 and HTTP/3 connections, including an upload
// larger than the capture preview. No upstream hit is allowed before Forward.
func TestInterceptProtocols(t *testing.T) {
	for _, protocol := range []string{"HTTP/1.1", "HTTP/2.0", "HTTP/3.0"} {
		t.Run(protocol, func(t *testing.T) {
			e := testEngine(t)
			e.intercept = true
			var hits atomic.Int32
			payload := strings.Repeat("upload", 12000)
			originHandler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				hits.Add(1)
				b, err := io.ReadAll(r.Body)
				if err != nil || string(b) != payload || r.Header.Get("X-Held") != "unchanged" {
					t.Errorf("request changed: bytes=%d err=%v", len(b), err)
				}
				w.Write([]byte("forwarded"))
			})
			var client *http.Client
			var endpoint string
			if protocol == "HTTP/3.0" {
				cert, err := e.certificate("localhost")
				if err != nil {
					t.Fatal(err)
				}
				origin, err := net.ListenPacket("udp", "127.0.0.1:0")
				if err != nil {
					t.Fatal(err)
				}
				h3 := &http3.Server{TLSConfig: &tls.Config{Certificates: []tls.Certificate{*cert}}, Handler: originHandler}
				go h3.Serve(origin)
				defer h3.Close()
				incoming, err := net.ListenPacket("udp", "127.0.0.1:0")
				if err != nil {
					t.Fatal(err)
				}
				defer incoming.Close()
				go e.serveQUIC(incoming, origin.LocalAddr().String())
				tr := &http3.Transport{TLSClientConfig: trust(e)}
				defer tr.Close()
				client = &http.Client{Transport: tr, Timeout: 10 * time.Second}
				endpoint = "https://" + incoming.LocalAddr().String()
			} else {
				origin := httptest.NewServer(originHandler)
				defer origin.Close()
				handler := e.handler(origin.Listener.Addr().String(), false, false, "")
				defer handler.close()
				proxy := httptest.NewUnstartedServer(handler)
				if protocol == "HTTP/2.0" {
					proxy.EnableHTTP2 = true
					proxy.StartTLS()
				} else {
					proxy.Start()
				}
				defer proxy.Close()
				client = proxy.Client()
				client.Timeout = 10 * time.Second
				endpoint = proxy.URL
			}
			defer queueAPI(t, e, "/intercept", `{"enabled":false}`)
			done := make(chan error, 1)
			go func() {
				req, _ := http.NewRequest("POST", endpoint+"/held", strings.NewReader(payload))
				req.Header.Set("X-Held", "unchanged")
				res, err := client.Do(req)
				if err == nil {
					b, readErr := io.ReadAll(res.Body)
					res.Body.Close()
					if readErr != nil {
						err = readErr
					}
					if string(b) != "forwarded" || res.Proto != protocol {
						t.Errorf("response %s %s", res.Proto, b)
					}
				}
				done <- err
			}()
			pending := waitPending(t, e, 1)
			if pending[0].Protocol != protocol || !pending[0].Pending || pending[0].Request.Bytes != int64(len(payload)) {
				t.Fatalf("bad held metadata: %+v", pending[0])
			}
			// The queue has definitely received the request; give any mistaken
			// forwarding time to reach the local origin before checking.
			time.Sleep(75 * time.Millisecond)
			if hits.Load() != 0 {
				t.Fatal("origin reached before Forward")
			}
			body, _ := json.Marshal(map[string]string{"id": pending[0].ID})
			s := queueAPI(t, e, "/forward", string(body))
			if s.Forwarded != 1 || len(s.Pending) != 0 || !s.Enabled {
				t.Fatalf("bad release %+v", s)
			}
			if err := <-done; err != nil {
				t.Fatal(err)
			}
			if hits.Load() != 1 {
				t.Fatalf("origin hits %d", hits.Load())
			}
			waitPending(t, e, 0)
		})
	}
}

func TestInterceptQueueActionsAndCancel(t *testing.T) {
	e := testEngine(t)
	queueAPI(t, e, "/intercept", `{"enabled":true}`)
	start := func(name string) (context.CancelFunc, <-chan error) {
		ctx, cancel := context.WithCancel(context.Background())
		t.Cleanup(cancel)
		done := make(chan error, 1)
		go func() { _, err := e.awaitForward(ctx, Flow{URL: name}, -1, true); done <- err }()
		return cancel, done
	}
	_, first := start("first")
	waitPending(t, e, 1)
	cancel, second := start("second")
	queue := waitPending(t, e, 2)
	if queue[0].URL != "first" || queue[1].URL != "second" {
		t.Fatal("queue is not FIFO")
	}
	body, _ := json.Marshal(map[string]string{"id": queue[0].ID})
	queueAPI(t, e, "/forward", string(body))
	if err := <-first; err != nil {
		t.Fatal(err)
	}
	select {
	case <-second:
		t.Fatal("Forward released another request")
	default:
	}
	cancel()
	if err := <-second; err != context.Canceled {
		t.Fatal(err)
	}
	waitPending(t, e, 0)
	_, third := start("third")
	waitPending(t, e, 1)
	_, fourth := start("fourth")
	waitPending(t, e, 2)
	s := queueAPI(t, e, "/forward-all", `{}`)
	if s.Forwarded != 2 || !s.Enabled {
		t.Fatal(s)
	}
	<-third
	<-fourth
	_, later := start("later")
	waitPending(t, e, 1)
	select {
	case <-later:
		t.Fatal("Forward all disabled interception")
	default:
	}
	queueAPI(t, e, "/intercept", `{"enabled":false}`)
	if err := <-later; err != nil {
		t.Fatal(err)
	}
	if _, err := e.awaitForward(context.Background(), Flow{}, 0, false); err != nil {
		t.Fatal(err)
	}
	waitPending(t, e, 0)
}

func TestInterceptAPIValidation(t *testing.T) {
	e := testEngine(t)
	e.cfg.Token = "test-secret"
	for _, tc := range []struct {
		method, path, body, token string
		code                      int
	}{
		{"GET", "/intercept", "", "", 401},
		{"POST", "/forward-all", `{}`, "", 401},
		{"GET", "/forward", "", "test-secret", 405},
		{"GET", "/forward-all", "", "test-secret", 405},
		{"POST", "/intercept", `{}`, "test-secret", 400},
		{"POST", "/intercept", `bad`, "test-secret", 400},
		{"POST", "/forward", `{"id":"expired"}`, "test-secret", 404},
	} {
		r := httptest.NewRequest(tc.method, tc.path, strings.NewReader(tc.body))
		if tc.token != "" {
			r.Header.Set("Authorization", "Bearer "+tc.token)
		}
		w := httptest.NewRecorder()
		e.api(w, r)
		if w.Code != tc.code {
			t.Fatalf("%s %s: %d", tc.method, tc.path, w.Code)
		}
	}
}

func TestRetention3000AndDiskAccounting(t *testing.T) {
	e, err := newEngine(Config{Dir: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	if e.cfg.FlowLimit != 3000 || e.cfg.StorageMiB != 512 {
		t.Fatal(e.cfg)
	}
	var oldest string
	for i := 0; i < 3001; i++ {
		id, err := e.record(Flow{URL: "http://example.test/retention"})
		if err != nil {
			t.Fatal(err)
		}
		if i == 0 {
			oldest = id
		}
	}
	if len(e.flows) != 3000 {
		t.Fatalf("retained %d", len(e.flows))
	}
	if _, err := os.Stat(filepath.Join(e.cfg.Dir, "flows", oldest+".json")); !os.IsNotExist(err) {
		t.Fatal("oldest retained")
	}
	restarted, err := newEngine(e.cfg)
	if err != nil {
		t.Fatal(err)
	}
	if len(restarted.flows) != 3000 || restarted.storageBytes != e.storageBytes {
		t.Fatal("restart accounting mismatch")
	}
	queueAPI(t, e, "/clear", `{}`)
	if e.storageBytes != 0 || len(e.flowSizes) != 0 {
		t.Fatal("clear did not reset accounting")
	}
	// Exceed the old 32 MiB cap using real serialized capture files.
	for i := 0; i < 36; i++ {
		if _, err := e.record(Flow{Request: Body{Text: string(bytes.Repeat([]byte("x"), 1<<20))}}); err != nil {
			t.Fatal(err)
		}
	}
	if len(e.flows) != 36 || e.storageBytes <= 32<<20 {
		t.Fatal("old disk cap remains")
	}
	e.cfg.StorageMiB = 32
	e.prune()
	if e.storageBytes > 32<<20 || len(e.flows) >= 36 {
		t.Fatal("configured disk cap not enforced")
	}
	var actual int64
	entries, err := os.ReadDir(filepath.Join(e.cfg.Dir, "flows"))
	if err != nil {
		t.Fatal(err)
	}
	for _, entry := range entries {
		info, err := entry.Info()
		if err != nil {
			t.Fatal(err)
		}
		actual += info.Size()
	}
	if actual != e.storageBytes {
		t.Fatalf("disk=%d tracked=%d", actual, e.storageBytes)
	}
}
