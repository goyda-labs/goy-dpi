package com.freeroot.zapret.engine.dpi

import android.content.Context
import com.freeroot.zapret.service.ZapretVpnService
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.URI
import java.net.UnknownHostException
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.min

data class DnsResolverItem(
    val name: String,
    val address: String,
    val protocol: String,
    val isSmartDns: Boolean
)

data class DnsResolverTestResult(
    val name: String,
    val address: String,
    val protocol: String,
    val isSmartDns: Boolean,
    val medianLatencyMs: Int,
    val stabilityPercent: Float,
    val isWorking: Boolean,
    val supported: Boolean = true,
    val chatGptHttp: Int? = null,
    val chatGptCountry: String? = null,
    val geminiHttp: Int? = null
) {
    val canApply: Boolean get() =
        supported && protocol == "UDP IPv4" && stabilityPercent == 100f && isWorking
    val smartRouteVerified: Boolean get() =
        chatGptHttp == 200 && chatGptCountry != null && chatGptCountry != "RU" &&
            (geminiHttp ?: 0) in 200..299
}

data class ServiceAccessResult(
    val serviceName: String,
    val url: String,
    val status: Boolean,
    val httpCode: Int,
    val latencyMs: Int,
    val browserChallenge: Boolean = false,
    val downloadBytes: Long? = null
) {
    val displayName: String get() = if (serviceName == "Telegram") "Telegram Web" else serviceName
    val statusText: String get() = when {
        downloadBytes != null && httpCode in 200..299 -> "$downloadBytes/$YOUTUBE_PROBE_BYTES Б"
        status -> "$latencyMs мс"
        browserChallenge -> "Проверка браузера"
        httpCode > 0 -> "HTTP $httpCode"
        else -> "Нет ответа"
    }
}

data class ServiceDiagnostics(val results: List<ServiceAccessResult>, val route: String, val checkedAt: String) {
    val summary: String get() = "$route · $checkedAt"
}

class SmartDnsTester {

    internal suspend fun hasInternet(): Boolean = withContext(Dispatchers.IO) {
        val check = client.newBuilder().callTimeout(4, TimeUnit.SECONDS).followRedirects(false)
            .connectionPool(okhttp3.ConnectionPool()).build()
        try {
            listOf("https://one.one.one.one/cdn-cgi/trace", "https://www.google.com/generate_204").map { url ->
                async {
                    try {
                        check.newCall(Request.Builder().url(url).build()).execute().use { it.code > 0 }
                    } catch (_: java.io.IOException) { false }
                }
            }.awaitAll().any { it }
        } finally { check.connectionPool.evictAll() }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .build()

    private val dnsHttpClient = client.newBuilder()
        .callTimeout(DNS_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    val targetServices = listOf(
        Pair("ChatGPT", "https://chatgpt.com"),
        Pair("Claude AI", "https://claude.ai"),
        Pair("Google Gemini", "https://gemini.google.com"),
        Pair("Qwen AI", "https://chat.qwenlm.ai"),
        Pair("DeepSeek", "https://chat.deepseek.com"),
        Pair("Telegram", "https://telegram.org"),
        Pair("YouTube", "https://www.youtube.com"),
        Pair("Discord", "https://discord.com")
    )

    fun loadResolversFromAssets(context: Context?): List<DnsResolverItem> {
        val list = mutableListOf<DnsResolverItem>()
        val seen = mutableSetOf<String>()

        if (context != null) {
            try {
                context.assets.open("dns-catalog.tsv").use { inputStream ->
                    BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
                        reader.forEachLine { rawLine ->
                            val line = rawLine.trim()
                            if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                            val parts = line.split("\t")
                            if (parts.size >= 2) {
                                val name = parts[0].trim()
                                val addr = parts[1].trim()
                                if (addr.isNotEmpty() && seen.add(addr)) {
                                    val isSmart = parts.getOrNull(2)?.trim()?.equals("Smart", ignoreCase = true) == true
                                    val proto = detectProtocol(addr)
                                    list.add(DnsResolverItem(name, addr, proto, isSmart))
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        if (list.isEmpty()) {
            list.addAll(getBuiltInFallbackResolvers())
        }
        return nameResolvers(list)
    }

    private fun nameResolvers(resolvers: List<DnsResolverItem>): List<DnsResolverItem> {
        fun key(name: String) = name.lowercase(Locale.ROOT)
        val names = resolvers.groupingBy { key(it.name) }.eachCount()
        val labeled = resolvers.map { resolver ->
            val suffix = when {
                names.getValue(key(resolver.name)) < 2 || resolver.protocol == "UDP IPv4" -> ""
                resolver.protocol == "UDP IPv6" -> "IPv6"
                resolver.address.startsWith("quic://", ignoreCase = true) -> "DoQ"
                resolver.address.startsWith("sdns://", ignoreCase = true) -> "DNSCrypt"
                resolver.address.startsWith("h3://", ignoreCase = true) -> "DoH3"
                else -> resolver.protocol
            }
            if (suffix.isBlank() || resolver.name.endsWith(" $suffix", ignoreCase = true)) resolver
            else resolver.copy(name = "${resolver.name} $suffix")
        }
        val totals = labeled.groupingBy { key(it.name) }.eachCount()
        val numbered = mutableMapOf<String, Int>()
        return labeled.map { resolver ->
            val name = key(resolver.name)
            if (totals.getValue(name) < 2) resolver else {
                val number = numbered.getOrDefault(name, 0) + 1
                numbered[name] = number
                resolver.copy(name = "${resolver.name} № $number")
            }
        }
    }

    private fun detectProtocol(addr: String): String {
        return when {
            addr.startsWith("https://", ignoreCase = true) -> "DoH"
            addr.startsWith("tls://", ignoreCase = true) -> "DoT"
            addr.startsWith("quic://", ignoreCase = true) || addr.startsWith("sdns://", ignoreCase = true) ||
                addr.startsWith("h3://", ignoreCase = true) -> "QUIC"
            addr.contains(":") -> "UDP IPv6"
            else -> "UDP IPv4"
        }
    }

    private fun getBuiltInFallbackResolvers(): List<DnsResolverItem> {
        return listOf(
            DnsResolverItem("Comss.one DNS", "https://dns.comss.one/dns-query", "DoH", true),
            DnsResolverItem("Comss.one DNS", "83.220.169.155", "UDP IPv4", true),
            DnsResolverItem("GeoHide EU", "45.13.237.213", "UDP IPv4", true),
            DnsResolverItem("GeoHide EU", "https://eu.geohide.ru/dns-query", "DoH", true),
            DnsResolverItem("GeoHide US", "192.255.159.241", "UDP IPv4", true),
            DnsResolverItem("Без межаў DNS", "https://dns.bezmezhau.com/dns-query", "DoH", true),
            DnsResolverItem("Zapret DNS", "https://dns.zapret.moe/dns-query", "DoH", true),
            DnsResolverItem("Malw.link DNS", "179.254.166.171", "UDP IPv4", true),
            DnsResolverItem("Astracat DNS", "https://dns.astracat.ru/dns-query", "DoH", true),
            DnsResolverItem("Cloudflare (1.1.1.1)", "1.1.1.1", "UDP IPv4", false),
            DnsResolverItem("Cloudflare DoH", "https://cloudflare-dns.com/dns-query", "DoH", false),
            DnsResolverItem("Google Public DNS", "8.8.8.8", "UDP IPv4", false),
            DnsResolverItem("Google DoH", "https://dns.google/dns-query", "DoH", false),
            DnsResolverItem("Quad9 DNS", "9.9.9.9", "UDP IPv4", false),
            DnsResolverItem("Quad9 DoH", "https://dns.quad9.net/dns-query", "DoH", false),
            DnsResolverItem("AdGuard DNS", "94.140.14.14", "UDP IPv4", false),
            DnsResolverItem("AdGuard DoH", "https://dns.adguard-dns.com/dns-query", "DoH", false),
            DnsResolverItem("Yandex Safe", "77.88.8.8", "UDP IPv4", false)
        )
    }

    suspend fun testAllResolvers(
        context: Context?,
        onProgress: ((tested: Int, total: Int) -> Unit)? = null
    ): List<DnsResolverTestResult> = withContext(Dispatchers.IO) {
        val allItems = loadResolversFromAssets(context)
        val total = allItems.size
        val results = mutableListOf<DnsResolverTestResult>()
        var testedCount = 0

        val chunkSize = 25
        val chunks = allItems.chunked(chunkSize)

        for (chunk in chunks) {
            val chunkResults = chunk.map { item ->
                async { testSingleResolver(item) }
            }.awaitAll()
            results.addAll(chunkResults)
            testedCount += chunk.size
            onProgress?.invoke(min(testedCount, total), total)
        }

        val smartCandidates = results.filter { it.isSmartDns && it.canApply }
        val testedSmartRoutes = smartCandidates.chunked(8).flatMap { group ->
            group.map { item -> async { testSmartRoute(item) } }.awaitAll()
        }.associateBy(DnsResolverTestResult::address)
        results.map { testedSmartRoutes[it.address] ?: it }
    }

    private suspend fun testSmartRoute(item: DnsResolverTestResult): DnsResolverTestResult =
        kotlinx.coroutines.coroutineScope {
            val resolver = requireNotNull(DnsWire.ipv4Literal(item.address))
            val builder = client.newBuilder()
                .connectionPool(okhttp3.ConnectionPool())
                .callTimeout(8, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .dns { host ->
                    DnsWire.udp(resolver, DnsWire.query(host), DNS_TIMEOUT_MS)
                        .takeIf { it.isNotEmpty() } ?: throw UnknownHostException(host)
                }
            ZapretVpnService.byeDpiDiagnosticPort()?.let { builder.useLocalSocks(it) }
            val serviceClient = builder.build()
            try {
                val chat = async {
                    runCatching {
                        val req = Request.Builder().url("https://chatgpt.com/cdn-cgi/trace").build()
                        serviceClient.newCall(req).execute().use { response ->
                            val source = response.body.source()
                            val country = if (response.code == 200 && !source.request(8193)) {
                                source.readUtf8().lineSequence().firstOrNull { it.startsWith("loc=") }
                                    ?.substringAfter('=')?.takeIf { it.matches(Regex("[A-Z]{2}")) }
                            } else {
                                null
                            }
                            response.code to country
                        }
                    }.getOrDefault(0 to null)
                }
                val gemini = async {
                    runCatching {
                        val req = Request.Builder().url("https://gemini.google.com/").build()
                        serviceClient.newCall(req).execute().use { it.code }
                    }.getOrDefault(0)
                }
                val chatResult = chat.await()
                item.copy(chatGptHttp = chatResult.first, chatGptCountry = chatResult.second, geminiHttp = gemini.await())
            } finally {
                serviceClient.connectionPool.evictAll()
            }
        }

    suspend fun testAllServices(context: Context): ServiceDiagnostics = withContext(Dispatchers.IO) {
        val port = ZapretVpnService.byeDpiDiagnosticPort()
        val activeDns = ZapretVpnService.byeDpiDiagnosticDns()
        val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
        val route = when {
            port != null -> "ByeDPI"
            manager.getNetworkCapabilities(manager.activeNetwork)
                ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true -> "Системный VPN"
            else -> "Напрямую"
        }
        val builder = client.newBuilder().callTimeout(6, TimeUnit.SECONDS)
            .connectionPool(okhttp3.ConnectionPool())
        if (port != null) {
            builder.useLocalSocks(port).dns { host ->
                val query = DnsWire.query(host)
                activeDns.firstNotNullOfOrNull { address ->
                    runCatching { DnsWire.udp(address, query, DNS_TIMEOUT_MS) }.getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                } ?: throw UnknownHostException(host)
            }
        }
        val serviceClient = builder.build()
        val youTubeClient = serviceClient.newBuilder().useYouTubeTls().apply {
            if (port != null) useLocalSocks(port, resolveAtProxy = true)
        }.build()
        try {
            val thumbnail = async {
                val probe = probeYouTubeThumbnail(youTubeClient)
                ServiceAccessResult("Превью YouTube", YOUTUBE_THUMBNAIL_URL, probe.complete,
                    probe.httpCode, probe.latencyMs, downloadBytes = probe.bytes)
            }
            val results = targetServices.map { (name, url) ->
                async { testSingleService(name, url, if (name == "YouTube") youTubeClient else serviceClient) }
            }.awaitAll().toMutableList()
            results.add(results.indexOfFirst { it.serviceName == "YouTube" } + 1, thumbnail.await())
            ServiceDiagnostics(results, route, java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")))
        } finally {
            if (port != null) serviceClient.connectionPool.evictAll()
        }
    }

    private fun testSingleResolver(item: DnsResolverItem): DnsResolverTestResult {
        val supported = item.protocol != "QUIC"
        val domains = listOf("google.com", "chatgpt.com")
        val latencies = if (!supported) emptyList() else domains.mapNotNull { domain ->
            val start = System.nanoTime()
            val addresses = runCatching {
                val query = DnsWire.query(domain)
                when (item.protocol) {
                    "DoH" -> testDoH(item.address, query)
                    "DoT" -> testDoT(item.address, query)
                    else -> DnsWire.udp(requireNotNull(DnsWire.ipLiteral(item.address)), query, DNS_TIMEOUT_MS)
                }
            }.getOrDefault(emptyList())
            if (addresses.isEmpty()) null else ((System.nanoTime() - start) / 1_000_000).toInt()
        }.sorted()
        val median = when (latencies.size) {
            0 -> -1
            1 -> latencies.first()
            else -> (latencies.first() + latencies.last()) / 2
        }
        return DnsResolverTestResult(
            name = item.name,
            address = item.address,
            protocol = item.protocol,
            isSmartDns = item.isSmartDns,
            medianLatencyMs = median,
            stabilityPercent = latencies.size * 100f / domains.size,
            isWorking = latencies.isNotEmpty(),
            supported = supported
        )
    }

    private fun testDoH(url: String, query: DnsWire.Query): List<InetAddress> {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-message")
            .post(query.bytes.toRequestBody("application/dns-message".toMediaType()))
            .build()
        return dnsHttpClient.newCall(request).execute().use { reply ->
            val body = reply.body
            val contentType = body.contentType()
            if (!reply.isSuccessful || contentType?.type != "application" || contentType.subtype != "dns-message") {
                return@use emptyList()
            }
            val source = body.source()
            if (source.request(4097)) emptyList() else DnsWire.answers(query, source.readByteArray())
        }
    }

    private fun testDoT(endpoint: String, query: DnsWire.Query): List<InetAddress> {
        val uri = URI(endpoint)
        val host = requireNotNull(uri.host)
        val port = if (uri.port > 0) uri.port else 853
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        return Socket().use { plain ->
            plain.connect(InetSocketAddress(host, port), DNS_TIMEOUT_MS)
            (factory.createSocket(plain, host, port, true) as SSLSocket).use { socket ->
                socket.soTimeout = DNS_TIMEOUT_MS
                socket.sslParameters = socket.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                    serverNames = listOf(SNIHostName(host))
                }
                socket.startHandshake()
                val output = DataOutputStream(socket.getOutputStream())
                output.writeShort(query.bytes.size)
                output.write(query.bytes)
                output.flush()
                val input = DataInputStream(socket.getInputStream())
                val size = input.readUnsignedShort()
                require(size in 12..4096)
                val response = ByteArray(size).also(input::readFully)
                DnsWire.answers(query, response)
            }
        }
    }

    private fun testSingleService(name: String, url: String, serviceClient: OkHttpClient): ServiceAccessResult {
        val start = System.nanoTime()
        return try {
            val request = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()

            serviceClient.newCall(request).execute().use { response ->
                val elapsed = ((System.nanoTime() - start) / 1_000_000).toInt()
                val code = response.code
                val isSuccessHttpCode = code in 200..399
                val bodySnippet = try {
                    val source = response.body.source()
                    source.request(1000)
                    source.buffer.clone().readUtf8(minOf(1000L, source.buffer.size))
                } catch (_: Exception) { "" }

                val browserChallenge = response.header("cf-mitigated").equals("challenge", ignoreCase = true) ||
                    bodySnippet.contains("Just a moment...", ignoreCase = true)
                val isGeoOrCfBlocked = browserChallenge ||
                        bodySnippet.contains("Attention Required! | Cloudflare", ignoreCase = true) ||
                        bodySnippet.contains("Access denied", ignoreCase = true) ||
                        bodySnippet.contains("403 Forbidden", ignoreCase = true) ||
                        bodySnippet.contains("Sorry, you have been blocked", ignoreCase = true)

                val isAvailable = isSuccessHttpCode && !isGeoOrCfBlocked

                ServiceAccessResult(
                    serviceName = name,
                    url = url,
                    status = isAvailable,
                    httpCode = code,
                    latencyMs = if (isAvailable) elapsed else -1,
                    browserChallenge = browserChallenge
                )
            }
        } catch (_: Exception) {
            ServiceAccessResult(
                serviceName = name,
                url = url,
                status = false,
                httpCode = 0,
                latencyMs = -1
            )
        }
    }
    companion object {
        private const val DNS_TIMEOUT_MS = 3000
    }
}
