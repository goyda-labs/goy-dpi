package com.freeroot.zapret.engine

import com.freeroot.zapret.data.model.FakePacketParams
import com.freeroot.zapret.data.model.StrategyMode
import com.freeroot.zapret.data.model.ZapretProfile
import com.freeroot.zapret.engine.dpi.DpiBypassEngine
import com.freeroot.zapret.engine.dpi.DpiEngineManager
import com.freeroot.zapret.engine.dpi.DpiStrategy
import com.freeroot.zapret.engine.dpi.DpiStrategyParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DpiEngineTest {

    @Test
    fun testStrategyParserWithCustomFlags() {
        val profile = ZapretProfile(
            id = "test-profile",
            name = "Тестовая стратегия",
            strategyMode = StrategyMode.ZAPRET,
            splitPosition = 2,
            ttl = 8,
            fakePacketParams = FakePacketParams(fakeTtl = 8, fakeSize = 64, fakePayloadHex = "160301"),
            hostList = listOf("youtube.com", "googlevideo.com"),
            customCommandFlags = "--split-pos=3 --ttl=5 --disorder --hostlist=\"instagram.com\""
        )

        val strategy = DpiStrategyParser.parse(profile)

        assertEquals(3, strategy.splitPosition)
        assertEquals(5, strategy.fakeTtl)
        assertTrue(strategy.disorder)
        assertTrue(strategy.hostList.contains("youtube.com"))
        assertTrue(strategy.hostList.contains("instagram.com"))
        assertNotNull(strategy.fakePayload)
        assertArrayEquals(byteArrayOf(0x16.toByte(), 0x03.toByte(), 0x01.toByte()), strategy.fakePayload)
    }

    @Test
    fun testParseHexUtility() {
        val bytes = DpiStrategyParser.parseHex("474554202f")
        assertNotNull(bytes)
        assertEquals(5, bytes!!.size)
        assertEquals('G'.code.toByte(), bytes[0])

        assertNull(DpiStrategyParser.parseHex(null))
        assertNull(DpiStrategyParser.parseHex("invalid_hex"))
    }

    @Test
    fun testDpiBypassPayloadSplitting() {
        val engine = DpiBypassEngine()
        val strategy = DpiStrategy(splitPosition = 2, disorder = false)

        val payload = "HELLO_WORLD".toByteArray(Charsets.UTF_8)
        val parts = engine.processPayload(payload, strategy)

        assertEquals(2, parts.size)
        assertEquals("HE", String(parts[0], Charsets.UTF_8))
        assertEquals("LLO_WORLD", String(parts[1], Charsets.UTF_8))
        assertEquals(1L, engine.packetsProcessed)
        assertEquals(1L, engine.packetsBypassed)
    }

    @Test
    fun testDpiBypassDisorderSplitting() {
        val engine = DpiBypassEngine()
        val strategy = DpiStrategy(splitPosition = 2, disorder = true)

        val payload = "HELLO_WORLD".toByteArray(Charsets.UTF_8)
        val parts = engine.processPayload(payload, strategy)

        assertEquals(2, parts.size)
        // В режиме disorder вторая часть идет первой
        assertEquals("LLO_WORLD", String(parts[0], Charsets.UTF_8))
        assertEquals("HE", String(parts[1], Charsets.UTF_8))
    }

    @Test
    fun testShouldApplyBypassWithHostlist() {
        val engine = DpiBypassEngine()
        val strategy = DpiStrategy(
            hostList = setOf("youtube.com", "discord.com")
        )

        assertTrue(engine.shouldApplyBypass("youtube.com", "1.2.3.4", strategy))
        assertTrue(engine.shouldApplyBypass("sub.youtube.com", "1.2.3.4", strategy))
        assertTrue(engine.shouldApplyBypass("discord.com", "1.2.3.4", strategy))
    }

    @Test
    fun testTelegramSubnetAndPortBypassWithoutSni() {
        val engine = DpiBypassEngine()
        val strategy = DpiStrategy(
            hostList = setOf("youtube.com"),
            splitPosition = 2
        )

        assertTrue(engine.isTelegramSubnet("149.154.175.50"))
        assertTrue(engine.isTelegramSubnet("91.108.56.100"))
        assertFalse(engine.isTelegramSubnet("1.1.1.1"))

        // Для IP Telegram обход применяется даже при отсутствии SNI!
        assertTrue(engine.shouldApplyBypass(null, "149.154.175.50", strategy, 443))
        // Для портов 443 / 80 обход применяется даже при отсутствии SNI!
        assertTrue(engine.shouldApplyBypass(null, "1.2.3.4", strategy, 443))
        assertTrue(engine.shouldApplyBypass(null, "1.2.3.4", strategy, 80))
    }

    @Test
    fun testDpiEngineManagerLifecycle() {
        val manager = DpiEngineManager()
        val profile = ZapretProfile(
            id = "p1",
            name = "Профиль 1",
            splitPosition = 3
        )

        assertFalse(manager.isEngineRunning())
        manager.start(profile)
        assertTrue(manager.isEngineRunning())
        assertEquals(3, manager.getActiveStrategy().splitPosition)

        val payload = "TEST_PAYLOAD_DATA".toByteArray(Charsets.UTF_8)
        val result = manager.processPayload(payload, "youtube.com", "1.1.1.1")
        assertTrue(result.isNotEmpty())

        manager.stop()
        assertFalse(manager.isEngineRunning())
    }
}
