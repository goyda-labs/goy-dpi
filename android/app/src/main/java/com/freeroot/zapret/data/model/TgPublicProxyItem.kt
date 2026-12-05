package com.freeroot.zapret.data.model

enum class TgProxyCheckStatus {
    IDLE,
    CHECKING,
    ACTIVE,
    ERROR
}

/**
 * Модель данных публичного прокси Telegram (MTProto / SOCKS5).
 */
data class TgPublicProxyItem(
    val id: String,
    val server: String,
    val port: Int,
    val secret: String = "",
    val isMtproto: Boolean = true,
    val pingMs: Int = -1,
    val status: TgProxyCheckStatus = TgProxyCheckStatus.IDLE,
    val isBest: Boolean = false,
    val country: String = "Global",
    val description: String = "MTProto GitHub Каталог"
) {
    val tgUri: String
        get() = if (isMtproto && secret.isNotBlank()) {
            "tg://proxy?server=$server&port=$port&secret=$secret"
        } else {
            "tg://socks?server=$server&port=$port"
        }
}
