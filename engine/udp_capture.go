package main

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net"
	"path/filepath"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"

	"golang.org/x/net/dns/dnsmessage"
)

type UDPPacket struct {
	Direction        string `json:"direction"`
	DecodedProtocol  string `json:"decodedProtocol"`
	Decoded          string `json:"decoded"`
	Omitted          uint64 `json:"omitted"`
	ResponseProtocol string `json:"responseProtocol,omitempty"`
	ResponseDecoded  string `json:"responseDecoded,omitempty"`
}

// A UDP socket's recent unanswered datagrams. A reply joins the datagram it
// answers (DNS by transaction ID, otherwise oldest first) so one flow shows both.
type udpSession struct {
	mu      sync.Mutex
	pending []*udpPending
}
type udpPending struct {
	id    string
	flow  Flow
	ready chan struct{}
	txID  int
	at    time.Time
}

const udpPairWindow = 30 * time.Second

func udpTxID(b []byte, src, dst int) int {
	if len(b) >= 2 && (src == 53 || dst == 53 || src == 5355 || dst == 5355) {
		return int(binary.BigEndian.Uint16(b))
	}
	return -1
}
func (s *udpSession) add(p *udpPending) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.pending = append(s.pending, p)
	if len(s.pending) > 64 {
		s.pending = s.pending[1:]
	}
}
func (s *udpSession) take(txID int) *udpPending {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	for i, p := range s.pending {
		if now.Sub(p.at) <= udpPairWindow && p.txID == txID {
			s.pending = append(s.pending[:i:i], s.pending[i+1:]...)
			return p
		}
	}
	return nil
}

// QUIC v1/v2 Initial packets have long headers and are at least 1200 bytes.
// Do not route arbitrary UDP on an HTTP port into the HTTP/3 server.
func quicInitial(b []byte) bool {
	if len(b) < 1200 || b[0]&0xc0 != 0xc0 {
		return false
	}
	version := binary.BigEndian.Uint32(b[1:5])
	typ := (b[0] >> 4) & 3
	return (version == 1 && typ == 0) || (version == 0x6b3343cf && typ == 1)
}

type firstDatagram struct {
	net.PacketConn
	first []byte
	peer  net.Addr
}

func (p *firstDatagram) ReadFrom(b []byte) (int, net.Addr, error) {
	if p.first != nil {
		v := p.first
		p.first = nil
		return copy(b, v), p.peer, nil
	}
	return p.PacketConn.ReadFrom(b)
}

// At most 32 packet previews may be in flight. Disk congestion drops previews,
// never forwarded traffic. Capture timestamps retain datagram order information.
func (e *Engine) captureUDP(data []byte, direction, target string, meta *connectionMeta, sess *udpSession) {
	if !e.cfg.CaptureUDP || (direction != "Blocked" && e.bypass(target)) {
		return
	}
	select {
	case e.udpSlots <- struct{}{}:
	default:
		e.udpDropped.Add(1)
		return
	}
	epoch := e.udpEpoch.Load()
	now := time.Now()
	at := now.Format(time.RFC3339Nano)
	info := meta.snapshot()
	size := len(data)
	txID := udpTxID(data, info.SourcePort, info.DestinationPort)
	data = append([]byte(nil), data[:min(size, e.cfg.BodyLimit)]...)
	var mine, answered *udpPending
	if sess != nil && direction == "Sent" {
		mine = &udpPending{ready: make(chan struct{}), txID: txID, at: now}
		sess.add(mine)
	} else if sess != nil && direction == "Received" {
		answered = sess.take(txID)
	}
	go func() {
		defer func() { <-e.udpSlots }()
		if mine != nil {
			defer close(mine.ready)
		}
		proto, decoded := decodeUDP(data, info.SourcePort, info.DestinationPort)
		body := Body{Bytes: int64(size), Base64: base64.StdEncoding.EncodeToString(data), Truncated: len(data) < size}
		if printableUDP(data) {
			body.Text = string(data)
		} else {
			body.Note = "Binary or encrypted payload; use decoded fields or raw hex."
		}
		if len(decoded) > e.cfg.BodyLimit {
			decoded = decoded[:e.cfg.BodyLimit] + "\n[Decoded preview limited]"
		}
		f := Flow{ConnectionInfo: info, Time: at, Method: strings.ToUpper(direction), URL: "udp://" + target, Upstream: target, Protocol: "UDP", Request: body,
			Packet: &UDPPacket{Direction: direction, DecodedProtocol: proto, Decoded: decoded, Omitted: e.udpDropped.Load()}}
		if direction == "Blocked" {
			f.Method = "DROP"
			f.Request = Body{Bytes: int64(size), Note: "UDP blocked by this app's TCP fallback rule. Payload not saved."}
			f.Packet.DecodedProtocol = "Blocked"
			f.Packet.Decoded = "Not forwarded. This app may retry over TCP. UDP-only services cannot fall back."
		}
		if answered != nil {
			select {
			case <-answered.ready:
			case <-time.After(5 * time.Second):
			}
		}
		e.mu.Lock()
		defer e.mu.Unlock()
		if epoch != e.udpEpoch.Load() {
			return
		}
		if answered != nil && answered.id != "" && e.pairLocked(answered, f, now) {
			return
		}
		id, err := e.recordLocked(f)
		if mine != nil && err == nil {
			f.ID = id
			mine.id, mine.flow = id, f
		}
	}()
}

// pairLocked folds a reply into the flow of the datagram it answers. It reports
// false when that flow was pruned, so the reply is recorded on its own.
func (e *Engine) pairLocked(p *udpPending, reply Flow, now time.Time) bool {
	if _, ok := e.flowSizes[p.id]; !ok {
		return false
	}
	full := p.flow
	packet := *full.Packet
	packet.Direction = "Exchange"
	packet.ResponseProtocol, packet.ResponseDecoded = reply.Packet.DecodedProtocol, reply.Packet.Decoded
	full.Packet, full.Response, full.Method = &packet, reply.Request, "EXCHANGE"
	full.Duration = now.Sub(p.at).Milliseconds()
	b, _ := json.Marshal(full)
	if err := atomicFile(filepath.Join(e.cfg.Dir, "flows", full.ID+".json"), b); err != nil {
		return false
	}
	e.storageBytes += int64(len(b)) - e.flowSizes[full.ID]
	e.flowSizes[full.ID] = int64(len(b))
	for i := len(e.flows) - 1; i >= 0; i-- {
		if e.flows[i].ID == full.ID {
			e.flows[i] = summarizeFlow(full)
			break
		}
	}
	return true
}
func printableUDP(b []byte) bool {
	if !utf8.Valid(b) {
		return false
	}
	for _, r := range string(b) {
		if !unicode.IsPrint(r) && r != '\n' && r != '\r' && r != '\t' {
			return false
		}
	}
	return true
}
func decodeUDP(b []byte, src, dst int) (string, string) {
	port := func(p int) bool { return src == p || dst == p }
	if port(53) || port(5353) || port(5355) {
		label := "DNS"
		if port(5353) {
			label = "mDNS"
		}
		if port(5355) {
			label = "LLMNR"
		}
		var m dnsmessage.Message
		if err := m.Unpack(b); err != nil {
			return label, "Malformed or incomplete DNS message: " + err.Error()
		}
		var s strings.Builder
		fmt.Fprintf(&s, "ID: %d\nResponse: %t\nOpcode: %d\nRCode: %s\nTruncated: %t\nRecursion desired: %t\nRecursion available: %t\n", m.ID, m.Response, m.OpCode, m.RCode, m.Truncated, m.RecursionDesired, m.RecursionAvailable)
		for _, q := range m.Questions {
			fmt.Fprintf(&s, "Question: %s %s %s\n", q.Name.String(), q.Type, q.Class)
		}
		for _, section := range []struct {
			name string
			rr   []dnsmessage.Resource
		}{{"Answer", m.Answers}, {"Authority", m.Authorities}, {"Additional", m.Additionals}} {
			for _, r := range section.rr {
				fmt.Fprintf(&s, "%s: %s %s TTL=%d %s\n", section.name, r.Header.Name.String(), r.Header.Type, r.Header.TTL, dnsValue(r.Body))
			}
		}
		return label, s.String()
	}
	if port(123) {
		if len(b) < 48 {
			return "NTP", "Malformed or incomplete NTP packet: expected at least 48 bytes"
		}
		return "NTP", fmt.Sprintf("Leap indicator: %d\nVersion: %d\nMode: %d\nStratum: %d\nPoll exponent: %d\nPrecision exponent: %d\nReference ID: %x\nTransmit timestamp (NTP seconds): %d + %d/2^32\n", b[0]>>6, (b[0]>>3)&7, b[0]&7, b[1], int8(b[2]), int8(b[3]), b[12:16], binary.BigEndian.Uint32(b[40:44]), binary.BigEndian.Uint32(b[44:48]))
	}
	if len(b) >= 8 && b[0]&0xc0 == 0 && binary.BigEndian.Uint32(b[4:8]) == 0x2112a442 {
		if len(b) < 20 {
			return "STUN", "Incomplete STUN header"
		}
		length := int(binary.BigEndian.Uint16(b[2:4]))
		if length%4 != 0 || length != len(b)-20 {
			return "STUN", "Invalid STUN message length"
		}
		var s strings.Builder
		fmt.Fprintf(&s, "Message type: 0x%04x\nTransaction ID: %x\n", binary.BigEndian.Uint16(b[:2]), b[8:20])
		for off := 20; off < len(b); {
			if off+4 > len(b) {
				return "STUN", s.String() + "Incomplete attribute header"
			}
			typ, n := binary.BigEndian.Uint16(b[off:off+2]), int(binary.BigEndian.Uint16(b[off+2:off+4]))
			off += 4
			if off+((n+3)&^3) > len(b) {
				return "STUN", s.String() + "Incomplete attribute"
			}
			v := b[off : off+n]
			fmt.Fprintf(&s, "Attribute 0x%04x (%d bytes): %x\n", typ, n, v)
			if (typ == 1 || typ == 0x20) && n >= 8 {
				size := 4
				if v[1] == 2 {
					size = 16
				}
				if (v[1] == 1 || v[1] == 2) && n == size+4 {
					address := append([]byte(nil), v[4:]...)
					p := binary.BigEndian.Uint16(v[2:4])
					if typ == 0x20 {
						p ^= 0x2112
						mask := b[4:20]
						for i := range address {
							address[i] ^= mask[i]
						}
					}
					fmt.Fprintf(&s, "Mapped address: %s\n", net.JoinHostPort(net.IP(address).String(), fmt.Sprint(p)))
				}
			}
			off += (n + 3) &^ 3
		}
		return "STUN", s.String()
	}
	if proto, text, ok := decodeQUIC(b); ok {
		return proto, text
	}
	if text, ok := decodeDTLS(b); ok {
		return "DTLS", text
	}
	if text, ok := decodeWireGuard(b); ok {
		return "WireGuard", text
	}
	if (port(67) || port(68)) && len(b) >= 240 {
		if text, ok := decodeDHCP(b); ok {
			return "DHCP", text
		}
	}
	if json.Valid(b) {
		var out bytes.Buffer
		json.Indent(&out, b, "", "  ")
		return "JSON", out.String()
	}
	if printableUDP(b) {
		return "Text", string(b)
	}
	if len(b) >= 4 {
		if text, ok := guessProtobuf(b); ok {
			return "Protobuf", "Schema-less guess: field names are unknown and types are inferred from the bytes.\n\n" + text
		}
	}
	return "Binary", "No supported decoder identified. Inspect raw hex or export Base64. Encrypted UDP requires protocol-specific keys."
}

func quicMajor(v2 bool) int {
	if v2 {
		return 2
	}
	return 1
}

func quicVarint(b []byte) (uint64, int) {
	if len(b) == 0 {
		return 0, 0
	}
	n := 1 << (b[0] >> 6)
	if len(b) < n {
		return 0, 0
	}
	v := uint64(b[0] & 0x3f)
	for _, c := range b[1:n] {
		v = v<<8 | uint64(c)
	}
	return v, n
}

func hkdfLabel(secret []byte, label string, n int) []byte {
	full := "tls13 " + label
	info := append([]byte{byte(n >> 8), byte(n), byte(len(full))}, full...)
	info = append(info, 0)
	out, err := hkdf.Expand(sha256.New, secret, string(info), n)
	if err != nil {
		return nil
	}
	return out
}

// decodeQUIC reports long-header QUIC packets. Client Initial packets are
// decrypted with the keys every observer can derive from the destination
// connection ID, exposing the TLS ClientHello (SNI, ALPN).
func decodeQUIC(b []byte) (string, string, bool) {
	if len(b) < 7 || b[0]&0xc0 != 0xc0 {
		return "", "", false
	}
	version := binary.BigEndian.Uint32(b[1:5])
	dcidLen := int(b[5])
	if dcidLen > 20 || len(b) < 7+dcidLen {
		return "", "", false
	}
	dcid := b[6 : 6+dcidLen]
	scidLen := int(b[6+dcidLen])
	if scidLen > 20 || len(b) < 7+dcidLen+scidLen {
		return "", "", false
	}
	scid := b[7+dcidLen : 7+dcidLen+scidLen]
	rest := b[7+dcidLen+scidLen:]
	if version == 0 {
		return "QUIC", fmt.Sprintf("Version Negotiation\nDCID: %x\nSCID: %x\n", dcid, scid), true
	}
	v2 := version == 0x6b3343cf
	if version != 1 && !v2 {
		return "", "", false
	}
	typ := (b[0] >> 4) & 3
	if v2 {
		typ = [4]byte{3, 0, 1, 2}[typ]
	}
	names := [4]string{"Initial", "0-RTT", "Handshake", "Retry"}
	var s strings.Builder
	fmt.Fprintf(&s, "QUIC v%d %s packet\nDCID: %x\nSCID: %x\n", quicMajor(v2), names[typ], dcid, scid)
	if typ != 0 {
		s.WriteString("Encrypted payload.\n")
		return "QUIC", s.String(), true
	}
	tokenLen, n := quicVarint(rest)
	if n == 0 || uint64(len(rest)-n) < tokenLen {
		return "QUIC", s.String() + "Truncated Initial header.\n", true
	}
	fmt.Fprintf(&s, "Token: %d bytes\n", tokenLen)
	rest = rest[n+int(tokenLen):]
	hello, pn, err := quicInitialPayload(b, len(b)-len(rest), rest, dcid, v2)
	if err != nil {
		if quicInitial(b) {
			s.WriteString("Likely a server Initial or retry: its keys derive from the client's first destination ID, which is not available here.\nEnable HTTP/3 for this port to intercept it.\n")
		} else {
			s.WriteString(err.Error() + "\n")
		}
		return "QUIC", s.String(), true
	}
	fmt.Fprintf(&s, "Packet number: %d\n", pn)
	s.WriteString(hello)
	return "QUIC", s.String(), true
}

func quicInitialPayload(packet []byte, headerLen int, rest, dcid []byte, v2 bool) (string, uint64, error) {
	length, n := quicVarint(rest)
	if n == 0 || length > uint64(len(rest)-n) || length < 20 {
		return "", 0, fmt.Errorf("Truncated Initial: payload is not in this datagram.")
	}
	pnOffset := headerLen + n
	end := pnOffset + int(length)
	salt, _ := hex.DecodeString("38762cf7f55934b34d179ae6a4c80cadccbb7f0a")
	keyLabel, ivLabel, hpLabel := "quic key", "quic iv", "quic hp"
	if v2 {
		salt, _ = hex.DecodeString("0dede3def700a6db819381be6e269dcbf9bd2ed9")
		keyLabel, ivLabel, hpLabel = "quicv2 key", "quicv2 iv", "quicv2 hp"
	}
	initial, err := hkdf.Extract(sha256.New, dcid, salt)
	if err != nil {
		return "", 0, err
	}
	secret := hkdfLabel(initial, "client in", 32)
	key, iv, hp := hkdfLabel(secret, keyLabel, 16), hkdfLabel(secret, ivLabel, 12), hkdfLabel(secret, hpLabel, 16)
	block, err := aes.NewCipher(hp)
	if err != nil || pnOffset+20 > end {
		return "", 0, fmt.Errorf("Initial packet too short to decrypt.")
	}
	var mask [16]byte
	block.Encrypt(mask[:], packet[pnOffset+4:pnOffset+20])
	first := packet[0] ^ mask[0]&0x0f
	pnLen := int(first&3) + 1
	header := append([]byte(nil), packet[:pnOffset+pnLen]...)
	header[0] = first
	var pn uint64
	for i := 0; i < pnLen; i++ {
		header[pnOffset+i] ^= mask[1+i]
		pn = pn<<8 | uint64(header[pnOffset+i])
	}
	nonce := append([]byte(nil), iv...)
	for i := 0; i < 8; i++ {
		nonce[len(nonce)-1-i] ^= byte(pn >> (8 * i))
	}
	aead, err := newGCM(key)
	if err != nil {
		return "", 0, err
	}
	plain, err := aead.Open(nil, nonce, packet[pnOffset+pnLen:end], header)
	if err != nil {
		return "", 0, fmt.Errorf("Initial could not be decrypted with client keys (likely a server packet).")
	}
	return quicCryptoSummary(plain), pn, nil
}

func newGCM(key []byte) (cipher.AEAD, error) {
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}

// quicCryptoSummary reassembles CRYPTO frames and reads the TLS ClientHello.
func quicCryptoSummary(plain []byte) string {
	crypto := map[uint64][]byte{}
	for len(plain) > 0 {
		switch typ := plain[0]; {
		case typ == 0 || typ == 1:
			plain = plain[1:]
		case typ == 6:
			off, a := quicVarint(plain[1:])
			size, c := quicVarint(plain[1+a:])
			if a == 0 || c == 0 || uint64(len(plain)-1-a-c) < size {
				plain = nil
				break
			}
			crypto[off] = plain[1+a+c : 1+a+c+int(size)]
			plain = plain[1+a+c+int(size):]
		default:
			plain = nil
		}
	}
	var stream []byte
	for {
		next, ok := crypto[uint64(len(stream))]
		if !ok {
			break
		}
		stream = append(stream, next...)
	}
	if len(stream) < 4 {
		return "No CRYPTO data in this packet (ClientHello may continue in another datagram).\n"
	}
	return "Decrypted CRYPTO:\n" + tlsClientHello(stream)
}

func tlsClientHello(h []byte) string {
	if h[0] != 1 {
		return fmt.Sprintf("TLS handshake type %d\n", h[0])
	}
	body := h[4:]
	if int(h[1])<<16|int(h[2])<<8|int(h[3]) > len(body) {
		return "ClientHello is split across datagrams; only its start is available.\n"
	}
	skip := func(n int) bool {
		if len(body) < n {
			body = nil
			return false
		}
		body = body[n:]
		return true
	}
	vec := func(width int) bool {
		if len(body) < width {
			return false
		}
		n := 0
		for _, c := range body[:width] {
			n = n<<8 | int(c)
		}
		return skip(width + n)
	}
	if !skip(34) || !vec(1) || !vec(2) || !vec(1) || len(body) < 2 {
		return "Malformed ClientHello.\n"
	}
	ext := body[2:]
	var s strings.Builder
	s.WriteString("TLS ClientHello\n")
	for len(ext) >= 4 {
		typ, size := binary.BigEndian.Uint16(ext), int(binary.BigEndian.Uint16(ext[2:]))
		if len(ext) < 4+size {
			break
		}
		data := ext[4 : 4+size]
		ext = ext[4+size:]
		switch typ {
		case 0:
			if len(data) >= 5 {
				fmt.Fprintf(&s, "SNI: %s\n", data[5:])
			}
		case 16:
			var protocols []string
			for p := data[min(2, len(data)):]; len(p) > 0; {
				n := int(p[0])
				if len(p) < 1+n {
					break
				}
				protocols = append(protocols, string(p[1:1+n]))
				p = p[1+n:]
			}
			fmt.Fprintf(&s, "ALPN: %s\n", strings.Join(protocols, ", "))
		case 57:
			fmt.Fprintf(&s, "QUIC transport parameters: %d bytes\n", len(data))
		}
	}
	return s.String()
}

func decodeDTLS(b []byte) (string, bool) {
	if len(b) < 13 || b[0] < 20 || b[0] > 23 || b[1] != 0xfe || (b[2] != 0xfd && b[2] != 0xff) {
		return "", false
	}
	n := int(binary.BigEndian.Uint16(b[11:13]))
	if n > len(b)-13 {
		return "", false
	}
	types := map[byte]string{20: "ChangeCipherSpec", 21: "Alert", 22: "Handshake", 23: "ApplicationData"}
	var s strings.Builder
	fmt.Fprintf(&s, "Version: DTLS %s\nRecord: %s\nEpoch: %d\nSequence: %d\nLength: %d\n", map[byte]string{0xfd: "1.2", 0xff: "1.0"}[b[2]], types[b[0]], binary.BigEndian.Uint16(b[3:5]), uint64(b[5])<<40|uint64(b[6])<<32|uint64(binary.BigEndian.Uint32(b[7:11])), n)
	if b[0] == 22 && binary.BigEndian.Uint16(b[3:5]) == 0 && len(b) > 13 {
		names := map[byte]string{1: "ClientHello", 2: "ServerHello", 3: "HelloVerifyRequest", 11: "Certificate", 12: "ServerKeyExchange", 14: "ServerHelloDone", 16: "ClientKeyExchange", 20: "Finished"}
		fmt.Fprintf(&s, "Handshake: %s\n", names[b[13]])
	} else if b[0] == 23 {
		s.WriteString("Encrypted application data.\n")
	}
	return s.String(), true
}

func decodeWireGuard(b []byte) (string, bool) {
	if len(b) < 32 || b[1]|b[2]|b[3] != 0 {
		return "", false
	}
	switch {
	case b[0] == 1 && len(b) == 148:
		return fmt.Sprintf("Handshake initiation\nSender index: %d\n", binary.LittleEndian.Uint32(b[4:8])), true
	case b[0] == 2 && len(b) == 92:
		return fmt.Sprintf("Handshake response\nSender index: %d\nReceiver index: %d\n", binary.LittleEndian.Uint32(b[4:8]), binary.LittleEndian.Uint32(b[8:12])), true
	case b[0] == 3 && len(b) == 64:
		return fmt.Sprintf("Cookie reply\nReceiver index: %d\n", binary.LittleEndian.Uint32(b[4:8])), true
	case b[0] == 4:
		return fmt.Sprintf("Transport data\nReceiver index: %d\nCounter: %d\nEncrypted payload: %d bytes\n", binary.LittleEndian.Uint32(b[4:8]), binary.LittleEndian.Uint64(b[8:16]), len(b)-16), true
	}
	return "", false
}

func decodeDHCP(b []byte) (string, bool) {
	if binary.BigEndian.Uint32(b[236:240]) != 0x63825363 {
		return "", false
	}
	var s strings.Builder
	fmt.Fprintf(&s, "Op: %d\nTransaction ID: %x\nClient MAC: %x\nClient IP: %s\nYour IP: %s\n", b[0], b[4:8], b[28:34], net.IP(b[12:16]), net.IP(b[16:20]))
	for opts := b[240:]; len(opts) >= 2 && opts[0] != 255; {
		if opts[0] == 0 {
			opts = opts[1:]
			continue
		}
		n := int(opts[1])
		if len(opts) < 2+n {
			break
		}
		v := opts[2 : 2+n]
		switch {
		case opts[0] == 53 && n == 1:
			fmt.Fprintf(&s, "Message type: %s\n", map[byte]string{1: "Discover", 2: "Offer", 3: "Request", 4: "Decline", 5: "Ack", 6: "Nak", 7: "Release", 8: "Inform"}[v[0]])
		case opts[0] == 12:
			fmt.Fprintf(&s, "Hostname: %s\n", v)
		case opts[0] == 50 && n == 4:
			fmt.Fprintf(&s, "Requested IP: %s\n", net.IP(v))
		}
		opts = opts[2+n:]
	}
	return s.String(), true
}
func dnsValue(r dnsmessage.ResourceBody) string {
	switch v := r.(type) {
	case *dnsmessage.AResource:
		return net.IP(v.A[:]).String()
	case *dnsmessage.AAAAResource:
		return net.IP(v.AAAA[:]).String()
	case *dnsmessage.CNAMEResource:
		return v.CNAME.String()
	case *dnsmessage.PTRResource:
		return v.PTR.String()
	case *dnsmessage.NSResource:
		return v.NS.String()
	case *dnsmessage.TXTResource:
		return strings.Join(v.TXT, " | ")
	case *dnsmessage.MXResource:
		return fmt.Sprintf("%d %s", v.Pref, v.MX.String())
	case *dnsmessage.SRVResource:
		return fmt.Sprintf("%d %d %d %s", v.Priority, v.Weight, v.Port, v.Target.String())
	default:
		return fmt.Sprintf("%+v", r)
	}
}
