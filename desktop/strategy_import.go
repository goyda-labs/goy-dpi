package main

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"regexp"
	"strings"
)

// Never evaluate a launcher or forward its arguments. Only retain TCP split
// markers that can be represented by the local engine.
var splitPosition = regexp.MustCompile(`^(?:-?[1-9][0-9]{0,3}|(?:method|host|endhost|sld|endsld|midsld|sniext)(?:[+-][0-9]{1,4})?)$`)

func tcpPresets(raw string) ([]preset, int) {
	seen := map[string]bool{}
	for _, p := range presets {
		seen[strings.Join(p.args, " ")] = true
	}
	var out []preset
	skipped := 0
	for _, block := range strings.Split(strings.ToLower(raw), "--new") {
		var pos, mode string
		udp := false
		for _, arg := range strings.Fields(block) {
			arg = strings.Trim(arg, "\"^")
			key, value, _ := strings.Cut(arg, "=")
			switch key {
			case "--lua-desync":
				name, params, _ := strings.Cut(value, ":")
				if name == "multisplit" || name == "multidisorder" {
					for _, param := range strings.Split(params, ":") {
						if marker, ok := strings.CutPrefix(param, "pos="); ok {
							pos = marker
							mode = strings.TrimPrefix(name, "multi")
						}
					}
				}
			case "--filter-udp":
				udp = true
			case "--dpi-desync-split-pos":
				pos = value
			case "--dpi-desync":
				for _, v := range strings.Split(value, ",") {
					switch v {
					case "multisplit", "split2", "split", "fakedsplit":
						mode = "split"
					case "multidisorder", "disorder2", "disorder", "fakeddisorder":
						mode = "disorder"
					}
				}
			}
		}
		if udp || mode == "" || pos == "" || len(pos) > 100 {
			skipped++
			continue
		}
		valid := true
		parts := strings.Split(pos, ",")
		for _, v := range parts {
			if !splitPosition.MatchString(v) {
				valid = false
			}
		}
		if !valid || len(parts) > 16 {
			skipped++
			continue
		}
		args := []string{"--split-pos=" + pos}
		if mode == "disorder" {
			args = append(args, "--disorder")
		}
		key := strings.Join(args, " ")
		if seen[key] {
			skipped++
			continue
		}
		seen[key] = true
		out = append(out, preset{fmt.Sprintf("tpws-import-%x", sha256.Sum256([]byte(key)))[:28], "tpws · " + mode + " · " + pos, args})
		if len(out) == 24 {
			break
		}
	}
	return out, skipped
}
func availablePresets() []preset {
	imported, _ := tcpPresets(readSetting("tcp-presets") + " --new " + readSetting("flow-presets"))
	return append(presets[:len(presets):len(presets)], imported...)
}
func importStrategies(raw string) (string, error) { return storeStrategies("tcp-presets", raw) }
func storeStrategies(key, raw string) (string, error) {
	if len(raw) > 1<<20 {
		return "", errors.New("Лимит импорта · 1 МБ")
	}
	imported, skipped := tcpPresets(raw)
	if len(imported) == 0 {
		return "", errors.New("Нет новых совместимых TCP-правил")
	}
	var lines []string
	for _, p := range imported {
		mode := "multisplit"
		if len(p.args) > 1 {
			mode = "multidisorder"
		}
		lines = append(lines, "--dpi-desync="+mode+" --dpi-desync-split-pos="+strings.TrimPrefix(p.args[0], "--split-pos="))
	}
	if err := writeSetting(key, strings.Join(lines, " --new ")); err != nil {
		return "", err
	}
	return fmt.Sprintf("TCP · %d · пропущено %d", len(imported), skipped), nil
}
