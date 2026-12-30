#!/usr/bin/python3
"""Small GTK console for the local GoyDPI C ABI. No system proxy changes."""
import ctypes as c
import json
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import threading

HERE = Path(__file__).resolve().parent
PLANS = {
    "auto": "Автовыбор",
    "direct": "Прямое соединение",
    "split:1": "Split · 1 байт",
    "split:2": "Split · 2 байта",
    "split:3,7": "Split · 3 и 7 байт",
    "split:tls": "Split · TLS",
    "split:sni": "Split · SNI",
    "split:mid-sni": "Split · середина SNI",
}
ERRORS = {4: "Профиль отклонён", 5: "Режим недоступен на этой ОС",
          6: "Сервер уже запущен", 7: "Порт занят. Выберите другой или укажите 0.",
          8: "План не поддерживается", 9: "Ошибка ввода-вывода",
          10: "Сервер выключен", 13: "Для смены порта остановите сервер"}


class Stats(c.Structure):
    _fields_ = [(name, c.c_uint64) for name in
                "total active rejected tcp_up tcp_down udp_up udp_down".split()]


class Core:
    def __init__(self):
        dll = c.CDLL(str(HERE / "libgoydpi_ffi.so"))
        def bind(name, result=c.c_int32, args=()):
            fn = getattr(dll, "goydpi_" + name)
            fn.argtypes, fn.restype = args, result
            return fn
        if bind("abi_version", c.c_uint32)() != 1:
            raise RuntimeError("Требуется GoyDPI ABI v1")
        self.version = bind("v1_version", c.c_char_p)().decode()
        self.status = bind("v1_status")
        self.port = bind("v1_port", c.c_uint16)
        self.start = bind("v1_start", args=(c.c_char_p, c.c_size_t))
        self.reload = bind("v1_reload", args=(c.c_char_p, c.c_size_t))
        self.stop = bind("v1_stop")
        self.read = bind("v1_stats", args=(c.POINTER(Stats),))

    def apply(self, plan, port, reload=False):
        if plan not in PLANS or not 0 <= port <= 65535:
            raise ValueError("Проверьте режим и порт")
        data = f"version=1\nport={port}\nplan={plan}\nmax_sessions=128\n".encode()
        code = (self.reload if reload else self.start)(data, len(data))
        if code:
            raise RuntimeError(ERRORS.get(code, f"Ошибка ядра {code}"))

    def stats(self):
        value = Stats()
        return value if self.read(c.byref(value)) == 0 else None


def probe(port):
    """Send application bytes through SOCKS to a disposable loopback peer."""
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        listener.settimeout(4)
        with socket.create_connection(("127.0.0.1", port), timeout=4) as client:
            with client.makefile("rb") as reader:
                client.sendall(bytes([5, 1, 0]))
                if reader.read(2) != bytes([5, 0]):
                    raise RuntimeError("Ошибка согласования SOCKS5")
                client.sendall(bytes([5, 1, 0, 1, 127, 0, 0, 1]) +
                               listener.getsockname()[1].to_bytes(2, "big"))
                if reader.read(10)[:4] != bytes([5, 0, 0, 1]):
                    raise RuntimeError("SOCKS5 отклонил запрос")
                with listener.accept()[0] as peer:
                    peer.settimeout(4)
                    client.sendall(b"PING")
                    with peer.makefile("rb") as stream:
                        if stream.read(4) != b"PING":
                            raise RuntimeError("Ошибка отправки")
                    peer.sendall(b"PONG")
                    if reader.read(4) != b"PONG":
                        raise RuntimeError("Ошибка ответа")


def self_test(core):
    with socket.socket() as busy:
        busy.bind(("127.0.0.1", 0))
        busy.listen()
        try:
            core.apply("auto", busy.getsockname()[1])
        except RuntimeError as error:
            if str(error) != ERRORS[7]:
                raise
        else:
            raise RuntimeError("Busy port accepted")
    core.apply("auto", 0)
    try:
        port = core.port()
        for plan in PLANS:
            core.apply(plan, port, True)
            probe(port)
        stats = core.stats()
        if not stats or stats.tcp_up != 4 * len(PLANS) or stats.tcp_down != stats.tcp_up:
            raise RuntimeError("Traffic counters differ")
    finally:
        core.stop()
    core.apply("direct", port)
    core.stop()
    print(f"PASS GoyDPI {core.version}: {len(PLANS)} plans, SOCKS5, traffic, restart")


def firefox(port):
    binary = shutil.which("firefox")
    if not binary:
        raise RuntimeError("Firefox не установлен")
    # Snap cannot read arbitrary files under /tmp.
    parent = Path.home() / "snap/firefox/common"
    if Path("/snap/firefox/current").exists():
        parent.mkdir(parents=True, exist_ok=True)
    elif not parent.is_dir():
        parent = Path.home()
    with tempfile.TemporaryDirectory(prefix="GoyDPI-test-", dir=parent) as profile:
        prefs = {"network.proxy.type": 1, "network.proxy.socks": "127.0.0.1",
                 "network.proxy.socks_port": port, "network.proxy.socks_version": 5,
                 "network.proxy.socks_remote_dns": True, "network.http.http3.enable": False,
                 "network.trr.mode": 5, "browser.shell.checkDefaultBrowser": False,
                 "browser.startup.firstrunSkipsHomepage": True}
        (Path(profile) / "user.js").write_text("".join(
            f'user_pref("{k}", {json.dumps(v)});\n' for k, v in prefs.items()))
        subprocess.run([binary, "--no-remote", "--profile", profile,
                        "--private-window", "about:blank"], check=True)


def amount(n):
    for unit in ("Б", "КиБ", "МиБ", "ГиБ"):
        if n < 1024 or unit == "ГиБ":
            return f"{n:.0f} {unit}" if unit == "Б" else f"{n:.1f} {unit}"
        n /= 1024


def window(core, testing=False):
    import gi
    gi.require_version("Gtk", "3.0")
    from gi.repository import Gdk, GLib, Gtk
    css = Gtk.CssProvider()
    css.load_from_data(b"""
        #title {font-size:23px; font-weight:bold;}
        #endpoint {font: bold 19px monospace;}
        #metric {font-size:18px; font-weight:bold;}
        #muted {opacity:0.73;}
        #live {color:#16875f; font-weight:bold;}
        #error {color:#d74a40;}
        #card {background:alpha(@theme_fg_color,0.045); border-radius:12px; padding:16px;}
        button {padding:8px 13px; border-radius:8px;}
    """)
    Gtk.StyleContext.add_provider_for_screen(Gdk.Screen.get_default(), css, 600)
    win = Gtk.Window(title="GoyDPI · Rust")
    win.set_default_size(520, -1)
    win.set_position(Gtk.WindowPosition.CENTER)
    win.set_icon_from_file(str(HERE / "icon.png"))
    def box(vertical=False, spacing=10):
        return Gtk.Box(orientation=Gtk.Orientation.VERTICAL if vertical else Gtk.Orientation.HORIZONTAL,
                       spacing=spacing)
    def label(text, name="muted"):
        widget = Gtk.Label(label=text, xalign=0)
        widget.set_name(name)
        return widget
    def add(parent, widget, grow=False):
        parent.pack_start(widget, grow, True, 0)
        return widget
    def button(parent, text, callback, grow=False):
        b = add(parent, Gtk.Button(label=text), grow)
        b.connect("clicked", callback)
        return b

    page = box(True, 16)
    page.set_border_width(22)
    win.add(page)
    top = add(page, box())
    brand = add(top, box(True, 2), True)
    add(brand, label("GoyDPI", "title"))
    add(brand, label("Rust Core  " + core.version))
    status = add(top, label("●  Остановлен"))
    card = add(page, box(True, 12))
    card.set_name("card")
    header = add(card, box())
    addr = add(header, box(True, 4), True)
    add(addr, label("Локальный SOCKS5"))
    endpoint = add(addr, label("127.0.0.1:10808", "endpoint"))
    metrics = add(card, box())
    metrics.set_homogeneous(True)
    values = []
    for name in ("Соединения", "↓  Получено", "↑  Отправлено"):
        cell = add(metrics, box(True, 4), True)
        add(cell, label(name))
        values.append(add(cell, label("—", "metric")))
    fields = add(page, box())
    modes = add(fields, box(True, 5), True)
    add(modes, label("Стратегия"))
    mode = add(modes, Gtk.ComboBoxText())
    for key, title in PLANS.items():
        mode.append(key, title)
    mode.set_active_id("auto")
    ports = add(fields, box(True, 5))
    add(ports, label("Порт · 0 = авто"))
    port = add(ports, Gtk.SpinButton.new_with_range(0, 65535, 1))
    port.set_value(10808)
    port.set_numeric(True)
    actions = add(page, box())
    actions.set_homogeneous(True)
    note = add(page, label("Нажмите «Запустить», затем откройте тестовый Firefox."))
    note.set_line_wrap(True)
    note.set_max_width_chars(55)
    note.set_lines(3)
    note.set_size_request(-1, 48)
    running = busy = closing = browser = checking = False
    last_plan = "auto"
    generation = 0

    def info(message, bad=False):
        note.set_name("error" if bad else "muted")
        note.set_text(message)

    def update():
        status.set_text("●  Остановка…" if busy else "●  Работает" if running else "●  Остановлен")
        status.set_name("live" if running and not busy else "muted")
        toggle.set_label("Остановить" if running else "Запустить")
        toggle.set_sensitive(not busy)
        port.set_sensitive(not running and not busy)
        mode.set_sensitive(not busy)
        copy.set_sensitive(running and not busy)
        test.set_sensitive(running and not busy and not checking)
        launch.set_sensitive(running and not busy and not browser)
        if not busy:
            number = core.port() if running else port.get_value_as_int()
            endpoint.set_text("127.0.0.1:" + (str(number) if number else "авто"))

    def finish_stop(rc):
        nonlocal running, busy
        running = busy = False
        if closing:
            Gtk.main_quit()
            return False
        update()
        if rc:
            info(f"Ошибка остановки: {rc}", True)
        return False

    def stop():
        nonlocal busy, generation
        generation += 1
        busy = True
        update()
        info("Прокси остановлен. Системные настройки не менялись.")
        threading.Thread(target=lambda: GLib.idle_add(finish_stop, core.stop()), daemon=True).start()

    def switch(_):
        nonlocal running, last_plan
        if running:
            stop()
            return
        try:
            port.update()
            last_plan = mode.get_active_id()
            core.apply(last_plan, port.get_value_as_int())
            running = True
            update()
            refresh()
            info("Откройте Firefox кнопкой «Firefox» или укажите этот SOCKS5 в приложении.")
        except (RuntimeError, ValueError) as error:
            info(str(error), True)

    def change(_):
        nonlocal last_plan
        if not running or busy or mode.get_active_id() == last_plan:
            return
        try:
            core.apply(mode.get_active_id(), core.port(), True)
            last_plan = mode.get_active_id()
            info("Стратегия изменена для новых соединений.")
        except RuntimeError as error:
            mode.set_active_id(last_plan)
            info(str(error), True)

    def refresh():
        if running and not busy:
            if core.status() != 1:
                stop()
                info("Ядро неожиданно остановилось.", True)
            else:
                s = core.stats()
                if s:
                    for widget, text in zip(values, [str(s.active), amount(s.tcp_down+s.udp_down),
                                                     amount(s.tcp_up+s.udp_up)]):
                        widget.set_text(text)
        return True

    def run_task(is_browser):
        nonlocal browser, checking
        current = generation
        number = core.port()
        if is_browser:
            browser = True
            info("Откройте сайт в отдельном окне Firefox. Закройте его перед сменой порта.")
        else:
            checking = True
            info("Проверяю локальную передачу через SOCKS5…")
        update()
        def done(error):
            nonlocal checking, browser
            if is_browser:
                browser = False
            else:
                checking = False
            if current == generation:
                info(error or ("Тестовый Firefox закрыт." if is_browser else
                               "SOCKS5 передал данные в обе стороны. Проверка локальная."), bool(error))
            update()
            return False
        def worker():
            try:
                (firefox if is_browser else probe)(number)
                GLib.idle_add(done, None)
            except Exception as error:
                GLib.idle_add(done, str(error))
        threading.Thread(target=worker, daemon=not is_browser).start()

    def clipboard(_):
        clip = Gtk.Clipboard.get(Gdk.SELECTION_CLIPBOARD)
        clip.set_text("socks5h://" + endpoint.get_text(), -1)
        clip.store()
        info("Адрес SOCKS5 скопирован.")

    def close(*_):
        nonlocal closing
        if browser:
            info("Сначала закройте тестовое окно Firefox, чтобы удалить его временный профиль.", True)
            return True
        closing = True
        if not busy:
            if running:
                stop()
            else:
                Gtk.main_quit()
        return True

    copy = button(header, "Копировать", clipboard)
    toggle = button(actions, "Запустить", switch, True)
    toggle.get_style_context().add_class("suggested-action")
    test = button(actions, "Проверить", lambda _: run_task(False), True)
    launch = button(actions, "Firefox ↗", lambda _: run_task(True), True)
    launch.set_tooltip_text("Открыть отдельный профиль Firefox через SOCKS5")
    port.connect("value-changed", lambda _: update())
    mode.connect("changed", change)
    win.connect("delete-event", close)
    update()
    win.show_all()
    GLib.timeout_add(700, refresh)
    passed = []
    if testing:
        def exercise():
            port.set_value(0)
            toggle.clicked()
            mode.set_active_id("direct")
            test.clicked()
            return False
        def verify():
            if checking:
                return True
            if running and last_plan == "direct" and "обе стороны" in note.get_text():
                passed.append(True)
            close()
            return False
        GLib.idle_add(exercise)
        GLib.timeout_add(250, verify)
    Gtk.main()
    win.destroy()
    if testing:
        if not passed or core.status() != 0:
            raise RuntimeError("GUI smoke test failed")
        print("PASS GTK start, reload, SOCKS5 test and shutdown")


if __name__ == "__main__":
    instance = Core()
    if "--self-test" in sys.argv:
        self_test(instance)
    else:
        window(instance, "--test-ui" in sys.argv)
