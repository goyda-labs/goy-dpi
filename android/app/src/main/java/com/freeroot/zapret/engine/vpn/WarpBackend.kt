package com.freeroot.zapret.engine.vpn

import android.content.Context
import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.freeroot.zapret.data.parser.AmneziaWgConfigParser
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.backend.NoopTunnelActionHandler
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.config.Config

internal class WarpBackend(context: Context) {
    private val backend by lazy { GoBackend(context.applicationContext, NoopTunnelActionHandler()) }
    private val tunnel = object : Tunnel {
        override fun getName() = "ZapretWARP"
        override fun onStateChange(newState: Tunnel.State) = Unit
        override fun isIpv4ResolutionPreferred() = true
        override fun isMetered() = false
    }
    private var started = false

    @Synchronized
    fun start(
        profile: AmneziaWgProfile,
        includedApps: Set<String> = emptySet(),
        excludedApps: Set<String> = emptySet()
    ) {
        val config = try {
            val configText = AmneziaWgConfigParser.exportConfig(profile)
            val appRules = when {
                includedApps.isNotEmpty() -> "IncludedApplications = ${includedApps.joinToString()}\n"
                excludedApps.isNotEmpty() -> "ExcludedApplications = ${excludedApps.joinToString()}\n"
                else -> ""
            }
            configText.replaceFirst("[Interface]\n", "[Interface]\n$appRules")
                .byteInputStream().use(Config::parse)
        } catch (_: Exception) {
            throw IllegalArgumentException("Бэкенд AmneziaWG не принял профиль. Проверьте формат .conf и версию AWG.")
        }
        check(backend.setState(tunnel, Tunnel.State.UP, config) == Tunnel.State.UP) {
            "Не удалось создать туннель AmneziaWG"
        }
        started = true
    }

    @Synchronized
    fun sample(): Traffic? {
        if (!started || backend.getState(tunnel) != Tunnel.State.UP) return null
        val stats = backend.getStatistics(tunnel)
        return Traffic(stats.totalRx(), stats.totalTx(),
            stats.peers().maxOfOrNull { stats.peer(it)?.latestHandshakeEpochMillis() ?: 0L } ?: 0L)
    }

    @Synchronized
    fun stop() {
        if (!started) return
        backend.setState(tunnel, Tunnel.State.DOWN, null)
        started = false
    }

    data class Traffic(val received: Long, val sent: Long, val handshakeAt: Long)
}
