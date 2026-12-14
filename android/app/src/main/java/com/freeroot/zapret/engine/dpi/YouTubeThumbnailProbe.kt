package com.freeroot.zapret.engine.dpi

import android.os.Build
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.conscrypt.Conscrypt
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal const val YOUTUBE_THUMBNAIL_URL = "https://i.ytimg.com/vi/aqz-KE-bpKQ/maxresdefault.jpg"
internal const val YOUTUBE_PROBE_BYTES = 64L * 1024

internal data class ThumbnailProbe(val bytes: Long, val httpCode: Int, val latencyMs: Int) {
    val complete: Boolean get() = bytes >= YOUTUBE_PROBE_BYTES
}

private val legacyTls by lazy {
    try {
        if (!Conscrypt.isAvailable()) null else {
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            trust.init(null as KeyStore?)
            val certificates = trust.trustManagers.filterIsInstance<X509TrustManager>().single()
            val context = SSLContext.getInstance("TLS", Conscrypt.newProvider())
            context.init(null, arrayOf(certificates), null)
            context.socketFactory to certificates
        }
    } catch (e: GeneralSecurityException) {
        Log.w("YouTubeProbe", "TLS 1.3 недоступен", e)
        null
    } catch (e: LinkageError) {
        Log.w("YouTubeProbe", "Не удалось загрузить TLS-провайдер", e)
        null
    }
}

internal fun OkHttpClient.Builder.useYouTubeTls(): OkHttpClient.Builder = apply {
    if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P) {
        legacyTls?.let { (sockets, certificates) -> sslSocketFactory(sockets, certificates) }
    }
}

internal fun probeYouTubeThumbnail(client: OkHttpClient): ThumbnailProbe {
    val start = System.nanoTime()
    var received = 0L
    var code = 0
    try {
        val request = Request.Builder().url(YOUTUBE_THUMBNAIL_URL)
            .header("Range", "bytes=0-${YOUTUBE_PROBE_BYTES - 1}")
            .header("Accept-Encoding", "identity").build()
        client.newCall(request).execute().use { response ->
            code = response.code
            if ((code == 200 || code == 206) && response.body.contentType()?.subtype == "jpeg") {
                val source = response.body.source()
                val buffer = ByteArray(8192)
                while (received < YOUTUBE_PROBE_BYTES) {
                    val count = source.read(buffer, 0, minOf(buffer.size.toLong(), YOUTUBE_PROBE_BYTES - received).toInt())
                    if (count < 0) break
                    received += count
                }
            }
        }
    } catch (_: IOException) {
        // A timeout after the response headers still leaves a useful byte count.
    }
    return ThumbnailProbe(received, code, ((System.nanoTime() - start) / 1_000_000).toInt())
}
