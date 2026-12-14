package main

import (
	"bytes"
	"compress/flate"
	"compress/gzip"
	"compress/zlib"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"flag"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode/utf8"

	"github.com/andybalholm/brotli"
	"github.com/klauspost/compress/zstd"
)

type Config struct {
	UDPBlockedApps string `json:"udpBlockedApps"`
	BlockUDPDNS    bool   `json:"blockUdpDns"`
	Dir            string `json:"dir"`
	Token          string `json:"token"`
	Mode           string `json:"mode"`
	Socket         string `json:"socket"`
	OwnerSocket    string `json:"ownerSocket"`
	ProxyPort      int    `json:"proxyPort"`
	CaptureUDP     bool   `json:"captureUdp"`
	HTTP3          bool   `json:"http3"`
	Insecure       bool   `json:"insecure"`
	BodyLimit      int    `json:"bodyLimit"`
	FlowLimit      int    `json:"flowLimit"`
	StorageMiB     int    `json:"storageMiB"`
	Intercept      bool   `json:"intercept"`
	Ports          string `json:"ports"`
	Bypass         string `json:"bypass"`
}
type Body struct {
	Text      string `json:"text"`
	Base64    string `json:"base64"`
	Bytes     int64  `json:"bytes"`
	Truncated bool   `json:"truncated"`
	Note      string `json:"note"`
}
type Flow struct {
	ConnectionInfo
	Packet          *UDPPacket  `json:"packet,omitempty"`
	ID              string      `json:"id"`
	Pending         bool        `json:"pending,omitempty"`
	Time            string      `json:"time"`
	Method          string      `json:"method"`
	URL             string      `json:"url"`
	Protocol        string      `json:"protocol"`
	Upstream        string      `json:"upstream"`
	Status          int         `json:"status"`
	Duration        int64       `json:"duration"`
	RequestHeaders  http.Header `json:"requestHeaders"`
	ResponseHeaders http.Header `json:"responseHeaders"`
	Request         Body        `json:"request"`
	Response        Body        `json:"response"`
	Error           string      `json:"error"`
	TLS             string      `json:"tls"`
}
type Engine struct {
	cfg          Config
	ca           *x509.Certificate
	key          *ecdsa.PrivateKey
	mu           sync.Mutex
	certs        map[string]*tls.Certificate
	flows        []Flow
	seq          int64
	active       chan struct{}
	connections  chan struct{}
	udpSlots     chan struct{}
	udpDropped   atomic.Uint64
	udpEpoch     atomic.Uint64
	interceptMu  sync.Mutex
	intercept    bool
	pending      map[string]*heldRequest
	heldSeq      uint64
	flowSizes    map[string]int64
	storageBytes int64
}

func main() {
	cfgPath := flag.String("config", "", "config file")
	initDir := flag.String("init", "", "initialize CA")
	flag.Parse()
	if *initDir != "" {
		_, err := newEngine(Config{Dir: *initDir})
		if err != nil {
			log.Fatal(err)
		}
		return
	}
	b, err := os.ReadFile(*cfgPath)
	if err != nil {
		log.Fatal(err)
	}
	var cfg Config
	if err = json.Unmarshal(b, &cfg); err != nil {
		log.Fatal(err)
	}
	e, err := newEngine(cfg)
	if err != nil {
		log.Fatal(err)
	}
	if len(cfg.Token) < 24 {
		log.Fatal("Control token too short")
	}
	if cfg.Mode == "proxy" {
		if err = e.startProxy(); err != nil {
			log.Fatal(err)
		}
	} else if cfg.Mode == "vpn" {
		if err = e.startVPN(); err != nil {
			log.Fatal(err)
		}
	} else {
		log.Fatal("Unknown mode")
	}
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		log.Fatal(err)
	}
	ready, _ := json.Marshal(map[string]any{"port": ln.Addr().(*net.TCPAddr).Port, "mode": cfg.Mode})
	atomicFile(filepath.Join(cfg.Dir, "ready.json"), ready)
	log.Printf("READY %s", ready)
	s := http.Server{Handler: http.HandlerFunc(e.api), ReadHeaderTimeout: 5 * time.Second, IdleTimeout: 15 * time.Second, MaxHeaderBytes: 8192}
	log.Fatal(s.Serve(ln))
}
func atomicFile(path string, b []byte) error {
	if err := os.WriteFile(path+".tmp", b, 0600); err != nil {
		return err
	}
	return os.Rename(path+".tmp", path)
}
func newEngine(c Config) (*Engine, error) {
	if c.BodyLimit < 4096 || c.BodyLimit > 1048576 {
		c.BodyLimit = 262144
	}
	if c.FlowLimit < 10 || c.FlowLimit > 3000 {
		c.FlowLimit = 3000
	}
	if c.StorageMiB < 32 || c.StorageMiB > 2048 {
		c.StorageMiB = 512
	}
	if c.Ports == "" {
		c.Ports = "80,443,8080,8443"
	}
	if err := os.MkdirAll(filepath.Join(c.Dir, "flows"), 0700); err != nil {
		return nil, err
	}
	e := &Engine{cfg: c, certs: map[string]*tls.Certificate{}, active: make(chan struct{}, 128), connections: make(chan struct{}, 512), udpSlots: make(chan struct{}, 32)}
	e.intercept = c.Intercept
	e.pending = make(map[string]*heldRequest)
	e.flowSizes = make(map[string]int64)
	caDir, err := authorityDir(c.Dir)
	if err != nil {
		return nil, err
	}
	cp, kp := filepath.Join(caDir, "ca.pem"), filepath.Join(caDir, "ca-key.pem")
	certData, ce := os.ReadFile(cp)
	keyData, ke := os.ReadFile(kp)
	if os.IsNotExist(ce) && os.IsNotExist(ke) {
		key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			return nil, err
		}
		serial, _ := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
		subject, err := authoritySubject(caDir)
		if err != nil {
			return nil, err
		}
		tmpl := &x509.Certificate{SerialNumber: serial, Subject: subject, NotBefore: time.Now().Add(-24 * time.Hour), NotAfter: time.Now().AddDate(10, 0, 0), IsCA: true, BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign | x509.KeyUsageCRLSign, MaxPathLenZero: true}
		der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
		if err != nil {
			return nil, err
		}
		kb, _ := x509.MarshalECPrivateKey(key)
		keyData = pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: kb})
		certData = pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
		if err = atomicFile(kp, keyData); err != nil {
			return nil, err
		}
		if err = atomicFile(cp, certData); err != nil {
			return nil, err
		}
	} else if ce != nil || ke != nil {
		return nil, fmt.Errorf("CA files incomplete; restore app data or reset certificate")
	}
	cb, _ := pem.Decode(certData)
	kb, _ := pem.Decode(keyData)
	if cb == nil || kb == nil {
		return nil, fmt.Errorf("invalid CA PEM")
	}
	e.ca, err = x509.ParseCertificate(cb.Bytes)
	if err != nil {
		return nil, err
	}
	e.key, err = x509.ParseECPrivateKey(kb.Bytes)
	if err != nil {
		return nil, err
	}
	if !e.ca.PublicKey.(*ecdsa.PublicKey).Equal(&e.key.PublicKey) {
		return nil, fmt.Errorf("CA key mismatch")
	}
	if caDir != c.Dir {
		if err = atomicFile(filepath.Join(c.Dir, "ca.pem"), certData); err != nil {
			return nil, err
		}
	}
	if err = atomicFile(filepath.Join(c.Dir, "ca.cer"), e.ca.Raw); err != nil {
		return nil, err
	}
	sum := sha256.Sum256(e.ca.Raw)
	if err = atomicFile(filepath.Join(c.Dir, "fingerprint.txt"), []byte(strings.ToUpper(hex.EncodeToString(sum[:])))); err != nil {
		return nil, err
	}
	files, _ := filepath.Glob(filepath.Join(c.Dir, "flows", "*.json"))
	sort.Strings(files)
	for _, p := range files {
		b, _ := os.ReadFile(p)
		var f Flow
		if json.Unmarshal(b, &f) == nil {
			e.flowSizes[f.ID] = int64(len(b))
			e.storageBytes += int64(len(b))
			e.flows = append(e.flows, summarizeFlow(f))
		}
	}
	e.prune()
	return e, nil
}
func (e *Engine) certificate(host string) (*tls.Certificate, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if c := e.certs[host]; c != nil {
		return c, nil
	}
	if host == "" {
		return nil, fmt.Errorf("missing server name")
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	serial, _ := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	t := &x509.Certificate{SerialNumber: serial, Subject: pkix.Name{CommonName: host}, NotBefore: time.Now().Add(-24 * time.Hour), NotAfter: time.Now().AddDate(0, 1, 0), KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	if ip := net.ParseIP(host); ip != nil {
		t.IPAddresses = []net.IP{ip}
	} else {
		t.DNSNames = []string{host}
	}
	der, err := x509.CreateCertificate(rand.Reader, t, e.ca, &key.PublicKey, e.key)
	if err != nil {
		return nil, err
	}
	c := &tls.Certificate{Certificate: [][]byte{der, e.ca.Raw}, PrivateKey: key}
	if len(e.certs) > 512 {
		e.certs = map[string]*tls.Certificate{}
	}
	e.certs[host] = c
	return c, nil
}
func (e *Engine) tlsConfig(target string, metadata ...*connectionMeta) *tls.Config {
	host, _, _ := net.SplitHostPort(target)
	m := firstMeta(metadata)
	return &tls.Config{MinVersion: tls.VersionTLS12, NextProtos: []string{"h2", "http/1.1"}, GetCertificate: func(h *tls.ClientHelloInfo) (*tls.Certificate, error) {
		name := h.ServerName
		m.hostname(name, "TLS SNI")
		if name == "" {
			name = host
		}
		return e.certificate(name)
	}}
}
func (e *Engine) selected(port string) bool {
	for _, p := range strings.Split(e.cfg.Ports, ",") {
		if strings.TrimSpace(p) == port {
			return true
		}
	}
	return false
}
func (e *Engine) bypass(target string) bool {
	host, _, _ := net.SplitHostPort(target)
	for _, p := range strings.Split(e.cfg.Bypass, ",") {
		if strings.TrimSpace(p) == host {
			return true
		}
	}
	return false
}
func (e *Engine) prune() {
	removed := 0
	for removed < len(e.flows) && (len(e.flows)-removed > e.cfg.FlowLimit || e.storageBytes > int64(e.cfg.StorageMiB)*1024*1024) {
		f := e.flows[removed]
		os.Remove(filepath.Join(e.cfg.Dir, "flows", f.ID+".json"))
		e.storageBytes -= e.flowSizes[f.ID]
		delete(e.flowSizes, f.ID)
		removed++
	}
	if removed > 0 {
		e.flows = append([]Flow(nil), e.flows[removed:]...)
	}
}
func (e *Engine) record(f Flow) (string, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.recordLocked(f)
}
func (e *Engine) recordLocked(f Flow) (string, error) {
	e.seq++
	f.ID = fmt.Sprintf("%019d-%04d", time.Now().UnixNano(), e.seq)
	b, _ := json.Marshal(f)
	if err := atomicFile(filepath.Join(e.cfg.Dir, "flows", f.ID+".json"), b); err != nil {
		log.Print(err)
		return "", err
	}
	e.flowSizes[f.ID] = int64(len(b))
	e.storageBytes += int64(len(b))
	e.flows = append(e.flows, summarizeFlow(f))
	e.prune()
	return f.ID, nil
}

// summarizeFlow drops payloads; the full flow stays on disk.
func summarizeFlow(f Flow) Flow {
	if f.Packet != nil {
		p := *f.Packet
		p.Decoded, p.ResponseDecoded = "", ""
		f.Packet = &p
	}
	f.Request = Body{Bytes: f.Request.Bytes, Truncated: f.Request.Truncated}
	f.Response = Body{Bytes: f.Response.Bytes, Truncated: f.Response.Truncated}
	return f
}
func (e *Engine) failed(target, proto string, err error, metadata ...*connectionMeta) {
	e.record(Flow{ConnectionInfo: firstMeta(metadata).snapshot(), Time: time.Now().Format(time.RFC3339), URL: target, Method: "CONNECT", Protocol: proto, Error: err.Error()})
}
func (e *Engine) api(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("Authorization") != "Bearer "+e.cfg.Token {
		http.Error(w, "Unauthorized", 401)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	if e.interceptAPI(w, r) {
		return
	}
	if r.URL.Path == "/replay" && r.Method == "POST" {
		e.replay(w, r)
		return
	}
	if r.URL.Path == "/flows" && r.Method == "GET" {
		e.mu.Lock()
		defer e.mu.Unlock()
		json.NewEncoder(w).Encode(e.flows)
		return
	}
	if r.URL.Path == "/clear" && r.Method == "POST" {
		e.mu.Lock()
		for _, f := range e.flows {
			os.Remove(filepath.Join(e.cfg.Dir, "flows", f.ID+".json"))
		}
		e.udpEpoch.Add(1)
		e.flows = nil
		e.flowSizes = make(map[string]int64)
		e.storageBytes = 0
		e.mu.Unlock()
		io.WriteString(w, "{}")
		return
	}
	http.NotFound(w, r)
}

type captureBody struct {
	io.ReadCloser
	mu    sync.Mutex
	buf   bytes.Buffer
	n     int64
	limit int
	eof   bool
}

func (b *captureBody) Read(p []byte) (int, error) {
	n, err := b.ReadCloser.Read(p)
	b.mu.Lock()
	defer b.mu.Unlock()
	b.n += int64(n)
	if err == io.EOF {
		b.eof = true
	}
	left := b.limit - b.buf.Len()
	if left > n {
		left = n
	}
	if left > 0 {
		b.buf.Write(p[:left])
	}
	return n, err
}
func (e *Engine) body(b *captureBody, h http.Header) Body {
	if b == nil {
		return Body{}
	}
	b.mu.Lock()
	raw := append([]byte(nil), b.buf.Bytes()...)
	v := Body{Bytes: b.n, Truncated: b.n > int64(len(raw)), Base64: base64.StdEncoding.EncodeToString(raw)}
	b.mu.Unlock()
	var rd io.Reader = bytes.NewReader(raw)
	var closers []io.Closer
	encs := strings.Split(strings.ToLower(h.Get("Content-Encoding")), ",")
	var err error
	if !v.Truncated {
		for i := len(encs) - 1; i >= 0; i-- {
			switch strings.TrimSpace(encs[i]) {
			case "gzip":
				var z *gzip.Reader
				z, err = gzip.NewReader(rd)
				if err == nil {
					rd = z
					closers = append(closers, z)
				}
			case "deflate":
				var z io.ReadCloser
				z, err = zlib.NewReader(rd)
				if err != nil {
					z = flate.NewReader(bytes.NewReader(raw))
					err = nil
				}
				rd = z
				closers = append(closers, z)
			case "br":
				rd = brotli.NewReader(rd)
			case "zstd":
				var z *zstd.Decoder
				z, err = zstd.NewReader(rd, zstd.WithDecoderMaxMemory(16<<20), zstd.WithDecoderConcurrency(1))
				if err == nil {
					defer z.Close()
					rd = z
				}
			case "", "identity":
			default:
				v.Note = "Unknown encoding: " + encs[i]
			}
			if err != nil {
				break
			}
		}
	}
	defer func() {
		for _, c := range closers {
			c.Close()
		}
	}()
	var decoded []byte
	if err == nil {
		decoded, err = io.ReadAll(io.LimitReader(rd, int64(e.cfg.BodyLimit)+1))
	}
	if err != nil {
		v.Note = "Decode error: " + err.Error()
		decoded = raw
	}
	if len(decoded) > e.cfg.BodyLimit {
		decoded = decoded[:e.cfg.BodyLimit]
		v.Truncated = true
	}
	if v.Truncated {
		v.Note = "Preview limited; forwarded body is unchanged. " + v.Note
	}
	if text, note := protobufBody(decoded, h.Get("Content-Type")); text != "" {
		v.Text = text
		v.Note = note + " " + v.Note
	} else if utf8.Valid(decoded) && !bytes.ContainsRune(decoded, 0) {
		v.Text = string(decoded)
		var pretty bytes.Buffer
		if json.Indent(&pretty, decoded, "", "  ") == nil {
			v.Text = pretty.String()
		}
	} else {
		v.Text = hex.Dump(decoded)
		v.Note = "Binary (hex preview). " + v.Note
	}
	return v
}
func shellQuote(s string) string { return "'" + strings.ReplaceAll(s, "'", "'\"'\"'") + "'" }
func curl(f Flow) string {
	cmd := "curl --path-as-is -X " + shellQuote(f.Method) + " " + shellQuote(f.URL)
	for k, vals := range f.RequestHeaders {
		for _, v := range vals {
			cmd += " -H " + shellQuote(k+": "+v)
		}
	}
	if f.Request.Bytes > 0 {
		cmd += " --data-binary @-"
		return "printf %s " + shellQuote(f.Request.Base64) + " | base64 -d | " + cmd
	}
	return cmd
}

// protobufBody renders declared protobuf/gRPC bodies, and undeclared binary bodies
// that parse cleanly as protobuf. Anything else returns "" for the normal paths.
func protobufBody(b []byte, contentType string) (string, string) {
	ct := strings.ToLower(contentType)
	const note = "Protobuf, schema-less: field types are guessed."
	switch {
	case strings.Contains(ct, "grpc"):
		msgs := grpcMessages(b)
		if len(msgs) == 0 {
			return "", ""
		}
		var out strings.Builder
		for i, m := range msgs {
			text, ok := guessProtobuf(m)
			if !ok {
				text = "(not parseable as protobuf) " + hex.EncodeToString(m) + "\n"
			}
			fmt.Fprintf(&out, "# gRPC message %d (%d bytes)\n%s", i+1, len(m), text)
		}
		return out.String(), "gRPC frames; " + note
	case strings.Contains(ct, "protobuf") || strings.Contains(ct, "x-proto"):
		if text, ok := guessProtobuf(b); ok {
			return text, note
		}
	case len(b) >= 4 && (!utf8.Valid(b) || bytes.ContainsRune(b, 0)) && !strings.HasPrefix(ct, "image/") && !strings.HasPrefix(ct, "video/") && !strings.HasPrefix(ct, "audio/") && !strings.HasPrefix(ct, "font/") && !strings.Contains(ct, "zip"):
		if text, ok := guessProtobuf(b); ok {
			return text, "Binary body parses as protobuf (guess). Field types are inferred."
		}
	}
	return "", ""
}
