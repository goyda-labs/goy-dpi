package org.goydpi.core

import java.nio.charset.CharacterCodingException

enum class Result(val code: Int) {
    OK(0), NULL(1), TOO_LARGE(2), UTF8(3), INVALID_PROFILE(4), UNSUPPORTED_PLATFORM(5),
    ALREADY_STARTED(6), PORT_BUSY(7), UNSUPPORTED_PLAN(8), IO(9), NOT_STARTED(10),
    EMPTY(11), BUSY(12), RESTART_REQUIRED(13), INTERNAL(255);

    companion object {
        private val codes = values().associateBy { it.code }
        fun from(code: Int): Result = codes[code] ?: INTERNAL
    }
}

enum class State { STOPPED, RUNNING, FAILED, INTERNAL }
enum class EventKind(val code: Int) {
    STARTED(1), ADMITTED(2), CLOSED(3), LIMIT(4), HANDSHAKE_REJECTED(5),
    CONNECT_FAILED(6), SESSION_ERROR(7), SERVER_ERROR(8), RELOADED(9), UNKNOWN(0)
}

data class Stats(val admitted: Long, val active: Long, val rejectedLimit: Long,
                 val tcpUp: Long, val tcpDown: Long, val udpUp: Long, val udpDown: Long)
data class Event(val sequence: Long, val sessionId: Long, val kind: EventKind, val code: Int)
data class Readout<T>(val result: Result, val value: T?)

/** One native server per process. Call stop off the UI thread after a successful start. */
object GoyDpi {
    init {
        System.loadLibrary("goydpi_ffi")
        System.loadLibrary("goydpi_jni")
        check(abiVersion() == 1) { "Unsupported GoyDPI ABI" }
    }

    external fun abiVersion(): Int
    private external fun metadata(capabilities: Boolean): ByteArray
    private external fun applyProfile(operation: Int, data: ByteArray): Int
    private external fun stopNative(): Int
    private external fun stateNative(): Int
    external fun port(): Int
    private external fun readNative(event: Boolean, output: LongArray): Int

    fun version() = metadata(false).decodeToString(throwOnInvalidSequence = true)
    fun capabilities() = metadata(true).decodeToString(throwOnInvalidSequence = true)
    fun status() = when (stateNative()) {
        0 -> State.STOPPED
        1 -> State.RUNNING
        2 -> State.FAILED
        else -> State.INTERNAL
    }

    private fun apply(operation: Int, profile: String): Result {
        if (profile.length > 16384) return Result.TOO_LARGE
        val bytes = try {
            profile.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return Result.UTF8
        }
        return Result.from(applyProfile(operation, bytes))
    }

    fun validate(profile: String) = apply(0, profile)
    fun start(profile: String) = apply(1, profile)
    fun reload(profile: String) = apply(2, profile)
    fun stop() = Result.from(stopNative())

    fun stats(): Readout<Stats> {
        val a = LongArray(7)
        val rc = Result.from(readNative(false, a))
        return Readout(rc, if (rc == Result.OK) Stats(a[0], a[1], a[2], a[3], a[4], a[5], a[6]) else null)
    }

    fun pollEvent(): Readout<Event> {
        val a = LongArray(4)
        val rc = Result.from(readNative(true, a))
        if (rc != Result.OK) return Readout(rc, null)
        val kind = EventKind.values().firstOrNull { it.code == a[2].toInt() } ?: EventKind.UNKNOWN
        return Readout(rc, Event(a[0], a[1], kind, a[3].toInt()))
    }
}
