package main

import (
	"bytes"
	"compress/gzip"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/quic-go/quic-go/http3"
)

func TestReplayHTTP3(t *testing.T) {
	e := testEngine(t)
	e.cfg.Token = "test-token"
	cert, err := e.certificate("localhost")
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	s := &http3.Server{TLSConfig: &tls.Config{Certificates: []tls.Certificate{*cert}}, Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Proto != "HTTP/3.0" {
			t.Error(r.Proto)
		}
		w.WriteHeader(201)
		io.Copy(w, r.Body)
	})}
	go s.Serve(conn)
	defer s.Close()
	code, f := replayCall(t, e, replayInput{Method: "POST", URL: "https://" + conn.LocalAddr().String() + "/quic", Protocol: "http3", Base64: base64.StdEncoding.EncodeToString([]byte("quic-body"))}, e.cfg.Token)
	if code != 200 || f.Status != 201 || f.Upstream != "HTTP/3.0" || f.Response.Text != "quic-body" || f.Error != "" {
		t.Fatalf("HTTP/3 replay failed: %d %+v", code, f)
	}
}

func replayCall(t *testing.T, e *Engine, in replayInput, token string) (int, Flow) {
	t.Helper()
	b, _ := json.Marshal(in)
	r := httptest.NewRequest("POST", "http://localhost/replay", bytes.NewReader(b))
	r.Header.Set("Authorization", "Bearer "+token)
	w := httptest.NewRecorder()
	e.api(w, r)
	var f Flow
	if w.Code == 200 {
		if err := json.Unmarshal(w.Body.Bytes(), &f); err != nil {
			t.Fatal(err)
		}
	}
	return w.Code, f
}

func TestReplayEditedBinaryHeadersAndRecording(t *testing.T) {
	e := testEngine(t)
	e.cfg.Token = "replay-test-token"
	payload := []byte{0, 1, 2, 255, 13, 10, 34}
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		if !bytes.Equal(b, payload) || r.Method != "PATCH" || r.URL.RequestURI() != "/edited?q=1" || r.ContentLength != int64(len(payload)) {
			t.Error("edited request changed")
		}
		if strings.Join(r.Header.Values("X-Test"), ",") != "first,second" || r.Header.Get("X-Remove") != "" {
			t.Error("header preservation/stripping failed")
		}
		w.Header().Set("Content-Encoding", "gzip")
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(201)
		z := gzip.NewWriter(w)
		z.Write([]byte(`{"replayed":true}`))
		z.Close()
	}))
	defer origin.Close()
	code, f := replayCall(t, e, replayInput{Method: "PATCH", URL: origin.URL + "/edited?q=1", Protocol: "auto", Base64: base64.StdEncoding.EncodeToString(payload),
		Headers: http.Header{"X-Test": {"first", "second"}, "Content-Length": {"9999"}, "Connection": {"X-Remove"}, "X-Remove": {"gone"}}}, e.cfg.Token)
	if code != 200 || f.Status != 201 || f.Error != "" || !strings.Contains(f.Response.Text, `"replayed": true`) {
		t.Fatalf("unexpected result %d %+v", code, f)
	}
	if f.Request.Base64 != base64.StdEncoding.EncodeToString(payload) || f.ID == "" || f.AppName != "MITMy · Replay" {
		t.Fatal("missing request bytes/identity")
	}
	if _, err := os.Stat(filepath.Join(e.cfg.Dir, "flows", f.ID+".json")); err != nil {
		t.Fatal(err)
	}
}

func TestReplayValidationAndAuthorization(t *testing.T) {
	e := testEngine(t)
	e.cfg.Token = "test-token"
	valid := replayInput{Method: "GET", URL: "http://127.0.0.1:1/", Protocol: "auto"}
	if code, _ := replayCall(t, e, valid, "bad"); code != 401 {
		t.Fatal(code)
	}
	for _, change := range []func(*replayInput){
		func(i *replayInput) { i.URL = "file:///etc/passwd" }, func(i *replayInput) { i.URL = "https://a:b@localhost/" },
		func(i *replayInput) { i.Method = "GET\r\nBad" }, func(i *replayInput) { i.Method = "CONNECT" },
		func(i *replayInput) { i.Base64 = "!" }, func(i *replayInput) { i.Base64 = base64.StdEncoding.EncodeToString(make([]byte, 1048577)) },
		func(i *replayInput) { i.Headers = http.Header{"X-Test": {"a\r\nInjected: yes"}} },
		func(i *replayInput) { i.Headers = http.Header{"Upgrade": {"websocket"}} },
		func(i *replayInput) { i.Protocol = "http3" }, func(i *replayInput) { i.Protocol = "bogus" },
	} {
		in := valid
		change(&in)
		if code, _ := replayCall(t, e, in, e.cfg.Token); code != 400 {
			t.Fatalf("validation returned %d", code)
		}
	}
	if len(e.flows) != 0 {
		t.Fatal("invalid inputs recorded or sent")
	}
}

func TestReplayRedirectTLSAndHTTP2(t *testing.T) {
	e := testEngine(t)
	e.cfg.Token = "test-token"
	seen := 0
	origin := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seen++
		w.Header().Set("Location", "/next")
		w.WriteHeader(302)
	}))
	origin.EnableHTTP2 = true
	origin.StartTLS()
	defer origin.Close()
	in := replayInput{Method: "GET", URL: origin.URL, Protocol: "auto"}
	code, f := replayCall(t, e, in, e.cfg.Token)
	if code != 200 || f.Status != 302 || seen != 1 || f.Upstream != "HTTP/2.0" {
		t.Fatalf("redirect/H2 failed: %d %+v", code, f)
	}
	e.cfg.Insecure = false
	_, f = replayCall(t, e, in, e.cfg.Token)
	if f.Error == "" || f.Status != 0 || seen != 1 {
		t.Fatal("untrusted TLS was accepted")
	}
}

func TestReplayResponseLimitAndFailure(t *testing.T) {
	e := testEngine(t)
	e.cfg.Token = "test-token"
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, strings.Repeat("x", 10000)) }))
	defer origin.Close()
	_, f := replayCall(t, e, replayInput{Method: "GET", URL: origin.URL, Protocol: "http1"}, e.cfg.Token)
	if f.Response.Bytes != 10000 || !f.Response.Truncated || len(f.Response.Text) != 4096 {
		t.Fatal("preview limit broken")
	}
	_, f = replayCall(t, e, replayInput{Method: "GET", URL: "http://127.0.0.1:1/", Protocol: "auto"}, e.cfg.Token)
	if f.Error == "" || f.ID == "" {
		t.Fatal("network failure was not recorded")
	}
}
