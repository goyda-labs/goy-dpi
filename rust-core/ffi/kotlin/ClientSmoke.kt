package org.goydpi.core

import com.freeroot.zapret.engine.dpi.RustProxy
import java.net.Socket

fun testClientProxy() {
    val service = RustProxy()
    check(!service.running() && service.port == 0)
    repeat(2) {
        service.start()
        try {
            val other = RustProxy()
            check(runCatching { other.start() }.isFailure)
            other.stop()
            check(service.running() && service.port == GoyDpi.port())
            Socket("127.0.0.1", service.port).use {
                it.soTimeout = 3000
                it.getOutputStream().write(byteArrayOf(5, 1, 0))
                check(it.getInputStream().read() == 5 && it.getInputStream().read() == 0)
            }
        } finally {
            service.stop()
        }
        check(!service.running() && service.port == 0 && GoyDpi.status() == State.STOPPED)
    }
}
