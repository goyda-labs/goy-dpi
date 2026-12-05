package com.freeroot.zapret.engine.dpi

import android.content.Context
import android.util.Log
import com.freeroot.zapret.data.model.ZapretProfile

/**
 * Менеджер управления жизненным циклом и настройками движка DPI Bypass Engine.
 */
class DpiEngineManager(
    val engine: DpiBypassEngine = DpiBypassEngine(),
    useNative: Boolean = false,
    context: Context? = null
) {
    private val nativeProxy = if (useNative) NativeByeDpi(context) else null
    @Volatile
    private var isRunning: Boolean = false

    private var activeStrategy: DpiStrategy = DpiStrategy()

    val packetsProcessed: Long get() = engine.packetsProcessed
    val packetsBypassed: Long get() = engine.packetsBypassed
    val bytesProcessed: Long get() = bytesProcessedCounter

    private val bytesProcessedCounter: Long get() = engine.bytesProcessed

    fun start(profile: ZapretProfile) {
        val strategy = DpiStrategyParser.parse(profile)
        start(strategy)
    }

    fun start(strategy: DpiStrategy) {
        if (isEngineRunning() && activeStrategy == strategy) return
        activeStrategy = strategy
        engine.resetStats()
        val proxyStarted = nativeProxy?.start(strategy) ?: engine.startProxy(10808, strategy)
        isRunning = proxyStarted
        Log.d(
            TAG,
            "DpiEngineManager: Запуск ByeDPI (SOCKS5 127.0.0.1:10808 success=$proxyStarted). Стратегия: splitPos=${strategy.splitPosition}, disorder=${strategy.disorder}, fakeSize=${strategy.fakeSize}"
        )
    }

    fun stop() {
        isRunning = false
        if (nativeProxy != null) nativeProxy.stop() else engine.stopProxy()
        Log.d(TAG, "DpiEngineManager: Движок ByeDPI остановлен")
    }

    fun isEngineRunning(): Boolean = nativeProxy?.running() ?: isRunning

    fun getActiveStrategy(): DpiStrategy = activeStrategy

    fun processPayload(payload: ByteArray, host: String? = null, ip: String = ""): List<ByteArray> {
        if (!isRunning) return listOf(payload)

        val extractedHost = host ?: engine.extractSniFromTlsClientHello(payload)

        if (engine.shouldApplyBypass(extractedHost, ip, activeStrategy)) {
            val fakes = engine.buildFakePackets(activeStrategy, extractedHost)
            val realPayloadParts = engine.processPayload(payload, activeStrategy)
            return fakes + realPayloadParts
        }

        return listOf(payload)
    }

    companion object {
        private const val TAG = "ZapretVpn"
    }
}
