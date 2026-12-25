package main

import (
	"context"
	"errors"
	"fmt"
	"os/exec"
	"runtime"
	"strings"
	"time"
)

// Only test units already installed by the user. An active unit is never stopped
// merely to establish a baseline.
func compareUnits(ctx context.Context, log logLine) error {
	if runtime.GOOS != "linux" {
		return errors.New("Требуется Linux с systemd")
	}
	var names []string
	for _, name := range []string{"zapret", "zapret2"} {
		out, e := exec.CommandContext(ctx, "/usr/bin/systemctl", "show", name+".service", "-p", "LoadState", "-p", "ActiveState").Output()
		if e != nil || !strings.Contains(string(out), "LoadState=loaded") {
			continue
		}
		if !strings.Contains(string(out), "ActiveState=inactive") {
			return errors.New("Сначала остановите " + name)
		}
		names = append(names, name)
	}
	if len(names) == 0 {
		return errors.New("Установленные службы zapret не найдены")
	}
	best := ""
	count := 0
	var rate int64
	for _, name := range names {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if _, e := systemService(ctx, name, "start"); e != nil {
			return e
		}
		time.Sleep(500 * time.Millisecond)
		rows := diagnostics(ctx, "")
		success := 0
		for _, r := range rows {
			if strings.HasPrefix(r.Status, "HTTP 2") {
				success++
			}
		}
		n, _ := speed(ctx, "")
		if _, e := systemService(context.Background(), name, "stop"); e != nil {
			return fmt.Errorf("Проверьте %s · не удалось остановить службу", name)
		}
		log(fmt.Sprintf("%s · %d/%d · %.1f Мбит/с", name, success, len(rows), float64(n)/1000))
		if success > count || success == count && success > 0 && n > rate {
			best = name
			count = success
			rate = n
		}
	}
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if best == "" {
		return errors.New("Нет подходящей службы")
	}
	if _, e := systemService(ctx, best, "start"); e != nil {
		return e
	}
	log("Выбрано · " + best)
	return nil
}
