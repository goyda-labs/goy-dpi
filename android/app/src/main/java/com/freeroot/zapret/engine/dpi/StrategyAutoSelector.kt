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
    val serviceResults: List<ServiceTestResult>
)

sealed class StrategyAutoSelectorState {
    data object Idle : StrategyAutoSelectorState()
    data class Testing(
        val currentStrategyIndex: Int,
        val totalStrategies: Int,
        val currentStrategyName: String,
        val progress: Float,
        val resultsSoFar: List<StrategyBenchmarkResult>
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
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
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

    suspend fun startAutoSelection(): StrategyBenchmarkResult? = withContext(Dispatchers.IO) {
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
        val total = presetStrategies.size

        presetStrategies.forEachIndexed { index, item ->
            val progress = index.toFloat() / total
            _state.value = StrategyAutoSelectorState.Testing(
                currentStrategyIndex = index + 1,
                totalStrategies = total,
                currentStrategyName = item.name,
                progress = progress,
                resultsSoFar = results.toList()
            )

            coroutineContext.ensureActive()
            val started = proxy.start(item.strategy, TEST_PORT)
            val serviceResults = try {
                if (!started) {
                    (testServices.map { it.name } + "Telegram WSS").map { ServiceTestResult(it, false, 999) }
                } else {
                    coroutineScope {
                        val webResults = testServices.map { target ->
                            async { testTargetService(target, item.name) }
                        }
                        val relayChecks = listOf("pclead.co.uk", "cakeisalie.co.uk").map { domain ->
                            async {
                                TgRelayAutoSelector.measureRelayLatency(
                                    domain, 5000, socksPort = TEST_PORT, resolveLocally = true
                                )
                            }
                        }
                        val latency = relayChecks.awaitAll().filter { it > 0 }.minOrNull() ?: -1
                        webResults.awaitAll() + ServiceTestResult("Telegram WSS", latency > 0, latency)
                    }
                }
            } finally {
                client.connectionPool.evictAll()
                proxy.stop()
            }
            val successes = serviceResults.filter { it.isSuccess }
            val avgLatency = if (successes.isEmpty()) 999 else successes.sumOf { it.latencyMs } / successes.size
            val isWorking = successes.isNotEmpty()

            val benchmarkResult = StrategyBenchmarkResult(
                strategyName = item.name,
                strategy = item.strategy,
                totalLatencyMs = avgLatency,
                isWorking = isWorking,
                serviceResults = serviceResults
            )

            results.add(benchmarkResult)
        }

        val best = results.filter { it.isWorking }.sortedWith(
            compareByDescending<StrategyBenchmarkResult> { it.serviceResults.count(ServiceTestResult::isSuccess) }
                .thenBy { it.totalLatencyMs }
        ).firstOrNull()

        _state.value = StrategyAutoSelectorState.Completed(
            bestStrategy = best,
            results = results
        )

        best
    }

    private fun testTargetService(target: TestTarget, strategy: String): ServiceTestResult {
        val start = System.nanoTime()
        return try {
            val request = Request.Builder()
                .url(target.url)
                .get()
                .header("User-Agent", "ZapretAndroidAutoTester/1.0")
                .build()

            client.newCall(request).execute().use { response ->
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
        internal const val SELECTED_PROFILE_ID = "strat_auto_native"
    }
}
