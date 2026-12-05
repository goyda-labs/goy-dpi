package com.freeroot.zapret.data

import com.freeroot.zapret.data.model.AmneziaWgNoiseParams
import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.freeroot.zapret.data.model.ConnectionMode
import com.freeroot.zapret.data.model.ConnectionProfile
import com.freeroot.zapret.data.model.ConnectionState
import com.freeroot.zapret.data.model.ConnectionStatus
import com.freeroot.zapret.data.model.FakePacketParams
import com.freeroot.zapret.data.model.StrategyMode
import com.freeroot.zapret.data.model.TgWsProxyProfile
import com.freeroot.zapret.data.model.ZapretProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DataModelsTest {

    @Test
    fun testAmneziaWgProfileCreation() {
        val noiseParams = AmneziaWgNoiseParams(
            jc = 5,
            jmin = 50,
            jmax = 100,
            s1 = 20,
            s2 = 40,
            h1 = 123456789L,
            h2 = 987654321L,
            h3 = 1122334455L,
            h4 = 5544332211L
        )

        val profile = AmneziaWgProfile(
            id = "awg_1",
            name = "Amnezia Server 1",
            endpoints = listOf("192.168.1.1:51820"),
            addresses = listOf("10.0.0.2/32"),
            privateKey = "priv_key",
            publicKey = "pub_key",
            presharedKey = "psk_key",
            dnsServers = listOf("1.1.1.1"),
            mtu = 1420,
            noiseParams = noiseParams
        )

        assertEquals("awg_1", profile.id)
        assertEquals("Amnezia Server 1", profile.name)
        assertEquals(1, profile.endpoints.size)
        assertEquals(5, profile.noiseParams.jc)
        assertEquals(50, profile.noiseParams.jmin)
        assertEquals(100, profile.noiseParams.jmax)
        assertEquals(20, profile.noiseParams.s1)
        assertEquals(40, profile.noiseParams.s2)
        assertEquals(123456789L, profile.noiseParams.h1)
        assertEquals(987654321L, profile.noiseParams.h2)
        assertEquals(1122334455L, profile.noiseParams.h3)
        assertEquals(5544332211L, profile.noiseParams.h4)
    }

    @Test
    fun testZapretProfileCreation() {
        val fakeParams = FakePacketParams(
            fakeTtl = 5,
            fakeSize = 128,
            fakePayloadHex = "1234567890abcdef",
            repeats = 2
        )

        val profile = ZapretProfile(
            id = "zap_1",
            name = "Bypass YouTube",
            strategyMode = StrategyMode.BYE_DPI,
            splitPosition = 3,
            ttl = 6,
            fakePacketParams = fakeParams,
            hostList = listOf("youtube.com", "googlevideo.com"),
            customCommandFlags = "--dpi-desync=split",
            isEnabled = true
        )

        assertEquals("zap_1", profile.id)
        assertEquals(StrategyMode.BYE_DPI, profile.strategyMode)
        assertEquals(3, profile.splitPosition)
        assertEquals(6, profile.ttl)
        assertEquals(5, profile.fakePacketParams.fakeTtl)
        assertEquals(128, profile.fakePacketParams.fakeSize)
        assertEquals("1234567890abcdef", profile.fakePacketParams.fakePayloadHex)
        assertEquals(2, profile.fakePacketParams.repeats)
        assertEquals(2, profile.hostList.size)
        assertEquals("--dpi-desync=split", profile.customCommandFlags)
        assertTrue(profile.isEnabled)
    }

    @Test
    fun testTgWsProxyProfileCreation() {
        val profile = TgWsProxyProfile(
            id = "tg_1",
            name = "Telegram WS Proxy",
            listenPort = 1080,
            targetWsServer = "wss://tg.example.com/ws",
            hostHeader = "tg.example.com",
            secret = "supersecret",
            isEnabled = true
        )

        assertEquals("tg_1", profile.id)
        assertEquals(1080, profile.listenPort)
        assertEquals("wss://tg.example.com/ws", profile.targetWsServer)
        assertEquals("tg.example.com", profile.hostHeader)
        assertEquals("supersecret", profile.secret)
        assertTrue(profile.isEnabled)
    }

    @Test
    fun testConnectionProfileCreation() {
        val profile = ConnectionProfile(
            id = "conn_1",
            name = "Full Protection Profile",
            mode = ConnectionMode.COMBINED_ALL,
            amneziaWgProfileId = "awg_1",
            zapretProfileId = "zap_1",
            tgWsProxyProfileId = "tg_1",
            isDefault = true
        )

        assertEquals("conn_1", profile.id)
        assertEquals(ConnectionMode.COMBINED_ALL, profile.mode)
        assertEquals("awg_1", profile.amneziaWgProfileId)
        assertEquals("zap_1", profile.zapretProfileId)
        assertEquals("tg_1", profile.tgWsProxyProfileId)
        assertTrue(profile.isDefault)
    }

    @Test
    fun testConnectionStateSealedClassAndStatus() {
        val states: List<ConnectionState> = listOf(
            ConnectionState.Disconnected,
            ConnectionState.Connecting(profileName = "Profile 1", progress = 0.5f),
            ConnectionState.Connected(profileName = "Profile 1"),
            ConnectionState.Disconnecting(profileName = "Profile 1"),
            ConnectionState.Error(message = "Network unreachable", cause = RuntimeException("Timeout"))
        )

        assertEquals(ConnectionStatus.DISCONNECTED, states[0].status)
        assertEquals(ConnectionStatus.CONNECTING, states[1].status)
        assertEquals(ConnectionStatus.CONNECTED, states[2].status)
        assertEquals(ConnectionStatus.DISCONNECTING, states[3].status)
        assertEquals(ConnectionStatus.ERROR, states[4].status)

        val errState = states[4] as ConnectionState.Error
        assertEquals("Network unreachable", errState.message)
        assertNotNull(errState.cause)
    }
}
