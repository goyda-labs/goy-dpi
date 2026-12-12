package com.freeroot.zapret.engine.tg

import android.net.Network

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import com.freeroot.zapret.service.ZapretVpnService
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.SNIHostName

/**
 * Информация о результаты измерения задержки WSS реле Telegram Cloudflare.
 */
data class TgRelayInfo(
    val domain: String,
    val name: String = domain,
    val latencyMs: Int = -1,
    val isAvailable: Boolean = false,
    val isTesting: Boolean = false
)

/**
 * Каталог Telegram Cloudflare WSS реле и автоподбор наилучшего узла по RTT и WSS рукопожатию.
 * Воспроизводит логику бенчмаркинга реле из ZapretWidget (TgBridge.cs).
 */
object TgRelayAutoSelector {

    private const val TAG = "TgRelayAutoSelector"

    /**
     * Возвращает полный базовый каталог расшифрованных доменов Cloudflare WSS реле.
     */
    fun getRelayCatalog(): List<String> {
        return TgDomainCodec.getDecodedDomains()
    }

    /**
     * Измеряет RTT задержку (мс) и производит проверку WebSocket WSS рукопожатия для одного реле.
     * Возвращает задержку в мс, либо -1, если реле недоступно.
     */
    suspend fun measureRelayLatency(
        domain: String,
        timeoutMs: Int = 4000,
        socketProtector: ((Socket) -> Boolean)? = null,
        socksPort: Int? = null,
        resolveLocally: Boolean = false,
        network: Network? = null
    ): Int = withContext(Dispatchers.IO) {
        val cleanHost = domain.removePrefix("wss://")
            .removePrefix("ws://")
            .removePrefix("https://")
            .removePrefix("http://")
            .split("/")[0]
            .split(":")[0]
            .trim()

        if (cleanHost.isBlank()) return@withContext -1

        val host = if (cleanHost.startsWith("kws")) cleanHost else "kws2.$cleanHost"
        val start = System.nanoTime()
        try {
            openRelay(host, timeoutMs, socketProtector, socksPort, resolveLocally, network).use {
                return@withContext ((System.nanoTime() - start) / 1_000_000).toInt().coerceAtLeast(1)
            }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "$host: ${e.message}")
        }
        return@withContext -1
    }

    internal fun openRelay(
        host: String, timeoutMs: Int, protector: ((Socket) -> Boolean)?,
        socksPort: Int? = null, resolveLocally: Boolean = false, network: Network? = null
    ): SSLSocket {
        val externalVpn = socksPort == null && ZapretVpnService.hasExternalVpnForTelegram()
        val localPort = if (network == null)
            socksPort ?: 10808.takeIf { !externalVpn && ZapretVpnService.useByeDpiForTelegram() } else null
        val viaByeDpi = localPort != null
        val socket = if (localPort != null) Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", localPort)))
            else network?.socketFactory?.createSocket() ?: Socket()
        var stage = if (viaByeDpi) "ByeDPI SOCKS5" else "TCP/DNS"
        try {
            if (network == null && !viaByeDpi && !externalVpn) protector?.invoke(socket)
            socket.tcpNoDelay = true
            val localResolution = resolveLocally ||
                (socksPort == null && ZapretVpnService.requiresResolvedByeDpiTargets())
            val target = if (network != null) {
                InetSocketAddress(network.getByName(host), 443)
            } else if (viaByeDpi && !localResolution) {
                InetSocketAddress.createUnresolved(host, 443)
            } else {
                InetSocketAddress(host, 443)
            }
            socket.connect(target, timeoutMs)
            stage = if (viaByeDpi) "TLS через ByeDPI" else "TLS"
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val tls = factory.createSocket(socket, host, 443, true) as SSLSocket
            tls.soTimeout = timeoutMs
            tls.sslParameters = tls.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
                serverNames = listOf(SNIHostName(host))
            }
            tls.startHandshake()

            stage = "WebSocket"
            val keyBytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            val key = android.util.Base64.encodeToString(keyBytes, android.util.Base64.NO_WRAP)
            val request = "GET /apiws HTTP/1.1\r\nHost: $host\r\n" +
                "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\n" +
                "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: binary\r\n\r\n"
            tls.outputStream.write(request.toByteArray(Charsets.US_ASCII))
            tls.outputStream.flush()
            val headers = StringBuilder()
            while (headers.length < 8192 && !headers.endsWith("\r\n\r\n")) {
                val byte = tls.inputStream.read()
                if (byte < 0) break
                headers.append(byte.toChar())
            }
            val lines = headers.lineSequence().toList()
            val code = lines.first().split(' ').getOrNull(1)
            if (code != "101" || !headers.endsWith("\r\n\r\n")) {
                throw java.io.IOException("HTTP ${code ?: "без ответа"}")
            }
            val accept = lines.firstOrNull { it.substringBefore(':').equals("Sec-WebSocket-Accept", ignoreCase = true) }
                ?.substringAfter(':')?.trim()
            val digest = java.security.MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
            if (accept != android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP)) {
                throw java.io.IOException("неверный Sec-WebSocket-Accept")
            }
            val route = when {
                network != null || (!viaByeDpi && ZapretVpnService.usesOwnWarpForTelegram()) -> "WARP"
                viaByeDpi -> "ByeDPI"
                externalVpn -> "активный внешний VPN"
                else -> "системный маршрут"
            }
            Log.d(TAG, "$host: WebSocket 101 · $route")
            return tls
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw java.io.IOException("$stage: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    /**
     * Запускает параллельный автоподбор и тестирование всех Cloudflare WSS реле из каталога.
     * Возвращает список реле, отсортированный по доступности и наименьшей задержке (пинг мс).
     */
    suspend fun benchmarkRelays(
        onProgress: ((testedCount: Int, totalCount: Int, currentResult: TgRelayInfo) -> Unit)? = null,
        socketProtector: ((Socket) -> Boolean)? = null,
        network: Network? = null,
        socksPort: Int? = null
    ): List<TgRelayInfo> = withContext(Dispatchers.IO) {
        val catalog = getRelayCatalog()
        val total = catalog.size
        val results = mutableListOf<TgRelayInfo>()

        catalog.mapIndexed { _, domain ->
            async {
                val latency = measureRelayLatency(domain, 6500, socketProtector,
                    socksPort = socksPort, resolveLocally = socksPort != null, network = network)
                val info = TgRelayInfo(
                    domain = domain,
                    name = domain,
                    latencyMs = latency,
                    isAvailable = latency > 0,
                    isTesting = false
                )
                synchronized(results) {
                    results.add(info)
                    onProgress?.invoke(results.size, total, info)
                }
                info
            }
        }.awaitAll()

        results.sortedWith(
            compareBy(
                { !it.isAvailable },
                { if (it.latencyMs > 0) it.latencyMs else Int.MAX_VALUE }
            )
        )
    }

    /**
     * Выбирает наилучшее доступное реле с наименьшей задержкой.
     */
    fun selectBestRelay(testedRelays: List<TgRelayInfo>): String? {
        val available = testedRelays.filter { it.isAvailable && it.latencyMs > 0 }
            .sortedBy { it.latencyMs }
        return available.firstOrNull()?.domain
    }
}
