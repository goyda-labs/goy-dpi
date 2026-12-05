package com.freeroot.zapret.data.model

enum class StrategyMode {
    ZAPRET,
    BYE_DPI,
    HYBRID,
    AUTO
}

/**
 * Parameters for fake packet injection in Zapret/Bye-DPI strategies.
 */
data class FakePacketParams(
    val fakeTtl: Int = 8,
    val fakeSize: Int = 64,
    val fakePayloadHex: String? = null,
    val repeats: Int = 1
)

/**
 * Data model for Zapret / Bye-DPI Strategy Profile.
 */
data class ZapretProfile(
    val id: String,
    val name: String,
    val strategyMode: StrategyMode = StrategyMode.ZAPRET,
    val splitPosition: Int = 2,
    val ttl: Int = 8,
    val fakePacketParams: FakePacketParams = FakePacketParams(),
    val hostList: List<String> = emptyList(),
    val customCommandFlags: String = "",
    val isEnabled: Boolean = true
)
