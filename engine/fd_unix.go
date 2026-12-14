//go:build linux || android

package main

import (
	"fmt"
	"golang.org/x/sys/unix"
	"io"
	"net"
	"os"
	"time"
)

func receiveTUN(name, token string) (io.ReadWriteCloser, error) {
	c, err := net.DialUnix("unix", nil, &net.UnixAddr{Name: "@" + name, Net: "unix"})
	if err != nil {
		return nil, err
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(10 * time.Second))
	if _, err = c.Write([]byte(token + "\n")); err != nil {
		return nil, err
	}
	b := make([]byte, 1)
	oob := make([]byte, unix.CmsgSpace(4))
	_, n, _, _, err := c.ReadMsgUnix(b, oob)
	if err != nil {
		return nil, err
	}
	msgs, err := unix.ParseSocketControlMessage(oob[:n])
	if err != nil {
		return nil, err
	}
	for _, m := range msgs {
		fds, err := unix.ParseUnixRights(&m)
		if err == nil && len(fds) > 0 {
			unix.SetNonblock(fds[0], false)
			return os.NewFile(uintptr(fds[0]), "tun"), nil
		}
	}
	return nil, fmt.Errorf("No VPN descriptor received")
}
