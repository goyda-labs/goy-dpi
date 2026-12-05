package com.freeroot.zapret.data

import com.freeroot.zapret.data.local.entity.AmneziaWgProfileEntity
import com.freeroot.zapret.data.local.entity.ConnectionProfileEntity
import com.freeroot.zapret.data.local.entity.Converters
import com.freeroot.zapret.data.local.entity.TgWsProxyProfileEntity
import com.freeroot.zapret.data.local.entity.ZapretProfileEntity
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
import com.freeroot.zapret.data.repository.ConnectionStateRepositoryImpl
import org.junit.Assert.assertEquals
import org.junit.Test

class RepositoryTest {

    @Test
    fun testConnectionStateRepositoryUpdates() {
        val repo = ConnectionStateRepositoryImpl()
        assertEquals(ConnectionStatus.DISCONNECTED, repo.state.value.status)

        repo.updateState(ConnectionState.Connecting(profileName = "My Profile"))
        assertEquals(ConnectionStatus.CONNECTING, repo.state.value.status)
        assertEquals("My Profile", (repo.state.value as ConnectionState.Connecting).profileName)

        repo.updateState(ConnectionState.Connected(profileName = "My Profile"))
        assertEquals(ConnectionStatus.CONNECTED, repo.state.value.status)

        repo.updateState(ConnectionState.Error(message = "Connection Failed"))
        assertEquals(ConnectionStatus.ERROR, repo.state.value.status)
        assertEquals("Connection Failed", (repo.state.value as ConnectionState.Error).message)
    }

    @Test
    fun testAmneziaWgEntityMapping() {
        val domain = AmneziaWgProfile(
            id = "awg_test",
            name = "Test AWG",
            endpoints = listOf("1.2.3.4:51820"),
            addresses = listOf("10.0.0.1/32"),
            privateKey = "priv",
            publicKey = "pub",
            presharedKey = "psk",
            dnsServers = listOf("8.8.8.8"),
            mtu = 1400,
            noiseParams = AmneziaWgNoiseParams(jc = 8, jmin = 10, jmax = 20, s1 = 30, s2 = 40, h1 = 100L, h2 = 200L, h3 = 300L, h4 = 400L)
        )

        val entity = AmneziaWgProfileEntity.fromDomain(domain)
        val mappedDomain = entity.toDomain()

        assertEquals(domain, mappedDomain)
    }

    @Test
    fun testZapretEntityMapping() {
        val domain = ZapretProfile(
            id = "zap_test",
            name = "Test Zapret",
            strategyMode = StrategyMode.HYBRID,
            splitPosition = 2,
            ttl = 10,
            fakePacketParams = FakePacketParams(fakeTtl = 5, fakeSize = 64, fakePayloadHex = "aabb", repeats = 3),
            hostList = listOf("example.com"),
            customCommandFlags = "--flags",
            isEnabled = true
        )

        val entity = ZapretProfileEntity.fromDomain(domain)
        val mappedDomain = entity.toDomain()

        assertEquals(domain, mappedDomain)
    }

    @Test
    fun testTgWsProxyEntityMapping() {
        val domain = TgWsProxyProfile(
            id = "tg_test",
            name = "Test TG WS",
            listenPort = 8080,
            targetWsServer = "wss://server.com",
            hostHeader = "server.com",
            secret = "secret123",
            isEnabled = true
        )

        val entity = TgWsProxyProfileEntity.fromDomain(domain)
        val mappedDomain = entity.toDomain()

        assertEquals(domain, mappedDomain)
    }

    @Test
    fun testConnectionProfileEntityMapping() {
        val domain = ConnectionProfile(
            id = "conn_test",
            name = "Test Conn Profile",
            mode = ConnectionMode.VPN_WITH_ZAPRET,
            amneziaWgProfileId = "awg_test",
            zapretProfileId = "zap_test",
            tgWsProxyProfileId = null,
            isDefault = true
        )

        val entity = ConnectionProfileEntity.fromDomain(domain)
        val mappedDomain = entity.toDomain()

        assertEquals(domain, mappedDomain)
    }

    @Test
    fun testRoomConverters() {
        val converters = Converters()
        val list = listOf("a", "b", "c")
        val json = converters.fromStringList(list)
        val parsedList = converters.toStringList(json)

        assertEquals(list, parsedList)

        assertEquals(StrategyMode.HYBRID, converters.toStrategyMode(converters.fromStrategyMode(StrategyMode.HYBRID)))
        assertEquals(ConnectionMode.COMBINED_ALL, converters.toConnectionMode(converters.fromConnectionMode(ConnectionMode.COMBINED_ALL)))
    }
}
