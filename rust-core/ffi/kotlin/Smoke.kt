package org.goydpi.core

import java.net.Socket

fun main() {
    val profile = "version=1\nport=0\nplan=direct\nmax_sessions=1\n"
    with(GoyDpi) {
        check(abiVersion() == 1 && version().isNotEmpty() && capabilities().contains("\"schema\":1"))
        check(validate("") == Result.INVALID_PROFILE)
        check(validate("\uD800") == Result.UTF8)
        check(validate("Я".repeat(8193)) == Result.TOO_LARGE)
        check(validate(profile) == Result.OK)
        check(stats().result == Result.NOT_STARTED && pollEvent().value == null)
        check(start(profile) == Result.OK)
        try {
            val bound = port()
            check(bound in 1..65535 && status() == State.RUNNING)
            check(start(profile) == Result.ALREADY_STARTED)
            check(pollEvent().value == Event(1, 0, EventKind.STARTED, 0))
            Socket("127.0.0.1", bound).use { client ->
                client.soTimeout = 3000
                client.getOutputStream().write(byteArrayOf(5, 1, 0))
                check(client.getInputStream().read() == 5 && client.getInputStream().read() == 0)
                check(pollEvent().value == Event(2, 1, EventKind.ADMITTED, 0))
                check(reload("bad") == Result.INVALID_PROFILE)
                check(reload(profile.replace("direct", "auto")) == Result.OK && port() == bound)
                check(pollEvent().value == Event(3, 0, EventKind.RELOADED, 0))
                check(pollEvent().result == Result.EMPTY)
                check(stats().value == Stats(1, 1, 0, 0, 0, 0, 0))
            }
        } finally {
            check(stop() == Result.OK)
        }
        check(status() == State.STOPPED && port() == 0 && stop() == Result.OK)
        println("PASS Kotlin/JNI " + version())
    }
}
