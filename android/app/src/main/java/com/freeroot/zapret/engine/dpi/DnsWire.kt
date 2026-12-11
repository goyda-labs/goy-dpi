package com.freeroot.zapret.engine.dpi

import android.net.InetAddresses
import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.random.Random

internal object DnsWire {
    data class Query(val id: Int, val hostname: String, val type: Int, val bytes: ByteArray)

    fun ipLiteral(value: String): InetAddress? {
        val address = value.trim()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return runCatching { InetAddresses.parseNumericAddress(address) }.getOrNull()
        }
        val literal = address.removeSurrounding("[", "]")
        val family = if (':' in literal) OsConstants.AF_INET6 else OsConstants.AF_INET
        return Os.inet_pton(family, literal)
    }

    fun ipv4Literal(value: String): Inet4Address? = ipLiteral(value) as? Inet4Address

    fun query(hostname: String, type: Int = 1): Query {
        val host = hostname.trimEnd('.').lowercase()
        val id = Random.nextInt(65536)
        val payload = ByteArrayOutputStream()
        DataOutputStream(payload).use { stream ->
            stream.writeShort(id)
            stream.writeShort(0x0100)
            stream.writeShort(1)
            repeat(3) { stream.writeShort(0) }
            for (label in host.split('.')) {
                require(label.length in 1..63 && label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' })
                stream.writeByte(label.length)
                stream.write(label.toByteArray(Charsets.US_ASCII))
            }
            stream.writeByte(0)
            stream.writeShort(type)
            stream.writeShort(1)
        }
        return Query(id, host, type, payload.toByteArray())
    }

    fun udp(resolver: InetAddress, query: Query, timeoutMs: Int): List<InetAddress> =
        DatagramSocket().use { socket ->
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(resolver, 53))
            socket.send(DatagramPacket(query.bytes, query.bytes.size))
            val reply = DatagramPacket(ByteArray(4096), 4096)
            socket.receive(reply)
            answers(query, reply.data.copyOf(reply.length))
        }

    fun answers(query: Query, data: ByteArray): List<InetAddress> {
        val reader = MessageReader(data)
        if (data.size < 12 || reader.u16(0) != query.id || reader.u16(4) != 1) return emptyList()
        val flags = reader.u16(2)
        if (flags and 0xFA0F != 0x8000) return emptyList() // Response, standard opcode, complete and NOERROR.
        val (question, end) = reader.name(12)
        if (question != query.hostname || reader.u16(end) != query.type || reader.u16(end + 2) != 1) {
            return emptyList()
        }
        var offset = end + 4
        val records = mutableListOf<Triple<String, Int, ByteArray>>()
        val aliases = mutableMapOf<String, String>()
        repeat(reader.u16(6)) {
            val (owner, afterName) = reader.name(offset)
            val type = reader.u16(afterName)
            val recordClass = reader.u16(afterName + 2)
            val length = reader.u16(afterName + 8)
            val rdata = afterName + 10
            offset = rdata + length
            require(offset <= data.size)
            if (recordClass == 1 && type == 5) {
                val (alias, afterAlias) = reader.name(rdata)
                require(afterAlias == offset)
                aliases[owner] = alias
            }
            if (recordClass == 1 && ((type == 1 && length == 4) || (type == 28 && length == 16))) {
                records += Triple(owner, type, data.copyOfRange(rdata, offset))
            }
        }
        val names = mutableSetOf(query.hostname)
        var current = query.hostname
        while (true) {
            val next = aliases[current] ?: break
            if (!names.add(next)) break
            current = next
        }
        return records.filter { it.first in names && it.second == query.type }
            .map { InetAddress.getByAddress(it.third) }.distinct()
    }

    private class MessageReader(private val bytes: ByteArray) {
        private fun u8(offset: Int): Int = bytes[offset].toInt() and 0xff
        fun u16(offset: Int): Int = u8(offset) shl 8 or u8(offset + 1)

        fun name(start: Int): Pair<String, Int> {
            val labels = mutableListOf<String>()
            var offset = start
            var end = -1
            repeat(128) {
                val length = u8(offset++)
                if (length == 0) return labels.joinToString(".").lowercase() to if (end >= 0) end else offset
                if (length and 0xc0 == 0xc0) {
                    val pointer = ((length and 0x3f) shl 8) or u8(offset++)
                    require(pointer < offset - 2)
                    if (end < 0) end = offset
                    offset = pointer
                } else {
                    require(length in 1..63 && offset + length <= bytes.size)
                    labels += String(bytes, offset, length, Charsets.US_ASCII)
                    offset += length
                }
            }
            error("DNS name exceeded maximum labels")
        }
    }
}
