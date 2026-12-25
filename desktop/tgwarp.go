package main

import (
	"context"
	"errors"
	"net"
	"os"
	"runtime"
	"strings"
	"syscall"
)

func (a *panel) stopTelegram() {
	a.telegram.stop()
	a.tgTunnel.stop()
}

// Keep the existing system peer when it owns the key. Pin both DNS and
// WebSocket sockets to that device, including after a route change.
func (b *browserTunnel) startSystem(ctx context.Context) error {
	if readSetting("routes") != "" {
		return errors.New("Для реле отключите раздельные маршруты WARP")
	}
	name := "goydpi"
	if runtime.GOOS == "darwin" {
		raw, _ := os.ReadFile(stateDir() + "/interface")
		name = strings.TrimSpace(string(raw))
		if !strings.HasPrefix(name, "utun") {
			return invalid
		}
	}
	dev, e := net.InterfaceByName(name)
	if e != nil {
		return e
	}
	d := net.Dialer{Control: func(network, address string, c syscall.RawConn) error {
		current, e := net.InterfaceByName(name)
		if e != nil || current.Index != dev.Index || !active() {
			return net.ErrClosed
		}
		var bindErr error
		if e = c.Control(func(fd uintptr) { bindErr = bindWarp(int(fd), network, dev) }); e != nil {
			return e
		}
		return bindErr
	}}
	dns := d
	raw, _, e := saved()
	if e != nil {
		return e
	}
	server := strings.TrimSpace(strings.Split(field(raw, "DNS"), ",")[0])
	if net.ParseIP(server) == nil {
		server = "1.1.1.1"
	}
	d.Resolver = &net.Resolver{PreferGo: true, Dial: func(c context.Context, network, _ string) (net.Conn, error) {
		return dns.DialContext(c, network, net.JoinHostPort(server, "53"))
	}}
	if _, e = trace(ctx, d.DialContext); e != nil {
		return e
	}
	l, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		return e
	}
	g := newGateway(l, "", rules{Block: getRules().Block})
	g.warpDial = d.DialContext
	b.mu.Lock()
	b.gw = g
	b.endpoint = name
	b.release = func() {}
	b.mu.Unlock()
	go g.serve()
	return nil
}

func (a *panel) startTelegram(ctx context.Context, choice string, warp, choose bool) error {
	if a.telegram.running() {
		return errors.New("Реле уже работает")
	}
	a.stopTelegram()
	defer func() {
		if !a.telegram.running() {
			a.stopTelegram()
		}
	}()
	port := ""
	if warp || active() {
		if a.apps.running() {
			return errors.New("Сначала отключите WARP приложений")
		}
		var e error
		if active() {
			e = a.tgTunnel.startSystem(ctx)
		} else {
			e = a.tgTunnel.start(ctx)
		}
		if e != nil {
			return errors.New("Telegram через WARP · " + e.Error())
		}
		_, port, e = net.SplitHostPort(a.tgTunnel.gw.listener.Addr().String())
		if e != nil || port == "" {
			return invalid
		}
	}
	if choose && choice == "" {
		var e error
		choice, e = relayCall(ctx, "fastest", "", port)
		if e != nil {
			return e
		}
		a.log("Реле · " + choice)
	}
	if ctx.Err() != nil {
		return ctx.Err()
	}
	return a.telegram.start(choice, port)
}

// A second peer with the same private key would interrupt the first tunnel.
func (a *panel) existingDial() dialFunc {
	for _, tunnel := range []*browserTunnel{&a.tgTunnel, &a.apps} {
		tunnel.mu.RLock()
		g := tunnel.gw
		tunnel.mu.RUnlock()
		if g != nil {
			return g.warpDial
		}
	}
	return nil
}
