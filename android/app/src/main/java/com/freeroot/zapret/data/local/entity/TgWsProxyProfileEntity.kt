package com.freeroot.zapret.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.freeroot.zapret.data.model.TgWsProxyProfile

@Entity(tableName = "tg_ws_proxy_profiles")
data class TgWsProxyProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    val listenPort: Int,
    val mtprotoPort: Int = 1088,
    val listenIp: String = "127.0.0.1",
    val targetWsServer: String,
    val hostHeader: String,
    val secret: String,
    val isAutoSelect: Boolean = true,
    val selectedRelay: String = "virkgj.co.uk",
    val isEnabled: Boolean
) {
    fun toDomain(): TgWsProxyProfile = TgWsProxyProfile(
        id = id,
        name = name,
        listenPort = listenPort,
        mtprotoPort = mtprotoPort,
        listenIp = listenIp,
        targetWsServer = targetWsServer,
        hostHeader = hostHeader,
        secret = secret,
        isAutoSelect = isAutoSelect,
        selectedRelay = selectedRelay,
        isEnabled = isEnabled
    )

    companion object {
        fun fromDomain(model: TgWsProxyProfile): TgWsProxyProfileEntity = TgWsProxyProfileEntity(
            id = model.id,
            name = model.name,
            listenPort = model.listenPort,
            mtprotoPort = model.mtprotoPort,
            listenIp = model.listenIp,
            targetWsServer = model.targetWsServer,
            hostHeader = model.hostHeader,
            secret = model.secret,
            isAutoSelect = model.isAutoSelect,
            selectedRelay = model.selectedRelay,
            isEnabled = model.isEnabled
        )
    }
}
