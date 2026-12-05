package com.freeroot.zapret.engine.dpi

import com.freeroot.zapret.data.model.StrategyMode

/**
 * Модель данных стратегии обхода DPI (Zapret / Bye-DPI).
 * Содержит настройки сегментации TCP, фейковых пакетов, перемешивания и списков хостов.
 */
data class DpiStrategy(
    val splitPosition: Int = 2,
    val fakeTtl: Int = 8,
    val fakePayload: ByteArray? = null,
    val fakeSize: Int = 64,
    val repeats: Int = 1,
    val disorder: Boolean = false,
    val hostList: Set<String> = emptySet(),
    val ipSet: Set<String> = emptySet(),
    val directHostList: Set<String> = emptySet(),
    val directIpSet: Set<String> = emptySet(),
    val warpHostList: Set<String> = emptySet(),
    val warpIpSet: Set<String> = emptySet(),
    val mode: StrategyMode = StrategyMode.ZAPRET,
    val customFlags: String = ""
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as DpiStrategy

        if (splitPosition != other.splitPosition) return false
        if (fakeTtl != other.fakeTtl) return false
        if (fakePayload != null) {
            if (other.fakePayload == null) return false
            if (!fakePayload.contentEquals(other.fakePayload)) return false
        } else if (other.fakePayload != null) return false
        if (fakeSize != other.fakeSize) return false
        if (repeats != other.repeats) return false
        if (disorder != other.disorder) return false
        if (hostList != other.hostList) return false
        if (ipSet != other.ipSet) return false
        if (directHostList != other.directHostList) return false
        if (directIpSet != other.directIpSet) return false
        if (warpHostList != other.warpHostList) return false
        if (warpIpSet != other.warpIpSet) return false
        if (mode != other.mode) return false
        if (customFlags != other.customFlags) return false

        return true
    }

    override fun hashCode(): Int {
        var result = splitPosition
        result = 31 * result + fakeTtl
        result = 31 * result + (fakePayload?.contentHashCode() ?: 0)
        result = 31 * result + fakeSize
        result = 31 * result + repeats
        result = 31 * result + disorder.hashCode()
        result = 31 * result + hostList.hashCode()
        result = 31 * result + ipSet.hashCode()
        result = 31 * result + directHostList.hashCode()
        result = 31 * result + directIpSet.hashCode()
        result = 31 * result + warpHostList.hashCode()
        result = 31 * result + warpIpSet.hashCode()
        result = 31 * result + mode.hashCode()
        result = 31 * result + customFlags.hashCode()
        return result
    }
}
