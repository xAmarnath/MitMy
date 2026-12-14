package main

import (
	"encoding/base64"
	"fmt"
	"io"
	"sync"
	"time"
)

const editableBodyLimit = 1024 * 1024

// Read the upload only when the user opens the editor. Every consumed byte is
// replayed to an unchanged forward, including the extra truncation-check byte.
type heldUpload struct {
	mu              sync.Mutex
	source          io.ReadCloser
	deadline        func(time.Time) error
	prefix          []byte
	offset          int
	loaded, started bool
	loadErr         error
}

type heldBodyPreview struct {
	Base64    string `json:"base64"`
	Bytes     int    `json:"bytes"`
	Truncated bool   `json:"truncated"`
}

func (b *heldUpload) preview() (heldBodyPreview, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.started {
		return heldBodyPreview{}, fmt.Errorf("Request already forwarding")
	}
	if !b.loaded {
		if b.deadline != nil {
			if err := b.deadline(time.Now().Add(5 * time.Second)); err != nil {
				return heldBodyPreview{}, fmt.Errorf("Cannot read this upload safely: %w", err)
			}
			defer b.deadline(time.Time{})
		}
		b.prefix, b.loadErr = io.ReadAll(io.LimitReader(b.source, editableBodyLimit+1))
		b.loaded = true
	}
	if b.loadErr != nil {
		return heldBodyPreview{}, fmt.Errorf("Client upload could not be loaded: %w", b.loadErr)
	}
	data := b.prefix
	truncated := len(data) > editableBodyLimit
	if truncated {
		data = data[:editableBodyLimit]
	}
	return heldBodyPreview{base64.StdEncoding.EncodeToString(data), len(data), truncated}, nil
}

func (b *heldUpload) Read(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.started = true
	if b.offset < len(b.prefix) {
		n := copy(p, b.prefix[b.offset:])
		b.offset += n
		return n, nil
	}
	return b.source.Read(p)
}

func (b *heldUpload) Close() error { return b.source.Close() }
