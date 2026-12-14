package main

import (
	"bufio"
	"bytes"
	"compress/gzip"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/andybalholm/brotli"
	"github.com/klauspost/compress/zstd"
	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"github.com/xjasonlyu/tun2socks/v2/core/device/iobased"
	"golang.org/x/net/http2"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

func testEngine(t *testing.T) *Engine {
	t.Helper()
	e, err := newEngine(Config{Dir: t.TempDir(), BodyLimit: 4096, FlowLimit: 10, HTTP3: true, Insecure: true})
	if err != nil {
		t.Fatal(err)
	}
	return e
}
func trust(e *Engine) *tls.Config {
	p := x509.NewCertPool()
	p.AddCert(e.ca)
	return &tls.Config{RootCAs: p, ServerName: "localhost"}
}
func echo(w http.ResponseWriter, r *http.Request) {
	b, _ := io.ReadAll(r.Body)
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("X-Origin-Protocol", r.Proto)
	w.Write([]byte(`{"echo":`))
	if len(b) == 0 {
		b = []byte(`"ok"`)
	}
	w.Write(b)
	w.Write([]byte(`}`))
}
func assertBody(t *testing.T, res *http.Response, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	b, err := io.ReadAll(res.Body)
	if err != nil || !bytes.Contains(b, []byte(`"echo"`)) {
		t.Fatalf("response %d %s %v", res.StatusCode, b, err)
	}
}
func TestCertificatePersistence(t *testing.T) {
	e := testEngine(t)
	other, err := newEngine(e.cfg)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(e.ca.Raw, other.ca.Raw) {
		t.Fatal("CA changed on restart")
	}
	c, err := e.certificate("localhost")
	if err != nil {
		t.Fatal(err)
	}
	leaf, _ := x509.ParseCertificate(c.Certificate[0])
	if err = leaf.CheckSignatureFrom(e.ca); err != nil {
		t.Fatal(err)
	}
}
func TestDecodeAndLimits(t *testing.T) {
	e := testEngine(t)
	raw := []byte(`{"message":"decoded payload"}`)
	for _, encoding := range []string{"gzip", "br", "zstd"} {
		var b bytes.Buffer
		var w io.WriteCloser
		switch encoding {
		case "gzip":
			w = gzip.NewWriter(&b)
		case "br":
			w = brotli.NewWriter(&b)
		case "zstd":
			w, _ = zstd.NewWriter(&b)
		}
		w.Write(raw)
		w.Close()
		cb := &captureBody{ReadCloser: io.NopCloser(&b), limit: 4096}
		io.Copy(io.Discard, cb)
		body := e.body(cb, http.Header{"Content-Encoding": []string{encoding}})
		if !strings.Contains(body.Text, "decoded payload") {
			t.Fatalf("%s: %+v", encoding, body)
		}
	}
	cb := &captureBody{ReadCloser: io.NopCloser(strings.NewReader(strings.Repeat("a", 9000))), limit: 4096}
	io.Copy(io.Discard, cb)
	b := e.body(cb, nil)
	if !b.Truncated || b.Bytes != 9000 || len(b.Text) != 4096 {
		t.Fatal(b)
	}
}
func TestExplicitHTTPAndCONNECT(t *testing.T) {
	e := testEngine(t)
	plain := httptest.NewServer(http.HandlerFunc(echo))
	defer plain.Close()
	tlsOrigin := httptest.NewUnstartedServer(http.HandlerFunc(echo))
	tlsOrigin.EnableHTTP2 = true
	tlsOrigin.StartTLS()
	defer tlsOrigin.Close()
	l, _ := net.Listen("tcp", "127.0.0.1:0")
	e.cfg.ProxyPort = l.Addr().(*net.TCPAddr).Port
	l.Close()
	if err := e.startProxy(); err != nil {
		t.Fatal(err)
	}
	proxy, _ := url.Parse("http://127.0.0.1:" + strings.Split(l.Addr().String(), ":")[1])
	tr := &http.Transport{Proxy: http.ProxyURL(proxy), TLSClientConfig: trust(e), ForceAttemptHTTP2: true}
	defer tr.CloseIdleConnections()
	c := http.Client{Transport: tr, Timeout: 10 * time.Second}
	res, err := c.Get(plain.URL)
	assertBody(t, res, err)
	res, err = c.Get(tlsOrigin.URL)
	assertBody(t, res, err)
	if res.Proto != "HTTP/2.0" {
		t.Fatal(res.Proto)
	}
}

func TestForwardingLimitsTrailersAndHTTP10(t *testing.T) {
	e := testEngine(t)
	payload := strings.Repeat("body", 4096)
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		if string(b) != payload {
			t.Errorf("upload changed: %d", len(b))
		}
		w.Header().Set("Trailer", "X-Checksum")
		io.WriteString(w, payload)
		w.Header().Set("X-Checksum", "complete")
	}))
	defer origin.Close()
	h := e.handler("", false, false, "")
	defer h.close()
	proxy := httptest.NewServer(h)
	defer proxy.Close()
	pu, _ := url.Parse(proxy.URL)
	tr := &http.Transport{Proxy: http.ProxyURL(pu)}
	defer tr.CloseIdleConnections()
	res, err := (&http.Client{Transport: tr}).Post(origin.URL, "text/plain", strings.NewReader(payload))
	if err != nil {
		t.Fatal(err)
	}
	got, err := io.ReadAll(res.Body)
	res.Body.Close()
	if err != nil || string(got) != payload || res.Trailer.Get("X-Checksum") != "complete" {
		t.Fatalf("response changed or trailer lost: %v %v", err, res.Trailer)
	}
	files, _ := filepath.Glob(filepath.Join(e.cfg.Dir, "flows", "*.json"))
	if len(files) != 1 {
		t.Fatal("missing saved flow")
	}
	b, _ := os.ReadFile(files[0])
	var flow Flow
	json.Unmarshal(b, &flow)
	if !flow.Request.Truncated || !flow.Response.Truncated || flow.Request.Bytes != int64(len(payload)) || flow.Response.Bytes != int64(len(payload)) {
		t.Fatal("capture bounds incorrect")
	}
	conn, err := net.Dial("tcp", strings.TrimPrefix(proxy.URL, "http://"))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	fmt.Fprintf(conn, "POST %s HTTP/1.0\r\nContent-Length: %d\r\n\r\n%s", origin.URL, len(payload), payload)
	response, err := http.ReadResponse(bufio.NewReader(conn), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	got, err = io.ReadAll(response.Body)
	if err != nil || string(got) != payload || response.Proto != "HTTP/1.0" {
		t.Fatal("HTTP/1.0 forwarding failed", err)
	}
}

func TestControlAuthAndUpstreamVerification(t *testing.T) {
	e := testEngine(t)
	e.cfg.Token = "local-control-secret"
	e.cfg.Insecure = false
	for _, tc := range []struct {
		method, path, token string
		status              int
	}{{"GET", "/flows", "", 401}, {"GET", "/flows", "bad", 401}, {"GET", "/flows", e.cfg.Token, 200}, {"GET", "/clear", e.cfg.Token, 404}, {"POST", "/clear", e.cfg.Token, 200}} {
		r := httptest.NewRequest(tc.method, tc.path, nil)
		r.Header.Set("Authorization", "Bearer "+tc.token)
		w := httptest.NewRecorder()
		e.api(w, r)
		if w.Code != tc.status {
			t.Fatalf("%s %s: %d", tc.method, tc.path, w.Code)
		}
	}
	origin := httptest.NewTLSServer(http.HandlerFunc(echo))
	defer origin.Close()
	h := e.handler("", true, false, "")
	defer h.close()
	w := httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest("GET", origin.URL, nil))
	if w.Code != 502 {
		t.Fatalf("untrusted upstream accepted: %d", w.Code)
	}
}
func TestDirectHTTP3(t *testing.T) {
	e := testEngine(t)
	cert, err := e.certificate("localhost")
	if err != nil {
		t.Fatal(err)
	}
	origin, _ := net.ListenPacket("udp", "127.0.0.1:0")
	s := &http3.Server{TLSConfig: &tls.Config{Certificates: []tls.Certificate{*cert}}, Handler: http.HandlerFunc(echo)}
	go s.Serve(origin)
	defer s.Close()
	in, _ := net.ListenPacket("udp", "127.0.0.1:0")
	defer in.Close()
	go e.serveQUIC(in, origin.LocalAddr().String())
	tr := &http3.Transport{TLSClientConfig: trust(e)}
	defer tr.Close()
	c := http.Client{Transport: tr, Timeout: 15 * time.Second}
	res, err := c.Post("https://"+in.LocalAddr().String()+"/h3", "application/json", strings.NewReader(`"quic"`))
	assertBody(t, res, err)
	if res.Proto != "HTTP/3.0" || res.Header.Get("X-Origin-Protocol") != "HTTP/3.0" {
		t.Fatal("not HTTP3 end-to-end")
	}
}

type packets struct {
	in, out chan []byte
	done    chan struct{}
}

func (p *packets) Read(b []byte) (int, error) {
	select {
	case v := <-p.in:
		return copy(b, v), nil
	case <-p.done:
		return 0, io.EOF
	}
}
func (p *packets) Write(b []byte) (int, error) {
	v := append([]byte(nil), b...)
	select {
	case p.out <- v:
		return len(b), nil
	case <-p.done:
		return 0, io.EOF
	}
}
func virtualClient(t *testing.T, e *Engine) *stack.Stack {
	t.Helper()
	a, b := make(chan []byte, 1024), make(chan []byte, 1024)
	done := make(chan struct{})
	p := &packets{a, b, done}
	s, err := e.startStack(p)
	if err != nil {
		t.Fatal(err)
	}
	link, _ := iobased.New(&packets{b, a, done}, 1500, 0)
	client := stack.New(stack.Options{NetworkProtocols: []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol}, TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol}})
	client.CreateNIC(1, link)
	client.AddProtocolAddress(1, tcpip.ProtocolAddress{Protocol: ipv4.ProtocolNumber, AddressWithPrefix: tcpip.AddressWithPrefix{Address: tcpip.AddrFrom4([4]byte{10, 91, 0, 2}), PrefixLen: 24}}, stack.AddressProperties{})
	subnet, _ := tcpip.NewSubnet(tcpip.AddrFrom4([4]byte{}), tcpip.MaskFromBytes([]byte{0, 0, 0, 0}))
	client.AddProtocolAddress(1, tcpip.ProtocolAddress{Protocol: ipv6.ProtocolNumber, AddressWithPrefix: tcpip.AddressWithPrefix{Address: tcpip.AddrFromSlice(net.ParseIP("fd91:ca::2").To16()), PrefixLen: 64}}, stack.AddressProperties{})
	subnet6, _ := tcpip.NewSubnet(tcpip.AddrFrom16([16]byte{}), tcpip.MaskFromBytes(make([]byte, 16)))
	client.SetRouteTable([]tcpip.Route{{Destination: subnet, NIC: 1}, {Destination: subnet6, NIC: 1}})
	t.Cleanup(func() { close(done); client.Close(); s.Close() })
	return client
}
func TestVPNStackTCPAndQUIC(t *testing.T) {
	for _, family := range []string{"ipv4", "ipv6"} {
		t.Run(family, func(t *testing.T) { testVPNFamily(t, family) })
	}
}
func testVPNFamily(t *testing.T, family string) {
	e := testEngine(t)
	e.cfg.CaptureUDP = true
	network, routeTarget, proto := "udp4", "1.1.1.1:53", ipv4.ProtocolNumber
	if family == "ipv6" {
		network, routeTarget, proto = "udp6", "[2606:4700:4700::1111]:53", ipv6.ProtocolNumber
	}
	route, routeErr := net.Dial(network, routeTarget)
	if routeErr != nil {
		if family == "ipv6" {
			t.Skipf("no IPv6 route: %v", routeErr)
		}
		t.Fatal(routeErr)
	}
	host := route.LocalAddr().(*net.UDPAddr).IP.String()
	route.Close()
	origin := httptest.NewUnstartedServer(http.HandlerFunc(echo))
	origin.Listener.Close()
	origin.Listener, _ = net.Listen("tcp", net.JoinHostPort(host, "0"))
	origin.EnableHTTP2 = true
	origin.StartTLS()
	defer origin.Close()
	cert, _ := e.certificate("localhost")
	udpOrigin, _ := net.ListenPacket("udp", net.JoinHostPort(host, "0"))
	h3s := &http3.Server{TLSConfig: &tls.Config{Certificates: []tls.Certificate{*cert}}, Handler: http.HandlerFunc(echo)}
	go h3s.Serve(udpOrigin)
	defer h3s.Close()
	tcpPort := origin.Listener.Addr().(*net.TCPAddr).Port
	udpPort := udpOrigin.LocalAddr().(*net.UDPAddr).Port
	e.cfg.Ports = fmt.Sprintf("%d,%d", tcpPort, udpPort)
	u, err := net.ListenPacket(network, net.JoinHostPort(host, "0"))
	if err != nil {
		t.Fatal(err)
	}
	defer u.Close()
	e.cfg.Ports += fmt.Sprintf(",%d", u.LocalAddr().(*net.UDPAddr).Port)
	client := virtualClient(t, e)
	addr := func(port int) tcpip.FullAddress {
		ip := net.ParseIP(host).To4()
		if family == "ipv6" {
			ip = net.ParseIP(host).To16()
		}
		return tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFromSlice(ip), Port: uint16(port)}
	}
	tr := &http2.Transport{TLSClientConfig: trust(e), DialTLSContext: func(ctx context.Context, network, target string, cfg *tls.Config) (net.Conn, error) {
		c, err := gonet.DialContextTCP(ctx, client, addr(tcpPort), proto)
		if err != nil {
			return nil, err
		}
		tc := tls.Client(c, cfg)
		err = tc.HandshakeContext(ctx)
		return tc, err
	}}
	defer tr.CloseIdleConnections()
	hc := http.Client{Transport: tr, Timeout: 15 * time.Second}
	res, err := hc.Get(origin.URL + "/vpn-h2")
	assertBody(t, res, err)
	udpC, err := gonet.DialUDP(client, nil, nil, proto)
	if err != nil {
		t.Fatal(err)
	}
	defer udpC.Close()
	h3tr := &http3.Transport{TLSClientConfig: trust(e), Dial: func(ctx context.Context, target string, tc *tls.Config, qc *quic.Config) (*quic.Conn, error) {
		return quic.Dial(ctx, packetView{udpC}, &net.UDPAddr{IP: net.ParseIP(host), Port: udpPort}, tc, qc)
	}}
	defer h3tr.Close()
	hc = http.Client{Transport: h3tr, Timeout: 20 * time.Second}
	res, err = hc.Post("https://"+udpOrigin.LocalAddr().String()+"/vpn-h3", "application/json", strings.NewReader(`"vpn-quic"`))
	assertBody(t, res, err)
	if res.Header.Get("X-Origin-Protocol") != "HTTP/3.0" {
		t.Fatal("QUIC path fell back")
	}
	// A non-HTTP UDP exchange uses the same IPv4/IPv6 stack but must pass
	// through intact instead of being handed to the QUIC interceptor.
	go func() {
		buf := make([]byte, 4096)
		n, peer, err := u.ReadFrom(buf)
		if err == nil {
			u.WriteTo(buf[:n], peer)
		}
	}()
	udpEcho, err := gonet.DialUDP(client, nil, nil, proto)
	if err != nil {
		t.Fatal(err)
	}
	defer udpEcho.Close()
	udpEcho.SetDeadline(time.Now().Add(5 * time.Second))
	message := []byte("MITMy UDP forwarding " + family)
	if _, err = udpEcho.WriteTo(message, u.LocalAddr()); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 4096)
	n, _, err := udpEcho.ReadFrom(buf)
	if err != nil || !bytes.Equal(buf[:n], message) {
		t.Fatalf("UDP mismatch: %v", err)
	}
	deadline := time.Now().Add(3 * time.Second)
	for {
		e.mu.Lock()
		var ids []string
		for _, f := range e.flows {
			if f.Packet != nil && f.DestinationPort == u.LocalAddr().(*net.UDPAddr).Port {
				ids = append(ids, f.ID)
			}
		}
		e.mu.Unlock()
		// The datagram is saved first; its reply then joins the same flow.
		if len(ids) == 1 {
			data, err := os.ReadFile(filepath.Join(e.cfg.Dir, "flows", ids[0]+".json"))
			if err != nil {
				t.Fatal(err)
			}
			var saved Flow
			json.Unmarshal(data, &saved)
			if saved.Request.Text == string(message) && saved.Response.Text == string(message) && saved.Packet.DecodedProtocol == "Text" && saved.Packet.ResponseProtocol == "Text" && saved.Packet.Direction == "Exchange" {
				break
			}
		}
		if time.Now().After(deadline) {
			t.Fatalf("expected one paired UDP exchange, got %d flows", len(ids))
		}
		time.Sleep(10 * time.Millisecond)
	}
}
