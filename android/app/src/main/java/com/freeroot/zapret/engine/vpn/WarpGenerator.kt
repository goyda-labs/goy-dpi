package com.freeroot.zapret.engine.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.SystemClock
import com.freeroot.zapret.data.model.AmneziaWgNoiseParams
import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.freeroot.zapret.service.ZapretVpnService
import com.freeroot.zapret.engine.dpi.DpiStrategy
import com.freeroot.zapret.engine.dpi.NativeByeDpi
import com.freeroot.zapret.engine.dpi.CiadpiProcess
import com.freeroot.zapret.engine.dpi.useLocalSocks
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ConnectionSpec
import okhttp3.Protocol
import okhttp3.TlsVersion
import okhttp3.EventListener
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.crypto.KeyPair
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.net.URL
import java.time.Instant
import kotlin.coroutines.coroutineContext

data class WarpEndpointTestResult(
    val endpoint: String,
    val latencyMs: Int,
    val isWorking: Boolean,
    val mtu: Int,
    val compatibilityPreset: String? = null
)

data class WarpGenerationResult(
    val profile: AmneziaWgProfile,
    val selectedEndpoint: String,
    val latencyMs: Int,
    val endpointResults: List<WarpEndpointTestResult>
)

sealed class WarpGenerationState {
    data object Idle : WarpGenerationState()
    data class Generating(
        val stepMessage: String,
        val progress: Float
    ) : WarpGenerationState()
    data class Success(val result: WarpGenerationResult) : WarpGenerationState()
    data class Error(val message: String) : WarpGenerationState()
}

class WarpGenerator {

    suspend fun generateWarpProfile(
        context: Context,
        previous: AmneziaWgProfile?,
        saveRegistration: suspend (AmneziaWgProfile) -> Unit,
        onProgress: (WarpGenerationState) -> Unit
    ): WarpGenerationResult = withContext(Dispatchers.IO) {
        val networks = context.getSystemService(ConnectivityManager::class.java)
        check(ZapretVpnService.instance == null) {
            "Перед подбором отключите активное подключение Zapret"
        }
        val profile = if (previous == null) {
            registerThroughByeDpi(context, onProgress).also { saveRegistration(it.copy(id = REGISTERED_PROFILE_ID)) }
        } else {
            onProgress(WarpGenerationState.Generating("Используем сохранённый профиль WARP…", 0.05f))
            previous
        }
        check(!hasVpn(networks)) {
            "Профиль WARP сохранён. Отключите сторонний VPN и повторите подбор серверов."
        }
        check(VpnService.prepare(context) == null) { "Подтвердите разрешение Android на VPN" }
        val candidates = (profile.endpoints + DEFAULT_ENDPOINTS).distinct()
        val results = mutableListOf<WarpEndpointTestResult>()
        val tunnel = WarpBackend(context)
        for ((index, endpoint) in candidates.withIndex()) {
            coroutineContext.ensureActive()
            onProgress(WarpGenerationState.Generating(
                "Проверка туннеля $endpoint · ${index + 1}/${candidates.size}", index.toFloat() / candidates.size))
            results += testEndpoint(profile, endpoint, networks, tunnel)
        }
        var winningProfile = profile
        var best = results.filter { it.isWorking }.minByOrNull { it.latencyMs }
        if (best == null && profile.noiseParams.i1 == null) {
            val compatibility = listOf(
                "1" to listOf("engage.cloudflareclient.com:8854", "162.159.192.10:8854", "162.159.192.1:8854"),
                "3" to listOf("188.114.97.1:4500", "162.159.192.5:4500", "162.159.192.10:4500", "162.159.192.1:4500")
            )
            for ((preset, endpoints) in compatibility) {
                val compatibilityProfile = profile.copy(noiseParams = loadCompatibility(context, profile.noiseParams, preset))
                val presetResults = endpoints.mapIndexed { index, endpoint ->
                    coroutineContext.ensureActive()
                    onProgress(WarpGenerationState.Generating(
                        "AWG 2.0 №$preset · $endpoint · ${index + 1}/${endpoints.size}",
                        index.toFloat() / endpoints.size
                    ))
                    testEndpoint(compatibilityProfile, endpoint, networks, tunnel)
                        .copy(compatibilityPreset = preset)
                }
                results += presetResults
                val candidate = presetResults.filter { it.isWorking }.minByOrNull { it.latencyMs }
                if (candidate != null && (best == null || candidate.latencyMs < best.latencyMs)) {
                    best = candidate
                    winningProfile = compatibilityProfile
                }
            }
        }
        checkNotNull(best) { "Ни один сервер не подтвердил WARP по HTTPS. Текущий профиль сохранён." }
        WarpGenerationResult(winningProfile.copy(id = AUTO_PROFILE_ID, name = "WARP Auto",
            endpoints = listOf(best.endpoint), mtu = best.mtu),
            best.endpoint, best.latencyMs, results)
    }

    private fun loadCompatibility(
        context: Context,
        base: AmneziaWgNoiseParams,
        preset: String
    ): AmneziaWgNoiseParams {
        val packets = context.assets.open("warp-awg2-preset-$preset.txt").bufferedReader().useLines { lines ->
            lines.associate { line -> line.substringBefore(" = ") to line.substringAfter(" = ") }
        }
        return base.copy(s3 = 0, s4 = 0, i1 = packets.getValue("I1"), i2 = packets["I2"])
    }

    private suspend fun testEndpoint(
        profile: AmneziaWgProfile,
        endpoint: String,
        networks: ConnectivityManager,
        tunnel: WarpBackend
    ): WarpEndpointTestResult {
        val mtuOptions = if (profile.mtu > 1200 && profile.allowedIPs.none { ':' in it }) {
            listOf(profile.mtu, 1200, 960)
        } else {
            listOf(profile.mtu)
        }
        for (mtu in mtuOptions) {
            val startedAt = SystemClock.elapsedRealtime()
            var traffic: WarpBackend.Traffic? = null
            try {
                tunnel.start(profile.copy(endpoints = listOf(endpoint), mtu = mtu))
                if (confirmWarp(networks, tunnel)) {
                    val elapsed = (SystemClock.elapsedRealtime() - startedAt).toInt()
                    return WarpEndpointTestResult(endpoint, elapsed, true, mtu)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("WarpRegistration", "$endpoint: ${e.javaClass.simpleName}")
            } finally {
                traffic = runCatching { tunnel.sample() }.getOrNull()
                android.util.Log.d("WarpRegistration",
                    "$endpoint MTU $mtu: handshake=${traffic?.handshakeAt?.let { it > 0 }}, rx=${traffic?.received}")
                tunnel.stop()
            }
            if ((traffic?.handshakeAt ?: 0L) == 0L) break
        }
        return WarpEndpointTestResult(endpoint, -1, false, profile.mtu)
    }

    private fun hasVpn(networks: ConnectivityManager): Boolean =
        networks.getNetworkCapabilities(networks.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

    internal suspend fun confirmWarp(
        networks: ConnectivityManager,
        tunnel: WarpBackend,
        timeoutMs: Long = 12000
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val probes = listOf(
            "https://1.1.1.1/cdn-cgi/trace",
            "https://www.cloudflare.com/cdn-cgi/trace",
            "https://www.google.com/generate_204"
        )
        var probeIndex = 0
        while (SystemClock.elapsedRealtime() < deadline) {
            coroutineContext.ensureActive()
            val network = networks.activeNetwork
            if (network != null && networks.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                val probe = probes[probeIndex++ % probes.size]
                val remaining = (deadline - SystemClock.elapsedRealtime()).coerceIn(1, 3000)
                val client = OkHttpClient.Builder()
                    .socketFactory(network.socketFactory)
                    .proxy(Proxy.NO_PROXY)
                    .dns { host ->
                        when (host) {
                            "www.cloudflare.com" -> listOf(InetAddress.getByName("104.16.123.96"))
                            "www.google.com" -> listOf(InetAddress.getByName("142.251.150.4"))
                            else -> network.getAllByName(host).toList()
                        }
                    }
                    .callTimeout(remaining, TimeUnit.MILLISECONDS)
                    .followRedirects(false)
                    .build()
                try {
                    val before = tunnel.sample()?.received ?: 0
                    val request = Request.Builder().url(probe).build()
                    client.newCall(request).execute().use { reply ->
                        val source = reply.body?.source()
                        if (reply.code == 200 && source != null && !source.request(8193)) {
                            val warp = source.readUtf8().lineSequence().any {
                                it == "warp=on" || it == "warp=plus"
                            }
                            val traffic = tunnel.sample()
                            if (warp && traffic != null && traffic.handshakeAt > 0 && traffic.received > 0) {
                                android.util.Log.i("WarpRegistration", "WARP confirmed through Cloudflare trace")
                                return true
                            }
                        }
                        if (request.url.host == "www.google.com" && reply.code == 204) {
                            val traffic = tunnel.sample()
                            if (traffic != null && traffic.handshakeAt > 0 && traffic.received > before) {
                                android.util.Log.i("WarpRegistration", "WARP confirmed through HTTPS on VPN interface")
                                return true
                            }
                        }
                        android.util.Log.d("WarpRegistration", "HTTPS ${request.url.host}: HTTP ${reply.code}, WARP не подтверждён")
                    }
                } catch (e: IOException) {
                    android.util.Log.d("WarpRegistration", "HTTPS ${URL(probe).host}: ${e.javaClass.simpleName}")
                } finally {
                    client.connectionPool.evictAll()
                }
            }
            kotlinx.coroutines.delay(150)
        }
        return false
    }

    private suspend fun registerThroughByeDpi(
        context: Context,
        onProgress: (WarpGenerationState) -> Unit
    ): AmneziaWgProfile {
        val keys = KeyPair()
        val proxy = NativeByeDpi(context)
        val attempts = listOf(
            Triple(CiadpiProcess.PROFILE_FLAGS, "162.159.143.174", TlsVersion.TLS_1_3),
            Triple(CiadpiProcess.PROFILE_FLAGS, "172.66.3.170", TlsVersion.TLS_1_2),
            Triple("native:fake-split", "162.159.137.105", TlsVersion.TLS_1_3),
            Triple("native:fake-ttl-8", "162.159.138.105", TlsVersion.TLS_1_3),
            Triple("native:fake-split", "172.66.3.170", TlsVersion.TLS_1_2),
            Triple("native:disorder-tls", "162.159.143.174", TlsVersion.TLS_1_2)
        )
        val clientBuilder = OkHttpClient.Builder()
            .useLocalSocks(REGISTRATION_PORT)
            .connectTimeout(4, TimeUnit.SECONDS)
            .protocols(listOf(Protocol.HTTP_1_1))
            .eventListener(object : EventListener() {
                override fun secureConnectStart(call: Call) {
                    android.util.Log.d("WarpRegistration", "TLS handshake started")
                }
                override fun responseHeadersStart(call: Call) {
                    android.util.Log.d("WarpRegistration", "Waiting for HTTP response")
                }
                override fun callFailed(call: Call, ioe: IOException) {
                    android.util.Log.w("WarpRegistration", "${ioe.javaClass.simpleName}: ${ioe.message}")
                }
            })
            .callTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
        var failure: IOException? = null
        for ((index, attempt) in attempts.withIndex()) {
            val (strategy, address, tls) = attempt
            coroutineContext.ensureActive()
            onProgress(WarpGenerationState.Generating(
                "Регистрация через ByeDPI · ${index + 1}/${attempts.size}", 0.05f))
            val client = clientBuilder
                .dns { host ->
                    check(host == REGISTRATION_HOST)
                    listOf(InetAddress.getByName(address))
                }
                .connectionSpecs(listOf(ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                    .tlsVersions(tls).build()))
                .build()
            try {
                check(proxy.start(DpiStrategy(customFlags = strategy), REGISTRATION_PORT)) {
                    "ByeDPI занят или не запустился. Остановите прокси или подбор стратегий и повторите."
                }
                return registerProfile(keys, client)
            } catch (e: IOException) {
                failure = e
            } finally {
                client.connectionPool.evictAll()
                proxy.stop()
            }
        }
        throw IOException("Регистрация через ByeDPI не удалась: ${failure?.localizedMessage ?: "сетевая ошибка"}.", failure)
    }

    private fun registerProfile(keys: KeyPair, client: OkHttpClient): AmneziaWgProfile {
        val registration = JSONObject().put("key", keys.publicKey.toBase64()).put("install_id", "")
            .put("tos", Instant.now().toString()).put("locale", "en_US")
            .put("fcm_token", "").put("serial_number", "").put("model", android.os.Build.MODEL)
            .put("os_version", "16.0.0").put("key_type", "curve25519").put("tunnel_type", "wireguard")
        val request = Request.Builder().url("https://$REGISTRATION_HOST/v0a5641/reg")
            .header("User-Agent", "1.1.1.1/6.38.9-5641 (Android 16.0.0)")
            .header("CF-Client-Version", "a-6.38.9-5641")
            .post(registration.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val response = client.newCall(request).execute().use { reply ->
            if (!reply.isSuccessful) throw IOException("Cloudflare · HTTP ${reply.code}")
            val source = reply.body?.source() ?: throw IOException("Cloudflare вернул пустой ответ")
            check(!source.request(65537)) { "Слишком большой ответ регистрации Cloudflare" }
            source.readUtf8()
        }
        return try {
            val config = JSONObject(response).getJSONObject("config")
            val peer = config.getJSONArray("peers").getJSONObject(0)
            val address = config.getJSONObject("interface").getJSONObject("addresses").getString("v4").substringBefore('/')
            check(address.matches(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")))
            val endpoint = peer.getJSONObject("endpoint").getString("host")
            check(endpoint.matches(Regex("(?:[A-Za-z0-9.-]+|\\[[0-9A-Fa-f:]+\\]):[0-9]{1,5}")))
            AmneziaWgProfile(
                id = AUTO_PROFILE_ID, name = "WARP Auto", endpoints = listOf(endpoint),
                addresses = listOf("$address/32"), privateKey = keys.privateKey.toBase64(),
                publicKey = Key.fromBase64(peer.getString("public_key")).toBase64(),
                dnsServers = listOf("1.1.1.1", "1.0.0.1"), mtu = 1280,
                allowedIPs = listOf("0.0.0.0/0"), persistentKeepalive = 25,
                noiseParams = AmneziaWgNoiseParams(s1 = 0, s2 = 0)
            )
        } catch (_: Exception) {
            throw IOException("Cloudflare вернул неполный WARP-профиль")
        }
    }

    companion object {
        private const val REGISTRATION_PORT = 10810
        private const val REGISTRATION_HOST = "api.cloudflareclient.com"
        internal const val AUTO_PROFILE_ID = "warp_auto_verified"
        internal const val REGISTERED_PROFILE_ID = "warp_registered_pending"
        internal fun hasActiveVpn(context: Context): Boolean =
            context.getSystemService(ConnectivityManager::class.java).let { networks ->
                networks.getNetworkCapabilities(networks.activeNetwork)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        private val DEFAULT_ENDPOINTS = listOf(
            "162.159.192.1:2408", "162.159.192.2:2408", "162.159.192.4:2408",
            "162.159.192.10:8854", "162.159.192.1:4500",
            "162.159.192.10:2408", "162.159.192.1:500", "162.159.192.1:1701"
        )

        internal fun canReuse(profile: AmneziaWgProfile): Boolean =
            "0.0.0.0/0" in profile.allowedIPs && profile.endpoints.any { endpoint ->
                val host = endpoint.substringBeforeLast(':').lowercase()
                host == "engage.cloudflareclient.com" ||
                    DEFAULT_ENDPOINTS.any { it.substringBeforeLast(':') == host }
            }
    }
}
