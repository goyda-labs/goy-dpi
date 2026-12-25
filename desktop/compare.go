package main

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"
)

type modeScore struct {
	name         string
	hits, stable int
	thumb        bool
	rate         int64
	elapsed      time.Duration
	packet       int
}

func (x modeScore) better(y modeScore) bool {
	if x.stable != y.stable {
		return x.stable > y.stable
	}
	if x.hits != y.hits {
		return x.hits > y.hits
	}
	if x.thumb != y.thumb {
		return x.thumb
	}
	// Prefer the earlier, less invasive option for near ties.
	if x.rate > y.rate+y.rate/10 {
		return true
	}
	if y.rate > x.rate+x.rate/10 {
		return false
	}
	return x.elapsed+y.elapsed/5 < y.elapsed
}
func successes(rows []result) int {
	n := 0
	for _, r := range rows {
		if strings.HasPrefix(r.Status, "HTTP 2") {
			n++
		}
	}
	return n
}
func measureMode(ctx context.Context, name, addr string, log logLine) modeScore {
	score := modeScore{name: name, packet: -1}
	start := time.Now()
	first := diagnostics(ctx, addr)
	second := diagnostics(ctx, addr)
	score.elapsed = time.Since(start)
	score.hits = successes(first) + successes(second)
	for i, r := range first {
		if strings.HasPrefix(r.Status, "HTTP 2") && strings.HasPrefix(second[i].Status, "HTTP 2") {
			score.stable++
		}
	}
	if score.stable > 0 {
		_, err := downloadProbe(ctx, addr, true)
		score.thumb = err == nil
		score.rate, _ = speed(ctx, addr)
	}
	log(fmt.Sprintf("%s · %d/%d дважды · %d мс · %.1f Мбит/с", name, score.stable, len(first), score.elapsed.Milliseconds()/2, float64(score.rate)/1000))
	return score
}

func (a *panel) compare(ctx context.Context, local preset, warp, packets bool) (string, error) {
	best := measureMode(ctx, "Напрямую", "", a.log)
	if local.ID != "" {
		addr, e := freeAddr()
		if e != nil {
			return "", e
		}
		test := &proxy{address: addr, binary: a.proxy.binary}
		if e = test.start(local); e == nil {
			candidate := measureMode(ctx, local.Name, addr, a.log)
			test.stop()
			if candidate.better(best) {
				best = candidate
			}
		} else {
			a.log(local.Name + " · ошибка запуска")
		}
	}
	if warp && ctx.Err() == nil {
		var b browserTunnel
		if e := b.start(ctx); e == nil {
			candidate := measureMode(ctx, "WARP", b.gw.listener.Addr().String(), a.log)
			b.stop()
			if candidate.better(best) {
				best = candidate
			}
		} else {
			a.log("WARP · " + e.Error())
		}
	}
	if packets && ctx.Err() == nil {
		session, e := newPacket(ctx)
		if e != nil {
			a.log("nfqws · " + e.Error())
		} else {
			keep := false
			defer func() {
				if !keep {
					session.stop()
				}
			}()
			for i, name := range session.names {
				if e = session.selectMode(ctx, i); e != nil {
					a.log("nfqws · " + e.Error())
					break
				}
				candidate := measureMode(ctx, "nfqws · "+name, "", a.log)
				candidate.packet = i
				if candidate.better(best) {
					best = candidate
				}
			}
			if best.packet >= 0 && best.stable > 0 && ctx.Err() == nil {
				if err := session.selectMode(ctx, best.packet); err != nil {
					return "", err
				}
				if successes(diagnostics(ctx, "")) == 0 {
					return "", errors.New("Нет связи · nfqws отключён")
				}
				if ctx.Err() == nil {
					keep = true
					a.packet = session
					_ = writeSetting("packet-mode", session.names[best.packet])
				}
			}
		}
	}
	if ctx.Err() != nil {
		return "", ctx.Err()
	}
	if best.stable == 0 {
		return "", errors.New("Нет стабильного подключения")
	}
	a.log("Лучший режим · " + best.name)
	return best.name, nil
}

func (a *panel) stopPacket() error {
	s := a.packet
	a.packet = nil
	return s.stop()
}
func (a *panel) packetName() string {
	if a.packet == nil {
		return ""
	}
	select {
	case <-a.packet.done:
		return ""
	default:
		return a.packet.names[a.packet.mode]
	}
}
func (a *panel) startPacket(ctx context.Context, index int) (string, error) {
	if a.packetName() != "" {
		s := a.packet
		if index < 0 || index >= len(s.names) {
			return "", invalid
		}
		if index == s.mode {
			return s.names[index], nil
		}
		baseline := successes(diagnostics(ctx, ""))
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		s.previous = s.mode
		if err := s.selectMode(ctx, index); err != nil {
			a.stopPacket()
			return "", err
		}
		hits := successes(diagnostics(ctx, ""))
		if hits == 0 || hits < baseline || ctx.Err() != nil {
			restore, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			defer cancel()
			return "", errors.New(a.recoverPacket(restore, true))
		}
		return s.names[index], writeSetting("packet-mode", s.names[index])
	}
	if a.busy() {
		return "", errors.New("Сначала отключите другие режимы")
	}
	names, _ := packetCatalog()
	if index < 0 || index >= len(names) {
		return "", invalid
	}
	baseline := successes(diagnostics(ctx, ""))
	s, e := newPacket(ctx)
	if e != nil {
		return "", e
	}
	if e = s.selectMode(ctx, index); e != nil {
		s.stop()
		return "", e
	}
	hits := successes(diagnostics(ctx, ""))
	if ctx.Err() != nil || hits == 0 || hits < baseline {
		s.stop()
		return "", errors.New("Доступность снизилась · nfqws отключён")
	}
	a.packet = s
	_ = writeSetting("packet-mode", names[index])
	return names[index], nil
}

// The session can restore a known working strategy without a second Polkit
// prompt. Retest it on the current network before reporting recovery.
func (a *panel) recoverPacket(ctx context.Context, healthy bool) string {
	s := a.packet
	if healthy && s.previous >= 0 && s.previous != s.mode && ctx.Err() == nil {
		target := s.previous
		s.previous = -1
		if s.selectMode(ctx, target) == nil && successes(diagnostics(ctx, "")) > 0 && ctx.Err() == nil {
			_ = writeSetting("packet-mode", s.names[target])
			return "Восстановлено · " + s.names[target]
		}
	}
	if a.stopPacket() != nil {
		return "Проверьте остановку nfqws"
	}
	return "Связь потеряна · nfqws отключён"
}
