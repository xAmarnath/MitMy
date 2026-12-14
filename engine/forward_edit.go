package main

import (
	"bytes"
	"encoding/base64"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"golang.org/x/net/http/httpguts"
)

// Nil Base64 preserves the original streaming upload; an empty string explicitly
// replaces it with an empty body. Validation finishes before releasing the hold.
type forwardEditInput struct {
	Method  string      `json:"method"`
	URL     string      `json:"url"`
	Headers http.Header `json:"headers"`
	Base64  *string     `json:"base64"`
}

type forwardEdit struct {
	method      string
	url         *url.URL
	headers     http.Header
	host        string
	body        []byte
	replaceBody bool
}

func validateForwardEdit(in *forwardEditInput) (*forwardEdit, error) {
	u, err := url.Parse(in.URL)
	if err != nil || u.Hostname() == "" || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil || u.Fragment != "" {
		return nil, fmt.Errorf("Use an absolute HTTP(S) URL without credentials or fragment")
	}
	if p := u.Port(); p != "" {
		n, err := strconv.Atoi(p)
		if err != nil || n < 1 || n > 65535 {
			return nil, fmt.Errorf("URL port must be 1–65535")
		}
	}
	if !httpguts.ValidHeaderFieldName(in.Method) || strings.EqualFold(in.Method, "CONNECT") {
		return nil, fmt.Errorf("Enter a valid method; CONNECT cannot be edited")
	}
	h := make(http.Header)
	for k, values := range in.Headers {
		if !httpguts.ValidHeaderFieldName(k) {
			return nil, fmt.Errorf("Invalid header name")
		}
		for _, v := range values {
			if !httpguts.ValidHeaderFieldValue(v) {
				return nil, fmt.Errorf("Invalid header value")
			}
			h.Add(k, v)
		}
	}
	if h.Get("Upgrade") != "" {
		return nil, fmt.Errorf("Upgraded streams must be forwarded unchanged")
	}
	if len(h.Values("Host")) > 1 {
		return nil, fmt.Errorf("Use at most one Host header")
	}
	host := h.Get("Host")
	if host != "" && !httpguts.ValidHostHeader(host) {
		return nil, fmt.Errorf("Invalid Host header")
	}
	stripHop(h)
	h.Del("Content-Length")
	h.Del("Host")
	edit := &forwardEdit{method: in.Method, url: u, headers: h, host: host, replaceBody: in.Base64 != nil}
	if in.Base64 != nil {
		edit.body, err = base64.StdEncoding.Strict().DecodeString(*in.Base64)
		if err != nil || len(edit.body) > 1048576 {
			return nil, fmt.Errorf("Replacement body must be valid Base64, up to 1 MiB")
		}
	}
	return edit, nil
}

func (edit *forwardEdit) apply(out *http.Request) {
	out.Method, out.URL, out.Header = edit.method, edit.url, edit.headers.Clone()
	out.Host = edit.host
	if out.Host == "" {
		out.Host = edit.url.Host
	}
	out.GetBody = nil // One explicit forward, without automatic body replay.
	if edit.replaceBody {
		out.Body = io.NopCloser(bytes.NewReader(edit.body))
		out.ContentLength = int64(len(edit.body))
		if len(edit.body) == 0 {
			out.Body = http.NoBody
		}
		out.Trailer = nil
		out.TransferEncoding = nil
		out.Header.Del("Expect")
	}
}
