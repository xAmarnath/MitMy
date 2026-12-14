package main

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"
)

func TestAuthorityProfileAndSelection(t *testing.T) {
	d := t.TempDir()
	subject, err := authoritySubject(d)
	if err != nil || subject.CommonName != "MITMy Local Inspection Root CA" || len(subject.OrganizationalUnit) != 1 {
		t.Fatalf("default subject: %v %v", subject, err)
	}
	profile := `{"commonName":"My Test Root","organization":"Test Lab","unit":"Inspection","country":"IN","state":"Test State","locality":"Test City"}`
	if err = os.WriteFile(filepath.Join(d, "ca-profile.json"), []byte(profile), 0600); err != nil {
		t.Fatal(err)
	}
	e, err := newEngine(Config{Dir: d, BodyLimit: 4096, FlowLimit: 10})
	if err != nil {
		t.Fatal(err)
	}
	if e.ca.Subject.CommonName != "My Test Root" || e.ca.Subject.Country[0] != "IN" || e.ca.Subject.Locality[0] != "Test City" {
		t.Fatal(e.ca.Subject)
	}
	// Editing profile metadata must not silently rotate an existing authority.
	os.WriteFile(filepath.Join(d, "ca-profile.json"), []byte(`{"commonName":"Different"}`), 0600)
	again, err := newEngine(e.cfg)
	if err != nil || !bytes.Equal(e.ca.Raw, again.ca.Raw) {
		t.Fatalf("authority changed: %v", err)
	}
	for _, pointer := range []string{"../outside", "authority-../bad", "authority-missing", ""} {
		os.WriteFile(filepath.Join(d, "ca-active.txt"), []byte(pointer), 0600)
		if _, err := authorityDir(d); err == nil {
			t.Fatalf("accepted bad generation %q", pointer)
		}
	}
	stage := filepath.Join(d, "authority-test")
	os.Mkdir(stage, 0700)
	for _, name := range []string{"ca.pem", "ca-key.pem"} {
		b, _ := os.ReadFile(filepath.Join(d, name))
		os.WriteFile(filepath.Join(stage, name), b, 0600)
	}
	os.WriteFile(filepath.Join(d, "ca-active.txt"), []byte("authority-test"), 0600)
	if got, err := authorityDir(d); err != nil || got != stage {
		t.Fatalf("selection: %q %v", got, err)
	}
}

func TestAuthorityRejectsInvalidIdentity(t *testing.T) {
	for _, profile := range []string{`{"country":"India"}`, `{"country":"in"}`, `{"commonName":""}`, `{"unit":"bad\nline"}`, `not json`} {
		d := t.TempDir()
		os.WriteFile(filepath.Join(d, "ca-profile.json"), []byte(profile), 0600)
		if _, err := authoritySubject(d); err == nil {
			t.Fatalf("accepted %s", profile)
		}
	}
}

func TestMetadataDoesNotChangeDestination(t *testing.T) {
	m := &connectionMeta{info: ConnectionInfo{AppUID: 12345, DestinationIP: "203.0.113.1", DestinationPort: 443}}
	m.hostname("example.com.", "TLS SNI")
	m.hostname("203.0.113.2", "HTTP authority")
	got := m.snapshot()
	if got.Hostname != "example.com" || got.HostnameSource != "TLS SNI" || got.DestinationIP != "203.0.113.1" || got.DestinationPort != 443 || got.AppUID != 12345 {
		t.Fatal(got)
	}
	if firstMeta(nil).snapshot().AppUID != -1 {
		t.Fatal("missing attribution guessed")
	}
}
