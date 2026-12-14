package main

import (
	"io"
	"net"
	"strconv"
	"time"

	"github.com/xjasonlyu/tun2socks/v2/core"
	"github.com/xjasonlyu/tun2socks/v2/core/adapter"
	"github.com/xjasonlyu/tun2socks/v2/core/device/iobased"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

func (e *Engine) startStack(rw io.ReadWriter) (*stack.Stack, error) {
	link, err := iobased.New(rw, 1500, 0)
	if err != nil {
		return nil, err
	}
	return core.CreateStack(&core.Config{LinkEndpoint: link, TransportHandler: e})
}
func (e *Engine) startVPN() error {
	fd, err := receiveTUN(e.cfg.Socket, e.cfg.Token)
	if err != nil {
		return err
	}
	_, err = e.startStack(fd)
	return err
}
func (e *Engine) HandleTCP(c adapter.TCPConn) {
	select {
	case e.connections <- struct{}{}:
	default:
		c.Close()
		return
	}
	go func() {
		defer func() { <-e.connections }()
		id := c.ID()
		target := net.JoinHostPort(id.LocalAddress.String(), strconv.Itoa(int(id.LocalPort)))
		meta := e.connectionInfo(6, id.RemoteAddress.String(), int(id.RemotePort), id.LocalAddress.String(), int(id.LocalPort))
		if e.selected(strconv.Itoa(int(id.LocalPort))) && !e.bypass(target) {
			e.serveTCP(c, target, false, meta)
		} else {
			e.tunnel(c, target, meta)
		}
	}()
}
func (e *Engine) HandleUDP(c adapter.UDPConn) {
	select {
	case e.connections <- struct{}{}:
	default:
		c.Close()
		return
	}
	go func() {
		defer func() { <-e.connections }()
		defer c.Close()
		id := c.ID()
		target := net.JoinHostPort(id.LocalAddress.String(), strconv.Itoa(int(id.LocalPort)))
		meta := e.connectionInfo(17, id.RemoteAddress.String(), int(id.RemotePort), id.LocalAddress.String(), int(id.LocalPort))
		c.SetReadDeadline(time.Now().Add(60 * time.Second))
		first := make([]byte, 65535)
		n, err := c.Read(first)
		if err != nil {
			return
		}
		first = first[:n]
		// Enforce before QUIC handling, destination bypass, or any upstream socket.
		if e.blockUDP(meta.snapshot()) {
			e.captureUDP(first, "Blocked", target, meta, nil)
			return
		}
		if e.cfg.HTTP3 && e.selected(strconv.Itoa(int(id.LocalPort))) && !e.bypass(target) && quicInitial(first) {
			e.serveQUIC(&firstDatagram{PacketConn: c, first: first, peer: c.RemoteAddr()}, target, meta)
			return
		}
		up, err := net.DialTimeout("udp", target, 10*time.Second)
		if err != nil {
			return
		}
		defer up.Close()
		sess := &udpSession{}
		if _, err = up.Write(first); err != nil {
			return
		}
		e.captureUDP(first, "Sent", target, meta, sess)

		done := make(chan struct{})
		go func() {
			defer close(done)
			buf := make([]byte, 65535)
			for {
				up.SetReadDeadline(time.Now().Add(60 * time.Second))
				n, err := up.Read(buf)
				if err != nil {
					c.Close()
					return
				}
				e.captureUDP(buf[:n], "Received", target, meta, sess)
				if _, err = c.Write(buf[:n]); err != nil {
					return
				}
			}
		}()
		buf := make([]byte, 65535)
		for {
			c.SetReadDeadline(time.Now().Add(60 * time.Second))
			n, err := c.Read(buf)
			if err != nil {
				break
			}
			e.captureUDP(buf[:n], "Sent", target, meta, sess)
			if _, err = up.Write(buf[:n]); err != nil {
				break
			}
		}
		up.Close()
		<-done
	}()
}
