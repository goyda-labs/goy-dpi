package main

import (
	"archive/tar"
	"compress/gzip"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
)

func targetApp() string {
	home, e := os.UserHomeDir()
	if e != nil {
		return ""
	}
	if runtime.GOOS == "darwin" {
		return filepath.Join(home, "Applications", "GoyDPI.app")
	}
	return filepath.Join(home, ".local", "opt", "GoyDPI")
}
func managed() bool {
	exe, e := os.Executable()
	if e != nil || targetApp() == "" {
		return false
	}
	if runtime.GOOS == "darwin" {
		return exe == filepath.Join(targetApp(), "Contents", "MacOS", "goydpi-core")
	}
	return exe == filepath.Join(targetApp(), "goydpi")
}
func requiredFiles() []string {
	files := []string{"tpws", "ciadpi", "Relay.exe", "icon.png"}
	if runtime.GOOS == "darwin" {
		files = []string{"tpws", "ciadpi", "GoyDPI", "goydpi-core"}
		for i, v := range files {
			files[i] = "Contents/MacOS/" + v
		}
		return append(files, "Contents/Resources/icon.png", "Contents/Resources/Relay.exe", "Contents/Info.plist", "Contents/_CodeSignature/CodeResources")
	}
	return append(files, "GoyDPI.sh", "goydpi", "THIRD-PARTY.txt", "LICENSE-zapret.txt", "LICENSE-ByeDPI.txt")
}
func stageFiles(dest, archive string) error {
	pending := map[string]bool{}
	for _, rel := range requiredFiles() {
		pending[rel] = true
	}
	put := func(name string, r io.Reader, mode os.FileMode) error {
		if !pending[name] {
			return errors.New("Непредусмотренный файл в сборке")
		}
		path := filepath.Join(dest, name)
		if e := os.MkdirAll(filepath.Dir(path), 0755); e != nil {
			return e
		}
		out, e := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_EXCL, mode.Perm()&0755)
		if e != nil {
			return e
		}
		n, e := io.Copy(out, io.LimitReader(r, 128<<20))
		end := out.Close()
		if e != nil {
			return e
		}
		if end != nil {
			return end
		}
		if n <= 0 || n >= 128<<20 {
			return errors.New("Неверный размер файла")
		}
		delete(pending, name)
		return nil
	}
	if archive == "" {
		base := filepath.Dir(sibling("goydpi"))
		if runtime.GOOS == "darwin" {
			base = filepath.Dir(filepath.Dir(base))
		}
		for _, name := range requiredFiles() {
			f, e := os.Open(filepath.Join(base, name))
			if e != nil {
				return e
			}
			info, e := f.Stat()
			if e == nil {
				e = put(name, f, info.Mode())
			}
			f.Close()
			if e != nil {
				return e
			}
		}
	} else {
		f, e := os.Open(archive)
		if e != nil {
			return e
		}
		defer f.Close()
		gz, e := gzip.NewReader(f)
		if e != nil {
			return e
		}
		defer gz.Close()
		tr := tar.NewReader(io.LimitReader(gz, 350<<20))
		root := "goydpi-" + runtime.GOOS + "-" + runtime.GOARCH + "/"
		if runtime.GOOS == "darwin" {
			root += "GoyDPI.app/"
		}
		for {
			h, e := tr.Next()
			if e == io.EOF {
				break
			}
			if e != nil {
				return e
			}
			if h.Typeflag == tar.TypeDir {
				continue
			}
			if h.Typeflag != tar.TypeReg {
				return errors.New("В архиве есть специальный файл")
			}
			if !strings.HasPrefix(h.Name, root) {
				continue
			}
			if e = put(strings.TrimPrefix(h.Name, root), tr, h.FileInfo().Mode()); e != nil {
				return e
			}
		}
	}
	if len(pending) > 0 {
		return errors.New("Неполная сборка")
	}
	if runtime.GOOS == "darwin" && exec.Command("/usr/bin/codesign", "--verify", "--deep", "--strict", dest).Run() != nil {
		return errors.New("Ошибка проверки подписи пакета")
	}
	return nil
}
func install(archive string) (string, error) {
	dest := targetApp()
	if dest == "" {
		return "", errors.New("Нет домашней папки")
	}
	parent := filepath.Dir(dest)
	if e := os.MkdirAll(parent, 0755); e != nil {
		return "", e
	}
	work, e := os.MkdirTemp(parent, ".goydpi-")
	if e != nil {
		return "", e
	}
	defer os.RemoveAll(work)
	staged := filepath.Join(work, filepath.Base(dest))
	if e = stageFiles(staged, archive); e != nil {
		return "", e
	}
	previous := ""
	if _, e = os.Lstat(dest); e == nil {
		if !managed() || archive == "" {
			return "", errors.New("Установка уже существует. Обновляйте из установленного приложения")
		}
		previous = work + ".previous"
		if e = os.Rename(dest, previous); e != nil {
			return "", e
		}
	} else if !os.IsNotExist(e) {
		return "", e
	}
	if e = os.Rename(staged, dest); e != nil {
		if previous != "" {
			if err := os.Rename(previous, dest); err != nil {
				return "", fmt.Errorf("Предыдущая копия осталась в %s", previous)
			}
		}
		return "", e
	}
	if runtime.GOOS == "linux" {
		dir := filepath.Join(filepath.Dir(parent), "share", "applications")
		if strings.ContainsAny(dest, "\r\n%$\"\\`") {
			return "", errors.New("Ошибка пути ярлыка")
		}
		if e = os.MkdirAll(dir, 0755); e != nil {
			return "", e
		}
		entry := "[Desktop Entry]\nType=Application\nName=GoyDPI\nStartupWMClass=goydpi\nCategories=Network;\nExec=\"" + dest + "/GoyDPI.sh\"\nIcon=" + dest + "/icon.png\n"
		if e = atomicWrite(dir, "goydpi.desktop", entry); e != nil {
			return "", e
		}
	}
	if previous != "" {
		return "Обновление установлено. Перезапустите GoyDPI.", nil
	}
	return "Установлено · " + dest, nil
}
