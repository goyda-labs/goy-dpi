package com.freeroot.zapret.engine

import com.freeroot.zapret.data.model.TgWsProxyProfile
import com.freeroot.zapret.engine.tg.TgDomainCodec
import com.freeroot.zapret.engine.tg.TgRelayAutoSelector
import com.freeroot.zapret.engine.tg.TgRelayInfo
import com.freeroot.zapret.engine.tg.TgWsProxyEngine
import com.freeroot.zapret.engine.tg.TgWsProxyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket

class TgWsProxyTest {

    @Test
    fun testTgDomainCodecDecoding() {
        val decoded = TgDomainCodec.decode("virkgj.com")
        assertTrue(decoded.endsWith(".co.uk"))

        val choices = TgDomainCodec.getRelayChoices()
        assertEquals(6, choices.size)
        for (choice in choices) {
            assertTrue(choice.endsWith(".co.uk"))
        }

        val allDomains = TgDomainCodec.getDecodedDomains()
        assertEquals(20, allDomains.size)
    }

    @Test
    fun testTgRelayAutoSelectorCatalogAndBestSelection() {
        val catalog = TgRelayAutoSelector.getRelayCatalog()
        assertEquals(20, catalog.size)
        val firstDecoded = TgDomainCodec.getDecodedDomains().first()
        assertTrue(catalog.contains(firstDecoded))

        val mockTested = listOf(
            TgRelayInfo("relay-slow.co.uk", latencyMs = 250, isAvailable = true),
            TgRelayInfo("relay-fast.co.uk", latencyMs = 35, isAvailable = true),
            TgRelayInfo("relay-down.co.uk", latencyMs = -1, isAvailable = false)
        )

        val best = TgRelayAutoSelector.selectBestRelay(mockTested)
        assertEquals("relay-fast.co.uk", best)
    }

    @Test
    fun testTgWsProxyManagerLifecycle() {
        val manager = TgWsProxyManager()
        val profile = TgWsProxyProfile(
            id = "tg-1",
            name = "Telegram Proxy",
            listenPort = 11080,
            mtprotoPort = 11088,
            listenIp = "127.0.0.1",
            isAutoSelect = true,
            selectedRelay = "pclead.co.uk"
        )

        assertFalse(manager.isRunning())
        val started = manager.start(profile)
        assertTrue(started)
        assertTrue(manager.isRunning())
        assertNotNull(manager.lastRoute)

        manager.stop()
        assertFalse(manager.isRunning())
    }

    @Test
    fun testWebSocketBinaryFrameLengthAndPayload() {
        val engine = TgWsProxyEngine()
        for (size in listOf(125, 126, 255, 256, 3554, 65535, 65536)) {
            val payload = ByteArray(size) { it.toByte() }
            val output = java.io.ByteArrayOutputStream()
            engine.sendWsBinaryFrame(output, payload, payload.size)
            val input = java.io.DataInputStream(java.io.ByteArrayInputStream(output.toByteArray()))
            assertEquals(0x82, input.readUnsignedByte())
            val indicator = input.readUnsignedByte()
            assertEquals(0x80, indicator and 0x80)
            val length = when (val code = indicator and 0x7f) {
                126 -> input.readUnsignedShort().toLong()
                127 -> input.readLong()
                else -> code.toLong()
            }
            assertEquals(size.toLong(), length)
            val mask = ByteArray(4).also(input::readFully)
            val decoded = ByteArray(size) { (input.readUnsignedByte() xor mask[it % 4].toInt()).toByte() }
            assertTrue(payload.contentEquals(decoded))
            assertEquals(-1, input.read())
        }
    }

    @Test
    fun testSocks5ReportsFailedRelay() {
        val engine = TgWsProxyEngine()
        engine.relayConnector = { _, _, _ -> throw java.io.IOException("Test relay unavailable") }
        val started = engine.start(
            port = 11080,
            mtprotoPort = 11088,
            listenIp = "127.0.0.1",
            isAutoSelect = true,
            selectedRelay = "pclead.co.uk"
        )
        assertTrue(started)

        try {
            Socket("127.0.0.1", 11080).use { socket ->
                socket.soTimeout = 2000
                val out = socket.getOutputStream()
                val inStream = socket.getInputStream()

                // 1. Отправляем приветствие SOCKS5 (NO AUTH)
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()

                val greetingResp = ByteArray(2)
                inStream.read(greetingResp)
                assertEquals(0x05.toByte(), greetingResp[0])
                assertEquals(0x00.toByte(), greetingResp[1]) // NO AUTH

                // 2. Отправляем запрос SOCKS5 CONNECT (149.154.175.50:443)
                val connectReq = byteArrayOf(
                    0x05, 0x01, 0x00, 0x01,
                    149.toByte(), 154.toByte(), 175.toByte(), 50.toByte(),
                    0x01, 0xBB.toByte() // 443
                )
                out.write(connectReq)
                out.flush()

                val connectResp = ByteArray(10)
                inStream.read(connectResp)
                assertEquals(0x05.toByte(), connectResp[0])
                assertEquals(0x04.toByte(), connectResp[1])
                assertEquals(0x00.toByte(), connectResp[2])
                assertEquals(0x01.toByte(), connectResp[3])
            }
        } finally {
            engine.stop()
        }
    }
}
