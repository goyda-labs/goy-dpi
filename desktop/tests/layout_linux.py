"""Run tests/layout.js in GTK with the packaged icon and a temporary profile."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile

import gi

gi.require_version("Gtk", "3.0")
gi.require_version("WebKit2", "4.1")
from gi.repository import Gtk, WebKit2, GLib

binary = Path(sys.argv[1]).resolve()
script = Path(__file__).with_name("layout.js").read_text()
with tempfile.TemporaryDirectory() as home, subprocess.Popen(
    [str(binary), "-watch"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
    env={**os.environ, "HOME": home, "XDG_CONFIG_HOME": home}, text=True,
) as core:
    window = Gtk.Window()
    window.set_icon_from_file(str(binary.with_name("icon.png")))
    window.set_default_size(420, 690)
    print(type(window.get_display()).__name__, flush=True)
    view = WebKit2.WebView.new_with_context(WebKit2.WebContext.new_ephemeral())
    window.add(view)
    view.load_uri(core.stdout.readline().strip())
    window.show_all()

    def start():
        view.evaluate_javascript(script, -1, None, None, None, None, None)
        return False

    def complete(*_):
        if view.get_title() not in (None, "", "GoyDPI"):
            Gtk.main_quit()

    view.connect("notify::title", complete)
    GLib.timeout_add(3000, start)
    GLib.timeout_add(30000, Gtk.main_quit)
    Gtk.main()
    core.stdin.close()
    core.wait(timeout=10)
    if view.get_title() != "layout passed":
        raise SystemExit("Layout test failed: " + str(view.get_title()))
    print(view.get_title())
