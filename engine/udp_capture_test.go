package main

import (
	"bytes"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"golang.org/x/net/dns/dnsmessage"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestUDPDecoders(t *testing.T) {
	name, _ := dnsmessage.NewName("example.com.")
	dns, _ := (&dnsmessage.Message{Header: dnsmessage.Header{ID: 42, Response: true}, Questions: []dnsmessage.Question{{Name: name, Type: dnsmessage.TypeAAAA, Class: dnsmessage.ClassINET}}, Answers: []dnsmessage.Resource{{Header: dnsmessage.ResourceHeader{Name: name, Type: dnsmessage.TypeAAAA, Class: dnsmessage.ClassINET, TTL: 60}, Body: &dnsmessage.AAAAResource{AAAA: [16]byte{0x20, 1, 0xd, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}}}}}).Pack()
	ntp := make([]byte, 48)
	ntp[0] = 0x24
	ntp[1] = 2
	stun := make([]byte, 32)
	binary.BigEndian.PutUint16(stun[:2], 0x101)
	binary.BigEndian.PutUint16(stun[2:4], 12)
	binary.BigEndian.PutUint32(stun[4:8], 0x2112a442)
	binary.BigEndian.PutUint16(stun[20:22], 0x20)
	binary.BigEndian.PutUint16(stun[22:24], 8)
	stun[25] = 1
	binary.BigEndian.PutUint16(stun[26:28], 3478^0x2112)
	ip := net.ParseIP("192.0.2.1").To4()
	for i := 0; i < 4; i++ {
		stun[28+i] = ip[i] ^ stun[4+i]
	}
	for _, tc := range []struct {
		name            string
		data            []byte
		port            int
		proto, contains string
	}{
		{"dns", dns, 53, "DNS", "2001:db8::1"}, {"mdns", dns, 5353, "mDNS", "example.com."}, {"llmnr", dns, 5355, "LLMNR", "example.com."},
		{"short dns", dns[:8], 53, "DNS", "Malformed"}, {"ntp", ntp, 123, "NTP", "Stratum: 2"}, {"short ntp", ntp[:20], 123, "NTP", "Malformed"},
		{"stun", stun, 3478, "STUN", "192.0.2.1:3478"}, {"short stun", stun[:25], 3478, "STUN", "Invalid"},
		{"json", []byte(`{"a":1}`), 9000, "JSON", "\"a\": 1"}, {"text", []byte("hello\n"), 9000, "Text", "hello"},
		{"binary", []byte{0xff, 0, 1}, 9000, "Binary", "No supported"}, {"empty", nil, 9000, "Text", ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			p, s := decodeUDP(tc.data, 12345, tc.port)
			if p != tc.proto || !strings.Contains(s, tc.contains) {
				t.Fatalf("%s: %s", p, s)
			}
		})
	}
	// Every prefix is safe to inspect, including incomplete attributes/DNS names.
	for _, data := range [][]byte{dns, stun, ntp} {
		for i := 0; i <= len(data); i++ {
			for _, p := range []int{53, 123, 3478} {
				decodeUDP(data[:i], 1, p)
			}
		}
	}
}
func TestQUICClassificationAndFirstDatagram(t *testing.T) {
	b := make([]byte, 1200)
	b[0] = 0xc0
	binary.BigEndian.PutUint32(b[1:5], 1)
	if !quicInitial(b) || quicInitial(b[:1199]) || quicInitial([]byte("ordinary UDP")) {
		t.Fatal("v1 classification")
	}
	b[0] = 0xd0
	binary.BigEndian.PutUint32(b[1:5], 0x6b3343cf)
	if !quicInitial(b) {
		t.Fatal("v2 classification")
	}
	p := &firstDatagram{first: []byte("hello"), peer: &net.UDPAddr{Port: 123}}
	out := make([]byte, 20)
	n, peer, err := p.ReadFrom(out)
	if err != nil || string(out[:n]) != "hello" || peer.String() != ":123" || p.first != nil {
		t.Fatal("first packet lost")
	}
}
func waitUDP(t *testing.T, e *Engine) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for len(e.udpSlots) > 0 {
		if time.Now().After(deadline) {
			t.Fatal("UDP recording timeout")
		}
		time.Sleep(time.Millisecond)
	}
}
func TestUDPCaptureBoundsAndExclusion(t *testing.T) {
	e := testEngine(t)
	m := &connectionMeta{info: ConnectionInfo{DestinationPort: 9000, AppUID: -1}}
	e.captureUDP([]byte("disabled"), "Sent", "127.0.0.1:9000", m, nil)
	if len(e.udpSlots) != 0 {
		t.Fatal("disabled capture")
	}
	e.cfg.CaptureUDP = true
	e.cfg.Bypass = "127.0.0.1"
	e.captureUDP([]byte("excluded"), "Sent", "127.0.0.1:9000", m, nil)
	if len(e.udpSlots) != 0 {
		t.Fatal("bypass captured")
	}
	e.cfg.Bypass = ""
	data := bytes.Repeat([]byte{0xff}, 6000)
	e.captureUDP(data, "Received", "127.0.0.1:9000", m, nil)
	waitUDP(t, e)
	e.mu.Lock()
	f := e.flows[0]
	e.mu.Unlock()
	raw, err := os.ReadFile(filepath.Join(e.cfg.Dir, "flows", f.ID+".json"))
	if err != nil {
		t.Fatal(err)
	}
	json.Unmarshal(raw, &f)
	payload, _ := base64.StdEncoding.DecodeString(f.Request.Base64)
	if f.Request.Bytes != 6000 || !f.Request.Truncated || len(payload) != 4096 || f.Packet.Direction != "Received" {
		t.Fatalf("bad payload metadata: %+v", f)
	}
	for i := 0; i < cap(e.udpSlots); i++ {
		e.udpSlots <- struct{}{}
	}
	e.captureUDP(data, "Sent", "127.0.0.1:9000", m, nil)
	if e.udpDropped.Load() != 1 {
		t.Fatal("missing drop accounting")
	}
	for len(e.udpSlots) > 0 {
		<-e.udpSlots
	}
}
