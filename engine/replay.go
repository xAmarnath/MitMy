package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"strings"
	"time"

	"github.com/quic-go/quic-go/http3"
	"golang.org/x/net/http/httpguts"
)

type replayInput struct {
	Method   string      `json:"method"`
	URL      string      `json:"url"`
	Headers  http.Header `json:"headers"`
	Base64   string      `json:"base64"`
	Protocol string      `json:"protocol"`
}

func (e *Engine) replay(w http.ResponseWriter, r *http.Request) {
	var in replayInput
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 2*1024*1024))
	if err := dec.Decode(&in); err != nil {
		http.Error(w, "Invalid request JSON or request exceeds 2 MiB", 400)
		return
	}
	if err := dec.Decode(new(any)); err != io.EOF {
		http.Error(w, "Expected one JSON request", 400)
		return
	}
	u, err := url.Parse(in.URL)
	if err != nil || u.Hostname() == "" || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil || u.Fragment != "" {
		http.Error(w, "Use an absolute HTTP(S) URL without credentials or fragment", 400)
		return
	}
	if !httpguts.ValidHeaderFieldName(in.Method) || strings.EqualFold(in.Method, "CONNECT") {
		http.Error(w, "Invalid method; CONNECT tunnels cannot be replayed", 400)
		return
	}
	if in.Protocol != "auto" && in.Protocol != "http1" && in.Protocol != "http3" {
		http.Error(w, "Choose auto, http1 or http3", 400)
		return
	}
	if in.Protocol == "http3" && u.Scheme != "https" {
		http.Error(w, "HTTP/3 needs HTTPS", 400)
		return
	}
	raw, err := base64.StdEncoding.Strict().DecodeString(in.Base64)
	if err != nil || len(raw) > 1048576 {
		http.Error(w, "Body must be valid Base64, up to 1 MiB", 400)
		return
	}
	hdr := make(http.Header)
	for k, vs := range in.Headers {
		if !httpguts.ValidHeaderFieldName(k) {
			http.Error(w, "Invalid header name", 400)
			return
		}
		for _, v := range vs {
			if !httpguts.ValidHeaderFieldValue(v) {
				http.Error(w, "Invalid header value", 400)
				return
			}
			hdr.Add(k, v)
		}
	}
	if hdr.Get("Upgrade") != "" {
		http.Error(w, "Upgraded streams cannot be replayed", 400)
		return
	}
	stripHop(hdr)
	hdr.Del("Content-Length")
	select {
	case e.active <- struct{}{}:
		defer func() { <-e.active }()
	default:
		http.Error(w, "Capture connection limit reached", 503)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, in.Method, in.URL, bytes.NewReader(raw))
	if err != nil {
		http.Error(w, err.Error(), 400)
		return
	}
	req.Header = hdr
	if hosts := hdr.Values("Host"); len(hosts) > 1 {
		http.Error(w, "Use at most one Host header", 400)
		return
	}
	if host := hdr.Get("Host"); host != "" {
		req.Host = host
		hdr.Del("Host")
	}
	// No redirects/retries: one explicit send corresponds to one exchange.
	req.GetBody = nil
	tcp := &http.Transport{ForceAttemptHTTP2: in.Protocol != "http1", DisableCompression: true,
		TLSClientConfig: &tls.Config{InsecureSkipVerify: e.cfg.Insecure}, DialContext: (&net.Dialer{Timeout: 15 * time.Second}).DialContext,
		TLSHandshakeTimeout: 15 * time.Second, ResponseHeaderTimeout: 20 * time.Second}
	defer tcp.CloseIdleConnections()
	var transport http.RoundTripper = tcp
	if in.Protocol == "http3" {
		h3 := &http3.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: e.cfg.Insecure}, DisableCompression: true}
		defer h3.Close()
		transport = h3
	}
	started := time.Now()
	f := Flow{Time: started.Format(time.RFC3339), Method: in.Method, URL: in.URL, Protocol: "Replay", RequestHeaders: hdr.Clone()}
	f.AppPackage = "dev.iqoo.capture"
	f.AppName = "MITMy · Replay"
	f.AppUID = -1
	f.Attribution = "Sent from the replay editor"
	f.Hostname = u.Hostname()
	f.RequestHeaders.Set("Host", req.Host)
	f.RequestHeaders.Set("Content-Length", fmt.Sprint(len(raw)))
	rb := &captureBody{ReadCloser: io.NopCloser(bytes.NewReader(raw)), limit: e.cfg.BodyLimit}
	io.Copy(io.Discard, rb)
	f.Request = e.body(rb, hdr)
	req = req.WithContext(httptrace.WithClientTrace(req.Context(), &httptrace.ClientTrace{GotConn: func(info httptrace.GotConnInfo) {
		host, _, err := net.SplitHostPort(info.Conn.RemoteAddr().String())
		if err == nil {
			f.DestinationIP = host
		}
	}}))
	res, err := transport.RoundTrip(req)
	if err != nil {
		f.Error = err.Error()
	} else {
		defer res.Body.Close()
		f.Status = res.StatusCode
		f.Upstream = res.Proto
		f.ResponseHeaders = res.Header.Clone()
		rb := &captureBody{ReadCloser: res.Body, limit: e.cfg.BodyLimit}
		// Bound both time and download size, including streaming endpoints.
		n, readErr := io.Copy(io.Discard, io.LimitReader(rb, 8*1024*1024+1))
		f.Response = e.body(rb, res.Header)
		if readErr != nil {
			f.Error = readErr.Error()
			f.Response.Truncated = true
		}
		if n > 8*1024*1024 {
			f.Response.Truncated = true
			f.Response.Note += " Replay stopped after 8 MiB."
		}
	}
	f.Duration = time.Since(started).Milliseconds()
	id, err := e.record(f)
	if err != nil {
		http.Error(w, "Request sent but saving the result failed", 500)
		return
	}
	f.ID = id
	json.NewEncoder(w).Encode(f)
}
