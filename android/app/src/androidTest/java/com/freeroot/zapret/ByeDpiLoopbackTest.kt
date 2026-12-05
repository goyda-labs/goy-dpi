package com.freeroot.zapret

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.freeroot.zapret.engine.dpi.CiadpiProcess
import com.freeroot.zapret.engine.dpi.NativeByeDpi
import com.freeroot.zapret.engine.dpi.StrategyAutoSelector
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ByeDpiLoopbackTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test
    fun allCatalogProfilesAcceptSocksConnectionsAfterRestart() {
        val profiles = StrategyAutoSelector(instrumentation.targetContext).presetStrategies
        val proxy = NativeByeDpi(instrumentation.targetContext)
        repeat(2) {
            for (profile in profiles) {
                val port = ServerSocket(0, 1, loopback).use { it.localPort }
                try {
                    assertTrue(profile.name, proxy.start(profile.strategy, port))
                    openSocksClient(port).close()
                } finally {
                    proxy.stop()
                }
                assertFalse(profile.name, proxy.running())
            }
        }
    }

    @Test
    fun defaultNativeProfileForwardsLocalTraffic() {
        val profile = StrategyAutoSelector(instrumentation.targetContext).presetStrategies.single {
            it.strategy.customFlags == CiadpiProcess.PROFILE_FLAGS
        }
        val proxy = NativeByeDpi(instrumentation.targetContext)
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        try {
            assertTrue(profile.name, proxy.start(profile.strategy, port))
            ServerSocket(0, 1, loopback).use { target ->
                target.soTimeout = 3000
                openSocksClient(port).use { client ->
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    output.write(
                        byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1,
                            (target.localPort shr 8).toByte(), target.localPort.toByte())
                    )
                    target.accept().use { server ->
                        server.soTimeout = 3000
                        val response = ByteArray(10)
                        input.readFully(response)
                        assertEquals(0, response[1].toInt())

                        val expected = "probe".toByteArray()
                        val payload = ByteArray(expected.size)
                        output.write(expected)
                        DataInputStream(server.getInputStream()).readFully(payload)
                        assertArrayEquals(expected, payload)

                        server.getOutputStream().write(payload)
                        input.readFully(payload)
                        assertArrayEquals(expected, payload)
                    }
                }
            }
        } finally {
            proxy.stop()
        }
        assertFalse(profile.name, proxy.running())
    }

    private fun openSocksClient(port: Int): Socket {
        val client = Socket()
        try {
            client.soTimeout = 3000
            client.connect(InetSocketAddress(loopback, port), 3000)
            client.getOutputStream().write(byteArrayOf(5, 1, 0))
            val greeting = ByteArray(2)
            DataInputStream(client.getInputStream()).readFully(greeting)
            assertArrayEquals(byteArrayOf(5, 0), greeting)
            return client
        } catch (error: Throwable) {
            client.close()
            throw error
        }
    }
}
