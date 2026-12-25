package main

import (
	"archive/zip"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestBundledPositions(t *testing.T) {
	for _, key := range []string{"--split-pos=1", "--split-pos=2", "--split-pos=2,sniext+1", "--split-pos=1,midsld --disorder"} {
		matches := 0
		for _, p := range presets {
			if strings.Join(p.args, " ") == key {
				matches++
			}
		}
		if matches != 1 {
			t.Errorf("%s: %d", key, matches)
		}
	}
}
func TestWindowsStrategies(t *testing.T) {
	path := os.Getenv("GOYDPI_FLOWSEAL_1104")
	if path == "" {
		t.Skip("optional Windows reference package")
	}
	z, e := zip.OpenReader(path)
	if e != nil {
		t.Fatal(e)
	}
	defer z.Close()
	count, sections := 0, 0
	for _, f := range z.File {
		ok, _ := filepath.Match("general*.bat", strings.ToLower(filepath.Base(f.Name)))
		if !ok {
			continue
		}
		r, e := f.Open()
		if e != nil {
			t.Fatal(e)
		}
		b, e := io.ReadAll(io.LimitReader(r, 1<<20))
		r.Close()
		if e != nil {
			t.Fatal(e)
		}
		count++
		extra, n := tcpPresets(string(b))
		sections += n + len(extra)
		if len(extra) != 0 {
			t.Errorf("%s: unbundled TCP settings %v", f.Name, extra)
		}
	}
	t.Log(count, sections)
	if count != 22 || sections != 195 {
		t.Fatal("unexpected reference package")
	}
}
