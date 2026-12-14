package main

import (
	"crypto/x509/pkix"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

type CAProfile struct {
	CommonName   string `json:"commonName"`
	Organization string `json:"organization"`
	Unit         string `json:"unit"`
	Country      string `json:"country"`
	State        string `json:"state"`
	Locality     string `json:"locality"`
}

func authorityDir(dir string) (string, error) {
	b, err := os.ReadFile(filepath.Join(dir, "ca-active.txt"))
	if os.IsNotExist(err) {
		return dir, nil
	}
	if err != nil {
		return "", err
	}
	name := strings.TrimSpace(string(b))
	if !strings.HasPrefix(name, "authority-") || strings.ContainsAny(name, "/\\.") || len(name) > 80 {
		return "", fmt.Errorf("Invalid active CA generation")
	}
	active := filepath.Join(dir, name)
	for _, f := range []string{"ca.pem", "ca-key.pem"} {
		if _, err := os.Stat(filepath.Join(active, f)); err != nil {
			return "", fmt.Errorf("Active CA is incomplete: %w", err)
		}
	}
	return active, nil
}
func authoritySubject(dir string) (pkix.Name, error) {
	p := CAProfile{CommonName: "MITMy Local Inspection Root CA", Organization: "MITMy", Unit: "On-device HTTPS Inspection"}
	b, err := os.ReadFile(filepath.Join(dir, "ca-profile.json"))
	if err == nil {
		if err = json.Unmarshal(b, &p); err != nil {
			return pkix.Name{}, err
		}
	} else if !os.IsNotExist(err) {
		return pkix.Name{}, err
	}
	for _, s := range []string{p.CommonName, p.Organization, p.Unit, p.Country, p.State, p.Locality} {
		if len(s) > 128 || strings.ContainsAny(s, "\r\n\x00") {
			return pkix.Name{}, fmt.Errorf("Certificate identity contains an invalid field")
		}
	}
	if strings.TrimSpace(p.CommonName) == "" || strings.TrimSpace(p.Organization) == "" || strings.TrimSpace(p.Unit) == "" {
		return pkix.Name{}, fmt.Errorf("Certificate name, organization and unit are required")
	}
	n := pkix.Name{CommonName: p.CommonName, Organization: []string{p.Organization}, OrganizationalUnit: []string{p.Unit}}
	if p.Country != "" {
		if len(p.Country) != 2 || p.Country[0] < 'A' || p.Country[0] > 'Z' || p.Country[1] < 'A' || p.Country[1] > 'Z' {
			return pkix.Name{}, fmt.Errorf("Country must be a two-letter uppercase code")
		}
		n.Country = []string{p.Country}
	}
	if p.State != "" {
		n.Province = []string{p.State}
	}
	if p.Locality != "" {
		n.Locality = []string{p.Locality}
	}
	return n, nil
}
