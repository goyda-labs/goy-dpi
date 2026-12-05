package com.freeroot.zapret.engine.tg

import com.freeroot.zapret.engine.dpi.useLocalSocks
import com.freeroot.zapret.service.ZapretVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class PublicMtProxy(val server: String, val port: Int, val secret: String) {
    val address: String get() = if (':' in server) "[$server]:$port" else "$server:$port"
    val query: String get() = "server=$server&port=$port&secret=$secret"
}

internal object PublicMtProxyCatalog {
    private const val URL = "https://raw.githubusercontent.com/SoliSpirit/mtproto/master/all_proxies.txt"
    private const val TIMEOUT = 7000
    private val random = SecureRandom()
    private val domain = Regex("(?=.{1,253}$)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+")
    private val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).followRedirects(false).build()

    suspend fun download(): List<PublicMtProxy> = withContext(Dispatchers.IO) {
        val client = ZapretVpnService.byeDpiDiagnosticPort()?.let { http.newBuilder().useLocalSocks(it).build() } ?: http
        client.newCall(Request.Builder().url(URL).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("GitHub · HTTP ${response.code}")
            val source = response.body.source()
            if (source.request(1024L * 1024 + 1)) throw IOException("Список слишком большой")
            source.readUtf8().lineSequence().take(2000).mapNotNull(::parse).distinct().toList()
                .ifEmpty { throw IOException("В списке нет подходящих MTProto-ссылок") }
        }
    }

    fun parse(line: String): PublicMtProxy? = runCatching {
        val uri = URI(line.trim())
        require((uri.scheme == "tg" && uri.host == "proxy") ||
            (uri.scheme == "https" && uri.host in setOf("t.me", "telegram.me") && uri.path == "/proxy"))
        val fields = uri.rawQuery.split('&').associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        val server = fields.getValue("server").removeSurrounding("[", "]").trimEnd('.').lowercase()
        require(domain.matches(server) || (':' in server && server.matches(Regex("[0-9a-f:.]+"))))
        val port = fields.getValue("port").toInt()
        require(port in 1..65535)
        val secret = fields.getValue("secret")
        require(secret.length in 20..540 && secret.matches(Regex("[a-zA-Z0-9_+/=-]+")))
        val bytes = decode(secret)
        require(bytes.size == 16 || (bytes.size == 17 && bytes[0] == 0xdd.toByte()) ||
            (bytes.size in 18..270 && bytes[0] == 0xee.toByte() &&
                domain.matches(bytes.copyOfRange(17, bytes.size).toString(Charsets.US_ASCII).lowercase())))
        PublicMtProxy(server, port, bytes.joinToString("") { "%02x".format(it) })
    }.getOrNull()

    private fun decode(secret: String): ByteArray =
        if (secret.length % 2 == 0 && secret.matches(Regex("[0-9a-fA-F]+"))) {
            secret.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        } else Base64.getDecoder().decode(secret.replace('-', '+').replace('_', '/'))

    suspend fun check(proxy: PublicMtProxy): Int? = withContext(Dispatchers.IO) {
        try {
            val start = System.nanoTime()
            val raw = decode(proxy.secret)
            val key = if (raw.size == 16) raw else raw.copyOfRange(1, 17)
            val fakeTls = raw.size > 17
            val address = InetAddress.getAllByName(proxy.server).firstOrNull(::publicAddress) ?: return@withContext null
            val route = ZapretVpnService.byeDpiDiagnosticPort()?.let {
                Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", it))
            } ?: Proxy.NO_PROXY
            Socket(route).use { socket ->
                fun remaining(): Int {
                    val ms = TIMEOUT - elapsed(start)
                    if (ms <= 0) throw IOException("timeout")
                    return ms
                }
                socket.connect(InetSocketAddress(address, proxy.port), remaining())
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                fun read(size: Int): ByteArray {
                    val bytes = ByteArray(size)
                    var offset = 0
                    while (offset < size) {
                        socket.soTimeout = remaining()
                        val count = input.read(bytes, offset, size - offset)
                        if (count < 0) throw IOException("EOF")
                        offset += count
                    }
                    return bytes
                }
                fun record(): Pair<ByteArray, ByteArray> {
                    val header = read(5)
                    val size = ((header[3].toInt() and 255) shl 8) or (header[4].toInt() and 255)
                    require(size <= 18000)
                    return header to read(size)
                }
                if (fakeTls) {
                    val hello = clientHello(raw.copyOfRange(17, raw.size), key)
                    output.write(hello)
                    val reply = ByteArrayOutputStream()
                    repeat(3) {
                        val (header, payload) = record()
                        reply.write(header)
                        reply.write(payload)
                    }
                    val data = reply.toByteArray()
                    if (data.size < 43 || data[0] != 0x16.toByte()) return@withContext null
                    val signature = data.copyOfRange(11, 43)
                    data.fill(0, 11, 43)
                    if (!MessageDigest.isEqual(signature, hmac(key, hello.copyOfRange(11, 43) + data))) {
                        return@withContext null
                    }
                }
                val init = ByteArray(64)
                do {
                    random.nextBytes(init)
                } while (init[0] == 0xef.toByte() || init.copyOfRange(4, 8).all { it == 0.toByte() } ||
                    init.copyOfRange(0, 4).toString(Charsets.ISO_8859_1) in setOf("HEAD", "POST", "GET ", "OPTI") ||
                    init[0] == 0x16.toByte() || init[0] == 0xdd.toByte() || init[0] == 0xee.toByte())
                val tag = if (raw.size == 16) 0xee.toByte() else 0xdd.toByte()
                init.fill(tag, 56, 60)
                init[60] = 2
                init[61] = 0
                val material = init.copyOfRange(8, 56)
                val encrypt = cipher(material, key)
                val decrypt = cipher(material.reversedArray(), key)
                encrypt.update(init).copyInto(init, 56, 56, 64)
                val nonce = ByteArray(16).also(random::nextBytes)
                val packet = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(40).putLong(0).putLong(System.currentTimeMillis() / 1000 shl 32)
                    .putInt(20).putInt(0xbe7e8ef1.toInt()).put(nonce).array()
                val outgoing = init + encrypt.update(packet)
                output.write(if (fakeTls) byteArrayOf(0x14, 3, 3, 0, 1, 1, 0x17, 3, 3) +
                    short(outgoing.size) + outgoing else outgoing)
                val received = ByteArrayOutputStream()
                while (received.size() < 44) {
                    if (fakeTls) {
                        val (header, payload) = record()
                        if (header[0] == 0x17.toByte() && payload.isNotEmpty()) received.write(decrypt.update(payload))
                    } else received.write(decrypt.update(read(44)))
                }
                val reply = ByteBuffer.wrap(received.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
                if (reply.int !in 56..4096 || reply.long != 0L) return@withContext null
                reply.long
                if (reply.int < 52 || reply.int != 0x05162463) return@withContext null
                val responseNonce = ByteArray(16).also { reply.get(it) }
                if (MessageDigest.isEqual(nonce, responseNonce)) elapsed(start) else null
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun publicAddress(ip: InetAddress): Boolean {
        if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isSiteLocalAddress || ip.isMulticastAddress) return false
        val bytes = ip.address
        val first = bytes[0].toInt() and 255
        val second = bytes[1].toInt() and 255
        return if (bytes.size == 4) first in 1..223 && !(first == 100 && second in 64..127) &&
            !(first == 198 && second in 18..19) else first in 0x20..0x3f
    }

    private fun elapsed(start: Long): Int = ((System.nanoTime() - start) / 1_000_000).toInt()
    private fun short(size: Int): ByteArray = byteArrayOf((size ushr 8).toByte(), size.toByte())
    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
    private fun cipher(material: ByteArray, key: ByteArray): Cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
        val digest = MessageDigest.getInstance("SHA-256").digest(material.copyOfRange(0, 32) + key)
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(digest, "AES"), IvParameterSpec(material.copyOfRange(32, 48)))
    }

    private fun clientHello(host: ByteArray, key: ByteArray): ByteArray {
        val extensions = ByteArrayOutputStream()
        DataOutputStream(extensions).apply {
            writeShort(0); writeShort(host.size + 5); writeShort(host.size + 3)
            writeByte(0); writeShort(host.size); write(host)
            write(byteArrayOf(0, 10, 0, 4, 0, 2, 0, 29, 0, 11, 0, 2, 1, 0))
            write(byteArrayOf(0, 13, 0, 8, 0, 6, 4, 3, 8, 4, 4, 1))
            write(byteArrayOf(0, 51, 0, 38, 0, 36, 0, 29, 0, 32))
            write(ByteArray(32).also(random::nextBytes))
            write(byteArrayOf(0, 43, 0, 3, 2, 3, 4))
        }
        val body = ByteArrayOutputStream()
        val stream = DataOutputStream(body)
        stream.writeShort(0x0303)
        stream.write(ByteArray(32))
        stream.writeByte(32)
        stream.write(ByteArray(32).also(random::nextBytes))
        val suites = listOf(0x1301, 0x1302, 0x1303, 0xc02b, 0xc02f, 0xc02c, 0xc030, 0xcca9, 0xcca8, 0xc013, 0xc014, 0x009c, 0x009d, 0x002f, 0x0035)
        stream.writeShort(suites.size * 2)
        suites.forEach(stream::writeShort)
        stream.writeShort(0x0100)
        val padding = 512 - 4 - body.size() - 2 - extensions.size() - 4
        if (padding >= 0) DataOutputStream(extensions).apply { writeShort(21); writeShort(padding); write(ByteArray(padding)) }
        stream.writeShort(extensions.size())
        extensions.writeTo(body)
        val payload = body.toByteArray()
        val hello = byteArrayOf(0x16, 3, 1) + short(payload.size + 4) + byteArrayOf(1, 0) + short(payload.size) + payload
        val digest = hmac(key, hello)
        val stamp = System.currentTimeMillis() / 1000
        repeat(4) { digest[28 + it] = (digest[28 + it].toInt() xor (stamp ushr (8 * it)).toInt()).toByte() }
        digest.copyInto(hello, 11)
        return hello
    }
}
