package com.freeroot.zapret.data.model

enum class ConnectionMode {
    VPN_ONLY,
    ZAPRET_ONLY,
    TG_WS_PROXY_ONLY,
    VPN_WITH_ZAPRET,
    COMBINED_ALL
}

/**
 * Combined Connection Profile uniting VPN, Zapret/Bye-DPI, and TG-WS-Proxy configurations.
 */
data class ConnectionProfile(
    val id: String,
    val name: String,
    val mode: ConnectionMode = ConnectionMode.VPN_ONLY,
    val amneziaWgProfileId: String? = null,
    val zapretProfileId: String? = null,
    val tgWsProxyProfileId: String? = null,
    val isDefault: Boolean = false
)
