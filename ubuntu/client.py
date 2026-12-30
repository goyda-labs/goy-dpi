#!/usr/bin/python3
"""Small GTK console for the local GoyDPI C ABI. No system proxy changes."""
import ctypes as c
from concurrent.futures import ThreadPoolExecutor, as_completed
import json
import os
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
for offsets in ("3", "4", "5", "6", "8", "16", "32", "1,2", "1,5", "2,5", "1,3,5", "1,2,5,10"):
    PLANS["split:" + offsets] = "Split · " + offsets.replace(",", ", ")
PLAN_KEYS = list(PLANS.keys())
PLAN_LABELS = list(PLANS.values())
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

        self._get = bind("v1_check_sites_get", c.c_size_t, (c.c_void_p, c.c_size_t))
        self._set = bind("v1_check_sites_set", args=(c.c_char_p, c.c_size_t))
        self._reset = bind("v1_check_sites_reset")

        self._coverage = bind("v1_preview_coverage", c.c_size_t,
                              (c.c_char_p, c.c_size_t, c.c_void_p, c.c_size_t))

    def coverage(self, command):
        data = command.strip(" \t\r\n").encode()
        if len(data) > 16384:
            raise ValueError("Команда превышает 16 КиБ.")
        if not data or b"\n" in data or b"\r" in data:
            raise ValueError("Введите одну непустую строку.")
        size = self._coverage(data, len(data), None, 0)
        if not size:
            raise ValueError("Не удалось разобрать команду. Проверьте формат блоков и фильтры TCP.")
        if size > 1024 * 1024:
            raise RuntimeError("Отчёт ядра слишком большой.")
        out = c.create_string_buffer(size)
        if self._coverage(data, len(data), out, size) != size:
            raise RuntimeError("Не удалось прочитать отчёт ядра.")
        report = json.loads(out.raw)
        if report.get("schema") != 1 or report.get("scope") != "tcp_coverage":
            raise RuntimeError("Неизвестный формат отчёта ядра.")
        return report

    def services(self):
        buf = c.create_string_buffer(16384)
        size = self._get(buf, len(buf))
        if not 0 < size <= len(buf):
            raise RuntimeError("Не удалось получить список")
        return buf.raw[:size].decode()

    def set_services(self, text):
        data = text.encode()
        if self._set(data, len(data)):
            raise ValueError("Нужны 1–32 уникальные строки: название и HTTPS-адрес. Проверьте повторы и формат.")

    def reset_services(self):
        if self._reset():
            raise RuntimeError("Ошибка сброса списка")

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


DEMO_COMMAND = ("--filter-tcp=10-20 --lua-desync=multisplit:pos=1 "
                "--new --filter-tcp=15-25 --lua-desync=multisplit:pos=2")


def describe_block(item):
    names = {"clear": "Без перекрытий", "partial": "Частично перекрыт",
             "unreachable": "Полностью перекрыт", "empty": "Фильтр исключает все порты"}
    title = f"Блок {item['block']} · {names[item['status']]}"
    details = f"Портов выбрано: {item['selected']}"
    if item["blocked_by"]:
        earlier = ", ".join(map(str, item["blocked_by"]))
        details += (f"\nПриоритет у блоков: {earlier}\n"
                    f"Тот же план: {item['same_plan']} · Другой план: {item['different_plan']}")
    return title, details


def self_test(core):
    report = core.coverage(DEMO_COMMAND)
    assert report["unmatched"] == 65519
    assert report["blocks"][1]["different_plan"] == 6
    assert core.status() == 0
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


def https_check(url, port):
    proxy = f"socks5h://127.0.0.1:{port}" if port else ""
    args = ["curl", "-q", "--globoff", "--proto", "=https", "--silent", "--show-error", "--proxy", proxy, "--noproxy", "",
            "--connect-timeout", "5", "--max-time", "8", "--http1.1",
            "--output", "/dev/null", "--write-out", "%{http_code} %{time_starttransfer}", url]
    try:
        proc = subprocess.run(args, capture_output=True, text=True, timeout=10)
        if proc.returncode:
            error = {6: "DNS", 7: "Нет связи", 28: "Таймаут", 35: "TLS",
                     52: "Пустой ответ", 56: "Обрыв", 60: "Сертификат",
                     97: "SOCKS5"}.get(proc.returncode, f"curl {proc.returncode}")
            if proc.returncode == 97 and "(4)" in proc.stderr:
                error = "DNS / сеть"
            return error, False, proc.returncode in (28, 35, 52, 56)
        code, elapsed = proc.stdout.split()
        ms = round(float(elapsed.replace(",", ".")) * 1000)
        return f"{code} · {ms} мс", code.startswith("2"), False
    except subprocess.TimeoutExpired:
        return "Таймаут", False, True
    except (OSError, ValueError):
        return "Ошибка curl", False, False


def compare_site(url, port, auto, direct, cancelled, request=https_check):
    if cancelled.is_set():
        return None
    baseline = request(url, 0)[0] if direct else "—"
    for attempt in range(1, 5 if auto else 2):
        if cancelled.is_set():
            return None
        result, ok, retry = request(url, port)
        if not retry:
            break
    return baseline, result, attempt, ok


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
    gi.require_version("Gtk", "4.0")
    gi.require_version("Gdk", "4.0")
    from gi.repository import Gdk, GLib, Gtk

    loop = GLib.MainLoop()
    display = Gdk.Display.get_default()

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
    Gtk.StyleContext.add_provider_for_display(display, css, 600)

    win = Gtk.Window(title="GoyDPI · Rust")
    win.set_default_size(605, -1)
    try:
        win.set_icon_from_file(str(HERE / "icon.png"))
    except Exception:
        pass

    def box(vertical=False, spacing=10):
        return Gtk.Box(orientation=Gtk.Orientation.VERTICAL if vertical else Gtk.Orientation.HORIZONTAL,
                       spacing=spacing)

    def label(text, name="muted"):
        widget = Gtk.Label(label=text, xalign=0)
        widget.set_name(name)
        return widget

    def add(parent, widget, grow=False):
        parent.append(widget)
        if grow:
            if parent.get_orientation() == Gtk.Orientation.VERTICAL:
                widget.set_vexpand(True)
            else:
                widget.set_hexpand(True)
        return widget

    def button(parent, text, callback, grow=False):
        b = add(parent, Gtk.Button(label=text), grow)
        b.connect("clicked", callback)
        return b

    page = box(True, 16)
    page.set_margin_top(22)
    page.set_margin_bottom(22)
    page.set_margin_start(22)
    page.set_margin_end(22)
    win.set_child(page)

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
    # Gtk.DropDown — современная замена Gtk.ComboBoxText
    mode_model = Gtk.StringList.new(PLAN_LABELS)
    mode = add(modes, Gtk.DropDown(model=mode_model))
    mode.set_selected(PLAN_KEYS.index("auto"))

    ports = add(fields, box(True, 5))
    add(ports, label("Порт · 0 = авто"))
    port = add(ports, Gtk.SpinButton.new_with_range(0, 65535, 1))
    port.set_value(10808)
    port.set_numeric(True)

    actions = add(page, box())
    actions.set_homogeneous(True)

    note = add(page, label("Нажмите «Запустить», затем откройте тестовый Firefox."))
    note.set_wrap(True)
    note.set_max_width_chars(55)
    note.set_lines(3)
    note.set_size_request(-1, 48)

    cancel = threading.Event()
    add(page, label("Auto запоминает результат TLS на 15 минут. Смена — со следующего подключения.")).set_wrap(True)
    compare = add(page, Gtk.CheckButton(label="Сравнить с прямыми запросами без SOCKS5"))
    compare.set_tooltip_text("Прямые запросы видны вашей сети. Используется обычный маршрут ОС.")
    path = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "goydpi-test/sites.txt"
    if not testing and path.exists():
        try:
            core.set_services(path.read_text(encoding="utf-8"))
        except (ValueError, OSError):
            note.set_text("Список не загружен. Проверьте адреса перед запуском.")
    grid = add(page, Gtk.ScrolledWindow())
    grid.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
    grid.set_size_request(-1, 202)
    rows = {}
    sites = {}

    def redraw():
        sites.clear()
        sites.update(line.rsplit(" ", 1) for line in core.services().splitlines())
        rows.clear()
        table = Gtk.Grid(column_spacing=12, row_spacing=5)
        grid.set_child(table)
        for y, site in enumerate(["Сервис", *sites]):
            row = []
            for x, title in enumerate([site, "Напрямую", "Через ядро", "Попытка"]):
                cell = label(title if not y or not x else "—", "muted" if not y else "cell")
                cell.set_hexpand(x < 3)
                if y:
                    cell.set_tooltip_text(sites[site])
                    if not x:
                        cell.set_ellipsize(3)
                        cell.set_max_width_chars(21)
                table.attach(cell, x, y, 1, 1)
                row.append(cell)
            if y:
                rows[site] = row[1:]
        grid.set_visible(False)
        editor.set_label(f"Сервисы ({len(sites)})")
        test.set_tooltip_text("HTTPS: " + ", ".join(sites))

    def edit_sites(_):
        dialog = Gtk.Window(title="Сервисы для проверки", transient_for=win, modal=True)
        dialog.set_default_size(565, 420)
        content = box(True)
        for edge in ("top", "bottom", "start", "end"):
            getattr(content, "set_margin_" + edge)(16)
        dialog.set_child(content)
        add(content, label("Одна строка на сервис · до 32 адресов"))
        add(content, label("Пример    YouTube https://www.youtube.com/"))
        scroll = add(content, Gtk.ScrolledWindow(), True)
        view = Gtk.TextView(monospace=True)
        scroll.set_child(view)
        buf = view.get_buffer()
        buf.set_text(core.services())
        warning = add(content, label("", "error"))
        warning.set_wrap(True)
        buttons = add(content, box())

        def save(reset):
            previous = core.services()
            try:
                if reset:
                    core.reset_services()
                    if not testing:
                        path.unlink(missing_ok=True)
                else:
                    core.set_services(buf.get_text(*buf.get_bounds(), True))
                    if not testing:
                        path.parent.mkdir(parents=True, exist_ok=True)
                        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8",
                                                         dir=path.parent, delete=False) as tmp:
                            tmp.write(core.services())
                        os.replace(tmp.name, path)
            except (ValueError, RuntimeError, OSError) as exc:
                core.set_services(previous)
                warning.set_text(str(exc))
                return
            redraw()
            dialog.destroy()
            info("Восстановлен список ядра." if reset else "Список сохранён.")

        button(buttons, "По умолчанию", lambda _: save(True))
        button(buttons, "Отмена", lambda _: dialog.destroy())
        button(buttons, "Сохранить", lambda _: save(False), True)
        dialog.present()

    def inspect_strategy(_):
        dialog = Gtk.Window(title="Разбор стратегии", transient_for=win, modal=True)
        dialog.set_default_size(700, 510)
        content = box(True, 12)
        for edge in ("top", "bottom", "start", "end"):
            getattr(content, "set_margin_" + edge)(18)
        dialog.set_child(content)
        add(content, label("TCP · zapret / zapret2 · числовой multisplit", "metric"))
        hint = add(content, label("Вставьте одну команду до 16 КиБ. Разбор выполняется локально. "
                                  "Команда не запускается и не меняет настройки прокси."))
        hint.set_wrap(True)
        scroll = add(content, Gtk.ScrolledWindow())
        scroll.set_min_content_height(100)
        view = Gtk.TextView(monospace=True, wrap_mode=Gtk.WrapMode.CHAR)
        scroll.set_child(view)
        buf = view.get_buffer()
        actions = add(content, box())
        summary = add(content, label(""))
        summary.set_wrap(True)
        results = add(content, Gtk.ScrolledWindow(), True)
        results.set_min_content_height(150)
        rows = box(True, 8)
        results.set_child(rows)

        def clear(*_):
            while rows.get_first_child() is not None:
                rows.remove(rows.get_first_child())
            summary.set_text("")
            analyze.set_sensitive(buf.get_char_count() > 0)

        def inspect(*_):
            clear()
            try:
                report = core.coverage(buf.get_text(*buf.get_bounds(), True))
            except (ValueError, RuntimeError) as exc:
                summary.set_name("error")
                summary.set_text(str(exc))
                return
            summary.set_name("metric")
            summary.set_text(f"Блоков: {len(report['blocks'])}   ·   Портов без правила: {report['unmatched']}")
            for item in report["blocks"]:
                card = add(rows, box(True, 4))
                card.set_name("card")
                title, details = describe_block(item)
                add(card, label(title, "live" if item["status"] == "clear" else "heading"))
                text = add(card, label(details))
                text.set_wrap(True)
                text.set_selectable(True)

        button(actions, "Пример", lambda _: buf.set_text(DEMO_COMMAND))
        button(actions, "Очистить", lambda _: buf.set_text(""))
        analyze = button(actions, "Разобрать", inspect, True)
        analyze.add_css_class("suggested-action")
        buf.connect("changed", clear)
        clear()
        dialog.present()
        if testing:
            buf.set_text(DEMO_COMMAND)
            analyze.emit("clicked")
            assert rows.get_first_child().get_next_sibling() is not None
            buf.set_text("invalid")
            assert not summary.get_text() and rows.get_first_child() is None
            analyze.emit("clicked")
            assert summary.get_name() == "error" and summary.get_text()
            dialog.destroy()
            passed.append("coverage")

    tools = add(page, box())
    editor = button(tools, "Сервисы", edit_sites, True)
    diagnostics = button(tools, "Разбор стратегии", inspect_strategy, True)

    running = busy = closing = browser = checking = False
    last_plan = "auto"
    generation = 0

    def current_plan():
        return PLAN_KEYS[mode.get_selected()]

    def select_plan(key):
        mode.set_selected(PLAN_KEYS.index(key))

    def info(message, bad=False):
        note.set_name("error" if bad else "muted")
        note.set_text(message)

    def update():
        status.set_text("●  Остановка…" if busy else "●  Работает" if running else "●  Остановлен")
        status.set_name("live" if running and not busy else "muted")
        toggle.set_label("Остановить" if running else "Запустить")
        toggle.set_sensitive(not busy)
        port.set_sensitive(not running and not busy)
        mode.set_sensitive(not busy and not checking)
        editor.set_sensitive(not checking and not busy)
        compare.set_sensitive(not checking and not busy)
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
            loop.quit()
            return False
        update()
        if rc:
            info(f"Ошибка остановки: {rc}", True)
        return False

    def stop():
        nonlocal busy, generation
        cancel.set()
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
            grid.set_visible(False)
            last_plan = current_plan()
            core.apply(last_plan, port.get_value_as_int())
            running = True
            update()
            refresh()
            info("Откройте Firefox кнопкой «Firefox» или укажите этот SOCKS5 в приложении.")
        except (RuntimeError, ValueError) as error:
            info(str(error), True)

    def change(*_):
        nonlocal last_plan
        plan = current_plan()
        if not running or busy or plan == last_plan:
            return
        try:
            core.apply(plan, core.port(), True)
            last_plan = plan
            grid.set_visible(False)
            info("Стратегия изменена для новых соединений.")
        except RuntimeError as error:
            select_plan(last_plan)
            info(str(error), True)

    def refresh():
        if running and not busy:
            if core.status() != 1:
                stop()
                info("Ядро неожиданно остановилось.", True)
            else:
                s = core.stats()
                if s:
                    for widget, text in zip(values, [str(s.active), amount(s.tcp_down + s.udp_down),
                                                     amount(s.tcp_up + s.udp_up)]):
                        widget.set_text(text)
        return True

    def run_task(is_browser):
        nonlocal browser, checking, cancel
        current = generation
        number = core.port()
        direct = compare.get_active()
        auto = last_plan == "auto"
        if is_browser:
            browser = True
            info("Откройте сайт в отдельном окне Firefox.")
        else:
            checking = True
            cancel = threading.Event()
            grid.set_visible(True)
            for left, right, count in rows.values():
                left.set_text("…" if direct else "—")
                right.set_name("cell")
                right.set_text("…")
                count.set_text("—")
            info("Проверяю HTTPS через SOCKS5. Время указано до первого байта.")
        token = cancel
        update()

        def show(site, result):
            if current == generation and result:
                baseline, value, attempts, ok = result
                left, right, count = rows[site]
                left.set_text(baseline)
                right.set_text(value)
                right.set_name("live" if ok else "error")
                count.set_text(str(attempts))
            return False

        def done(message, bad=False):
            nonlocal checking, browser
            if is_browser:
                browser = False
            else:
                checking = False
            if current == generation:
                info(message, bad)
            update()
            return False

        def worker():
            try:
                if is_browser:
                    firefox(number)
                    GLib.idle_add(done, "Тестовый Firefox закрыт.")
                    return
                probe(number)
                if testing:
                    def mock(url, port):
                        return "200 · 1 мс", True, False
                    request = mock
                else:
                    request = https_check
                passed = 0
                with ThreadPoolExecutor(max_workers=4) as pool:
                    jobs = {pool.submit(compare_site, url, number, auto, direct, token, request): site
                            for site, url in sites.items()}
                    for job in as_completed(jobs):
                        if token.is_set():
                            for pending in jobs:
                                pending.cancel()
                            return
                        result = job.result()
                        if result:
                            passed += int(result[3])
                            GLib.idle_add(show, jobs[job], result)
                GLib.idle_add(done, f"HTTP 2xx через ядро: {passed}/{len(sites)}. Проверяются веб-адреса, без воспроизведения видео.")
            except Exception as error:
                GLib.idle_add(done, str(error), True)
            finally:
                if not is_browser and token.is_set():
                    GLib.idle_add(done, "Проверка отменена.")

        threading.Thread(target=worker, daemon=not is_browser).start()

    def clipboard(_):
        display.get_clipboard().set("socks5h://" + endpoint.get_text())
        info("Адрес SOCKS5 скопирован.")

    def close(*_):
        nonlocal closing
        if browser:
            info("Сначала закройте тестовое окно Firefox.", True)
            return True
        closing = True
        if not busy:
            if running:
                stop()
            else:
                loop.quit()
        return True

    copy = button(header, "Копировать", clipboard)
    toggle = button(actions, "Запустить", switch, True)
    toggle.add_css_class("suggested-action")
    test = button(actions, "Проверить", lambda _: run_task(False), True)
    redraw()
    launch = button(actions, "Firefox ↗", lambda _: run_task(True), True)
    launch.set_tooltip_text("Открыть отдельный профиль Firefox через SOCKS5")

    port.connect("value-changed", lambda _: update())
    mode.connect("notify::selected", change)
    win.connect("close-request", close)

    update()
    win.present()
    GLib.timeout_add(700, refresh)

    passed = []
    if testing:
        def exercise():
            diagnostics.emit("clicked")
            core.set_services("Тест https://example.org/")
            redraw()
            assert len(sites) == 1
            core.reset_services()
            redraw()
            port.set_value(0)
            toggle.emit("clicked")
            select_plan("direct")
            test.emit("clicked")
            GLib.timeout_add(250, verify)
            return False

        def verify():
            if checking:
                return True
            if running and last_plan == "direct" and f"{len(sites)}/{len(sites)}" in note.get_text():
                passed.append(True)
            else:
                print("GUI failure:", running, last_plan, note.get_text(), flush=True)
            close()
            return False

        GLib.idle_add(exercise)

    loop.run()

    if testing:
        if passed != ["coverage", True] or core.status() != 0:
            raise RuntimeError("GUI smoke test failed")
        print("PASS GTK start, reload, SOCKS5 test and shutdown")


if __name__ == "__main__":
    instance = Core()
    if "--self-test" in sys.argv:
        self_test(instance)
    else:
        window(instance, "--test-ui" in sys.argv)
