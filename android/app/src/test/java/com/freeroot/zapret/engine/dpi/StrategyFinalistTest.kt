package com.freeroot.zapret.engine.dpi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StrategyFinalistTest {
    @Test
    fun failedSampleDoesNotEraseYouTubeResponse() {
        val quick = result("profile", youtube = true, latency = 450)
        val final = result("profile", youtube = false, latency = 999, bytes = 0)

        val merged = StrategyAutoSelector.mergeFinalist(quick, final)

        assertTrue(merged.isWorking)
        assertEquals(0L, merged.downloadBytes)
        assertTrue(merged.serviceResults.single().isSuccess)
        assertEquals(450, merged.totalLatencyMs)
    }

    @Test
    fun completeDownloadWinsBetweenEquallyReachableFinalists() {
        val fast = result("fast", youtube = true, latency = 450, bytes = 0)
        val confirmed = result("confirmed", youtube = true, latency = 700, bytes = StrategyAutoSelector.DOWNLOAD_BYTES)

        assertEquals(confirmed, listOf(fast, confirmed).minWithOrNull(StrategyAutoSelector.finalistRanking))
    }

    @Test
    fun failedChecksDoNotCreateAWorkingStrategy() {
        val quick = result("profile", youtube = false, latency = 999)
        val final = result("profile", youtube = false, latency = 999, bytes = 512)

        assertFalse(StrategyAutoSelector.mergeFinalist(quick, final).isWorking)
    }

    private fun result(name: String, youtube: Boolean, latency: Int, bytes: Long? = null) =
        StrategyBenchmarkResult(name, DpiStrategy(), latency, youtube,
            listOf(ServiceTestResult("YouTube", youtube, latency)), bytes)
}
