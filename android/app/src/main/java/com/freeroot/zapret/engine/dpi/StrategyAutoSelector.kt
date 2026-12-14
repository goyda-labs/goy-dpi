package com.freeroot.zapret.engine.dpi

import android.content.Context
import com.freeroot.zapret.data.model.StrategyMode
import com.freeroot.zapret.engine.tg.TgRelayAutoSelector
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.net.Inet4Address

data class ServiceTestResult(
    val serviceName: String,
    val isSuccess: Boolean,
    val latencyMs: Int
)

data class StrategyBenchmarkResult(
    val strategyName: String,
    val strategy: DpiStrategy,
    val totalLatencyMs: Int,
    val isWorking: Boolean,
    val serviceResults: List<ServiceTestResult>,
    val downloadBytes: Long? = null
)

sealed class StrategyAutoSelectorState {
    data object Idle : StrategyAutoSelectorState()
    data class Testing(
        val currentStrategyIndex: Int,
        val totalStrategies: Int,
        val currentStrategyName: String,
        val progress: Float,
        val resultsSoFar: List<StrategyBenchmarkResult>,
        val retrying: Boolean = false,
        val checkingDownload: Boolean = false
    ) : StrategyAutoSelectorState()

    data class Completed(
        val bestStrategy: StrategyBenchmarkResult?,
        val results: List<StrategyBenchmarkResult>,
        val message: String? = null
    ) : StrategyAutoSelectorState()
}

class StrategyAutoSelector(private val context: Context) {

    private val _state = MutableStateFlow<StrategyAutoSelectorState>(StrategyAutoSelectorState.Idle)
    val state: StateFlow<StrategyAutoSelectorState> = _state.asStateFlow()

    private val client = OkHttpClient.Builder()
        .useLocalSocks(TEST_PORT)
        .callTimeout(6, TimeUnit.SECONDS)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .dns { host -> okhttp3.Dns.SYSTEM.lookup(host).sortedByDescending { it is Inet4Address } }
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .build()

    private val youTubeClient = client.newBuilder()
        .useLocalSocks(TEST_PORT, resolveAtProxy = true)
        .useYouTubeTls()
        .build()

    val presetStrategies = listOf(
        StrategyBenchmarkItem("OOB + разбиение хвоста TLS", nativeStrategy(CiadpiProcess.PROFILE_FLAGS.removePrefix("native:"))),
        StrategyBenchmarkItem("Fake + MD5", nativeStrategy("fake-md5")),
        StrategyBenchmarkItem("Fake + Split", nativeStrategy("fake-split")),
        StrategyBenchmarkItem("Fake TTL 4", nativeStrategy("fake-ttl-4")),
        StrategyBenchmarkItem("Fake TTL 5", nativeStrategy("fake-ttl-5")),
        StrategyBenchmarkItem("Fake TTL 6", nativeStrategy("fake-ttl-6")),
        StrategyBenchmarkItem("Fake TTL 7", nativeStrategy("fake-ttl-7")),
        StrategyBenchmarkItem("Fake TTL 8", nativeStrategy("fake-ttl-8")),
        StrategyBenchmarkItem("Fake + TLS", nativeStrategy("fake-tls")),
        StrategyBenchmarkItem("Split + Disorder", nativeStrategy("split-disorder")),
        StrategyBenchmarkItem("OOB внутри SNI", nativeStrategy("oob-sni")),
        StrategyBenchmarkItem("Fake SNI", nativeStrategy("fake-sni")),
        StrategyBenchmarkItem("TLS с резервной стратегией", nativeStrategy("tls-fallback")),
        StrategyBenchmarkItem("Split 2", nativeStrategy("split")),
        StrategyBenchmarkItem("Split внутри SNI", nativeStrategy("split-sni")),
        StrategyBenchmarkItem("Disorder 1", nativeStrategy("disorder")),
        StrategyBenchmarkItem("Disorder внутри SNI", nativeStrategy("disorder-sni")),
        StrategyBenchmarkItem("Разбиение TLS-записи", nativeStrategy("tls-record")),
        StrategyBenchmarkItem("Disorder + TLS", nativeStrategy("disorder-tls"))
    )

    private fun nativeStrategy(profile: String) =
        DpiStrategy(mode = StrategyMode.BYE_DPI, customFlags = "native:$profile")

    data class StrategyBenchmarkItem(
        val name: String,
        val strategy: DpiStrategy
    )

    suspend fun startAutoSelection(previous: StrategyBenchmarkItem? = null): StrategyBenchmarkResult? = withContext(Dispatchers.IO) {
        if (NativeByeDpi.isInUse()) {
            _state.value = StrategyAutoSelectorState.Completed(
                null, emptyList(), "Отключите активный ByeDPI или Telegram Proxy перед подбором"
            )
            return@withContext null
        }
        val proxy = NativeByeDpi(context)
        val testServices = listOf(
            TestTarget("YouTube", "https://www.youtube.com/generate_204", 204),
            TestTarget("Discord", "https://discord.com/api/v9/gateway", 200)
        )

        val results = mutableListOf<StrategyBenchmarkResult>()
        var startedCount = 0
        val relayTargets = listOf("pclead.co.uk", "cakeisalie.co.uk")
        val extraRelays = TgRelayAutoSelector.getRelayCatalog().filterNot { it in relayTargets }.take(2)
        suspend fun test(item: StrategyBenchmarkItem, retrying: Boolean, checkingDownload: Boolean): StrategyBenchmarkResult {
            coroutineContext.ensureActive()
            val started = proxy.start(item.strategy, TEST_PORT)
            var downloadBytes: Long? = null
            val serviceResults = try {
                if (!started) {
                    android.util.Log.w("ByeDpiBenchmark", "${item.name} · не удалось запустить SOCKS5")
                    (testServices.map { it.name } + "Telegram WSS").map { ServiceTestResult(it, false, 999) }
                } else {
                    startedCount++
                    coroutineScope {
                        val webResults = testServices.map { target ->
                            async { testTargetService(target, item.name) }
                        }
                        val relayChecks = (if (retrying) relayTargets + extraRelays else relayTargets).map { domain ->
                            async {
                                TgRelayAutoSelector.measureRelayLatency(
                                    domain, 5000, socksPort = TEST_PORT, resolveLocally = true
                                )
                            }
                        }
                        val download = if (checkingDownload) async { checkDownload(item.name) } else null
                        val latency = relayChecks.awaitAll().filter { it > 0 }.minOrNull() ?: -1
                        val confirmed = download?.await()
                        downloadBytes = confirmed?.bytes
                        webResults.awaitAll().map { result ->
                            if (result.serviceName == "YouTube" && !result.isSuccess && confirmed?.siteLatencyMs != null)
                                result.copy(isSuccess = true, latencyMs = confirmed.siteLatencyMs) else result
                        } + ServiceTestResult("Telegram WSS", latency > 0, latency)
                    }
                }
            } finally {
                client.connectionPool.evictAll()
                proxy.stop()
            }
            val successes = serviceResults.filter { it.isSuccess }
            val avgLatency = if (successes.isEmpty()) 999 else successes.sumOf { it.latencyMs } / successes.size
            val isWorking = successes.isNotEmpty()

            return StrategyBenchmarkResult(
                strategyName = item.name,
                strategy = item.strategy,
                totalLatencyMs = avgLatency,
                isWorking = isWorking,
                serviceResults = serviceResults,
                downloadBytes = downloadBytes
            )

        }

        suspend fun testBatch(candidates: List<StrategyBenchmarkItem>, retrying: Boolean = false,
            checkingDownload: Boolean = false): List<StrategyBenchmarkResult> =
            candidates.mapIndexed { index, item ->
                _state.value = StrategyAutoSelectorState.Testing(index + 1, candidates.size, item.name,
                    index.toFloat() / candidates.size, results.toList(), retrying, checkingDownload)
                val existing = results.indexOfFirst { it.strategy.customFlags == item.strategy.customFlags }
                val measured = test(item, retrying, checkingDownload)
                val result = if (checkingDownload && existing >= 0) mergeFinalist(results[existing], measured) else measured
                if (existing < 0) results.add(result) else results[existing] = result
                result
            }

        val candidates = (listOfNotNull(previous) + presetStrategies).distinctBy { it.strategy.customFlags }
        testBatch(candidates)
        if (startedCount > 0 && results.none { it.isWorking }) {
            testBatch((listOfNotNull(previous) + presetStrategies.take(3)).distinctBy { it.strategy.customFlags },
                retrying = true)
        }
        val finalists = results.sortedWith(finalistRanking).take(3)
            .map { StrategyBenchmarkItem(it.strategyName, it.strategy) }
        val best = testBatch(finalists, checkingDownload = true).filter { it.isWorking }.minWithOrNull(finalistRanking)

        val failure = when {
            best != null -> null
            startedCount == 0 -> "Не удалось запустить ByeDPI"
            else -> {
                val controlClient = client.newBuilder().socketFactory(javax.net.SocketFactory.getDefault())
                    .callTimeout(4, TimeUnit.SECONDS).build()
                val online = coroutineScope {
                    listOf("https://example.com/", "https://www.cloudflare.com/cdn-cgi/trace").map { url ->
                        async {
                            try {
                                val request = Request.Builder().url(url).build()
                                controlClient.newCall(request).execute().use { true }
                            } catch (e: java.io.IOException) {
                                android.util.Log.d("ByeDpiBenchmark", "Контроль напрямую · $url · ${e.javaClass.simpleName}")
                                false
                            }
                        }
                    }.awaitAll().any { it }
                }
                android.util.Log.d("ByeDpiBenchmark", "Контроль напрямую · HTTPS ${if (online) "доступен" else "недоступен"}")
                if (online) "YouTube, Discord и реле не ответили через ByeDPI"
                else "Контрольный HTTPS тоже недоступен"
            }
        }
        _state.value = StrategyAutoSelectorState.Completed(
            bestStrategy = best,
            results = results,
            message = failure
        )

        best
    }

    private data class DownloadResult(val bytes: Long, val siteLatencyMs: Int?)

    private suspend fun checkDownload(strategy: String): DownloadResult = coroutineScope {
        val thumbnail = async {
            val result = probeYouTubeThumbnail(youTubeClient)
            val received = if (result.complete) result.bytes else maxOf(result.bytes, probeYouTubeThumbnail(client).bytes)
            android.util.Log.d("ByeDpiBenchmark", "$strategy · превью YouTube · HTTP ${result.httpCode} · $received/$DOWNLOAD_BYTES Б")
            received
        }
        val start = System.nanoTime()
        val siteLatency = if (checkYouTubePage(strategy)) ((System.nanoTime() - start) / 1_000_000).toInt() else null
        DownloadResult(thumbnail.await(), siteLatency)
    }

    private fun checkYouTubePage(strategy: String): Boolean {
        return try {
            val request = Request.Builder().url("https://www.youtube.com/").build()
            youTubeClient.newCall(request).execute().use { response ->
                android.util.Log.d("ByeDpiBenchmark", "$strategy · ${request.url.host} · HTTP ${response.code}")
                if (!response.isSuccessful || response.body.contentType()?.subtype != "html") return false
                val source = response.body.source()
                source.request(16384)
                val prefix = source.buffer.clone().readUtf8(minOf(16384L, source.buffer.size))
                prefix.contains("<title>YouTube", ignoreCase = true) || prefix.contains("ytInitialData")
            }
        } catch (e: java.io.IOException) {
            android.util.Log.d("ByeDpiBenchmark", "$strategy · страница YouTube · ${e.javaClass.simpleName}")
            false
        }
    }

    private fun testTargetService(target: TestTarget, strategy: String): ServiceTestResult {
        val start = System.nanoTime()
        return try {
            val request = Request.Builder()
                .url(target.url)
                .get()
                .header("User-Agent", "ZapretAndroidAutoTester/1.0")
                .build()

            val targetClient = if (target.name == "YouTube") youTubeClient else client
            targetClient.newCall(request).execute().use { response ->
                val elapsed = ((System.nanoTime() - start) / 1_000_000).toInt()
                val isSuccess = response.code == target.expectedStatus
                android.util.Log.d("ByeDpiBenchmark", "$strategy · ${target.name} · HTTP ${response.code} · $elapsed ms")
                ServiceTestResult(
                    serviceName = target.name,
                    isSuccess = isSuccess,
                    latencyMs = if (isSuccess) elapsed else 999
                )
            }
        } catch (e: java.io.IOException) {
            android.util.Log.d("ByeDpiBenchmark", "$strategy · ${target.name} · ${e.javaClass.simpleName}: ${e.message}")
            ServiceTestResult(
                serviceName = target.name,
                isSuccess = false,
                latencyMs = 999
            )
        }
    }

    private data class TestTarget(val name: String, val url: String, val expectedStatus: Int)

    companion object {
        private const val TEST_PORT = 10809
        internal const val DOWNLOAD_BYTES = YOUTUBE_PROBE_BYTES
        internal const val SELECTED_PROFILE_ID = "strat_auto_native"

        internal val finalistRanking = compareByDescending<StrategyBenchmarkResult> { it.serviceResults.count(ServiceTestResult::isSuccess) }
            .thenByDescending { (it.downloadBytes ?: 0) >= DOWNLOAD_BYTES }
            .thenBy { it.totalLatencyMs }

        internal fun mergeFinalist(quick: StrategyBenchmarkResult, final: StrategyBenchmarkResult): StrategyBenchmarkResult {
            val previous = quick.serviceResults.associateBy { it.serviceName }
            val merged = final.serviceResults.map { result ->
                val early = previous[result.serviceName]
                if (!result.isSuccess && early?.isSuccess == true) early else result
            }
            val successes = merged.filter(ServiceTestResult::isSuccess)
            return final.copy(serviceResults = merged, isWorking = successes.isNotEmpty(),
                totalLatencyMs = if (successes.isEmpty()) 999 else successes.sumOf { it.latencyMs } / successes.size)
        }
    }
}
