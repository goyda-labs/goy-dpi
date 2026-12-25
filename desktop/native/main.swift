import Cocoa
import WebKit

final class Client: NSObject, NSApplicationDelegate, WKUIDelegate, WKScriptMessageHandler {
    var localPort: Int?
    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        let origin = message.frameInfo.securityOrigin
        guard message.frameInfo.isMainFrame, origin.host == "127.0.0.1", origin.port == localPort,
              let name = message.body as? String, let menu = tray?.menu else { return }
        if name == "pin", let item = menu.item(at:1) { pin(item) }
        if name == "compact", let item = menu.item(at:2) { compact(item) }
    }
    func webView(_ webView: WKWebView, runOpenPanelWith parameters: WKOpenPanelParameters,
                 initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping ([URL]?) -> Void) {
        let picker = NSOpenPanel()
        picker.allowsMultipleSelection = parameters.allowsMultipleSelection
        picker.canChooseDirectories = false
        completionHandler(picker.runModal() == .OK ? picker.urls : nil)
    }
    let core = Process()
    let lifetime = Pipe()
    var window: NSWindow!
    var tray: NSStatusItem!
    var expanded: NSSize?
    @objc func showWindow() {
        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps:true)
    }
    @objc func pin(_ item:NSMenuItem) {
        window.level = window.level == .floating ? .normal : .floating
        item.state = window.level == .floating ? .on : .off
    }
    @objc func compact(_ item:NSMenuItem) {
        if let size = expanded {
            window.setContentSize(size)
            expanded = nil
        } else {
            expanded = window.contentView?.bounds.size
            window.setContentSize(NSSize(width:420,height:238))
        }
        item.state = expanded == nil ? .off : .on
        showWindow()
    }
    @objc func hideWindow() { window.orderOut(nil) }
    func setupTray() {
        tray = NSStatusBar.system.statusItem(withLength:NSStatusItem.squareLength)
        let icon=NSImage(contentsOf:Bundle.main.resourceURL!.appendingPathComponent("icon.png"))
        NSApp.applicationIconImage = icon
        icon?.size = NSSize(width:18,height:18)
        tray.button?.image = icon
        tray.button?.toolTip = "GoyDPI"
        let menu=NSMenu()
        for (label,action) in [("Открыть GoyDPI",#selector(showWindow)),("Поверх всех окон",#selector(pin(_:))),("Компактный режим",#selector(compact(_:))),("Скрыть",#selector(hideWindow))] {
            let item=menu.addItem(withTitle:label,action:action,keyEquivalent:"")
            item.target=self
        }
        menu.addItem(.separator())
        menu.addItem(withTitle:"Завершить GoyDPI",action:#selector(NSApplication.terminate(_:)),keyEquivalent:"q")
        tray.menu=menu
    }
    func applicationShouldHandleReopen(_ sender:NSApplication, hasVisibleWindows flag:Bool)->Bool { showWindow();return true }
    func applicationDidFinishLaunching(_ notification: Notification) {
        let output = Pipe()
        core.executableURL = Bundle.main.executableURL!.deletingLastPathComponent().appendingPathComponent("goydpi-core")
        core.arguments = ["-watch"]
        core.standardOutput = output
        core.standardInput = lifetime
        do {
            try core.run()
            guard let line = String(data: output.fileHandleForReading.availableData, encoding: .utf8),
                  let url = URL(string: line.trimmingCharacters(in: .whitespacesAndNewlines)),
                  url.host == "127.0.0.1" else { throw CocoaError(.fileReadUnknown) }
            window = NSWindow(contentRect: NSRect(x:0,y:0,width:420,height:690),
                              styleMask:[.titled,.closable,.miniaturizable,.resizable],backing:.buffered,defer:false)
            window.title = "GoyDPI"
            window.minSize = NSSize(width:420,height:210)
            window.appearance = NSAppearance(named:.darkAqua)
            window.isReleasedWhenClosed = false
            let config = WKWebViewConfiguration()
            localPort = url.port
            config.userContentController.add(self, name:"windowMode")
            config.websiteDataStore = .nonPersistent()
            let web = WKWebView(frame:window.contentView!.bounds,configuration:config)
            web.uiDelegate = self
            window.contentView = web
            web.load(URLRequest(url:url))
            setupTray()
            window.center()
            if CommandLine.arguments.contains("--tray") { window.orderOut(nil); return }
            window.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps:true)
        } catch {
            NSAlert(error:error).runModal()
            NSApp.terminate(nil)
        }
    }
    func applicationShouldTerminateAfterLastWindowClosed(_ sender:NSApplication)->Bool { true }
    func applicationWillTerminate(_ notification:Notification) { lifetime.fileHandleForWriting.closeFile() }
}
let app = NSApplication.shared
let client = Client()
app.delegate = client
app.setActivationPolicy(.regular)
let menu = NSMenu()
func submenu(_ title:String,_ entries:[(String,String,String)]) {
    let item = menu.addItem(withTitle:title,action:nil,keyEquivalent:"")
    let sub = NSMenu(title:title)
    item.submenu = sub
    for (name,selector,key) in entries { sub.addItem(withTitle:name,action:Selector(selector),keyEquivalent:key) }
}
submenu("GoyDPI",[("Закрыть","performClose:","w"),("Завершить GoyDPI","terminate:","q")])
submenu("Правка",[("Отменить","undo:","z"),("Вырезать","cut:","x"),("Копировать","copy:","c"),("Вставить","paste:","v"),("Выделить всё","selectAll:","a")])
app.mainMenu = menu
app.run()
