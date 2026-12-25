package main

import (
	"context"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

func TestDesktopSources(t *testing.T) {
	sandbox(t)
	raw, _, err := profile(example())
	if err != nil {
		t.Fatal(err)
	}
	fresh, _, err := profile(strings.Replace(example(), "172.16.0.2", "172.16.0.4", 1))
	if err != nil {
		t.Fatal(err)
	}
	clone, err := fromTemplate(raw, fresh)
	if err != nil || field(clone, "Address") != "172.16.0.4/32" || field(clone, "I1") != field(raw, "I1") {
		t.Fatal("template", err)
	}
	f := map[string]string{"direct": "true", "external": "true", "ports": "2408,500,4500", "mtus": "1280,1360"}
	log := func(string) {}
	calls := 0
	gen := func(_ context.Context, external bool) (string, error) {
		calls++
		return warpFormat(field(fresh, "PrivateKey"), field(fresh, "PublicKey"), "172.16.0.4", "example.org:2408")
	}
	check := func(_ context.Context, v, _, _ string, _ logLine) (warpChoice, error) { return warpChoice{raw: v}, nil }
	winner, err := chooseProfile(context.Background(), raw, f, log, gen, check)
	if err != nil || calls != 0 || winner.raw != raw {
		t.Fatal("replaced valid profile", err)
	}
	f["current"] = "false"
	winner, err = chooseProfile(context.Background(), raw, f, log, gen, check)
	if err != nil || calls != 1 || len(strings.Fields(winner.reserves)) != 2 {
		t.Fatal("registration", calls, err)
	}
	if len(strings.Fields(automaticDNS(raw))) != 12 {
		t.Fatal("DNS selection")
	}
	if len(tachyonCatalog()) < 100 {
		t.Fatal("missing categories")
	}
}
func TestServiceInstallScript(t *testing.T) {
	sandbox(t)
	files, clean, e := packetSnapshot("/engines", rules{Include: "example.com"})
	if e != nil {
		t.Fatal(e)
	}
	defer clean()
	for _, mode := range []int{0, 4} {
		unit := managedUnit("zapret")
		if mode == 4 {
			unit = managedUnit("zapret2")
		}
		script := unitInstaller(unit, mode, files)
		cmd := exec.Command("/bin/sh", "-n")
		cmd.Stdin = strings.NewReader(script)
		if out, e := cmd.CombinedOutput(); e != nil {
			t.Fatalf("%v %s", e, out)
		}
		if !strings.Contains(script, "systemd-notify --ready") || strings.Contains(script, "read -r mode") {
			t.Fatal("invalid unit")
		}
		if os.Getenv("GOY_TEST_NFQ") != "isolated" || os.Getuid() != 0 {
			continue
		}
		if _, e := os.Stat("/.dockerenv"); e != nil {
			t.Fatal(e)
		}
		dir := t.TempDir()
		script = strings.ReplaceAll(script, "/var/lib/", dir+"/")
		script = strings.ReplaceAll(script, "/etc/systemd/system/", dir+"/units/")
		if e = os.Mkdir(dir+"/units", 0700); e != nil {
			t.Fatal(e)
		}
		script = strings.Replace(script, "systemctl daemon-reload", ":", 1)
		script = strings.Replace(script, "systemd-notify --ready\n while alive; do sleep 2; done\n exit 1", "alive; exit 0", 1)
		if out, e := exec.Command("/bin/sh", "-c", script).CombinedOutput(); e != nil {
			t.Fatalf("%v %s", e, out)
		}
		ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		out, e := exec.CommandContext(ctx, "/bin/sh", dir+"/"+unit+"/run").CombinedOutput()
		cancel()
		if e != nil {
			t.Fatalf("mode %d %v %s", mode, e, out)
		}
	}
}
