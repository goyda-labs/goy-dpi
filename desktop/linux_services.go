package main

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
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
		out, e := exec.CommandContext(ctx, "/usr/bin/systemctl", "show", unitName(name), "-p", "LoadState", "-p", "ActiveState").Output()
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

func managedUnit(name string) string { return fmt.Sprintf("goydpi-%s-%d.service", name, os.Getuid()) }
func unitName(name string) string {
	own := managedUnit(name)
	if _, err := os.Stat("/etc/systemd/system/" + own); err == nil {
		return own
	}
	return name + ".service"
}
func unitState(ctx context.Context, unit string) (string, error) {
	out, err := exec.CommandContext(ctx, "/usr/bin/systemctl", "show", unit, "-p", "LoadState", "-p", "ActiveState").Output()
	if strings.Contains(string(out), "LoadState=not-found") {
		return "нет", nil
	}
	if err != nil || !strings.Contains(string(out), "LoadState=loaded") {
		return "", fmt.Errorf("Не удалось прочитать %s через systemd", unit)
	}
	for _, line := range strings.Fields(string(out)) {
		if strings.HasPrefix(line, "ActiveState=") {
			return strings.TrimPrefix(line, "ActiveState="), nil
		}
	}
	return "", invalid
}
func controlUnit(ctx context.Context, name, verb string) (string, error) {
	if _, e := os.Stat("/run/systemd/system"); e != nil {
		return "", errors.New("Для служб нужен запущенный systemd")
	}
	unit := unitName(name)
	state, err := unitState(ctx, unit)
	if err != nil {
		return "", err
	}
	if verb == "install" {
		if state != "нет" {
			return "", errors.New("Служба уже установлена · " + unit)
		}
		if e := installUnit(ctx, name); e != nil {
			return "", e
		}
		return "Установлена · " + managedUnit(name), nil
	}
	if state == "нет" {
		return "", errors.New("Сначала установите службу " + name)
	}
	if verb == "status" {
		return unit + " · " + state, nil
	}
	if verb != "start" && verb != "stop" && verb != "remove" {
		return "", invalid
	}
	if verb == "remove" && unit != managedUnit(name) {
		return "", errors.New("Удалять можно только службы GoyDPI")
	}
	if verb == "start" {
		other := "zapret"
		if name == other {
			other = "zapret2"
		}
		status, e := unitState(ctx, unitName(other))
		if e != nil {
			return "", e
		}
		if status == "active" || status == "activating" {
			return "", errors.New("Остановите " + other)
		}
	}
	script := "set -eu\nexport PATH=/usr/bin:/usr/sbin:/bin:/sbin\n"
	switch verb {
	case "remove":
		script += "systemctl stop " + unit + "\nrm -f /etc/systemd/system/" + unit + "\nrm -rf /var/lib/" + unit + "\nsystemctl daemon-reload"
	case "start", "stop":
		script += "systemctl " + verb + " " + unit
	}
	if err = unitAuth(ctx, unit, script); err != nil {
		return "", err
	}
	if verb == "remove" {
		return "Служба удалена", nil
	}
	return controlUnit(ctx, name, "status")
}
func unitAuth(ctx context.Context, unit, script string) error {
	if _, e := os.Stat("/usr/bin/pkexec"); e != nil {
		return errors.New("Установите pkexec")
	}
	err := exec.CommandContext(ctx, "/usr/bin/pkexec", "/bin/sh", "-c", script).Run()
	if ctx.Err() != nil {
		return ctx.Err()
	}
	var exit *exec.ExitError
	if errors.As(err, &exit) {
		switch exit.ExitCode() {
		case 126:
			return errors.New("Авторизация отменена")
		case 127:
			return errors.New("Polkit не выдал права · проверьте агент авторизации")
		case 72:
			return errors.New("Проверка SHA-256 не прошла · обновите движки")
		}
	}
	if err != nil {
		return fmt.Errorf("Ошибка %s · journalctl -u %s -n 20", unit, unit)
	}
	return nil
}
func installUnit(ctx context.Context, name string) error {
	if os.Getuid() <= 0 {
		return errors.New("Запускайте GoyDPI без sudo")
	}
	if !packetReady() {
		if _, err := fetchPacket(ctx); err != nil {
			return err
		}
	}
	files, clean, err := packetSnapshot(packetDir(), getRules())
	if err != nil {
		return err
	}
	defer clean()
	unit := managedUnit(name)
	mode := savedMode(packetModes)
	offset := 0
	if name == "zapret2" {
		offset = 4
	}
	if mode < offset || mode >= offset+4 {
		mode = offset
	}
	return unitAuth(ctx, unit, unitInstaller(unit, mode, files))
}
func unitInstaller(unit string, mode int, files map[string]archiveTool) string {
	var stage, setup strings.Builder
	for _, file := range files {
		base := filepath.Base(file.path)
		fmt.Fprintf(&stage, "head -c 16777216 < '%s' > \"$dst/%s\"\ntest \"$(sha256sum \"$dst/%s\" | cut -d' ' -f1)\" = %s || exit 72\n", strings.ReplaceAll(file.path, "'", "'\\''"), base, base, file.hash)
		fmt.Fprintf(&setup, "copy /var/lib/%s/%s %s %s\n", unit, base, base, file.hash)
	}
	// Only fixed numeric modes are used. No paths in the user profile are read at service startup.
	run := packetScript(os.Getuid(), setup.String())
	run = strings.Replace(run, "while IFS= read -r mode; do", "for mode in "+strconv.Itoa(mode)+"; do", 1)
	run = strings.Replace(run, " echo active\ndone", " systemd-notify --ready\n while alive; do sleep 2; done\n exit 1\ndone", 1)
	return `set -eu
export PATH=/usr/bin:/usr/sbin:/bin:/sbin
umask 077
dst=/var/lib/` + unit + `
file=/etc/systemd/system/` + unit + `
test ! -e "$file" && test ! -L "$file" || exit 1
mkdir "$dst"
trap 'rm -rf "$dst"' EXIT
` + stage.String() + `cat > "$dst/run" <<'GOYDPI_RUN'
` + run + `
GOYDPI_RUN
cat > "$dst/unit" <<'GOYDPI_UNIT'
[Unit]
Description=GoyDPI ` + unit + `
After=network.target
[Service]
Type=notify
NotifyAccess=all
ExecStart=/bin/sh /var/lib/` + unit + `/run
TimeoutStartSec=20
TimeoutStopSec=10
GOYDPI_UNIT
chmod 644 "$dst/unit"
(set -C; umask 022; cat "$dst/unit" > "$file")
trap 'rm -f "$file"; rm -rf "$dst"' EXIT
systemctl daemon-reload
trap - EXIT
`
}
