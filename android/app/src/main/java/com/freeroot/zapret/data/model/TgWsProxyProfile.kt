package com.freeroot.zapret.data.model

/**
 * Data model for TG-WS-Proxy Profile.
 */
data class TgWsProxyProfile(
    val id: String,
    val name: String,
    val listenPort: Int = 1080,
    val mtprotoPort: Int = 1088,
    val listenIp: String = "127.0.0.1",
    val targetWsServer: String = "wss://virkgj.co.uk/ws",
    val hostHeader: String = "discord.com",
    val secret: String = "dd00000000000000000000000000000000",
    val isAutoSelect: Boolean = true,
    val selectedRelay: String = "virkgj.co.uk",
    val isEnabled: Boolean = true
)
