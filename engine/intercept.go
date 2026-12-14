package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"sort"
	"time"
)

type heldRequest struct {
	flow    Flow
	ctx     context.Context
	release chan struct{}
	order   uint64
	edit    *forwardEdit
	upload  *heldUpload
}

// Hold before reading the upload or making any upstream connection. The client
// owns the body until Forward or an explicit editor preview; ordinary holds
// do not buffer large or streaming uploads.
func (e *Engine) awaitForward(ctx context.Context, flow Flow, length int64, hasBody bool, uploads ...*heldUpload) (*forwardEdit, error) {
	e.interceptMu.Lock()
	if !e.intercept {
		e.interceptMu.Unlock()
		return nil, ctx.Err()
	}
	e.heldSeq++
	flow.ID = fmt.Sprintf("held-%d-%d", time.Now().UnixNano(), e.heldSeq)
	flow.Pending = true
	flow.Request = Body{Bytes: length, Truncated: hasBody}
	if hasBody {
		flow.Request.Note = "Held before forwarding. Open Edit to load and change the original body."
	}
	held := &heldRequest{flow: flow, ctx: ctx, release: make(chan struct{}), order: e.heldSeq}
	if len(uploads) > 0 {
		held.upload = uploads[0]
	}
	e.pending[flow.ID] = held
	e.interceptMu.Unlock()
	defer func() {
		e.interceptMu.Lock()
		delete(e.pending, flow.ID)
		e.interceptMu.Unlock()
	}()
	select {
	case <-held.release:
		return held.edit, ctx.Err()
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func (e *Engine) releaseHeldLocked(id string) bool {
	h, ok := e.pending[id]
	if !ok {
		return false
	}
	delete(e.pending, id)
	close(h.release)
	return h.ctx.Err() == nil
}

func (e *Engine) interceptAPI(w http.ResponseWriter, r *http.Request) bool {
	if r.URL.Path != "/intercept" && r.URL.Path != "/forward" && r.URL.Path != "/forward-all" && r.URL.Path != "/held-body" {
		return false
	}
	if r.Method != http.MethodPost && !(r.Method == http.MethodGet && r.URL.Path == "/intercept") {
		http.Error(w, "Use POST for intercept actions", http.StatusMethodNotAllowed)
		return true
	}
	var in struct {
		Enabled *bool             `json:"enabled"`
		ID      string            `json:"id"`
		Edit    *forwardEditInput `json:"edit"`
	}
	if r.Method == http.MethodPost {
		decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, 2*1024*1024))
		if err := decoder.Decode(&in); err != nil {
			http.Error(w, "Expected a JSON action", http.StatusBadRequest)
			return true
		}
		if err := decoder.Decode(new(any)); err != io.EOF {
			http.Error(w, "Expected one JSON action", 400)
			return true
		}
	}
	var edit *forwardEdit
	if in.Edit != nil {
		if r.URL.Path != "/forward" {
			http.Error(w, "Edits require an individual Forward", 400)
			return true
		}
		var err error
		edit, err = validateForwardEdit(in.Edit)
		if err != nil {
			http.Error(w, err.Error(), 400)
			return true
		}
	}
	if r.URL.Path == "/held-body" {
		e.interceptMu.Lock()
		h := e.pending[in.ID]
		e.interceptMu.Unlock()
		if h == nil || h.ctx.Err() != nil {
			http.Error(w, "Request already forwarded or canceled by its client", 404)
			return true
		}
		preview := heldBodyPreview{}
		if h.upload != nil {
			var err error
			preview, err = h.upload.preview()
			if err != nil {
				http.Error(w, err.Error(), 422)
				return true
			}
		}
		json.NewEncoder(w).Encode(preview)
		return true
	}
	e.interceptMu.Lock()
	defer e.interceptMu.Unlock()
	if r.URL.Path == "/intercept" && r.Method == http.MethodPost {
		if in.Enabled == nil {
			http.Error(w, "enabled is required", 400)
			return true
		}
		e.intercept = *in.Enabled
		if !e.intercept {
			for id := range e.pending {
				e.releaseHeldLocked(id)
			}
		}
	}
	forwarded := 0
	if r.URL.Path == "/forward" {
		if h := e.pending[in.ID]; h != nil && edit != nil {
			if h.flow.RequestHeaders.Get("Upgrade") != "" {
				http.Error(w, "Upgraded streams must be forwarded unchanged", 400)
				return true
			}
			h.edit = edit
		}
		if !e.releaseHeldLocked(in.ID) {
			http.Error(w, "Request already forwarded or canceled by its client", http.StatusNotFound)
			return true
		}
		forwarded = 1
	}
	if r.URL.Path == "/forward-all" {
		// The lock defines the snapshot: later requests will still be held.
		for id := range e.pending {
			if e.releaseHeldLocked(id) {
				forwarded++
			}
		}
	}
	held := make([]*heldRequest, 0, len(e.pending))
	for _, p := range e.pending {
		if p.ctx.Err() == nil {
			held = append(held, p)
		}
	}
	sort.Slice(held, func(i, j int) bool { return held[i].order < held[j].order })
	flows := make([]Flow, 0, len(held))
	for _, p := range held {
		flows = append(flows, p.flow)
	}
	json.NewEncoder(w).Encode(struct {
		Enabled   bool   `json:"enabled"`
		Pending   []Flow `json:"pending"`
		Forwarded int    `json:"forwarded"`
	}{e.intercept, flows, forwarded})
	return true
}
