package com.freeroot.zapret.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.freeroot.zapret.data.model.FakePacketParams
import com.freeroot.zapret.data.model.StrategyMode
import com.freeroot.zapret.data.model.ZapretProfile

@Entity(tableName = "zapret_profiles")
data class ZapretProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    val strategyMode: StrategyMode,
    val splitPosition: Int,
    val ttl: Int,
    val fakeTtl: Int,
    val fakeSize: Int,
    val fakePayloadHex: String?,
    val fakeRepeats: Int,
    val hostList: List<String>,
    val customCommandFlags: String,
    val isEnabled: Boolean
) {
    fun toDomain(): ZapretProfile = ZapretProfile(
        id = id,
        name = name,
        strategyMode = strategyMode,
        splitPosition = splitPosition,
        ttl = ttl,
        fakePacketParams = FakePacketParams(
            fakeTtl = fakeTtl,
            fakeSize = fakeSize,
            fakePayloadHex = fakePayloadHex,
            repeats = fakeRepeats
        ),
        hostList = hostList,
        customCommandFlags = customCommandFlags,
        isEnabled = isEnabled
    )

    companion object {
        fun fromDomain(model: ZapretProfile): ZapretProfileEntity = ZapretProfileEntity(
            id = model.id,
            name = model.name,
            strategyMode = model.strategyMode,
            splitPosition = model.splitPosition,
            ttl = model.ttl,
            fakeTtl = model.fakePacketParams.fakeTtl,
            fakeSize = model.fakePacketParams.fakeSize,
            fakePayloadHex = model.fakePacketParams.fakePayloadHex,
            fakeRepeats = model.fakePacketParams.repeats,
            hostList = model.hostList,
            customCommandFlags = model.customCommandFlags,
            isEnabled = model.isEnabled
        )
    }
}
