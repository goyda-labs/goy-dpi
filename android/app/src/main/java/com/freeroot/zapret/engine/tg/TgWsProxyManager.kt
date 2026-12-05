package com.freeroot.zapret.engine.tg

import com.freeroot.zapret.data.model.TgWsProxyProfile
import java.net.Socket

/**
 * Менеджер для управления локальным WebSocket / MTProto прокси для Telegram.
 */
class TgWsProxyManager(
    private val socketProtector: ((Socket) -> Boolean)? = null
) {
    private var engine: TgWsProxyEngine? = null
    private var runningProfile: TgWsProxyProfile? = null

    val activeConnections: Int get() = engine?.activeConnections?.get() ?: 0
    val totalConnections: Int get() = engine?.totalConnections?.get() ?: 0
    val bytesSent: Long get() = engine?.bytesSent?.get() ?: 0L
    val bytesReceived: Long get() = engine?.bytesReceived?.get() ?: 0L
    val lastRoute: String get() = engine?.lastRoute ?: ""
    val lastError: String get() = engine?.lastError ?: ""
    val isAutoSelectMode: Boolean get() = engine?.isAutoSelectMode ?: true
    val socksPort: Int get() = engine?.socksPort ?: 1080
    val mtprotoPort: Int get() = engine?.mtprotoPort ?: 1088
    val listenIp: String get() = engine?.listenIp ?: "127.0.0.1"

    @Synchronized
    fun start(profile: TgWsProxyProfile): Boolean {
        if (runningProfile == profile && isRunning()) return true
        stop()
        val newEngine = TgWsProxyEngine(socketProtector)
        engine = newEngine
        val started = newEngine.start(
            port = profile.listenPort,
            mtprotoPort = profile.mtprotoPort,
            listenIp = profile.listenIp,
            isAutoSelect = profile.isAutoSelect,
            selectedRelay = profile.selectedRelay,
            targetServer = profile.targetWsServer,
            hostHeader = profile.hostHeader,
            secret = profile.secret
        )
        if (started) runningProfile = profile
        return started
    }

    @Synchronized
    fun stop() {
        engine?.stop()
        engine = null
        runningProfile = null
    }

    fun isRunning(): Boolean = engine?.isEngineRunning() == true

    suspend fun measureLatencyMs(targetDomain: String? = null): Int {
        val target = targetDomain?.ifBlank { null }
            ?: engine?.lastRoute?.ifBlank { null }
            ?: TgDomainCodec.getRelayChoices().firstOrNull()
            ?: "virkgj.co.uk"

        return TgRelayAutoSelector.measureRelayLatency(
            domain = target,
            timeoutMs = 3000,
            socketProtector = socketProtector
        )
    }
}
