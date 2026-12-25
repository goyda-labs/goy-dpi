package main

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"runtime"
	"strconv"
	"strings"
	"time"
)

// Change only the UDP port of the current peer. Keep the resolved IP, so
// the host route maintained by awg-quick remains valid.
func rotateScript(peer, endpoint string) (string, error) {
	key, e := base64.StdEncoding.DecodeString(peer)
	if e != nil || len(key) != 32 || base64.StdEncoding.EncodeToString(key) != peer {
		return "", invalid
	}
	_, port, e := net.SplitHostPort(endpoint)
	if e != nil {
		return "", invalid
	}
	n, e := strconv.ParseUint(port, 10, 16)
	if e != nil || n == 0 {
		return "", invalid
	}
	script := "set -eu\nexport PATH=/usr/bin:/bin:/usr/sbin:/sbin:/usr/local/bin\ncd /\n"
	if runtime.GOOS == "darwin" {
		script += `iface=$(cat /var/run/amneziawg/goydpi.name)
case "$iface" in utun[0-9]*) ;; *) exit 1 ;; esac
`
	} else {
		script += "iface=goydpi\n"
	}
	script += "peer='" + peer + "'\n"
	script += `test "$(awg show "$iface" peers)" = "$peer"
addr=$(awg show "$iface" endpoints | awk 'NR==1 {print $2}')
case "$addr" in *:*) ;; *) exit 1 ;; esac
awg set "$iface" peer "$peer" endpoint "${addr%:*}:` + strconv.Itoa(int(n)) + "\"\n"
	return script, nil
}
func (a *panel) watch(ctx context.Context) {
	ticker := time.NewTicker(30 * time.Second)
	defer ticker.Stop()
	misses := 0
	var lastFailed *packetSession
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		if a.gate.TryLock() {
			if !a.telegram.running() && a.tgTunnel.running() {
				a.stopTelegram()
			}
			s := a.packet
			if s != nil {
				_, e := fmt.Fprintln(s.in, "status")
				if e == nil {
					wait, cancel := context.WithTimeout(ctx, 2*time.Second)
					e = s.read(wait, "live")
					cancel()
				}
				a.gate.Unlock()
				if e != nil || successes(diagnostics(ctx, "")) == 0 {
					if (e != nil || lastFailed == s) && a.gate.TryLock() {
						if a.packet == s {
							msg := a.recoverPacket(ctx, e == nil)
							s = nil
							a.mu.Lock()
							a.notice = msg
							a.mu.Unlock()
						}
						a.gate.Unlock()
					}
					lastFailed = s
				} else {
					lastFailed = nil
				}
				continue
			}
			a.gate.Unlock()
		}
		if !active() || readSetting("routes") != "" || readSetting("failover") != "true" || readSetting("reserves") == "" {
			misses = 0
			continue
		}
		if _, e := trace(ctx, nil); e == nil {
			misses = 0
			continue
		}
		misses++
		if misses < 2 || ctx.Err() != nil || !a.gate.TryLock() {
			continue
		}
		if active() && ctx.Err() == nil {
			msg, e := rotate(ctx)
			if e != nil {
				msg = e.Error()
				_ = writeSetting("failover", "false")
			}
			a.mu.Lock()
			a.notice = msg
			a.mu.Unlock()
		}
		a.gate.Unlock()
		misses = 0
	}
}
func rotate(ctx context.Context) (string, error) {
	raw, _, err := saved()
	if err != nil {
		return "", err
	}
	primary := field(raw, "Endpoint")
	host, _, _ := net.SplitHostPort(primary)
	for _, ep := range strings.Fields(readSetting("reserves")) {
		h, _, e := net.SplitHostPort(ep)
		if e != nil || h != host || ep == primary {
			continue
		}
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		script, e := rotateScript(field(raw, "PublicKey"), ep)
		if e != nil {
			return "", e
		}
		if e = authorizeTunnel(script); e != nil {
			return "", e
		}
		if _, e = trace(ctx, nil); e == nil {
			if err = saveProfile(change(raw, "Endpoint", ep)); err != nil {
				return "", err
			}
			if err = writeSetting("reserves", strings.Replace(readSetting("reserves"), ep, primary, 1)); err != nil {
				return "", err
			}
			return fmt.Sprintf("WARP · переключено на %s", ep), nil
		}
	}
	script, e := rotateScript(field(raw, "PublicKey"), primary)
	if e != nil {
		return "", e
	}
	if e = authorizeTunnel(script); e != nil {
		return "", e
	}
	return "", errors.New("Резерв недоступен. Возвращён исходный порт")
}
