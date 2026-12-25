#!/usr/bin/env bash
# Keep the release and pinned SHA-256 values in sync with GitHub.
set -euo pipefail
version=1.4.2
base="https://github.com/goyda-labs/goy-dpi/releases/download/v$version"
die() { printf 'GoyDPI: %s\n' "$*" >&2; exit 1; }
usage() {
    echo 'bash install-linux.sh [--user | --without-warp]'
    echo 'На совместимых системах доступен APT. В остальных случаях клиент установится в домашний каталог.'
    echo '--user       Установить только для текущего пользователя без sudo.'
    echo '--without-warp  Пропустить установку AmneziaWG через APT.'
}
[[ $# -le 1 ]] || { usage; exit 2; }
mode=${1:-auto}
case "$mode" in
    -h|--help) usage; exit 0 ;;
    auto|--user|--with-warp|--without-warp) ;;
    *) usage; exit 2 ;;
esac
[[ $(uname -s) == Linux ]] || die 'Требуется Linux.'
case $(uname -m) in
    x86_64) arch=amd64; hash=d0420af492ea019bf7406aaa71b22037d65798578b059a9abd5f6028eb13e77c ;;
    aarch64|arm64) arch=arm64; hash=b812f5d788525d841189cdb459809c1a1c8705ac3669a9f55cdb85ec223ea66b ;;
    *) die 'Поддерживаются x86-64 и ARM64.' ;;
esac
ID= VERSION_ID=
if [[ -r /etc/os-release ]]; then . /etc/os-release; fi
if [[ $ID == ubuntu && $VERSION_ID == 26.10 && $arch == amd64 && $mode != --user ]]; then
    asset="GoyDPI-$version-Linux-amd64.zip"
    hash=ed45228317639ef30e4f7d77cfb7c77b07496259ea546b743d7ad6f2f20c127a
    admin=()
    if (( EUID != 0 )); then
        command -v sudo >/dev/null || die 'Нужен sudo. Для локальной установки используйте --user.'
        admin=(sudo)
    fi
    if [[ $mode != --without-warp ]]; then
        mode=--with-warp
        for tool in awg awg-quick amneziawg-go; do
            if command -v "$tool" >/dev/null; then
                echo "Найден $tool. Сохраняем установленную версию AmneziaWG."
                mode=--without-warp
                break
            fi
        done
    fi
else
    [[ $mode != --with-warp ]] || die 'Пакет AmneziaWG несовместим с этой системой.'
    (( EUID != 0 )) || die 'Для локальной установки запустите без sudo.'
    asset="goydpi-linux-$arch.tar.gz"
    dest="$HOME/.local/opt/GoyDPI"
    apps="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
    [[ ! -e $dest && ! -L $dest ]] || die "Уже существует $dest. Для обновления откройте «Ещё»."
    [[ ! -e $apps/goydpi.desktop && ! -L $apps/goydpi.desktop ]] || die 'Ярлык goydpi.desktop уже существует.'
    [[ ! $dest =~ [^[:alnum:]/._\ -] ]] || die 'Путь к домашнему каталогу содержит специальные символы.'
    /usr/bin/python3 -c 'import gi; gi.require_version("Gtk","3.0"); gi.require_version("WebKit2","4.1"); from gi.repository import Gtk, WebKit2' ||
        die 'Установите Python 3, PyGObject, GTK 3 и WebKit2 4.1.'
fi
tmp=$(mktemp -d)
stage=
cleanup() {
    rm -rf -- "$tmp"
    if [[ -n $stage ]]; then rm -rf -- "$stage"; fi
}
trap cleanup EXIT
echo "Загрузка $asset"
if command -v curl >/dev/null; then
    curl -fsSL --retry 2 --proto '=https' --proto-redir '=https' "$base/$asset" -o "$tmp/$asset"
else
    wget --https-only -O "$tmp/$asset" "$base/$asset"
fi
(cd "$tmp"; printf '%s  %s\n' "$hash" "$asset" | sha256sum -c -)
if [[ $asset == *.zip ]]; then
    packages=("goydpi_${version}-1_amd64.deb")
    if [[ $mode == --with-warp ]]; then packages+=("goydpi-awg_1.4.0-1_amd64.deb"); fi
    /usr/bin/python3 - "$tmp/$asset" "${packages[@]}" <<'PY'
import pathlib, sys, zipfile
path = pathlib.Path(sys.argv[1])
with zipfile.ZipFile(path) as archive:
    for name in sys.argv[2:]:
        archive.extract(name, path.parent)
PY
    "${admin[@]}" /bin/sh -ec 'apt-get update; exec apt-get --no-remove install -y "$@"' sh "${packages[@]/#/$tmp/}"
    echo 'Запуск из меню приложений или командой goydpi без sudo.'
else
    mkdir -p -- "$(dirname "$dest")" "$apps"
    stage=$(mktemp -d "$HOME/.local/opt/.goydpi.XXXXXXXX")
    tar_flags=()
    if [[ $(tar --version 2>/dev/null) == *"GNU tar"* ]]; then
        tar_flags+=(--warning=no-unknown-keyword)
    fi
    tar "${tar_flags[@]}" -xzf "$tmp/$asset" -C "$stage" --strip-components=1
    [[ -x $stage/GoyDPI.sh && -x $stage/goydpi ]] || die 'Не удалось распаковать клиент.'
    mv -T -- "$stage" "$dest"
    stage=
    (set -C; cat > "$apps/goydpi.desktop" <<ENTRY
[Desktop Entry]
Type=Application
Name=GoyDPI
StartupWMClass=goydpi
Categories=Network;
Exec="$dest/GoyDPI.sh"
Icon=$dest/icon.png
Terminal=false
ENTRY
    )
    echo "Откройте GoyDPI в меню приложений или запустите $dest/GoyDPI.sh"
    for tool in mono ping xdg-open; do
        command -v "$tool" >/dev/null || echo "Дополнительная зависимость не найдена: $tool"
    done
fi
