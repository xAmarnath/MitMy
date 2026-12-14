// Controlled integration-test peer. This binary is not included in the APK.
package main

import (
	"bytes"
	"compress/gzip"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"flag"
	"fmt"
	"github.com/quic-go/quic-go/http3"
	"io"
	"log"
	"math/big"
	"net"
	"net/http"
	"os"
	"strings"
	"time"
)

func main() {
	mode := flag.String("mode", "client", "")
	host := flag.String("host", "10.0.2.2", "")
	ca := flag.String("ca", "", "")
	flag.Parse()
	if *mode == "server" {
		serve()
		return
	}
	b, err := os.ReadFile(*ca)
	if err != nil {
		log.Fatal(err)
	}
	roots := x509.NewCertPool()
	roots.AppendCertsFromPEM(b)
	tc := &tls.Config{RootCAs: roots, ServerName: "localhost"}
	transports := []http.RoundTripper{&http.Transport{}, &http.Transport{TLSClientConfig: tc, ForceAttemptHTTP2: true}, &http3.Transport{TLSClientConfig: tc}}
	for i, tr := range transports {
		scheme, port := "http", "18080"
		if i > 0 {
			scheme, port = "https", "18443"
		}
		c := http.Client{Transport: tr, Timeout: 25 * time.Second}
		req, _ := http.NewRequest("POST", scheme+"://"+*host+":"+port+"/api/inspect?protocol="+fmt.Sprint(i), strings.NewReader(`{"device":"IQOO","test":"real interception"}`))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Accept-Encoding", "gzip")
		res, err := c.Do(req)
		if err != nil {
			log.Fatal(err)
		}
		raw, err := io.ReadAll(res.Body)
		res.Body.Close()
		if err != nil {
			log.Fatal(err)
		}
		gr, err := gzip.NewReader(bytes.NewReader(raw))
		if err != nil {
			log.Fatalf("bad gzip %d: %s %v", res.StatusCode, raw, err)
		}
		decoded, _ := io.ReadAll(gr)
		if res.StatusCode != 200 {
			log.Fatal(string(decoded))
		}
		fmt.Printf("PASS client=%s upstream=%s response=%s\n", res.Proto, res.Header.Get("X-Origin-Protocol"), decoded)
	}
}
func serve() {
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	cert := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "localhost"}, DNSNames: []string{"localhost"}, NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour), KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	der, _ := x509.CreateCertificate(rand.Reader, cert, cert, &key.PublicKey, key)
	tc := &tls.Config{Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: key}}}
	h := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Content-Encoding", "gzip")
		w.Header().Set("X-Origin-Protocol", r.Proto)
		z := gzip.NewWriter(w)
		json.NewEncoder(z).Encode(map[string]any{"ok": true, "protocol": r.Proto, "body": json.RawMessage(b)})
		z.Close()
	})
	go http.ListenAndServe("127.0.0.1:18080", h)
	s := &http.Server{Addr: "127.0.0.1:18443", TLSConfig: tc, Handler: h}
	go s.ListenAndServeTLS("", "")
	u, _ := net.ListenPacket("udp", "127.0.0.1:18443")
	log.Print("Test origins ready: 18080 TCP, 18443 TCP/UDP")
	q := &http3.Server{TLSConfig: tc, Handler: h}
	log.Fatal(q.Serve(u))
}
