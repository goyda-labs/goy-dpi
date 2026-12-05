package com.freeroot.zapret.engine.dpi

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

internal class CiadpiProcess(context: Context) {
    private val executable = File(context.applicationInfo.nativeLibraryDir, "libciadpi_exec.so")
    private var process: Process? = null

    fun start(port: Int, flags: List<String>): Boolean {
        val child = ProcessBuilder(
            listOf(executable.absolutePath, "--ip", "127.0.0.1", "--port", port.toString()) + flags
        )
            .redirectErrorStream(true)
            .redirectOutput(File("/dev/null"))
            .start()
        process = child
        val deadline = SystemClock.elapsedRealtime() + 1000
        while (child.isAlive && SystemClock.elapsedRealtime() < deadline) {
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 50) }
                return child.isAlive
            } catch (_: IOException) {
                SystemClock.sleep(30)
            }
        }
        stop()
        return false
    }

    fun running(): Boolean = process?.isAlive == true

    fun stop() {
        val child = process ?: return
        child.destroy()
        if (!child.waitFor(350, TimeUnit.MILLISECONDS)) {
            child.destroyForcibly()
            child.waitFor(1000, TimeUnit.MILLISECONDS)
        }
        if (!child.isAlive) process = null
    }

    companion object {
        const val PROFILE_FLAGS = "native:tls-tail-oob"
        val FLAGS = listOf("--oob", "1", "--tlsrec", "-5+se", "--timeout", "3",
            "--auto=torst", "--tlsrec", "1+s")
    }
}
