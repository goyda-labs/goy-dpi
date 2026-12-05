package com.freeroot.zapret.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.freeroot.zapret.data.model.ConnectionMode
import com.freeroot.zapret.data.model.ConnectionProfile

@Entity(tableName = "connection_profiles")
data class ConnectionProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    val mode: ConnectionMode,
    val amneziaWgProfileId: String?,
    val zapretProfileId: String?,
    val tgWsProxyProfileId: String?,
    val isDefault: Boolean
) {
    fun toDomain(): ConnectionProfile = ConnectionProfile(
        id = id,
        name = name,
        mode = mode,
        amneziaWgProfileId = amneziaWgProfileId,
        zapretProfileId = zapretProfileId,
        tgWsProxyProfileId = tgWsProxyProfileId,
        isDefault = isDefault
    )

    companion object {
        fun fromDomain(model: ConnectionProfile): ConnectionProfileEntity = ConnectionProfileEntity(
            id = model.id,
            name = model.name,
            mode = model.mode,
            amneziaWgProfileId = model.amneziaWgProfileId,
            zapretProfileId = model.zapretProfileId,
            tgWsProxyProfileId = model.tgWsProxyProfileId,
            isDefault = model.isDefault
        )
    }
}
