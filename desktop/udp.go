package main

import (
	"context"
	"encoding/binary"
	"io"
	"net"
	"sync"
	"time"
)

// UDP ASSOCIATE is limited to loopback, IP destinations and the WARP adapter.
// Each association lives only as long as its SOCKS control connection.
func (g *gateway) associate(control net.Conn) {
	if g.warpDial == nil {
		return
	}
	peer, ok := control.RemoteAddr().(*net.TCPAddr)
	if !ok || !peer.IP.IsLoopback() {
		return
	}
	u, e := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if e != nil {
		return
	}
	defer u.Close()
	ctx, cancel := context.WithCancel(g.ctx)
	defer cancel()
	port := u.LocalAddr().(*net.UDPAddr).Port
	if _, e = control.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, byte(port >> 8), byte(port)}); e != nil {
		return
	}
	control.SetDeadline(time.Time{})
	go func() { io.Copy(io.Discard, control); cancel(); u.Close() }()
	var client *net.UDPAddr
	var flows sync.Map
	buf := make([]byte, 65535)
	for {
		n, src, e := u.ReadFromUDP(buf)
		if e != nil {
			return
		}
		if !src.IP.Equal(peer.IP) || client != nil && src.Port != client.Port {
			continue
		}
		target, off := udpTarget(buf[:n])
		if off == 0 {
			continue
		}
		if client == nil {
			client = src
		}
		if g.route(target.IP.String()) == "Блокировка" {
			continue
		}
		key := target.String()
		existing, ok := flows.Load(key)
		if !ok {
			count := 0
			flows.Range(func(_, _ any) bool { count++; return count < 64 })
			if count >= 64 {
				continue
			}
			dial, stop := context.WithTimeout(ctx, 4*time.Second)
			conn, err := g.warpDial(dial, "udp", key)
			stop()
			if err != nil {
				continue
			}
			flows.Store(key, conn)
			existing = conn
			go func(header []byte, remote string, up net.Conn, dst *net.UDPAddr) {
				defer flows.Delete(remote)
				defer up.Close()
				defer context.AfterFunc(ctx, func() { up.Close() })()
				reply := make([]byte, 65535)
				copy(reply, header)
				for {
					up.SetReadDeadline(time.Now().Add(90 * time.Second))
					size, err := up.Read(reply[len(header):])
					if err != nil {
						return
					}
					if _, err = u.WriteToUDP(reply[:size+len(header)], dst); err != nil {
						return
					}
					g.rx.Add(uint64(size))
				}
			}(append([]byte(nil), buf[:off]...), key, conn, src)
		}
		if size, err := existing.(net.Conn).Write(buf[off:n]); err == nil {
			g.tx.Add(uint64(size))
		}
	}
}
func udpTarget(packet []byte) (*net.UDPAddr, int) {
	if len(packet) < 10 || packet[0] != 0 || packet[1] != 0 || packet[2] != 0 {
		return nil, 0
	}
	end := 8
	switch packet[3] {
	case 1:
	case 4:
		end = 20
	default:
		return nil, 0
	}
	if len(packet) < end+2 {
		return nil, 0
	}
	ip := net.IP(packet[4:end])
	port := int(binary.BigEndian.Uint16(packet[end:]))
	if !ip.IsGlobalUnicast() || ip.IsPrivate() || port == 0 {
		return nil, 0
	}
	return &net.UDPAddr{IP: ip, Port: port}, end + 2
}
