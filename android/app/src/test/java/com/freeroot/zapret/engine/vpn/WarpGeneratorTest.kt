package com.freeroot.zapret.engine.vpn

import com.freeroot.zapret.data.model.AmneziaWgProfile
import java.io.IOException
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WarpGeneratorTest {
    private val profile = AmneziaWgProfile(
        id = "imported",
        name = "WARP",
        endpoints = listOf("8.34.70.6:2408"),
        addresses = listOf("172.16.0.2/32"),
        privateKey = "private",
        publicKey = "public",
        allowedIPs = listOf("0.0.0.0/0")
    )

    @Test
    fun acceptsEndpointsFromImportedProfiles() {
        assertTrue(WarpGenerator.canReuse(profile))
        assertTrue(WarpGenerator.canReuse(profile.copy(
            endpoints = listOf("pl.llimonix.pw:1701", "[2606:4700:110::2]:2408"),
            allowedIPs = listOf("0.0.0.0/1", "128.0.0.0/1")
        )))
    }

    @Test
    fun rejectsInvalidEndpointsAndPartialRoutes() {
        assertFalse(WarpGenerator.canReuse(profile.copy(endpoints = emptyList())))
        assertFalse(WarpGenerator.canReuse(profile.copy(endpoints = listOf("8.34.70.6:65536"))))
        assertFalse(WarpGenerator.canReuse(profile.copy(endpoints = listOf("8.34.70.6:2408/path"))))
        assertFalse(WarpGenerator.canReuse(profile.copy(allowedIPs = listOf("0.0.0.0/1"))))
    }

    @Test
    fun externalRegistrationKeepsBothKeysAndTheIpv4Address() {
        val privateKey = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
        val publicKey = Base64.getEncoder().encodeToString(ByteArray(32) { 2 })
        val profile = WarpGenerationClient.parseRegistration(
            """{"success":true,"privKey":"$privateKey","peer_pub":"$publicKey","client_ipv4":"172.16.0.2/32"}"""
        )
        assertEquals(privateKey, profile.privateKey)
        assertEquals(publicKey, profile.publicKey)
        assertEquals(listOf("172.16.0.2/32"), profile.addresses)
        assertEquals(listOf("0.0.0.0/0"), profile.allowedIPs)
        assertTrue(WarpGenerator.canReuse(profile))
    }

    @Test
    fun externalRegistrationRejectsMalformedProfiles() {
        assertThrows(IOException::class.java) {
            WarpGenerationClient.parseRegistration("""{"success":true,"client_ipv4":"999.16.0.2"}""")
        }
        assertThrows(IOException::class.java) {
            WarpGenerationClient.parseRegistration(
                """{"success":true,"client_ipv4":"172.16.0.2","privKey":"invalid","peer_pub":"invalid"}"""
            )
        }
    }
}
