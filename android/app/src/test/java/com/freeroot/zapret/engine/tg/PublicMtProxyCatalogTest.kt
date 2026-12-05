package com.freeroot.zapret.engine.tg

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PublicMtProxyCatalogTest {
    @Test
    fun acceptsHexAndUrlSafeFakeTlsSecrets() {
        val key = ByteArray(16) { it.toByte() }
        val raw = byteArrayOf(0xee.toByte()) + key + "www.example.com".toByteArray()
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        val proxy = PublicMtProxyCatalog.parse("https://t.me/proxy?server=example.com&port=443&secret=$encoded")
        assertEquals("example.com:443", proxy?.address)
        assertEquals(raw.joinToString("") { "%02x".format(it) }, proxy?.secret)
        assertNotNull(PublicMtProxyCatalog.parse("tg://proxy?${proxy?.query}"))
    }

    @Test
    fun rejectsUnknownTransportAndInvalidParameters() {
        val key = "00".repeat(16)
        assertNull(PublicMtProxyCatalog.parse("tg://socks?server=example.com&port=443&secret=$key"))
        assertNull(PublicMtProxyCatalog.parse("tg://proxy?server=example.com&port=0&secret=$key"))
        assertNull(PublicMtProxyCatalog.parse("tg://proxy?server=example.com&port=443&secret=ff$key"))
    }
}
