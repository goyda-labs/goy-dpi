package main

import (
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"net"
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
