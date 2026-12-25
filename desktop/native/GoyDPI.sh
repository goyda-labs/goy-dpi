#!/usr/bin/python3
import sys
import pathlib
import subprocess
import gi
gi.require_version("Gtk", "3.0")
gi.require_version("WebKit2", "4.1")
from gi.repository import GLib, Gio
GLib.set_prgname("goydpi")
GLib.set_application_name("GoyDPI")
from gi.repository import Gtk, WebKit2
from fcntl import flock, LOCK_EX, LOCK_NB

# Register before spawning the core, including for tray launches.
app = Gio.Application(application_id="org.goyda.GoyDPI")
app.register(None)
if app.get_is_remote():
    app.activate()
    app.get_dbus_connection().flush_sync(None)
    sys.exit(0)
lock = (pathlib.Path(GLib.get_user_runtime_dir()) / "goydpi.lock").open("a")
try:
    flock(lock, LOCK_EX | LOCK_NB)
except BlockingIOError:
    sys.exit(0)
Gtk.Window.set_default_icon_name("goydpi")

with subprocess.Popen([str(pathlib.Path(__file__).resolve().with_name("goydpi")), "-watch"],
                      stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as core:
    address = core.stdout.readline().strip()
    if not address.startswith("http://127.0.0.1:"):
        raise RuntimeError("Ошибка запуска GoyDPI")
    window = Gtk.Window(title="GoyDPI")
    window.set_default_size(420, 690)
    window.set_resizable(False)
    window.set_wmclass("goydpi", "goydpi")
    app.connect("activate", lambda *_: window.present())
    icon = str(pathlib.Path(__file__).resolve().with_name("icon.png"))
    window.set_icon_from_file(icon)
    tray = Gtk.StatusIcon.new_from_file(icon)
    tray.set_tooltip_text("GoyDPI")
    tray.connect("activate", lambda *_: window.present())
    menu = Gtk.Menu()
    def compact(item):
        web.set_size_request(420, 238 if item.get_active() else 690)
        window.present()
    for title, action in [("Открыть",lambda _:window.present()),("Поверх всех окон",lambda x:window.set_keep_above(x.get_active())),("Компактный режим",compact),("Скрыть",lambda _:window.hide()),("Завершить",lambda _:window.destroy())]:
        check = title in ("Поверх всех окон","Компактный режим")
        item = (Gtk.CheckMenuItem if check else Gtk.MenuItem)(label=title)
        item.connect("toggled" if check else "activate",action)
        menu.append(item)
    menu.show_all()
    tray.connect("popup-menu",lambda _,button,t:menu.popup(None,None,Gtk.StatusIcon.position_menu,tray,button,t))
    web = WebKit2.WebView.new_with_context(WebKit2.WebContext.new_ephemeral())
    def mode(manager, result):
        from urllib.parse import urlsplit
        if urlsplit(web.get_uri()).netloc != urlsplit(address).netloc:
            return
        name = result.get_js_value().to_string()
        if name in ("pin", "compact"):
            menu.get_children()[1 if name == "pin" else 2].activate()
    manager = web.get_user_content_manager()
    manager.connect("script-message-received::windowMode", mode)
    manager.register_script_message_handler("windowMode")
    web.set_size_request(420, 690)
    window.add(web)
    window.connect("destroy", Gtk.main_quit)
    web.load_uri(address)
    window.show_all()
    if "--tray" in sys.argv:
        from gi.repository import GLib
        def start_hidden():
            if tray.is_embedded():
                window.hide()
            return False
        GLib.timeout_add(800, start_hidden)
    Gtk.main()
