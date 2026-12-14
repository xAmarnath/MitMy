package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/quic-go/quic-go/http3"
)

func TestEditedForwardProtocols(t *testing.T) {
	for _, protocol := range []string{"HTTP/1.1", "HTTP/2.0", "HTTP/3.0"} {
		for _, variant := range []string{"preserve", "replace", "empty", "retarget", "preview-preserve", "preview-replace", "preview-empty", "preview-retarget", "preview-large"} {
			t.Run(protocol+"/"+variant, func(t *testing.T) {
				mode := strings.TrimPrefix(variant, "preview-")
				e := testEngine(t)
				e.intercept = true
				e.cfg.Insecure = true
				var hits atomic.Int32
				original := bytes.Repeat([]byte{0, 255, 42, 13, 10}, 16000)
				if mode == "large" {
					original = bytes.Repeat([]byte{0, 255, 42, 13, 10}, 240000)
					mode = "preserve"
				}
				expected := original
				if mode == "replace" || mode == "retarget" {
					expected = []byte{0, 255, 'e', 'd', 'i', 't'}
				}
				if mode == "empty" {
					expected = nil
				}
				handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					hits.Add(1)
					b, err := io.ReadAll(r.Body)
					if err != nil || !bytes.Equal(b, expected) || r.Method != "PATCH" || r.URL.RequestURI() != "/edited?q=yes" || r.Header.Get("X-Edited") != "yes" || r.Header.Get("X-Original") != "" {
						t.Errorf("edited upload: %s %s bytes=%d error=%v headers=%v", r.Method, r.URL, len(b), err, r.Header)
					}
					w.WriteHeader(201)
					w.Write([]byte("original-client-received-edit"))
				})
				var client *http.Client
				var endpoint, originURL string
				if protocol == "HTTP/3.0" {
					cert, err := e.certificate("localhost")
					if err != nil {
						t.Fatal(err)
					}
					origin, err := net.ListenPacket("udp", "127.0.0.1:0")
					if err != nil {
						t.Fatal(err)
					}
					h3 := &http3.Server{TLSConfig: &tls.Config{Certificates: []tls.Certificate{*cert}}, Handler: handler}
					go h3.Serve(origin)
					defer h3.Close()
					originURL = "https://" + origin.LocalAddr().String()
					incoming, err := net.ListenPacket("udp", "127.0.0.1:0")
					if err != nil {
						t.Fatal(err)
					}
					defer incoming.Close()
					go e.serveQUIC(incoming, origin.LocalAddr().String())
					tr := &http3.Transport{TLSClientConfig: trust(e)}
					defer tr.Close()
					client = &http.Client{Transport: tr, Timeout: 8 * time.Second}
					endpoint = "https://" + incoming.LocalAddr().String()
				} else {
					origin := httptest.NewServer(handler)
					defer origin.Close()
					originURL = origin.URL
					proxyHandler := e.handler(origin.Listener.Addr().String(), false, false, "")
					defer proxyHandler.close()
					proxy := httptest.NewUnstartedServer(proxyHandler)
					if protocol == "HTTP/2.0" {
						proxy.EnableHTTP2 = true
						proxy.StartTLS()
					} else {
						proxy.Start()
					}
					defer proxy.Close()
					client = proxy.Client()
					client.Timeout = 8 * time.Second
					endpoint = proxy.URL
				}
				defer queueAPI(t, e, "/intercept", `{"enabled":false}`)
				done := make(chan error, 1)
				go func() {
					req, _ := http.NewRequest("POST", endpoint+"/original", bytes.NewReader(original))
					req.Header.Set("X-Original", "remove")
					res, err := client.Do(req)
					if err == nil {
						b, re := io.ReadAll(res.Body)
						res.Body.Close()
						if re != nil {
							err = re
						} else if res.StatusCode != 201 || string(b) != "original-client-received-edit" {
							err = fmt.Errorf("response %d %s", res.StatusCode, b)
						}
					}
					done <- err
				}()
				held := waitPending(t, e, 1)
				if strings.HasPrefix(variant, "preview-") {
					for repeat := 0; repeat < 2; repeat++ {
						p := previewHeld(t, e, held[0].ID)
						want := original
						if len(want) > editableBodyLimit {
							want = want[:editableBodyLimit]
						}
						decoded, err := base64.StdEncoding.DecodeString(p.Base64)
						if err != nil || !bytes.Equal(decoded, want) || p.Truncated != (len(original) > editableBodyLimit) || p.Bytes != len(want) {
							t.Fatalf("original body preview mismatch: bytes=%d truncated=%v err=%v", p.Bytes, p.Truncated, err)
						}
					}
				}
				if hits.Load() != 0 {
					t.Fatal("reached upstream before forward")
				}
				target := strings.TrimSuffix(held[0].URL, "/original") + "/edited?q=yes"
				if mode == "retarget" {
					target = originURL + "/edited?q=yes"
				}
				edit := map[string]any{"method": "PATCH", "url": target, "headers": http.Header{"X-Edited": {"yes"}, "Content-Length": {"999"}}}
				if mode != "preserve" {
					edit["base64"] = base64.StdEncoding.EncodeToString(expected)
				}
				spec, _ := json.Marshal(map[string]any{"id": held[0].ID, "edit": edit})
				state := queueAPI(t, e, "/forward", string(spec))
				if state.Forwarded != 1 {
					t.Fatal(state)
				}
				if err := <-done; err != nil {
					t.Fatal(err)
				}
				if hits.Load() != 1 {
					t.Fatalf("forwarded %d times", hits.Load())
				}
			})
		}
	}
}

func TestForwardEditValidationKeepsHold(t *testing.T) {
	e := testEngine(t)
	e.intercept = true
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { _, err := e.awaitForward(ctx, Flow{URL: "http://example.test/"}, 0, false); done <- err }()
	id := waitPending(t, e, 1)[0].ID
	for _, edit := range []map[string]any{
		{"method": "GET", "url": "file:///etc/passwd"},
		{"method": "CONNECT", "url": "http://example.test"},
		{"method": "GET\r\nInjected", "url": "http://example.test"},
		{"method": "GET", "url": "http://example.test:0"},
		{"method": "GET", "url": "http://u:p@example.test"},
		{"method": "GET", "url": "http://example.test/#fragment"},
		{"method": "POST", "url": "http://example.test", "base64": "%%%"},
		{"method": "POST", "url": "http://example.test", "base64": base64.StdEncoding.EncodeToString(make([]byte, 1048577))},
		{"method": "GET", "url": "http://example.test", "headers": http.Header{"X-Test": {"v\r\nBad: yes"}}},
		{"method": "GET", "url": "http://example.test", "headers": http.Header{"Host": {"one", "two"}}},
		{"method": "GET", "url": "http://example.test", "headers": http.Header{"Upgrade": {"websocket"}}},
	} {
		spec, _ := json.Marshal(map[string]any{"id": id, "edit": edit})
		req := httptest.NewRequest("POST", "/forward", bytes.NewReader(spec))
		req.Header.Set("Authorization", "Bearer "+e.cfg.Token)
		w := httptest.NewRecorder()
		e.api(w, req)
		if w.Code != 400 {
			t.Fatalf("invalid edit returned %d", w.Code)
		}
		if len(queueAPI(t, e, "/intercept", "").Pending) != 1 {
			t.Fatal("invalid edit released hold")
		}
	}
	cancel()
	<-done
	waitPending(t, e, 0)
	spec := fmt.Sprintf(`{"id":%q,"edit":{"method":"GET","url":"http://example.test"}}`, id)
	req := httptest.NewRequest("POST", "/forward", strings.NewReader(spec))
	req.Header.Set("Authorization", "Bearer "+e.cfg.Token)
	w := httptest.NewRecorder()
	e.api(w, req)
	if w.Code != 404 {
		t.Fatal("stale edit was accepted")
	}
}

func TestReplaceUnsentExpectContinueUpload(t *testing.T) {
	e := testEngine(t)
	e.intercept = true
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		if string(b) != "new" {
			t.Errorf("body=%q", b)
		}
		w.Write([]byte("returned"))
	}))
	defer origin.Close()
	h := e.handler(origin.Listener.Addr().String(), false, false, "")
	defer h.close()
	proxy := httptest.NewServer(h)
	defer proxy.Close()
	conn, err := net.Dial("tcp", proxy.Listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(5 * time.Second))
	// No original body is sent at all: responding must not wait for those bytes.
	fmt.Fprintf(conn, "POST / HTTP/1.1\r\nHost: example.test\r\nContent-Length: 50\r\nExpect: 100-continue\r\n\r\n")
	held := waitPending(t, e, 1)
	spec := fmt.Sprintf(`{"id":%q,"edit":{"method":"POST","url":"http://example.test/","base64":"bmV3"}}`, held[0].ID)
	queueAPI(t, e, "/forward", spec)
	res, err := http.ReadResponse(bufio.NewReader(conn), nil)
	if err != nil {
		t.Fatal(err)
	}
	b, err := io.ReadAll(res.Body)
	res.Body.Close()
	if err != nil || string(b) != "returned" || !res.Close {
		t.Fatalf("response %s close=%v err=%v", b, res.Close, err)
	}
}
