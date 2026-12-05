package com.freeroot.zapret.engine.dpi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsWireTest {
    @Test
    fun readsCompressedIpv4Answer() {
        val query = DnsWire.query("google.com")
        val response = dnsResponse(query)
        assertEquals(listOf("192.0.2.9"), DnsWire.answers(query, response).map { it.hostAddress })
    }

    @Test
    fun rejectsTruncatedAndMismatchedReplies() {
        val query = DnsWire.query("google.com")
        val response = dnsResponse(query)
        assertTrue(DnsWire.answers(query.copy(id = query.id xor 1), response).isEmpty())
        response[2] = 0x83.toByte()
        assertTrue(DnsWire.answers(query, response).isEmpty())
    }

    private fun dnsResponse(query: DnsWire.Query): ByteArray {
        val headerAndQuestion = query.bytes.clone().apply {
            this[2] = 0x81.toByte()
            this[3] = 0x80.toByte()
            this[7] = 1
        }
        val record = byteArrayOf(
            0xc0.toByte(), 0x0c, 0, 1, 0, 1, 0, 0, 0, 30, 0, 4, 192.toByte(), 0, 2, 9
        )
        return headerAndQuestion + record
    }
}
