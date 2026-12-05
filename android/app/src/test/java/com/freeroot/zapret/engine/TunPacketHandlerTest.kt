package com.freeroot.zapret.engine

import com.freeroot.zapret.engine.dpi.DpiBypassEngine
import com.freeroot.zapret.engine.vpn.TunPacketHandler
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class TunPacketHandlerTest {

    @Test
    fun testProcessNonIpPacketReturnsFalse() {
        val handler = TunPacketHandler(DpiBypassEngine())
        val output = ByteArrayOutputStream()
        val invalidPacket = byteArrayOf(0x00, 0x01, 0x02)

        val handled = handler.processTunPacket(invalidPacket, invalidPacket.size, output)
        assertFalse(handled)
    }

    @Test
    fun testProcessTcpSynPacketGeneratesSynAck() {
        val handler = TunPacketHandler(DpiBypassEngine())
        val output = ByteArrayOutputStream()

        // IPv4 TCP SYN Packet (10.0.0.2:12345 -> 1.1.1.1:80)
        val synPacket = ByteArray(40)
        synPacket[0] = 0x45.toByte() // IPv4, IHL 5
        synPacket[2] = 0x00.toByte()
        synPacket[3] = 40.toByte()   // Total length
        synPacket[8] = 64.toByte()   // TTL
        synPacket[9] = 6.toByte()    // Protocol TCP
        // Src IP: 10.0.0.2
        synPacket[12] = 10.toByte(); synPacket[13] = 0.toByte(); synPacket[14] = 0.toByte(); synPacket[15] = 2.toByte()
        // Dst IP: 1.1.1.1
        synPacket[16] = 1.toByte(); synPacket[17] = 1.toByte(); synPacket[18] = 1.toByte(); synPacket[19] = 1.toByte()

        // TCP Header (Src port 12345=0x3039, Dst port 80=0x0050)
        synPacket[20] = 0x30.toByte(); synPacket[21] = 0x39.toByte()
        synPacket[22] = 0x00.toByte(); synPacket[23] = 0x50.toByte()
        synPacket[32] = 0x50.toByte() // Data offset 5
        synPacket[33] = 0x02.toByte() // SYN flag

        val handled = handler.processTunPacket(synPacket, synPacket.size, output)
        assertTrue(handled)

        val writtenBytes = output.toByteArray()
        assertTrue(writtenBytes.isNotEmpty())
        // Written packet should be SYN-ACK (flags = 0x12)
        val tcpFlags = writtenBytes[33].toInt() and 0xFF
        assertTrue((tcpFlags and 0x12) == 0x12)

        handler.reset()
    }
}
