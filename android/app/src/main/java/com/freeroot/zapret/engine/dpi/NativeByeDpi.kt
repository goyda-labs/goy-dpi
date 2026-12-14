package com.freeroot.zapret.engine.dpi

import android.content.Context
import android.util.Log
import io.github.dovecoteescapee.byedpi.core.ByeDpiProxy
import java.util.concurrent.atomic.AtomicBoolean

internal class NativeByeDpi(context: Context? = null) {
    private val proxy by lazy { ByeDpiProxy() }
    private val executable = context?.let(::CiadpiProcess)
    private var usingExecutable = false
    private var worker: Thread? = null
    private var descriptor = -1

    @Synchronized
    fun start(strategy: DpiStrategy, port: Int = 10808): Boolean {
        stop()
        if (worker?.isAlive == true || !inUse.compareAndSet(false, true)) return false
        return try {
            val standalone = strategy.customFlags == CiadpiProcess.PROFILE_FLAGS
            if (standalone && startExecutable(port)) {
                usingExecutable = true
                Log.i(TAG, "ByeDPI 0.17.3 · 127.0.0.1:$port · ${CiadpiProcess.FLAGS.joinToString(" ")}")
                return true
            }
            val split = strategy.splitPosition.coerceAtLeast(1).toString()
            val method = if (strategy.disorder) "--disorder" else "--split"
            val settings = when (strategy.customFlags) {
                CiadpiProcess.PROFILE_FLAGS -> arrayOf("--oob", "1", "--tlsrec", "1+s")
                "native:split" -> arrayOf("--split", "2")
                "native:split-sni" -> arrayOf("--split", "1+s")
                "native:disorder-sni" -> arrayOf("--disorder", "1+s")
                "native:tls-record" -> arrayOf("--tlsrec", "3+s")
                "native:disorder-tls" -> arrayOf("--disorder", "1", "--tlsrec", "3+s")
                "native:disorder" -> arrayOf("--disorder", "1")
                "native:fake-md5" -> arrayOf("--fake", "-1", "--md5sig")
                "native:fake-ttl-4" -> arrayOf("--fake", "1+s", "--ttl", "4")
                "native:fake-ttl-5" -> arrayOf("--fake", "1+s", "--ttl", "5")
                "native:fake-ttl-6" -> arrayOf("--fake", "1+s", "--ttl", "6")
                "native:fake-ttl-7" -> arrayOf("--fake", "1+s", "--ttl", "7")
                "native:fake-ttl-8" -> arrayOf("--fake", "1+s", "--ttl", "8")
                "native:fake-split" -> arrayOf("--fake", "1+s", "--split", "3+s", "--md5sig")
                "native:fake-tls" -> arrayOf("--fake", "1+s", "--ttl", "6", "--tlsrec", "1+s")
                "native:split-disorder" -> arrayOf("--split", "1", "--disorder", "3+s")
                "native:oob-sni" -> arrayOf("--oob", "1+s")
                "native:fake-sni" -> arrayOf("--fake", "-1", "--ttl", "6", "--tls-sni", "www.google.com")
                "native:tls-fallback" -> arrayOf(
                    "--timeout", "1.5", "--tlsrec", "1+s",
                    "--auto=torst,ssl_err", "--fake", "1+s", "--ttl", "6"
                )
                else -> arrayOf(method, split) + if (strategy.disorder) arrayOf("--tlsrec", "3+s") else emptyArray()
            }
            if (standalone) Log.i(TAG, "Отдельный ByeDPI недоступен, запускаю совместимый вариант JNI")
            val args = arrayOf("ciadpi", "--ip", "127.0.0.1", "--port", port.toString()) + settings
            val fd = proxy.jniCreateSocketWithCommandLine(args)
            if (fd < 0) {
                inUse.set(false)
                return false
            }
            descriptor = fd
            worker = Thread({
                val code = proxy.jniStartProxy(fd)
                Log.d(TAG, "Нативный ByeDPI завершился · код $code")
            }, "NativeByeDPI").apply { start() }
            Log.i(TAG, "Нативный ByeDPI · 127.0.0.1:$port · ${settings.joinToString(" ")}")
            true
        } catch (e: java.io.IOException) {
            inUse.set(false)
            Log.e(TAG, "Не удалось запустить ByeDPI 0.17.3", e)
            false
        } catch (e: LinkageError) {
            inUse.set(false)
            Log.e(TAG, "Не удалось загрузить нативный ByeDPI", e)
            false
        }
    }

    private fun startExecutable(port: Int): Boolean = try {
        executable?.start(port, CiadpiProcess.FLAGS) == true
    } catch (e: java.io.IOException) {
        Log.w(TAG, "Отдельный ByeDPI не запустился", e)
        false
    }

    @Synchronized
    fun running(): Boolean = if (usingExecutable) executable?.running() == true else worker?.isAlive == true

    @Synchronized
    fun stop() {
        if (usingExecutable) {
            executable?.stop()
            if (executable?.running() != true) {
                usingExecutable = false
                inUse.set(false)
            }
            return
        }
        val thread = worker ?: return
        if (descriptor >= 0) {
            val result = proxy.jniStopProxy(descriptor)
            if (result != 0) Log.w(TAG, "Ошибка остановки нативного ByeDPI · код $result")
            descriptor = -1
        }
        try {
            thread.join(1500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (!thread.isAlive) {
            worker = null
            inUse.set(false)
        }
    }

    companion object {
        private const val TAG = "ZapretVpn"
        private val inUse = AtomicBoolean(false)
        fun isInUse(): Boolean = inUse.get()
    }
}
