package main

import (
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"net"
	"os"
	"strings"
)

//go:embed assets/generation.json
var compatibility []byte
var modes struct{ Regions, Presets map[string]string }

func init() {
	if e := json.Unmarshal(compatibility, &modes); e != nil {
		panic(e)
	}
}
func createWarp(ctx context.Context, f map[string]string) (string, error) {
	raw, e := generate(ctx, f["external"] == "true")
	if e != nil {
		return "", e
	}
	return applyMode(raw, f["region"], f["mode"])
}
func applyMode(raw, region, mode string) (string, error) {
	if region != "" {
		host, ok := modes.Regions[region]
		if !ok {
			return "", errors.New("Неизвестный регион")
		}
		_, port, _ := net.SplitHostPort(field(raw, "Endpoint"))
		raw = change(raw, "Endpoint", net.JoinHostPort(host, port))
	}
	if mode != "" {
		options, ok := modes.Presets[mode]
		if mode == "2" {
			var e error
			options, e = generationRecord()
			if e != nil {
				return "", e
			}
			ok = true
		}
		if !ok {
			return "", errors.New("Неизвестный режим WARP")
		}
		raw = strings.Replace(raw, "Jc = 4\nJmin = 40\nJmax = 70", "Jc = 6\nJmin = 10\nJmax = 50", 1)
		raw = strings.Replace(raw, "[Peer]", "S3 = 0\nS4 = 0\n"+options+"\n[Peer]", 1)
	}
	normalized, _, e := profile(raw)
	return normalized, e
}

// A template supplies transport settings, never the old account's keys.
func fromTemplate(template, fresh string) (string, error) {
	for _, key := range []string{"PrivateKey", "PublicKey", "Address", "PresharedKey", "HeaderProtectionKey"} {
		value := field(fresh, key)
		if key == "PublicKey" || key == "PresharedKey" {
			old := field(template, key)
			if old != "" {
				template = strings.Replace(template, key+" = "+old+"\n", "", 1)
			}
			if value != "" {
				template += key + " = " + value + "\n"
			}
		} else {
			template = change(template, key, value)
		}
	}
	raw, _, err := profile(template)
	return raw, err
}

func selectWarp(ctx context.Context, f map[string]string, log logLine) (warpChoice, error) {
	savedData, _, err := saved()
	if err != nil && !os.IsNotExist(err) {
		return warpChoice{}, err
	}
	return chooseProfile(ctx, savedData, f, log, generate, pickWarp)
}

func chooseProfile(ctx context.Context, savedData string, f map[string]string, log logLine, register func(context.Context, bool) (string, error), check func(context.Context, string, string, string, logLine) (warpChoice, error)) (warpChoice, error) {
	type source struct{ label, raw string }
	var failed []source
	var last error
	var winner warpChoice
	try := func(label, raw string, e error) bool {
		if ctx.Err() != nil {
			return false
		}
		log(label)
		if e == nil {
			if _, e = variants(raw, f["ports"], f["mtus"]); e == nil {
				winner, e = check(ctx, raw, "", "", log)
				if e == nil {
					return true
				}
				failed = append(failed, source{label, raw})
			}
		}
		last = e
		log(label + " · " + e.Error())
		return false
	}
	if savedData != "" && f["current"] != "false" && try("Текущий профиль", savedData, nil) {
		log("Текущий WARP работает")
		return warpChoice{raw: savedData, reserves: readSetting("reserves")}, nil
	}
	if ctx.Err() == nil && f["external"] == "true" {
		raw, e := register(ctx, true)
		if e != nil {
			try("WARP Generation", "", e)
		} else {
			for _, m := range []string{"1", "2", "3"} {
				v, e := applyMode(raw, f["region"], m)
				if try("WARP Generation № "+m, v, e) {
					break
				}
			}
		}
	}
	if winner.raw == "" && ctx.Err() == nil && (f["direct"] == "true" || f["template"] == "true" || f["renew"] == "true") {
		raw, e := register(ctx, false)
		if f["template"] == "true" && savedData != "" && e == nil {
			v, err := fromTemplate(savedData, raw)
			try("Шаблон .conf", v, err)
		}
		if winner.raw == "" && (f["direct"] == "true" || f["renew"] == "true" || e != nil) {
			if e == nil {
				raw, e = applyMode(raw, f["region"], f["mode"])
			}
			try("Cloudflare", raw, e)
		}
	}
	// Keep the original MTU for port trials and the original port for MTU trials.
	if winner.raw == "" {
	search:
		for _, item := range failed {
			for _, pair := range [][2]string{{f["ports"], ""}, {"", f["mtus"]}} {
				opts, e := variants(item.raw, pair[0], pair[1])
				if e != nil {
					return warpChoice{}, e
				}
				for _, v := range opts[1:] {
					if ctx.Err() != nil {
						return warpChoice{}, ctx.Err()
					}
					log(item.label)
					candidate, e := check(ctx, v, "", "", log)
					if e == nil {
						winner = candidate
						break search
					}
					last = e
				}
			}
		}
	}
	if ctx.Err() != nil {
		return warpChoice{}, ctx.Err()
	}
	if winner.raw == "" {
		if last != nil {
			return warpChoice{}, last
		}
		return warpChoice{}, errors.New("Выберите источник WARP")
	}
	opts, e := variants(winner.raw, f["ports"], "")
	if e != nil {
		return warpChoice{}, e
	}
	var reserves []string
	for _, v := range opts[1:min(3, len(opts))] {
		if ctx.Err() != nil {
			return warpChoice{}, ctx.Err()
		}
		log("Резервный порт")
		if alt, e := check(ctx, v, "", "", log); e == nil {
			reserves = append(reserves, field(alt.raw, "Endpoint"))
		}
	}
	if ctx.Err() != nil {
		return warpChoice{}, ctx.Err()
	}
	winner.reserves = strings.Join(reserves, " ")
	log("Итог WARP · " + field(winner.raw, "Endpoint") + " · MTU " + field(winner.raw, "MTU"))
	return winner, nil
}
