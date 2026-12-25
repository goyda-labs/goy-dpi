package main

import (
	"archive/tar"
	"compress/gzip"
	"errors"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
)

var engineTag = regexp.MustCompile(`^v[0-9]{1,6}(\.[0-9]{1,6}){1,3}$`)

func engineAsset(repo, tag, platform, arch string) (name, member, bin string) {
	if !engineTag.MatchString(tag) || (arch != "amd64" && arch != "arm64") || (platform != "linux" && platform != "darwin") {
		return
	}
	cpu := map[string]string{"amd64": "x86_64", "arm64": "arm64"}[arch]
	if repo == "bol-van/zapret" {
		dir := "linux-" + cpu
		if platform == "darwin" {
			dir = "mac64"
		}
		return "zapret-" + tag + ".tar.gz", "zapret-" + tag + "/binaries/" + dir + "/tpws", "tpws"
	}
	if repo == "hufrea/byedpi" && platform == "linux" && strings.HasPrefix(tag, "v0.") {
		if arch == "arm64" {
			cpu = "aarch64"
		}
		return "byedpi-" + tag[3:] + "-" + cpu + ".tar.gz", "ciadpi-" + cpu, "ciadpi"
	}
	return
}
func engineFile(bin string) string {
	if baseDir() == "" {
		return ""
	}
	return filepath.Join(baseDir(), "engines", runtime.GOOS+"-"+runtime.GOARCH, bin)
}
func enginePath(bin, fallback string) string {
	p := engineFile(bin)
	if info, e := os.Lstat(p); e == nil && info.Mode().IsRegular() && info.Mode().Perm() == 0700 {
		return p
	}
	return fallback
}
func installEngine(path, member, bin, tag string) (string, error) {
	dest := engineFile(bin)
	if dest == "" || member == "" || (bin != "ciadpi" && bin != "tpws") {
		return "", invalid
	}
	f, e := os.Open(path)
	if e != nil {
		return "", e
	}
	defer f.Close()
	gz, e := gzip.NewReader(f)
	if e != nil {
		return "", e
	}
	defer gz.Close()
	tr := tar.NewReader(io.LimitReader(gz, 512<<20))
	for {
		h, e := tr.Next()
		if e != nil {
			return "", errors.New("Нет бинарника для этой системы")
		}
		if h.Name != member {
			continue
		}
		if h.Typeflag != tar.TypeReg || h.Size < 4096 || h.Size > 32<<20 {
			return "", invalid
		}
		dir := filepath.Dir(dest)
		if e = os.MkdirAll(dir, 0700); e != nil {
			return "", e
		}
		out, e := os.CreateTemp(dir, ".candidate-")
		if e != nil {
			return "", e
		}
		defer os.Remove(out.Name())
		_, e = io.CopyN(out, tr, h.Size)
		end := out.Close()
		if e != nil {
			return "", e
		}
		if end != nil {
			return "", end
		}
		if e = os.Chmod(out.Name(), 0700); e != nil {
			return "", e
		}
		for _, p := range availablePresets() {
			if strings.HasPrefix(p.ID, "tpws-") != (bin == "tpws") {
				continue
			}
			addr, e := freeAddr()
			if e != nil {
				return "", e
			}
			test := &proxy{address: addr}
			if e = test.startWith(p, out.Name()); e != nil {
				return "", errors.New("Проверка " + p.Name + " не прошла · сохранена прежняя версия")
			}
			test.stop()
		}
		if e = os.Rename(out.Name(), dest); e != nil {
			return "", e
		}
		return bin + " " + tag + " · SHA-256 и запуск проверены", nil
	}
}
