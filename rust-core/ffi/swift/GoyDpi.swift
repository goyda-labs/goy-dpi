import CGoyDpi

public enum GoyDpi {
    public enum Failure: Error, Equatable {
        case incompatibleABI(UInt32)
        case native(Int32)
    }

    public enum State: Int32 {
        case stopped = 0, running = 1, failed = 2
    }

    public struct Stats {
        public let admitted, active, rejectedLimit, tcpUp, tcpDown, udpUp, udpDown: UInt64
    }

    public struct Event {
        public let sequence, sessionID: UInt64
        public let kind, code: UInt32
    }

    public static var abiVersion: UInt32 { goydpi_abi_version() }

    private static func requireABI() throws {
        let version = abiVersion
        guard version == 1 else { throw Failure.incompatibleABI(version) }
    }

    private static func check(_ result: Int32) throws {
        guard result == 0 else { throw Failure.native(result) }
    }

    private static func copy(_ ptr: UnsafePointer<CChar>?) throws -> String {
        guard let ptr = ptr else { throw Failure.native(255) }
        return String(cString: ptr)
    }

    public static func version() throws -> String {
        try requireABI()
        return try copy(goydpi_v1_version())
    }

    public static func capabilities() throws -> String {
        try requireABI()
        return try copy(goydpi_v1_capabilities())
    }

    private static func apply(_ profile: String,
                              _ call: (UnsafePointer<UInt8>?, Int) -> Int32) throws {
        try requireABI()
        let count = profile.utf8.count
        guard count <= 16384 else { throw Failure.native(2) }
        var bytes = Array(profile.utf8)
        bytes.append(0) // Non-null storage even when the profile is empty.
        try bytes.withUnsafeBufferPointer { try check(call($0.baseAddress, count)) }
    }

    public static func validate(_ profile: String) throws { try apply(profile, goydpi_v1_validate_profile) }
    public static func start(_ profile: String) throws { try apply(profile, goydpi_v1_start) }
    public static func reload(_ profile: String) throws { try apply(profile, goydpi_v1_reload) }

    public static func stop() throws {
        try requireABI()
        try check(goydpi_v1_stop())
    }

    public static func port() throws -> UInt16 {
        try requireABI()
        return goydpi_v1_port()
    }

    public static func status() throws -> State {
        try requireABI()
        let raw = goydpi_v1_status()
        guard let state = State(rawValue: raw) else { throw Failure.native(raw) }
        return state
    }

    public static func stats() throws -> Stats {
        try requireABI()
        var s = goydpi_stats_v1()
        try check(goydpi_v1_stats(&s))
        return Stats(admitted: s.admitted, active: s.active, rejectedLimit: s.rejected_limit,
                     tcpUp: s.tcp_up, tcpDown: s.tcp_down, udpUp: s.udp_up, udpDown: s.udp_down)
    }

    public static func pollEvent() throws -> Event? {
        try requireABI()
        var item = goydpi_event_v1()
        let result = goydpi_v1_poll_event(&item)
        if result == 11 { return nil }
        try check(result)
        return Event(sequence: item.sequence, sessionID: item.session_id, kind: item.kind, code: item.code)
    }
}
