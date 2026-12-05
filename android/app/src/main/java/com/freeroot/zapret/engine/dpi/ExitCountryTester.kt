package com.freeroot.zapret.engine.dpi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class ExitCountryResult(
    val ip: String,
    val countryCode: String,
    val countryName: String,
    val isWarpConfirmed: Boolean,
    val isp: String,
    val latencyMs: Int = -1
)

class ExitCountryTester {

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    suspend fun checkExitCountry(): ExitCountryResult = withContext(Dispatchers.IO) {
        val probes = listOf("https://www.cloudflare.com/cdn-cgi/trace", "https://1.1.1.1/cdn-cgi/trace")
        for (probe in probes) {
            coroutineContext.ensureActive()
            val result = runCatching { trace(probe) }.getOrNull()
            if (result != null) return@withContext result
        }
        ExitCountryResult(
            ip = "Недоступно", countryCode = "--", countryName = "Нет ответа",
            isWarpConfirmed = false, isp = "Ошибка сети", latencyMs = -1
        )
    }

    private fun trace(url: String): ExitCountryResult {
        val start = System.nanoTime()
        val request = Request.Builder().url(url).build()
        val traceClient = client.newBuilder().connectionPool(okhttp3.ConnectionPool()).build()
        try {
            return traceClient.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "HTTP ${response.code}" }
                val source = response.body.source()
                check(!source.request(8193)) { "Ответ проверки превышает лимит" }
                val fields = source.readUtf8().lineSequence().mapNotNull { line ->
                    val parts = line.split('=', limit = 2)
                    if (parts.size == 2) parts[0] to parts[1] else null
                }.toMap()
                val ip = fields.getValue("ip")
                val country = fields.getValue("loc")
                val warp = fields.getValue("warp") in setOf("on", "plus")
                check(ip.isNotBlank() && country.length == 2)
                ExitCountryResult(
                    ip = ip,
                    countryCode = country,
                    countryName = getCountryName(country),
                    isWarpConfirmed = warp,
                    isp = if (warp) "Cloudflare WARP (Anycast)" else "Провайдер",
                    latencyMs = ((System.nanoTime() - start) / 1_000_000).toInt()
                )
            }
        } finally {
            traceClient.connectionPool.evictAll()
        }
    }

    private fun getCountryName(code: String): String {
        return when (code.uppercase()) {
            "DE" -> "Германия"
            "US" -> "США"
            "NL" -> "Нидерланды"
            "FI" -> "Финляндия"
            "SE" -> "Швеция"
            "FR" -> "Франция"
            "GB" -> "Великобритания"
            "RU" -> "Россия"
            "TR" -> "Турция"
            "KZ" -> "Казахстан"
            else -> code
        }
    }
}
