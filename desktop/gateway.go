package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	socks "golang.org/x/net/proxy"
	"io"
	"net"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"
	"time"
)

func sibling(name string) string {
	p, _ := os.Executable()
	return filepath.Join(filepath.Dir(p), name)
}
func program(name string) string {
	if p, e := exec.LookPath(sibling(name)); e == nil {
		return p
	}
	p, _ := exec.LookPath(name)
	return p
}
func freeAddr() (string, error) {
	l, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		return "", e
	}
	defer l.Close()
	return l.Addr().String(), nil
}

type gateway struct {
	dns      serviceDNS
	warpDial dialFunc
	listener net.Listener
	upstream string
	cancel   context.CancelFunc
	ctx      context.Context
	policies map[string]string
	filters  []netip.Prefix
	fallback string
	rx, tx   atomic.Uint64
}

func (g *gateway) close() { g.cancel(); g.listener.Close() }
func newGateway(l net.Listener, upstream string, r rules) *gateway {
	ctx, cancel := context.WithCancel(context.Background())
	g := &gateway{dns: readDNS(), listener: l, upstream: upstream, cancel: cancel, ctx: ctx, policies: map[string]string{}, fallback: "Системный маршрут"}
	if r.effective() == "" {
		g.fallback = "Обход"
	}
	for _, entry := range []struct{ k, v string }{{"Обход", r.effective()}, {"Исключения", r.Exclude}, {"Блокировка", r.Block}} {
		for _, s := range strings.Fields(entry.v) {
			g.policies[s] = entry.k
		}
	}
	for _, s := range strings.Fields(r.IPs) {
		if p, e := netip.ParsePrefix(s); e == nil {
			g.filters = append(g.filters, p)
		}
	}
	return g
}
func (g *gateway) route(host string) string {
	if ip, e := netip.ParseAddr(host); e == nil {
		for _, p := range g.filters {
			if p.Contains(ip) {
				return "IP-исключения"
			}
		}
	}
	d := g.fallback
	for s := strings.TrimSuffix(strings.ToLower(host), "."); s != ""; {
		switch g.policies[s] {
		case "Блокировка":
			return "Блокировка"
		case "Исключения":
			d = "Исключения"
		case "Обход":
			if d != "Исключения" {
				d = "Обход"
			}
		}
		_, s, _ = strings.Cut(s, ".")
	}
	return d
}
func (g *gateway) serve() {
	for {
		c, e := g.listener.Accept()
		if e != nil {
			return
		}
		go g.handle(c)
	}
}

type counter struct {
	io.Writer
	n *atomic.Uint64
}

func (w counter) Write(b []byte) (int, error) {
	n, e := w.Writer.Write(b)
	w.n.Add(uint64(n))
	return n, e
}
func (g *gateway) handle(c net.Conn) {
	defer c.Close()
	defer context.AfterFunc(g.ctx, func() { c.Close() })()
	c.SetDeadline(time.Now().Add(12 * time.Second))
	read := func(n int) []byte {
		b := make([]byte, n)
		if _, e := io.ReadFull(c, b); e != nil {
			return nil
		}
		return b
	}
	h := read(2)
	if h == nil || h[0] != 5 || !bytes.Contains(read(int(h[1])), []byte{0}) {
		return
	}
	c.Write([]byte{5, 0})
	h = read(4)
	if h == nil || h[0] != 5 || (h[1] != 1 && h[1] != 3) {
		return
	}
	var host string
	switch h[3] {
	case 1:
		host = net.IP(read(4)).String()
	case 4:
		host = net.IP(read(16)).String()
	case 3:
		n := read(1)
		if n == nil {
			return
		}
		host = string(read(int(n[0])))
		if !hostname.MatchString(host) {
			return
		}
	default:
		return
	}
	port := read(2)
	if port == nil {
		return
	}
	if h[1] == 3 {
		g.associate(c)
		return
	}
	dest := net.JoinHostPort(host, fmt.Sprint(binary.BigEndian.Uint16(port)))
	reply := []byte{5, 2, 0, 1, 0, 0, 0, 0, 0, 0}
	choice := g.route(host)
	if choice == "Блокировка" || dest == g.listener.Addr().String() || dest == g.upstream {
		c.Write(reply)
		return
	}
	ctx, cancel := context.WithTimeout(g.ctx, 10*time.Second)
	defer cancel()
	var d socks.ContextDialer = &net.Dialer{}
	if g.warpDial != nil {
		d = g.warpDial
	} else if choice == "Обход" {
		s, e := socks.SOCKS5("tcp", g.upstream, nil, &net.Dialer{})
		if e != nil {
			return
		}
		d = s.(socks.ContextDialer)
	}
	if dns := g.dns.forHost(host); dns != "" && net.ParseIP(host) == nil && choice == "Обход" {
		resolver := dialFunc((&net.Dialer{}).DialContext)
		if g.warpDial != nil {
			resolver = g.warpDial
		}
		ip, err := resolve(ctx, dns, host, resolver)
		if err != nil {
			reply[1] = 4
			c.Write(reply)
			return
		}
		dest = net.JoinHostPort(ip, fmt.Sprint(binary.BigEndian.Uint16(port)))
		if g.warpDial == nil && g.route(ip) == "IP-исключения" {
			d = &net.Dialer{}
		}
	}
	upstream, e := d.DialContext(ctx, "tcp", dest)
	if e != nil {
		reply[1] = 5
		c.Write(reply)
		return
	}
	defer upstream.Close()
	reply[1] = 0
	c.Write(reply)
	c.SetDeadline(time.Time{})
	go func() {
		io.Copy(counter{upstream, &g.tx}, c)
		if t, ok := upstream.(interface{ CloseWrite() error }); ok {
			t.CloseWrite()
		} else {
			upstream.Close()
		}
	}()
	io.Copy(counter{c, &g.rx}, upstream)
}

func (f dialFunc) DialContext(ctx context.Context, network, addr string) (net.Conn, error) {
	return f(ctx, network, addr)
}
