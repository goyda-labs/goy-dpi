package main

import (
	"context"
	"os"
	"path/filepath"
	"runtime"
	"testing"
	"time"
)

func TestEnginePaths(t *testing.T) {
	for _, test := range []struct{ repo, version, platform, cpu, member string }{
		{"bol-van/zapret", "v72.13", "darwin", "arm64", "zapret-v72.13/binaries/mac64/tpws"},
		{"bol-van/zapret", "v72.13", "linux", "amd64", "zapret-v72.13/binaries/linux-x86_64/tpws"},
		{"hufrea/byedpi", "v0.17.3", "linux", "arm64", "ciadpi-aarch64"},
		{"hufrea/byedpi", "v0.17.3", "darwin", "arm64", ""},
		{"bol-van/zapret", "v72/../13", "linux", "arm64", ""},
	} {
		_, m, _ := engineAsset(test.repo, test.version, test.platform, test.cpu)
		if m != test.member {
			t.Error(m)
		}
	}
}
func TestLiveEngines(t *testing.T) {
	if os.Getenv("GOYDPI_TEST_ENGINE") != "yes" {
		t.Skip()
	}
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("XDG_CONFIG_HOME", home)
	if !filepath.IsAbs(baseDir()) || baseDir()[:len(home)] != home {
		t.Fatal("not isolated")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()
	repos := []string{"bol-van/zapret"}
	if runtime.GOOS == "linux" {
		repos = append(repos, "hufrea/byedpi")
	}
	for _, repo := range repos {
		msg, e := release(ctx, repo, true)
		if e != nil {
			t.Error(e)
		}
		t.Log(msg)
	}
}
