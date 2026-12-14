package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
)

func TestUDPPolicy(t *testing.T) {
	e := testEngine(t)
	e.cfg.UDPBlockedApps = " com.android.vending, , com.example.other "
	for _, tc := range []struct {
		pkg          string
		uid, port    int
		dns, blocked bool
	}{
		{"com.android.vending", 10001, 443, false, true},
		{"com.android.vending", 10001, 123, false, true},
		{"com.android.vending", 10001, 53, false, false},
		{"com.android.vending", 10001, 53, true, true},
		{"com.android.vending.extra", 10001, 443, false, false},
		{"com.example.shared, com.android.vending", 10001, 443, false, true},
		{"com.android.vending", -1, 443, false, false},
		{"", 10001, 443, false, false},
	} {
		e.cfg.BlockUDPDNS = tc.dns
		if got := e.blockUDP(ConnectionInfo{AppUID: tc.uid, AppPackage: tc.pkg, DestinationPort: tc.port}); got != tc.blocked {
			t.Errorf("%+v: blocked=%v", tc, got)
		}
	}
}

// Uses real owner IPC, the VPN stack, and upstream sockets, including IPv6.
func TestUDPPolicyVPN(t *testing.T) {
	for _, family := range []string{"ipv4", "ipv6"} {
		for _, mode := range []string{"selected", "other", "unknown", "dns"} {
			t.Run(family+"/"+mode, func(t *testing.T) {
				e := testEngine(t)
				e.cfg.UDPBlockedApps = "com.android.vending"
				// Policy enforcement must not depend on recording being enabled.
				e.cfg.CaptureUDP = false
				e.cfg.OwnerSocket = fmt.Sprintf("mitmy-policy-%d", time.Now().UnixNano())
				var queries atomic.Int32
				owner, err := net.Listen("unix", "@"+e.cfg.OwnerSocket)
				if err != nil {
					t.Fatal(err)
				}
				defer owner.Close()
				go func() {
					for {
						c, err := owner.Accept()
						if err != nil {
							return
						}
						c.SetDeadline(time.Now().Add(time.Second))
						var query map[string]any
						json.NewDecoder(c).Decode(&query)
						queries.Add(1)
						pkg, uid := "com.android.vending", 10001
						if mode == "other" {
							pkg = "com.example.other"
						}
						if mode == "unknown" {
							uid = -1
						}
						json.NewEncoder(c).Encode(map[string]any{"uid": uid, "package": pkg})
						c.Close()
					}
				}()
				host, network, proto := "192.0.2.1", "udp4", ipv4.ProtocolNumber
				if family == "ipv6" {
					host, network, proto = "fd00::1", "udp6", ipv6.ProtocolNumber
				}
				port := "0"
				if mode == "dns" {
					port = "53"
				}
				up, err := net.ListenPacket(network, net.JoinHostPort(host, port))
				if err != nil {
					if mode == "dns" {
						t.Skipf("DNS fixture unavailable: %v", err)
					}
					t.Fatal(err)
				}
				defer up.Close()
				// Destination bypass must not override an app's explicit UDP rule.
				e.cfg.Bypass = host
				client := virtualClient(t, e)
				c, err := gonet.DialUDP(client, nil, nil, proto)
				if err != nil {
					t.Fatal(err)
				}
				defer c.Close()
				c.SetDeadline(time.Now().Add(2 * time.Second))
				if _, err = c.WriteTo([]byte("policy-probe"), up.LocalAddr()); err != nil {
					t.Fatal(err)
				}
				up.SetReadDeadline(time.Now().Add(400 * time.Millisecond))
				buf := make([]byte, 128)
				n, peer, readErr := up.ReadFrom(buf)
				if mode == "selected" {
					if queries.Load() == 0 {
						t.Fatal("VPN did not query packet ownership")
					}
					if readErr == nil {
						t.Fatal("blocked packet reached upstream")
					}
					if timeout, ok := readErr.(net.Error); !ok || !timeout.Timeout() {
						t.Fatal(readErr)
					}
				} else {
					if readErr != nil || string(buf[:n]) != "policy-probe" {
						t.Fatalf("allowed UDP failed: %v", readErr)
					}
					up.WriteTo(buf[:n], peer)
					n, _, err = c.ReadFrom(buf)
					if err != nil || string(buf[:n]) != "policy-probe" {
						t.Fatalf("UDP response failed: %v", err)
					}
				}
				origin := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, "tcp-ok") }))
				origin.Listener.Close()
				origin.Listener, err = net.Listen("tcp", net.JoinHostPort(host, "0"))
				if err != nil {
					t.Fatal(err)
				}
				origin.Start()
				defer origin.Close()
				ip := net.ParseIP(host)
				if family == "ipv4" {
					ip = ip.To4()
				} else {
					ip = ip.To16()
				}
				addr := tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFromSlice(ip), Port: uint16(origin.Listener.Addr().(*net.TCPAddr).Port)}
				tr := &http.Transport{DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
					return gonet.DialContextTCP(ctx, client, addr, proto)
				}}
				defer tr.CloseIdleConnections()
				res, err := (&http.Client{Transport: tr, Timeout: 3 * time.Second}).Get(origin.URL)
				if err != nil {
					t.Fatal(err)
				}
				data, err := io.ReadAll(res.Body)
				res.Body.Close()
				if err != nil || string(data) != "tcp-ok" {
					t.Fatalf("TCP unavailable: %v", err)
				}
			})
		}
	}
}

func TestBlockedUDPPreview(t *testing.T) {
	e := testEngine(t)
	e.cfg.CaptureUDP = true
	e.cfg.Bypass = "127.0.0.1"
	e.captureUDP([]byte("not saved"), "Blocked", "127.0.0.1:443", nil, nil)
	waitUDP(t, e)
	e.mu.Lock()
	defer e.mu.Unlock()
	if len(e.flows) != 1 {
		t.Fatal("missing blocked preview")
	}
	f := e.flows[0]
	if f.Method != "DROP" || f.Packet.DecodedProtocol != "Blocked" || f.Request.Text != "" || f.Request.Base64 != "" {
		t.Fatal("incorrect blocked preview")
	}
}
