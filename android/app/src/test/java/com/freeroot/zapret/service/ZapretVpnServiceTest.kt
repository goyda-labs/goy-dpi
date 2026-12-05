package com.freeroot.zapret.service

import com.freeroot.zapret.data.model.ConnectionState
import com.freeroot.zapret.data.model.ConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ZapretVpnServiceTest {

    @Test
    fun testConnectionStateRepositoryInitialization() {
        val repo = ZapretVpnService.connectionStateRepository
        assertNotNull(repo)
        assertEquals(ConnectionStatus.DISCONNECTED, repo.state.value.status)

        repo.updateState(ConnectionState.Connecting("Test Profile", 0.5f))
        assertEquals(ConnectionStatus.CONNECTING, repo.state.value.status)

        repo.updateState(ConnectionState.Connected("Test Profile", 1000L, 500L, 200L))
        assertEquals(ConnectionStatus.CONNECTED, repo.state.value.status)

        repo.updateState(ConnectionState.Disconnected)
        assertEquals(ConnectionStatus.DISCONNECTED, repo.state.value.status)
    }

    @Test
    fun testProtectSocketWithNullOrNoInstance() {
        val socket: java.net.Socket? = null
        val datagramSocket: java.net.DatagramSocket? = null
        org.junit.Assert.assertFalse(ZapretVpnService.protectSocket(socket))
        org.junit.Assert.assertFalse(ZapretVpnService.protectSocket(datagramSocket))
        org.junit.Assert.assertFalse(ZapretVpnService.protectSocket(123))
    }
}
