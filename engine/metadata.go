package main

import (
	"encoding/json"
	"io"
	"net"
	"strings"
	"sync"
	"time"
)

// Connection identity is captured while the socket still exists. It is never
// used to change the upstream destination or to guess an application's UID.
// Per-app UDP rules only use packages returned for a verified owner UID.
type ConnectionInfo struct {
	AppUID          int    `json:"appUid"`
	AppName         string `json:"appName"`
	AppPackage      string `json:"appPackage"`
	Attribution     string `json:"attribution"`
	SourceIP        string `json:"sourceIp"`
	SourcePort      int    `json:"sourcePort"`
	DestinationIP   string `json:"destinationIp"`
	DestinationPort int    `json:"destinationPort"`
	Hostname        string `json:"hostname"`
	HostnameSource  string `json:"hostnameSource"`
}
type connectionMeta struct {
	mu   sync.Mutex
	info ConnectionInfo
}

func (m *connectionMeta) snapshot() ConnectionInfo {
	if m == nil {
		return ConnectionInfo{AppUID: -1, Attribution: "Unavailable for this connection"}
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.info
}
func (m *connectionMeta) hostname(name, source string) {
	if m == nil || name == "" || net.ParseIP(name) != nil {
		return
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	m.info.Hostname = strings.TrimSuffix(name, ".")
	m.info.HostnameSource = source
}
func firstMeta(ms []*connectionMeta) *connectionMeta {
	if len(ms) > 0 && ms[0] != nil {
		return ms[0]
	}
	return &connectionMeta{info: ConnectionInfo{AppUID: -1, Attribution: "App attribution requires VPN mode"}}
}
func (e *Engine) connectionInfo(protocol int, src string, sport int, dst string, dport int) *connectionMeta {
	m := &connectionMeta{info: ConnectionInfo{AppUID: -1, Attribution: "Owner unavailable", SourceIP: src, SourcePort: sport, DestinationIP: dst, DestinationPort: dport}}
	if e.cfg.OwnerSocket == "" {
		return m
	}
	c, err := net.DialTimeout("unix", "@"+e.cfg.OwnerSocket, 300*time.Millisecond)
	if err != nil {
		return m
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(500 * time.Millisecond))
	query := map[string]any{"token": e.cfg.Token, "protocol": protocol, "sourceIp": src, "sourcePort": sport, "destinationIp": dst, "destinationPort": dport}
	if json.NewEncoder(c).Encode(query) != nil {
		return m
	}
	var owner struct {
		UID     int    `json:"uid"`
		Name    string `json:"name"`
		Package string `json:"package"`
		Reason  string `json:"reason"`
	}
	owner.UID = -1
	if json.NewDecoder(io.LimitReader(c, 8192)).Decode(&owner) == nil {
		m.info.AppUID = owner.UID
		m.info.AppName = owner.Name
		m.info.AppPackage = owner.Package
		m.info.Attribution = owner.Reason
	}
	return m
}
