//go:build linux

package main

import (
	"os"
	"os/exec"
	"strings"
	"testing"
)

// Only run inside a disposable test container with its own network namespace.
func TestLinuxTunnel(t *testing.T) {
	if os.Getenv("GOYDPI_ISOLATED_TUN_TEST") != "1" || os.Geteuid() != 0 {
		t.Skip("requires isolated Linux test container")
	}
	if _, err := os.Stat("/.dockerenv"); err != nil {
		t.Skip("not in container")
	}
	sandbox(t)
	run := func(script string) error {
		script = strings.ReplaceAll(script, " >/dev/null 2>&1", "")
		cmd := exec.Command("/bin/sh", "-c", script)
		cmd.Stderr = os.Stderr
		return cmd.Run()
	}
	key := func() string {
		out, e := exec.Command("awg", "genkey").Output()
		if e != nil {
			t.Fatal(e)
		}
		return strings.TrimSpace(string(out))
	}
	conf, err := warpFormat(key(), key(), "10.10.5.2", "127.0.0.1:24978")
	if err != nil {
		t.Fatal(err)
	}
	if err = saveProfile(conf); err != nil {
		t.Fatal(err)
	}
	for _, route := range []string{"198.51.100.0/24", ""} {
		if err = writeSetting("routes", route); err != nil {
			t.Fatal(err)
		}
		if err = applyTunnel(true, run); err != nil {
			t.Fatal(err)
		}
		if !active() {
			t.Fatal("missing state")
		}
		out, err := exec.Command("ip", "route", "get", "198.51.100.4").CombinedOutput()
		if err != nil || !strings.Contains(string(out), "dev goydpi") {
			t.Fatalf("route: %s", out)
		}
		script, e := rotateScript(field(conf, "PublicKey"), "127.0.0.1:24979")
		if e != nil {
			t.Fatal(e)
		}
		if e = run(script); e != nil {
			t.Fatal(e)
		}
		ports, e := exec.Command("awg", "show", "goydpi", "endpoints").Output()
		if e != nil || !strings.Contains(string(ports), "127.0.0.1:24979") {
			t.Fatal("port change failed")
		}
		if err = applyTunnel(false, run); err != nil {
			t.Fatal(err)
		}
		if active() {
			t.Fatal("stale state")
		}
		if exec.Command("ip", "link", "show", "goydpi").Run() == nil {
			t.Fatal("stale interface")
		}
	}
}
