package main

import (
	"context"
	"net/netip"
	"os"
	"testing"
	"time"
)

func TestWarpSelection(t *testing.T) {
	raw, _, err := profile(example())
	if err != nil {
		t.Fatal(err)
	}
	opts, err := variants(raw, "443", "")
	if err != nil {
		t.Fatal(err)
	}
	opts = resolvedVariants(opts, []netip.Addr{netip.MustParseAddr("192.0.2.1"), netip.MustParseAddr("192.0.2.2")})
	if len(opts) != 4 {
		t.Fatal(len(opts))
	}
	delays := []int{1, 2, 3, 4, 0, 90, 4, 5}
	result, err := rankWarp(context.Background(), opts, func(s string) { t.Log(s) }, func(ctx context.Context, v string) (time.Duration, error) {
		ms := delays[0]
		delays = delays[1:]
		if ms == 0 {
			return 0, noWarp
		}
		return time.Duration(ms) * time.Millisecond, nil
	})
	if err != nil || field(result.raw, "Endpoint") != "192.0.2.2:2408" || result.reserves != "192.0.2.2:443" {
		t.Fatal(result.reserves, err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	_, err = rankWarp(ctx, opts, func(string) {}, func(context.Context, string) (time.Duration, error) { cancel(); return 0, nil })
	if err != context.Canceled {
		t.Fatal(err)
	}
}
func TestAWGPackage(t *testing.T) {
	if _, err := awgPayload([]byte("modified")); err == nil {
		t.Fatal("corrupt archive")
	}
	path := os.Getenv("GOYDPI_TEST_AWG_ZIP")
	if path == "" {
		t.Skip("requires release zip")
	}
	data, e := os.ReadFile(path)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = awgPayload(data); e != nil {
		t.Fatal(e)
	}
}
