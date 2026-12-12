package com.freeroot.zapret.engine.vpn

import com.freeroot.zapret.data.model.AmneziaWgNoiseParams
import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.amnezia.awg.crypto.Key
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

internal object WarpGenerationClient {
    const val STANDARD_ENDPOINT = "8.34.70.6:2408"
    private val mirrors = listOf(
        "warp-workers.warp-api.cfd",
        "warp-sub.warp-api.cfd",
        "warp-vercel-chi.warp-api.cfd",
        "warp-vercel-murex.warp-api.cfd",
        "warp-netlify.warp-api.cfd"
    )
    private val adapter = Moshi.Builder().build().adapter<Map<String, Any?>>(
        Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
    )

    suspend fun register(onMirror: (Int, Int) -> Unit): AmneziaWgProfile {
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .callTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        try {
            for ((index, host) in mirrors.withIndex()) {
                coroutineContext.ensureActive()
                onMirror(index + 1, mirrors.size)
                val request = Request.Builder().url("https://$host/").header("X-Client", "WARP").build()
                try {
                    return client.newCall(request).execute().use { reply ->
                        if (reply.code != 200) throw IOException("HTTP ${reply.code}")
                        val source = reply.body?.source() ?: throw IOException("Пустой ответ")
                        if (source.request(8193)) throw IOException("Слишком большой ответ")
                        parseRegistration(source.readUtf8())
                    }
                } catch (e: IOException) {
                    android.util.Log.w("WarpRegistration", "WARP Generation $host: ${e.javaClass.simpleName}")
                }
            }
        } finally {
            client.connectionPool.evictAll()
        }
        throw IOException("Зеркала WARP Generation не выдали профиль.")
    }

    internal fun parseRegistration(json: String): AmneziaWgProfile {
        try {
            val payload = requireNotNull(adapter.fromJson(json))
            require(payload["success"] != false)
            val address = (payload["client_ipv4"] as String).substringBefore('/')
            val octets = address.split('.')
            require(octets.size == 4 && octets.all { part ->
                val value = part.toIntOrNull()
                value != null && value in 0..255 && value.toString() == part
            })
            return AmneziaWgProfile(
                id = WarpGenerator.REGISTERED_PROFILE_ID,
                name = "WARP Generation",
                // The API issues credentials only. These are standard-server options from the generator.
                endpoints = listOf(STANDARD_ENDPOINT, "engage.cloudflareclient.com:4500", "188.114.97.1:8854"),
                addresses = listOf("$address/32"),
                privateKey = Key.fromBase64(payload["privKey"] as String).toBase64(),
                publicKey = Key.fromBase64(payload["peer_pub"] as String).toBase64(),
                dnsServers = listOf("1.1.1.1", "1.0.0.1"),
                mtu = 1280,
                noiseParams = AmneziaWgNoiseParams(jc = 6, jmin = 10, jmax = 50, s1 = 0, s2 = 0),
                allowedIPs = listOf("0.0.0.0/0"),
                persistentKeepalive = 25
            )
        } catch (_: Exception) {
            // JSON errors may include fragments of the returned private key.
            throw IOException("WARP Generation вернул некорректный профиль.")
        }
    }
}
