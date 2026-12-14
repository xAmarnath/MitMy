package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http/httptest"
	"strings"
	"testing"
)

func previewHeld(t *testing.T, e *Engine, id string) heldBodyPreview {
	t.Helper()
	req := httptest.NewRequest("POST", "/held-body", strings.NewReader(fmt.Sprintf(`{"id":%q}`, id)))
	req.Header.Set("Authorization", "Bearer "+e.cfg.Token)
	w := httptest.NewRecorder()
	e.api(w, req)
	if w.Code != 200 {
		t.Fatalf("preview: %d %s", w.Code, w.Body.String())
	}
	var p heldBodyPreview
	if err := json.Unmarshal(w.Body.Bytes(), &p); err != nil {
		t.Fatal(err)
	}
	return p
}

func TestHeldUploadPreviewPreservesBytes(t *testing.T) {
	for _, size := range []int{0, 17, editableBodyLimit, editableBodyLimit + 1, editableBodyLimit + 4096} {
		t.Run(fmt.Sprint(size), func(t *testing.T) {
			original := bytes.Repeat([]byte{0xff}, size)
			b := &heldUpload{source: io.NopCloser(bytes.NewReader(original))}
			for repeat := 0; repeat < 2; repeat++ {
				p, err := b.preview()
				if err != nil {
					t.Fatal(err)
				}
				data, _ := base64.StdEncoding.DecodeString(p.Base64)
				want := original
				if len(want) > editableBodyLimit {
					want = want[:editableBodyLimit]
				}
				if !bytes.Equal(data, want) || p.Truncated != (size > editableBodyLimit) {
					t.Fatal("preview mismatch")
				}
			}
			forwarded, err := io.ReadAll(b)
			if err != nil || !bytes.Equal(forwarded, original) {
				t.Fatal("preview lost original bytes")
			}
			if _, err = b.preview(); err == nil {
				t.Fatal("preview after forwarding accepted")
			}
		})
	}
}

func TestEmptyHeldBodyAndStalePreview(t *testing.T) {
	e := testEngine(t)
	e.intercept = true
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan struct{})
	go func() { e.awaitForward(ctx, Flow{URL: "http://example.test"}, 0, false); close(done) }()
	id := waitPending(t, e, 1)[0].ID
	if p := previewHeld(t, e, id); p.Bytes != 0 || p.Base64 != "" || p.Truncated {
		t.Fatal(p)
	}
	cancel()
	<-done
	req := httptest.NewRequest("POST", "/held-body", strings.NewReader(fmt.Sprintf(`{"id":%q}`, id)))
	req.Header.Set("Authorization", "Bearer "+e.cfg.Token)
	w := httptest.NewRecorder()
	e.api(w, req)
	if w.Code != 404 {
		t.Fatal("stale preview accepted")
	}
}
