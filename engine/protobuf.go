package main

import (
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"math"
	"net/url"
	"strings"
	"unicode"
	"unicode/utf8"
)

const (
	pbMaxDepth  = 6
	pbMaxFields = 4096
	pbMaxField  = 10000
)

// guessProtobuf renders a schema-less protobuf message. Field types are guesses:
// the wire format only carries a wire type, so strings, nested messages and
// packed values are inferred from the bytes. ok is false unless the whole buffer
// parses as a plausible message.
func guessProtobuf(b []byte) (string, bool) {
	if len(b) == 0 {
		return "", false
	}
	var s strings.Builder
	budget := pbMaxFields
	if !pbWrite(&s, b, 0, &budget) {
		return "", false
	}
	return s.String(), true
}

// grpcMessages splits gRPC / gRPC-Web length-prefixed frames. Compressed frames
// and trailer frames (flag bit 7) are skipped; they are not protobuf payloads.
func grpcMessages(b []byte) [][]byte {
	var out [][]byte
	for len(b) >= 5 {
		n := int(binary.BigEndian.Uint32(b[1:5]))
		if n < 0 || n > len(b)-5 {
			return nil
		}
		if b[0] == 0 {
			out = append(out, b[5:5+n])
		}
		b = b[5+n:]
	}
	if len(b) != 0 {
		return nil
	}
	return out
}

func pbWrite(s *strings.Builder, b []byte, depth int, budget *int) bool {
	indent := strings.Repeat("  ", depth)
	for len(b) > 0 {
		if *budget--; *budget < 0 {
			return false
		}
		tag, n := binary.Uvarint(b)
		if n <= 0 || tag>>3 == 0 || tag>>3 > pbMaxField {
			return false
		}
		b = b[n:]
		field := tag >> 3
		switch tag & 7 {
		case 0:
			v, n := binary.Uvarint(b)
			if n <= 0 {
				return false
			}
			b = b[n:]
			fmt.Fprintf(s, "%s%d: %d%s\n", indent, field, v, varintHint(v))
		case 1:
			if len(b) < 8 {
				return false
			}
			v := binary.LittleEndian.Uint64(b)
			b = b[8:]
			fmt.Fprintf(s, "%s%d: 0x%016x%s\n", indent, field, v, fixed64Hint(v))
		case 5:
			if len(b) < 4 {
				return false
			}
			v := binary.LittleEndian.Uint32(b)
			b = b[4:]
			fmt.Fprintf(s, "%s%d: 0x%08x%s\n", indent, field, v, fixed32Hint(v))
		case 2:
			l, n := binary.Uvarint(b)
			if n <= 0 || l > uint64(len(b)-n) {
				return false
			}
			payload := b[n : n+int(l)]
			b = b[n+int(l):]
			pbLengthDelimited(s, indent, field, payload, depth, budget)
		default:
			return false
		}
	}
	return true
}

func pbLengthDelimited(s *strings.Builder, indent string, field uint64, payload []byte, depth int, budget *int) {
	if len(payload) == 0 {
		fmt.Fprintf(s, "%s%d: \"\"\n", indent, field)
		return
	}
	if pbText(payload) {
		fmt.Fprintf(s, "%s%d: %q\n", indent, field, string(payload))
		return
	}
	if depth < pbMaxDepth {
		var inner strings.Builder
		sub := *budget
		if pbWrite(&inner, payload, depth+1, &sub) {
			*budget = sub
			fmt.Fprintf(s, "%s%d {\n%s%s}\n", indent, field, inner.String(), indent)
			return
		}
	}
	if values, ok := packedVarints(payload); ok {
		fmt.Fprintf(s, "%s%d: packed varints %v\n", indent, field, values)
		return
	}
	fmt.Fprintf(s, "%s%d: bytes(%d) %s\n", indent, field, len(payload), pbHex(payload))
}

func pbText(b []byte) bool {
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

func packedVarints(b []byte) ([]uint64, bool) {
	var out []uint64
	for len(b) > 0 {
		v, n := binary.Uvarint(b)
		if n <= 0 || len(out) >= 64 {
			return nil, false
		}
		out = append(out, v)
		b = b[n:]
	}
	return out, len(out) > 1
}

func pbHex(b []byte) string {
	if len(b) > 64 {
		return hex.EncodeToString(b[:64]) + "…"
	}
	return hex.EncodeToString(b)
}

// Signed and boolean readings are offered only where the value makes them plausible.
func varintHint(v uint64) string {
	var hints []string
	if v > 1<<31 && int64(v) < 0 {
		hints = append(hints, fmt.Sprintf("int64=%d", int64(v)))
	}
	if v >= 1_000_000_000 && v < 1<<42 {
		hints = append(hints, "timestamp?")
	}
	if len(hints) == 0 {
		return ""
	}
	return "  # " + strings.Join(hints, ", ")
}

func fixed32Hint(v uint32) string {
	if f := math.Float32frombits(v); f == f && !math.IsInf(float64(f), 0) && f != 0 && math.Abs(float64(f)) >= 1e-6 && math.Abs(float64(f)) < 1e9 {
		return fmt.Sprintf("  # float=%g, int=%d", f, int32(v))
	}
	return fmt.Sprintf("  # int=%d", int32(v))
}

func fixed64Hint(v uint64) string {
	if f := math.Float64frombits(v); f == f && !math.IsInf(f, 0) && f != 0 && math.Abs(f) >= 1e-9 && math.Abs(f) < 1e15 {
		return fmt.Sprintf("  # double=%g, int=%d", f, int64(v))
	}
	return fmt.Sprintf("  # int=%d", int64(v))
}

// queryProtobuf decodes base64 query values that hold protobuf, as Google's
// APIs send in requests like ?$req=...; it returns "" when none does.
func queryProtobuf(rawURL string) string {
	u, err := url.Parse(rawURL)
	if err != nil {
		return ""
	}
	var out strings.Builder
	for name, values := range u.Query() {
		for _, v := range values {
			if len(v) < 8 {
				continue
			}
			for _, enc := range []*base64.Encoding{base64.RawURLEncoding, base64.URLEncoding, base64.RawStdEncoding, base64.StdEncoding} {
				raw, err := enc.DecodeString(v)
				if err != nil || len(raw) < 4 {
					continue
				}
				if text, ok := guessProtobuf(raw); ok {
					fmt.Fprintf(&out, "Query parameter %s (base64 protobuf, %d bytes):\n%s", name, len(raw), text)
				}
				break
			}
		}
	}
	return out.String()
}
