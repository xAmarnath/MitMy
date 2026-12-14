package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"strings"
	"sync"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"golang.org/x/net/http2"
)

type bufferedConn struct {
	net.Conn
	r *bufio.Reader
}

func (c *bufferedConn) Read(p []byte) (int, error) { return c.r.Read(p) }

type oneListener struct {
	c        net.Conn
	done     chan struct{}
	once     sync.Once
	accepted bool
}

func (l *oneListener) Accept() (net.Conn, error) {
	if !l.accepted {
		l.accepted = true
		return &notifyingConn{Conn: l.c, done: l.done}, nil
	}
	<-l.done
	return nil, net.ErrClosed
}
func (l *oneListener) Close() error   { l.once.Do(func() { l.c.Close() }); return nil }
func (l *oneListener) Addr() net.Addr { return l.c.LocalAddr() }

type notifyingConn struct {
	net.Conn
	done chan struct{}
	once sync.Once
}

func (c *notifyingConn) Close() error { c.once.Do(func() { close(c.done) }); return c.Conn.Close() }
func pipe(a, b net.Conn) {
	defer a.Close()
	defer b.Close()
	done := make(chan struct{})
	go func() { io.Copy(a, b); a.SetDeadline(time.Now()); close(done) }()
	io.Copy(b, a)
	b.SetDeadline(time.Now())
	<-done
}
func (e *Engine) tunnel(c net.Conn, target string, metadata ...*connectionMeta) {
	up, err := net.DialTimeout("tcp", target, 15*time.Second)
	if err != nil {
		e.failed(target, "TCP", err, metadata...)
		c.Close()
		return
	}
	pipe(c, up)
}
func (e *Engine) serveTCP(c net.Conn, target string, forcedTLS bool, metadata ...*connectionMeta) {
	meta := firstMeta(metadata)
	defer c.Close()
	if e.bypass(target) {
		e.tunnel(c, target)
		return
	}
	c.SetReadDeadline(time.Now().Add(15 * time.Second))
	br := bufio.NewReader(c)
	lead, err := br.Peek(1)
	if err != nil {
		return
	}
	bc := &bufferedConn{Conn: c, r: br}
	c.SetReadDeadline(time.Time{})
	tlsMode := forcedTLS || lead[0] == 22
	proto := "http/1.1"
	var srvConn net.Conn = bc
	tlsInfo := ""
	if tlsMode {
		tc := tls.Server(bc, e.tlsConfig(target, meta))
		tc.SetDeadline(time.Now().Add(15 * time.Second))
		if err = tc.Handshake(); err != nil {
			e.failed(target, "TLS", err, meta)
			return
		}
		tc.SetDeadline(time.Time{})
		srvConn = tc
		proto = tc.ConnectionState().NegotiatedProtocol
		tlsInfo = tls.VersionName(tc.ConnectionState().Version)
	} else {
		if lead[0] == 'P' {
			peek, _ := br.Peek(14)
			if string(peek) == "PRI * HTTP/2.0" {
				proto = "h2"
			}
		}
		if !strings.ContainsRune("GPHDCOT", rune(lead[0])) {
			e.tunnel(bc, target)
			return
		}
	}
	handler := e.handler(target, tlsMode, false, tlsInfo, meta)
	defer handler.close()
	if proto == "h2" {
		s := &http2.Server{IdleTimeout: 60 * time.Second, MaxConcurrentStreams: 64}
		s.ServeConn(srvConn, &http2.ServeConnOpts{Handler: handler})
		return
	}
	l := &oneListener{c: srvConn, done: make(chan struct{})}
	s := http.Server{Handler: handler, ReadHeaderTimeout: 20 * time.Second, IdleTimeout: 60 * time.Second, MaxHeaderBytes: 1 << 20}
	s.Serve(l)
}
func (e *Engine) startProxy() error {
	if e.cfg.ProxyPort < 1024 || e.cfg.ProxyPort > 65535 {
		return fmt.Errorf("proxy port must be 1024–65535")
	}
	l, err := net.Listen("tcp4", fmt.Sprintf("127.0.0.1:%d", e.cfg.ProxyPort))
	if err != nil {
		return err
	}
	s := &http.Server{ReadHeaderTimeout: 15 * time.Second, IdleTimeout: 60 * time.Second, Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodConnect {
			target := r.Host
			if _, _, err := net.SplitHostPort(target); err != nil {
				target = net.JoinHostPort(target, "443")
			}
			h, ok := w.(http.Hijacker)
			if !ok {
				http.Error(w, "CONNECT needs HTTP/1", 400)
				return
			}
			c, b, err := h.Hijack()
			if err != nil {
				return
			}
			b.WriteString("HTTP/1.1 200 Connection Established\r\n\r\n")
			b.Flush()
			go e.serveTCP(&bufferedConn{Conn: c, r: b.Reader}, target, true)
			return
		}
		if !r.URL.IsAbs() {
			http.Error(w, "Use an explicit HTTP proxy URL", 400)
			return
		}
		h := e.handler("", false, false, "")
		defer h.close()
		h.ServeHTTP(w, r)
	})}
	go s.Serve(l)
	return nil
}
func stripHop(h http.Header) {
	for _, v := range strings.Split(strings.Join(h.Values("Connection"), ","), ",") {
		if v = strings.TrimSpace(v); v != "" {
			h.Del(v)
		}
	}
	for _, k := range []string{"Connection", "Proxy-Connection", "Keep-Alive", "Proxy-Authenticate", "Proxy-Authorization", "TE", "Trailer", "Transfer-Encoding", "Upgrade"} {
		h.Del(k)
	}
}

type ownedHandler struct {
	http.Handler
	close func()
}

func (e *Engine) handler(target string, secure, h3 bool, tlsInfo string, metadata ...*connectionMeta) *ownedHandler {
	dial := func(ctx context.Context, network, addr string) (net.Conn, error) {
		if target != "" {
			addr = target
		}
		d := net.Dialer{Timeout: 15 * time.Second}
		return d.DialContext(ctx, network, addr)
	}
	tcpT := &http.Transport{DialContext: dial, ForceAttemptHTTP2: true, TLSClientConfig: &tls.Config{InsecureSkipVerify: e.cfg.Insecure}, DisableCompression: true, MaxIdleConns: 8, MaxIdleConnsPerHost: 4, IdleConnTimeout: 30 * time.Second, TLSHandshakeTimeout: 15 * time.Second, ResponseHeaderTimeout: 30 * time.Second}
	var rt http.RoundTripper = tcpT
	if h3 {
		rt = &http3.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: e.cfg.Insecure}, DisableCompression: true, QUICConfig: &quic.Config{MaxIdleTimeout: 30 * time.Second, HandshakeIdleTimeout: 15 * time.Second}, Dial: func(ctx context.Context, addr string, tc *tls.Config, qc *quic.Config) (*quic.Conn, error) {
			if target != "" {
				addr = target
			}
			return quic.DialAddr(ctx, addr, tc, qc)
		}}
	}
	closeTransport := tcpT.CloseIdleConnections
	if h3 {
		closeTransport = func() { rt.(*http3.Transport).Close() }
	}
	return &ownedHandler{close: closeTransport, Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case e.active <- struct{}{}:
			defer func() { <-e.active }()
		default:
			http.Error(w, "Capture connection limit reached", 503)
			return
		}
		start := time.Now()
		out := r.Clone(r.Context())
		out.RequestURI = ""
		out.Header = r.Header.Clone()
		scheme := "http"
		if secure {
			scheme = "https"
		}
		if out.URL.Scheme == "" {
			out.URL.Scheme = scheme
		}
		if out.URL.Host == "" {
			out.URL.Host = r.Host
		}
		f := Flow{Time: start.Format(time.RFC3339), Method: r.Method, URL: out.URL.String(), Protocol: r.Proto, RequestHeaders: r.Header.Clone(), TLS: tlsInfo}
		f.ConnectionInfo = firstMeta(metadata).snapshot()
		if host := out.URL.Hostname(); host != "" && net.ParseIP(host) == nil {
			f.Hostname = host
			f.HostnameSource = "HTTP authority"
		}
		if r.ContentLength > 0 {
			f.RequestHeaders.Set("Content-Length", fmt.Sprint(r.ContentLength))
		}
		f.RequestHeaders.Set("Host", r.Host)
		var heldBody *heldUpload
		if r.Body != nil && r.Body != http.NoBody {
			heldBody = &heldUpload{source: r.Body, deadline: http.NewResponseController(w).SetReadDeadline}
			out.Body = heldBody
		}
		edit, holdErr := e.awaitForward(r.Context(), f, r.ContentLength, r.Body != nil && r.Body != http.NoBody, heldBody)
		if holdErr != nil {
			f.Error = "Held request canceled: " + holdErr.Error()
			f.Request = Body{Truncated: r.Body != nil && r.Body != http.NoBody, Note: "Canceled before forwarding; request body was not read."}
			f.Duration = time.Since(start).Milliseconds()
			e.record(f)
			return
		}
		transport := rt
		if edit != nil {
			changedDestination := !strings.EqualFold(edit.url.Host, out.URL.Host) || edit.url.Scheme != out.URL.Scheme
			edit.apply(out)
			if edit.replaceBody && r.ProtoMajor == 1 && r.Body != nil && r.Body != http.NoBody {
				// The original upload may never arrive (Expect: 100-continue or
				// a streaming producer). Return the edited response without draining
				// it, and close this incoming connection so unread bytes cannot be
				// mistaken for the next request. HTTP/2 and /3 cancel only the stream.
				controller := http.NewResponseController(w)
				controller.EnableFullDuplex()
				w.Header().Set("Connection", "close")
				defer func() { controller.SetReadDeadline(time.Now()) }()
			}
			f.Method, f.URL = out.Method, out.URL.String()
			f.Hostname, f.HostnameSource = out.URL.Hostname(), "Edited HTTP authority"
			f.RequestHeaders = out.Header.Clone()
			f.RequestHeaders.Set("Host", out.Host)
			if out.ContentLength >= 0 {
				f.RequestHeaders.Set("Content-Length", fmt.Sprint(out.ContentLength))
			}
			// A different authority must not use the original VPN/CONNECT destination.
			if changedDestination {
				fresh := tcpT.Clone()
				fresh.DialContext = (&net.Dialer{Timeout: 15 * time.Second}).DialContext
				defer fresh.CloseIdleConnections()
				transport = fresh
				f.DestinationIP, f.DestinationPort = "", 0
				if h3 && out.URL.Scheme == "https" {
					quicTransport := &http3.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: e.cfg.Insecure}, DisableCompression: true,
						QUICConfig: &quic.Config{MaxIdleTimeout: 30 * time.Second, HandshakeIdleTimeout: 15 * time.Second}}
					defer quicTransport.Close()
					transport = quicTransport
				}
				out = out.WithContext(httptrace.WithClientTrace(out.Context(), &httptrace.ClientTrace{GotConn: func(info httptrace.GotConnInfo) {
					host, port, err := net.SplitHostPort(info.Conn.RemoteAddr().String())
					if err == nil {
						f.DestinationIP = host
						fmt.Sscan(port, &f.DestinationPort)
					}
				}}))
			}
		}
		upload := out.Body
		uploadLength := out.ContentLength

		rb := &captureBody{ReadCloser: upload, limit: e.cfg.BodyLimit}
		requestBody := func() Body {
			b := e.body(rb, out.Header)
			rb.mu.Lock()
			complete := rb.eof || upload == nil || upload == http.NoBody || (uploadLength >= 0 && rb.n == uploadLength)
			rb.mu.Unlock()
			if !complete {
				b.Truncated = true
				b.Note = "Request upload was incomplete when the exchange ended. " + b.Note
			}
			return b
		}
		if upload != nil && upload != http.NoBody {
			out.Body = rb
		}
		upgrade := out.Header.Get("Upgrade")
		stripHop(out.Header)
		// Upgrade streams are forwarded as byte streams after the HTTP handshake.
		if upgrade != "" {
			out.Header.Set("Connection", "Upgrade")
			out.Header.Set("Upgrade", upgrade)
		}
		res, err := transport.RoundTrip(out)
		if err != nil {
			f.Error = err.Error()
			f.Request = requestBody()
			f.Duration = time.Since(start).Milliseconds()
			e.record(f)
			http.Error(w, "Upstream request failed: "+err.Error(), 502)
			return
		}
		defer res.Body.Close()
		f.Upstream = res.Proto
		f.Status = res.StatusCode
		f.ResponseHeaders = res.Header.Clone()
		f.Request = requestBody()
		if res.StatusCode == 101 {
			up, ok := res.Body.(io.ReadWriteCloser)
			hj, hok := w.(http.Hijacker)
			if ok && hok {
				c, b, err := hj.Hijack()
				if err == nil {
					fmt.Fprintf(b, "HTTP/1.1 101 Switching Protocols\r\n")
					res.Header.Write(b)
					b.WriteString("\r\n")
					b.Flush()
					f.Response.Note = "Upgraded stream; frames are forwarded without body decoding."
					f.Duration = time.Since(start).Milliseconds()
					e.record(f)
					defer c.Close()
					done := make(chan struct{})
					go func() { io.Copy(c, up); c.Close(); close(done) }()
					io.Copy(up, b)
					up.Close()
					<-done
					return
				}
			}
			f.Error = "Upgrade unavailable on this transport"
			e.record(f)
			http.Error(w, f.Error, 502)
			return
		}
		stripHop(res.Header)
		for k := range res.Trailer {
			w.Header().Add("Trailer", k)
		}
		for k, vs := range res.Header {
			for _, v := range vs {
				w.Header().Add(k, v)
			}
		}
		w.WriteHeader(res.StatusCode)
		body := &captureBody{ReadCloser: res.Body, limit: e.cfg.BodyLimit}
		buf := make([]byte, 32*1024)
		for {
			n, re := body.Read(buf)
			if n > 0 {
				_, we := w.Write(buf[:n])
				if we != nil {
					f.Error = "Client write: " + we.Error()
					break
				}
				if fl, ok := w.(http.Flusher); ok {
					fl.Flush()
				}
			}
			if re != nil {
				if re != io.EOF {
					f.Error = "Response read: " + re.Error()
				}
				break
			}
		}
		for k, vals := range res.Trailer {
			w.Header()[http.TrailerPrefix+k] = vals
		}
		f.Request = requestBody()
		if f.Request.Bytes == 0 {
			if text := queryProtobuf(f.URL); text != "" {
				f.Request.Text, f.Request.Note = text, "Decoded from the URL query; schema-less protobuf, field types are guessed."
			}
		}
		f.Response = e.body(body, f.ResponseHeaders)
		if f.Error != "" {
			f.Response.Truncated = true
			f.Response.Note = "Response did not finish. " + f.Response.Note
		}
		f.Duration = time.Since(start).Milliseconds()
		e.record(f)
	})}
}

// packetView intentionally exposes only net.PacketConn, disabling UDP offloads
// that require a kernel socket and are unavailable on the userspace VPN stack.
type packetView struct{ net.PacketConn }

func (p packetView) ReadFrom(b []byte) (int, net.Addr, error) {
	p.PacketConn.SetReadDeadline(time.Now().Add(90 * time.Second))
	return p.PacketConn.ReadFrom(b)
}
func (e *Engine) serveQUIC(p net.PacketConn, target string, metadata ...*connectionMeta) {
	defer p.Close()
	meta := firstMeta(metadata)
	h := e.handler(target, true, true, "TLS 1.3 / QUIC", meta)
	defer h.close()
	s := &http3.Server{TLSConfig: e.tlsConfig(target, meta), QUICConfig: &quic.Config{MaxIdleTimeout: 45 * time.Second, KeepAlivePeriod: 15 * time.Second, HandshakeIdleTimeout: 15 * time.Second, MaxIncomingStreams: 64}, Handler: h, MaxHeaderBytes: 1 << 20}
	defer s.Close()
	if err := s.Serve(packetView{p}); err != nil && !strings.Contains(err.Error(), "closed") && !strings.Contains(err.Error(), "timeout") {
		e.failed(target, "HTTP/3", err, meta)
	}
}
