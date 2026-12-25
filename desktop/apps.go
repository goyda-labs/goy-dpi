package main

import (
	"context"
	"errors"
	"fmt"
	"github.com/amnezia-vpn/amneziawg-go/tun/netstack"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"
)

// An isolated WARP adapter for explicitly launched browsers. Never fall back to
// a direct connection when the tunnel is down.
type browserTunnel struct {
	router   *routeSession
	mu       sync.RWMutex
	gw       *gateway
	stack    *netstack.Net
	release  func()
	endpoint string
}

func (b *browserTunnel) running() bool { b.mu.RLock(); defer b.mu.RUnlock(); return b.gw != nil }
func (b *browserTunnel) status() string {
	b.mu.RLock()
	defer b.mu.RUnlock()
	if b.gw == nil {
		return ""
	}
	if b.router != nil {
		select {
		case <-b.router.done:
			return "Маршрутизация остановлена · отключите WARP приложений"
		default:
		}
	}
	return b.endpoint + " · ↓ " + quantity(b.gw.rx.Load()) + " ↑ " + quantity(b.gw.tx.Load())
}
func (b *browserTunnel) stop() {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.gw == nil {
		return
	}
	b.router.stop()
	b.router = nil
	b.gw.close()
	b.gw = nil
	b.release()
	b.stack = nil
}
func (b *browserTunnel) dial(ctx context.Context, network, addr string) (net.Conn, error) {
	b.mu.RLock()
	n := b.stack
	b.mu.RUnlock()
	if n == nil {
		return nil, net.ErrClosed
	}
	return n.DialContext(ctx, network, addr)
}
func (b *browserTunnel) start(ctx context.Context) error {
	if b.running() {
		return nil
	}
	raw, _, err := saved()
	if err != nil {
		return invalid
	}
	l, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		return e
	}
	n, release, e := isolated(ctx, raw)
	if e != nil {
		l.Close()
		return e
	}
	if _, e = trace(ctx, n.DialContext); e != nil {
		release()
		l.Close()
		return e
	}
	gw := newGateway(l, "", rules{Block: getRules().Block})
	gw.warpDial = b.dial
	b.mu.Lock()
	b.gw = gw
	b.stack = n
	b.release = release
	b.endpoint = field(raw, "Endpoint")
	b.mu.Unlock()
	go gw.serve()
	go b.monitor(gw, raw, strings.Fields(readSetting("reserves")))
	return nil
}
func (b *browserTunnel) monitor(g *gateway, raw string, reserves []string) {
	if len(reserves) == 0 {
		return
	}
	endpoints := append(reserves, field(raw, "Endpoint"))
	tick := time.NewTicker(30 * time.Second)
	defer tick.Stop()
	misses := 0
	for {
		select {
		case <-g.ctx.Done():
			return
		case <-tick.C:
		}
		if _, e := trace(g.ctx, b.dial); e == nil {
			misses = 0
			continue
		}
		misses++
		if misses < 2 {
			continue
		}
		for _, ep := range endpoints {
			if g.ctx.Err() != nil {
				return
			}
			b.mu.RLock()
			same := b.endpoint == ep
			b.mu.RUnlock()
			if same {
				continue
			}
			ctx, cancel := context.WithTimeout(g.ctx, 8*time.Second)
			n, closeNet, e := isolated(ctx, change(raw, "Endpoint", ep))
			if e == nil {
				_, e = trace(ctx, n.DialContext)
				if e == nil {
					b.mu.Lock()
					if b.gw != g {
						b.mu.Unlock()
						closeNet()
						cancel()
						return
					}
					old := b.release
					b.release = closeNet
					b.stack = n
					b.endpoint = ep
					b.mu.Unlock()
					old()
					cancel()
					misses = 0
					break
				}
				closeNet()
			}
			cancel()
		}
	}
}
func browserPath(id string) string {
	if id == "Firefox" {
		if runtime.GOOS == "darwin" {
			return "/Applications/Firefox.app/Contents/MacOS/firefox"
		}
		return program("firefox")
	}
	for _, v := range [][3]string{{"Chrome", "Google Chrome", "google-chrome"}, {"Chromium", "Chromium", "chromium"}, {"Brave", "Brave Browser", "brave-browser"}, {"Edge", "Microsoft Edge", "microsoft-edge"}} {
		if v[0] != id {
			continue
		}
		if runtime.GOOS == "darwin" {
			return "/Applications/" + v[1] + ".app/Contents/MacOS/" + v[1]
		}
		return program(v[2])
	}
	return ""
}
func browsers() []string {
	var out []string
	for _, id := range []string{"Chrome", "Chromium", "Brave", "Edge", "Firefox"} {
		if _, e := os.Stat(browserPath(id)); e == nil {
			out = append(out, id)
		}
	}
	return out
}
func (b *browserTunnel) launch(ctx context.Context, id string) (string, error) {
	exe := browserPath(id)
	if _, e := os.Stat(exe); e != nil {
		return "", errors.New("Браузер не установлен")
	}
	if e := b.start(ctx); e != nil {
		return "", e
	}
	dir := filepath.Join(folder(current()), "browser", id)
	if e := os.MkdirAll(dir, 0700); e != nil {
		return "", e
	}
	b.mu.RLock()
	addr := b.gw.listener.Addr().String()
	b.mu.RUnlock()
	cmd := exec.Command(exe, "--user-data-dir="+dir, "--proxy-server=socks5://"+addr, "--disable-quic", "--force-webrtc-ip-handling-policy=disable_non_proxied_udp", "--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1", "https://www.cloudflare.com/cdn-cgi/trace")
	if id == "Firefox" {
		_, port, err := net.SplitHostPort(addr)
		if err != nil {
			return "", err
		}
		prefs := fmt.Sprintf(`user_pref("network.proxy.type", 1);
user_pref("network.proxy.socks", "127.0.0.1");
user_pref("network.proxy.socks_port", %s);
user_pref("network.proxy.socks_version", 5);
user_pref("network.proxy.socks_remote_dns", true);
user_pref("network.proxy.failover_direct", false);
user_pref("network.http.http3.enable", false);
user_pref("network.trr.mode", 5);
user_pref("media.peerconnection.enabled", false);
`, port)
		if err = os.WriteFile(filepath.Join(dir, "user.js"), []byte(prefs), 0600); err != nil {
			return "", err
		}
		cmd = exec.Command(exe, "-no-remote", "-profile", dir, "https://www.cloudflare.com/cdn-cgi/trace")
	}
	if e := cmd.Start(); e != nil {
		return "", e
	}
	go cmd.Wait()
	return fmt.Sprintf("%s · WARP для веб-запросов", id), nil
}
