import GoyDpiKit

func expect(_ code: Int32, _ call: () throws -> Void) throws {
    do {
        try call()
        fatalError("Expected error \(code)")
    } catch GoyDpi.Failure.native(let actual) {
        precondition(actual == code)
    }
}

func check(_ value: Bool) { precondition(value) }
let profile = "version=1\nport=0\nplan=direct\n"
try check(GoyDpi.abiVersion == 1 && !GoyDpi.version().isEmpty)
try check(GoyDpi.capabilities().contains("\"schema\":1"))
try expect(2) { try GoyDpi.validate(String(repeating: "Я", count: 8193)) }
try expect(4) { try GoyDpi.validate("") }
try expect(10) { try GoyDpi.reload(profile) }
try GoyDpi.validate(profile)
try GoyDpi.start(profile)
do {
    let port = try GoyDpi.port()
    try check(port > 0 && GoyDpi.status() == .running)
    try expect(6) { try GoyDpi.start(profile) }
    try check(GoyDpi.pollEvent()?.kind == 1)
    try expect(4) { try GoyDpi.reload("bad") }
    try GoyDpi.reload("version=1\nport=0\nplan=auto\n")
    try check(GoyDpi.port() == port)
    let event = try GoyDpi.pollEvent()
    check(event?.sequence == 2 && event?.kind == 9)
    try check(GoyDpi.pollEvent() == nil)
    try check(GoyDpi.stats().active == 0)
} catch {
    try? GoyDpi.stop()
    throw error
}
try GoyDpi.stop()
try check(GoyDpi.status() == .stopped && GoyDpi.port() == 0)
print("PASS Swift ABI v1")
