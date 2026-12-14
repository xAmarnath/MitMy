package main

import (
	"crypto/aes"
	"crypto/hkdf"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"golang.org/x/net/dns/dnsmessage"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func pbVarint(v uint64) []byte { return binary.AppendUvarint(nil, v) }
func pbField(n, wire uint64, payload ...[]byte) []byte {
	out := pbVarint(n<<3 | wire)
	for _, p := range payload {
		out = append(out, p...)
	}
	return out
}
func pbBytes(n uint64, b []byte) []byte { return pbField(n, 2, pbVarint(uint64(len(b))), b) }

func TestGuessProtobuf(t *testing.T) {
	msg := append(pbField(1, 0, pbVarint(150)), pbBytes(2, []byte("testing"))...)
	msg = append(msg, pbBytes(3, pbField(1, 0, pbVarint(7)))...)
	msg = append(msg, pbField(4, 5, []byte{0, 0, 0x80, 0x3f})...)
	msg = append(msg, pbBytes(5, []byte{0xff, 0xfe, 0xfd})...)
	msg = append(msg, pbBytes(6, []byte{1, 2, 3, 200, 1})...)
	msg = append(msg, pbField(1, 0, pbVarint(151))...)
	text, ok := guessProtobuf(msg)
	if !ok {
		t.Fatal("valid message rejected")
	}
	for _, want := range []string{"1: 150", "2: \"testing\"", "3 {\n  1: 7\n}", "float=1", "5: bytes(3) fffefd", "6: packed varints [1 2 3 200]", "1: 151"} {
		if !strings.Contains(text, want) {
			t.Fatalf("missing %q in:\n%s", want, text)
		}
	}
	for _, bad := range [][]byte{nil, {0}, {0x08}, {0x0a, 0x05, 'a'}, {0x0b, 0x01}, {0x0f}, {0x08, 0x80}, {0x0d, 1, 2}} {
		if _, ok := guessProtobuf(bad); ok {
			t.Fatalf("accepted invalid message %x", bad)
		}
	}
	for i := 0; i <= len(msg); i++ {
		guessProtobuf(msg[:i])
	}
}

func TestGuessProtobufDeepAndLarge(t *testing.T) {
	deep := pbField(1, 0, pbVarint(1))
	for i := 0; i < 20; i++ {
		deep = pbBytes(1, deep)
	}
	if text, ok := guessProtobuf(deep); !ok || strings.Count(text, "{") != pbMaxDepth {
		t.Fatalf("deep nesting: %v %.80s", ok, text)
	}
	var many []byte
	for i := 0; i < pbMaxFields+10; i++ {
		many = append(many, pbField(1, 0, pbVarint(1))...)
	}
	if _, ok := guessProtobuf(many); ok {
		t.Fatal("field budget not enforced")
	}
}

func TestProtobufBody(t *testing.T) {
	msg := append(pbField(1, 0, pbVarint(5)), pbBytes(2, []byte("hello"))...)
	frame := append([]byte{0, 0, 0, 0, byte(len(msg))}, msg...)
	text, note := protobufBody(append(frame, frame...), "application/grpc+proto")
	if strings.Count(text, "gRPC message") != 2 || !strings.Contains(text, "\"hello\"") || !strings.Contains(note, "gRPC") {
		t.Fatalf("grpc: %q %q", text, note)
	}
	if text, _ := protobufBody(msg, "application/x-protobuf"); !strings.Contains(text, "2: \"hello\"") {
		t.Fatalf("declared: %q", text)
	}
	if text, _ := protobufBody(append([]byte{0xf0, 0xf1}, msg...), "application/octet-stream"); text != "" {
		t.Fatalf("non-protobuf binary accepted: %q", text)
	}
	if text, _ := protobufBody(pbBytes(1, []byte{0xff, 0xfe, 0x80, 0x81}), "application/octet-stream"); text == "" {
		t.Fatal("undeclared binary protobuf ignored")
	}
	for _, ct := range []string{"image/png", "video/mp4", "application/zip"} {
		if text, _ := protobufBody(pbBytes(1, []byte{0xff, 0xfe, 0x80, 0x81}), ct); text != "" {
			t.Fatalf("%s decoded as protobuf", ct)
		}
	}
	if text, _ := protobufBody([]byte(`{"a":1}`), "application/json"); text != "" {
		t.Fatal("JSON treated as protobuf")
	}
	if m := grpcMessages([]byte{0, 0, 0, 0, 9, 1}); m != nil {
		t.Fatal("truncated gRPC frame accepted")
	}
}

func TestUDPProtobufFallback(t *testing.T) {
	msg := append(pbField(1, 0, pbVarint(5)), pbBytes(2, []byte("hello"))...)
	proto, text := decodeUDP(msg, 40000, 9000)
	if proto != "Protobuf" || !strings.Contains(text, "2: \"hello\"") {
		t.Fatalf("%s %s", proto, text)
	}
}

// RFC 9001 appendix A.1/A.2 key schedule for DCID 8394c8f03e515708.
func TestQUICInitialKeys(t *testing.T) {
	dcid, _ := hex.DecodeString("8394c8f03e515708")
	salt, _ := hex.DecodeString("38762cf7f55934b34d179ae6a4c80cadccbb7f0a")
	initial, _ := hkdf.Extract(sha256.New, dcid, salt)
	secret := hkdfLabel(initial, "client in", 32)
	for label, want := range map[string]string{"quic key": "1f369613dd76d5467730efcbe3b1a22d", "quic iv": "fa044b2f42a3fd3b46fb255c", "quic hp": "9f50449e04a0e810283a1e9933adedd2"} {
		n := len(want) / 2
		if got := hex.EncodeToString(hkdfLabel(secret, label, n)); got != want {
			t.Fatalf("%s = %s", label, got)
		}
	}
	block, _ := aes.NewCipher(hkdfLabel(secret, "quic hp", 16))
	sample, _ := hex.DecodeString("d1b1c98dd7689fb8ec11d242b123dc9b")
	var mask [16]byte
	block.Encrypt(mask[:], sample)
	if hex.EncodeToString(mask[:5]) != "437b9aec36" {
		t.Fatalf("header protection mask %x", mask[:5])
	}
}

func clientHello(sni string, alpn ...string) []byte {
	var protocols []byte
	for _, p := range alpn {
		protocols = append(protocols, byte(len(p)))
		protocols = append(protocols, p...)
	}
	u16 := func(v int) []byte { return []byte{byte(v >> 8), byte(v)} }
	name := append([]byte{0}, u16(len(sni))...)
	name = append(name, sni...)
	sniExt := append(u16(len(name)), name...)
	alpnExt := append(u16(len(protocols)), protocols...)
	var ext []byte
	for _, e := range []struct {
		typ  int
		data []byte
	}{{0, sniExt}, {16, alpnExt}, {57, []byte{1, 2, 3}}} {
		ext = append(append(ext, u16(e.typ)...), append(u16(len(e.data)), e.data...)...)
	}
	body := append([]byte{3, 3}, make([]byte, 32)...)
	body = append(body, 0)
	body = append(body, u16(2)...)
	body = append(body, 0x13, 0x01, 1, 0)
	body = append(body, u16(len(ext))...)
	body = append(body, ext...)
	return append([]byte{1, 0, byte(len(body) >> 8), byte(len(body))}, body...)
}

// quicClientInitial builds a protected v1 or v2 client Initial the way a real client does.
func quicClientInitial(t *testing.T, v2 bool, dcid, hello []byte) []byte {
	t.Helper()
	salt, _ := hex.DecodeString("38762cf7f55934b34d179ae6a4c80cadccbb7f0a")
	labels := []string{"quic key", "quic iv", "quic hp"}
	version, first := uint32(1), byte(0xc3)
	if v2 {
		salt, _ = hex.DecodeString("0dede3def700a6db819381be6e269dcbf9bd2ed9")
		labels = []string{"quicv2 key", "quicv2 iv", "quicv2 hp"}
		version, first = 0x6b3343cf, 0xd3
	}
	initial, _ := hkdf.Extract(sha256.New, dcid, salt)
	secret := hkdfLabel(initial, "client in", 32)
	key, iv, hp := hkdfLabel(secret, labels[0], 16), hkdfLabel(secret, labels[1], 12), hkdfLabel(secret, labels[2], 16)
	crypto := append([]byte{6, 0, 0x40 | byte(len(hello)>>8), byte(len(hello))}, hello...)
	payload := append(crypto, make([]byte, 1200-len(crypto)-30)...)
	const pn = 2
	header := []byte{first}
	header = binary.BigEndian.AppendUint32(header, version)
	header = append(header, byte(len(dcid)))
	header = append(header, dcid...)
	header = append(header, 0, 0)
	length := 4 + len(payload) + 16
	header = append(header, 0x40|byte(length>>8), byte(length))
	pnOffset := len(header)
	header = binary.BigEndian.AppendUint32(header, pn)
	nonce := append([]byte(nil), iv...)
	nonce[11] ^= pn
	aead, _ := newGCM(key)
	packet := append(append([]byte(nil), header...), aead.Seal(nil, nonce, payload, header)...)
	block, _ := aes.NewCipher(hp)
	var mask [16]byte
	block.Encrypt(mask[:], packet[pnOffset+4:pnOffset+20])
	packet[0] ^= mask[0] & 0x0f
	for i := 0; i < 4; i++ {
		packet[pnOffset+i] ^= mask[1+i]
	}
	return packet
}

func TestQUICInitialDecryption(t *testing.T) {
	dcid, _ := hex.DecodeString("8394c8f03e515708")
	for _, v2 := range []bool{false, true} {
		packet := quicClientInitial(t, v2, dcid, clientHello("example.com", "h3", "hq-interop"))
		proto, text := decodeUDP(packet, 40000, 443)
		for _, want := range []string{"QUIC", "SNI: example.com", "ALPN: h3, hq-interop", "Packet number: 2", "DCID: 8394c8f03e515708", "transport parameters: 3 bytes"} {
			if !strings.Contains(proto+text, want) {
				t.Fatalf("v2=%v missing %q in %s\n%s", v2, want, proto, text)
			}
		}
		if len(packet) < 1200 || !quicInitial(packet) {
			t.Fatal("test packet is not a valid Initial")
		}
		for _, cut := range []int{0, 1, 5, 7, 20, 40, 60, 100, 1199} {
			decodeUDP(packet[:cut], 40000, 443)
		}
		damaged := append([]byte(nil), packet...)
		damaged[len(damaged)-1] ^= 1
		if _, text := decodeUDP(damaged, 40000, 443); strings.Contains(text, "SNI") {
			t.Fatal("modified packet authenticated")
		}
	}
}

func TestOtherUDPDecoders(t *testing.T) {
	wg := make([]byte, 148)
	wg[0] = 1
	wg[4] = 9
	dtls := append([]byte{22, 0xfe, 0xfd, 0, 0, 0, 0, 0, 0, 0, 1, 0, 3}, 1, 0, 0)
	dhcp := make([]byte, 241)
	dhcp[0] = 1
	copy(dhcp[28:34], []byte{1, 2, 3, 4, 5, 6})
	binary.BigEndian.PutUint32(dhcp[236:240], 0x63825363)
	dhcp = append(dhcp[:240], 53, 1, 1, 12, 4, 'p', 'h', 'o', 'n', 255)
	for _, tc := range []struct {
		name, proto, contains string
		data                  []byte
		port                  int
	}{
		{"wireguard", "WireGuard", "Sender index: 9", wg, 51820},
		{"dtls", "DTLS", "Handshake: ClientHello", dtls, 5684},
		{"dhcp", "DHCP", "Message type: Discover", dhcp, 67},
		{"quic version negotiation", "QUIC", "Version Negotiation", []byte{0xc0, 0, 0, 0, 0, 1, 2, 1, 3, 0, 0, 0, 1}, 443},
	} {
		proto, text := decodeUDP(tc.data, 40000, tc.port)
		if proto != tc.proto || !strings.Contains(text, tc.contains) {
			t.Fatalf("%s: %s\n%s", tc.name, proto, text)
		}
		for i := 0; i <= len(tc.data); i++ {
			decodeUDP(tc.data[:i], 40000, tc.port)
		}
	}
}

func TestUDPRepliesJoinTheirRequest(t *testing.T) {
	e := testEngine(t)
	e.cfg.CaptureUDP = true
	m := &connectionMeta{info: ConnectionInfo{SourcePort: 40000, DestinationPort: 9000, AppUID: -1}}
	sess := &udpSession{}
	e.captureUDP([]byte("ping"), "Sent", "127.0.0.1:9000", m, sess)
	e.captureUDP([]byte("pong"), "Received", "127.0.0.1:9000", m, sess)
	e.captureUDP([]byte("push"), "Received", "127.0.0.1:9000", m, sess)
	waitUDP(t, e)
	var exchange, pushed *Flow
	deadline := time.Now().Add(3 * time.Second)
	for exchange == nil || pushed == nil {
		if time.Now().After(deadline) {
			t.Fatal("expected an exchange plus an unsolicited packet")
		}
		time.Sleep(5 * time.Millisecond)
		e.mu.Lock()
		exchange, pushed = nil, nil
		for i := range e.flows {
			switch e.flows[i].Method {
			case "EXCHANGE":
				exchange = &e.flows[i]
			case "RECEIVED":
				pushed = &e.flows[i]
			}
		}
		e.mu.Unlock()
	}
	full := e.readFlow(t, exchange.ID)
	if full.Packet.Direction != "Exchange" || full.Request.Text != "ping" || full.Response.Text != "pong" || full.Packet.ResponseProtocol != "Text" || full.Packet.ResponseDecoded != "pong" {
		t.Fatalf("not paired: %+v %+v", full, full.Packet)
	}
	if exchange.Packet.ResponseDecoded != "" || exchange.Response.Text != "" {
		t.Fatal("summary retained payload")
	}
	if pushed.Request.Text != "" || e.readFlow(t, pushed.ID).Request.Text != "push" {
		t.Fatal("unsolicited packet lost")
	}
}

func TestDNSRepliesPairByTransactionID(t *testing.T) {
	e := testEngine(t)
	e.cfg.CaptureUDP = true
	m := &connectionMeta{info: ConnectionInfo{SourcePort: 40000, DestinationPort: 53, AppUID: -1}}
	sess := &udpSession{}
	query := func(id uint16) []byte { return packDNS(id, false, mustName("a.example.")) }
	e.captureUDP(query(1), "Sent", "127.0.0.1:53", m, sess)
	e.captureUDP(query(2), "Sent", "127.0.0.1:53", m, sess)
	waitUDP(t, e)
	e.captureUDP(packDNS(2, true, mustName("a.example.")), "Received", "127.0.0.1:53", m, sess)
	deadline := time.Now().Add(3 * time.Second)
	for {
		e.mu.Lock()
		paired := 0
		for _, f := range e.flows {
			if f.Method == "EXCHANGE" {
				paired++
			}
		}
		e.mu.Unlock()
		if paired == 1 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("DNS reply never paired")
		}
		time.Sleep(5 * time.Millisecond)
	}
	e.mu.Lock()
	flows := append([]Flow(nil), e.flows...)
	e.mu.Unlock()
	if len(flows) != 2 {
		t.Fatalf("want 2 flows, got %d", len(flows))
	}
	for _, f := range flows {
		full := e.readFlow(t, f.ID)
		switch {
		case strings.Contains(full.Packet.Decoded, "ID: 2"):
			if f.Method != "EXCHANGE" || !strings.Contains(full.Packet.ResponseDecoded, "Response: true") {
				t.Fatalf("query 2 not answered: %s %s", f.Method, full.Packet.ResponseDecoded)
			}
		case strings.Contains(full.Packet.Decoded, "ID: 1"):
			if f.Method != "SENT" {
				t.Fatalf("query 1 wrongly answered: %s", f.Method)
			}
		default:
			t.Fatalf("unexpected flow: %s", full.Packet.Decoded)
		}
	}
}

func mustName(n string) dnsmessage.Name {
	name, err := dnsmessage.NewName(n)
	if err != nil {
		panic(err)
	}
	return name
}
func packDNS(id uint16, response bool, name dnsmessage.Name) []byte {
	m := dnsmessage.Message{Header: dnsmessage.Header{ID: id, Response: response}, Questions: []dnsmessage.Question{{Name: name, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET}}}
	if response {
		m.Answers = []dnsmessage.Resource{{Header: dnsmessage.ResourceHeader{Name: name, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET, TTL: 30}, Body: &dnsmessage.AResource{A: [4]byte{192, 0, 2, 1}}}}
	}
	b, err := m.Pack()
	if err != nil {
		panic(err)
	}
	return b
}
func (e *Engine) readFlow(t *testing.T, id string) Flow {
	t.Helper()
	raw, err := os.ReadFile(filepath.Join(e.cfg.Dir, "flows", id+".json"))
	if err != nil {
		t.Fatal(err)
	}
	var f Flow
	if err := json.Unmarshal(raw, &f); err != nil {
		t.Fatal(err)
	}
	return f
}

func TestQueryProtobuf(t *testing.T) {
	msg := append(pbField(1, 0, pbVarint(5)), pbBytes(2, []byte("hello"))...)
	enc := base64.RawURLEncoding.EncodeToString(msg)
	text := queryProtobuf("https://x.example/v4/fetch?$ct=application%2Fx-protobuf&$req=" + enc + "&key=AIzaSyBOOWlOhte3AhpCUZaoGoHa1yjYRI1dIww")
	if !strings.Contains(text, "$req") || !strings.Contains(text, "2: \"hello\"") || strings.Count(text, "Query parameter") != 1 {
		t.Fatalf("query protobuf: %q", text)
	}
	for _, u := range []string{"https://x.example/?q=quicktestword", "https://x.example/?q=a", "https://x.example/", "%%%"} {
		if queryProtobuf(u) != "" {
			t.Fatalf("false positive for %s", u)
		}
	}
}
