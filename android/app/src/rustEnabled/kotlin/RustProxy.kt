package com.freeroot.zapret.engine.dpi

import org.goydpi.core.GoyDpi
import org.goydpi.core.Result
import org.goydpi.core.State

/** The service owns the process-wide server only after its own successful start. */
internal class RustProxy {
    companion object { const val available = true }

    @Volatile var port = 0
        private set

    @Synchronized fun start() {
        check(port == 0)
        try {
            val result = GoyDpi.start("version=1\nport=0\nplan=auto\nmax_sessions=128\n")
            check(result == Result.OK) { "Rust SOCKS5: $result" }
            try {
                port = GoyDpi.port().also { check(it in 1..65535) }
            } catch (failure: Throwable) {
                GoyDpi.stop()
                throw failure
            }
        } catch (error: LinkageError) {
            throw IllegalStateException("Не удалось загрузить библиотеку Rust", error)
        }
    }

    fun running() = port != 0 && GoyDpi.status() == State.RUNNING

    @Synchronized fun stop() {
        if (port == 0) return
        port = 0
        val result = GoyDpi.stop()
        check(result == Result.OK) { "Rust stop: $result" }
    }
}
