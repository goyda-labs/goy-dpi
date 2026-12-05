package com.freeroot.zapret.engine.tg

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

internal class TgMtprotoSession(header: ByteArray, secretHex: String) {
    private val secret = secretHex.removePrefix("dd").also { require(it.length == 32) }
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val clientIn = cipher(header.copyOfRange(8, 56), secret)
    private val clientOut = cipher(header.copyOfRange(8, 56).reversedArray(), secret)
    private val plaintext = clientIn.update(header)
    private val tag = plaintext.copyOfRange(56, 60)
    private val signedDc = ((plaintext[60].toInt() and 0xff) or (plaintext[61].toInt() shl 8)).toShort().toInt()
    val dc = abs(signedDc).let { if (it == 203) 2 else it }
    val media = signedDc < 0
    val relayHeader = ByteArray(64)
    private val relayIn: Cipher
    private val relayOut: Cipher
    private var pending = ByteArray(0)
    private var pendingCipher = ByteArray(0)

    init {
        require(dc in 1..5 && (tag[0].toInt() and 0xff) in setOf(0xef, 0xee, 0xdd) && tag.all { it == tag[0] }) {
            "Неверный заголовок MTProto или секрет"
        }
        val random = SecureRandom()
        do {
            random.nextBytes(relayHeader)
        } while (relayHeader[0] == 0xef.toByte() || relayHeader.copyOfRange(4, 8).all { it == 0.toByte() } ||
            relayHeader.copyOfRange(0, 4).toList() in reservedPrefixes)
        val data = relayHeader.copyOf()
        tag.copyInto(data, 56)
        plaintext.copyInto(data, 60, 60, 62)
        relayOut = cipher(relayHeader.copyOfRange(8, 56))
        relayIn = cipher(relayHeader.copyOfRange(8, 56).reversedArray())
        relayOut.update(data).copyInto(relayHeader, 56, 56, 64)
    }

    fun upstream(buffer: ByteArray, size: Int): List<ByteArray> {
        val plain = clientIn.update(buffer, 0, size)
        pending += plain
        pendingCipher += relayOut.update(plain)
        val out = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < pending.size) {
            val remaining = pending.size - offset
            val headerSize: Int
            val payloadSize: Int
            val first = pending[offset].toInt() and 0x7f
            if (tag[0] == 0xef.toByte() && first != 0x7f) {
                headerSize = 1
                payloadSize = first * 4
            } else {
                if (remaining < 4) break
                headerSize = 4
                fun byte(i: Int) = pending[offset + i].toInt() and 0xff
                payloadSize = if (tag[0] == 0xef.toByte())
                    (byte(1) or (byte(2) shl 8) or (byte(3) shl 16)) * 4
                else byte(0) or (byte(1) shl 8) or (byte(2) shl 16) or ((byte(3) and 0x7f) shl 24)
            }
            require(payloadSize in 1..(16 * 1024 * 1024)) { "Некорректный кадр MTProto" }
            val frameSize = headerSize + payloadSize
            if (frameSize > remaining) break
            out.add(pendingCipher.copyOfRange(offset, offset + frameSize))
            offset += frameSize
        }
        if (offset > 0) {
            pending = pending.copyOfRange(offset, pending.size)
            pendingCipher = pendingCipher.copyOfRange(offset, pendingCipher.size)
        }
        return out
    }

    fun downstream(data: ByteArray, onTransportError: (Int) -> Unit = {}): ByteArray {
        val plain = relayIn.update(data)
        val prefix = if (tag[0] == 0xef.toByte()) 1 else 4
        if (plain.size in (prefix + 4)..(prefix + 19)) {
            val envelope = if (prefix == 1) (plain[0].toInt() and 0x7f) * 4 else littleEndianInt(plain, 0)
            if (envelope == plain.size - prefix) {
                val code = littleEndianInt(plain, prefix)
                if (code in setOf(-403, -404, -429, -444)) onTransportError(-code)
            }
        }
        return clientOut.update(plain)
    }

    private fun littleEndianInt(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xff) or ((data[offset + 1].toInt() and 0xff) shl 8) or
            ((data[offset + 2].toInt() and 0xff) shl 16) or (data[offset + 3].toInt() shl 24)

    private fun cipher(material: ByteArray, secret: ByteArray? = null): Cipher {
        val rawKey = material.copyOfRange(0, 32)
        val key = if (secret == null) rawKey else MessageDigest.getInstance("SHA-256").digest(rawKey + secret)
        return Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(material.copyOfRange(32, 48)))
        }
    }

    companion object {
        private val reservedPrefixes = listOf("HEAD", "POST", "GET ", "OPTI").map { it.toByteArray().toList() } +
            listOf(List(4) { 0xee.toByte() }, List(4) { 0xdd.toByte() }, listOf<Byte>(0x16, 3, 1, 2))
    }
}
