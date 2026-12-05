package com.freeroot.zapret.engine

import com.freeroot.zapret.data.model.AmneziaWgNoiseParams
import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.freeroot.zapret.engine.vpn.AmneziaWgManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AmneziaWgManagerTest {

    @Test
    fun testAmneziaWgProfileValidation() {
        val manager = AmneziaWgManager()
        val invalidProfile = AmneziaWgProfile(
            id = "w1",
            name = "Invalid",
            endpoints = emptyList(),
            addresses = listOf("10.8.0.2/32"),
            privateKey = "",
            publicKey = ""
        )
        assertFalse(manager.configureProfile(invalidProfile))

        val validProfile = AmneziaWgProfile(
            id = "w2",
            name = "Valid AmneziaWG",
            endpoints = listOf("192.0.2.1:51820"),
            addresses = listOf("10.8.0.2/32"),
            privateKey = "dGVzdF9wcml2YXRlX2tleQ==",
            publicKey = "dGVzdF9wdWJsaWNfa2V5"
        )
        assertTrue(manager.configureProfile(validProfile))
        assertNotNull(manager.getActiveProfile())
    }

    @Test
    fun testHandshakeNoiseGeneration() {
        val manager = AmneziaWgManager()
        val noiseParams = AmneziaWgNoiseParams(
            jc = 5,
            jmin = 20,
            jmax = 50,
            s1 = 15,
            s2 = 30,
            h1 = 1L,
            h2 = 2L,
            h3 = 3L,
            h4 = 4L
        )

        val noisePackets = manager.generateHandshakeNoisePackets(noiseParams)
        assertEquals(5, noisePackets.size)
        for (packet in noisePackets) {
            assertTrue(packet.size in 20..50)
        }
    }

    @Test
    fun testBuildWgConfigText() {
        val manager = AmneziaWgManager()
        val profile = AmneziaWgProfile(
            id = "w3",
            name = "Amnezia WG Config",
            endpoints = listOf("203.0.113.5:51820"),
            addresses = listOf("10.0.0.2/32"),
            privateKey = "PRIV_KEY",
            publicKey = "PUB_KEY",
            noiseParams = AmneziaWgNoiseParams(jc = 4, jmin = 40, jmax = 70)
        )

        val configText = manager.buildWgConfigText(profile)
        assertTrue(configText.contains("[Interface]"))
        assertTrue(configText.contains("PrivateKey = PRIV_KEY"))
        assertTrue(configText.contains("Jc = 4"))
        assertTrue(configText.contains("Jmin = 40"))
        assertTrue(configText.contains("Jmax = 70"))
        assertTrue(configText.contains("[Peer]"))
        assertTrue(configText.contains("PublicKey = PUB_KEY"))
    }
}
