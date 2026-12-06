package com.freeroot.zapret.data.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUpdatesTest {
    @Test
    fun selectsNewestAndroidReleaseByNumericVersion() {
        val older = apk("v1.0.2-preview.9")
        val newer = apk("v1.0.10-preview.1")
        val windows = apk("v9.9.9", "GoyDPI-Windows-x64.exe")
        assertEquals(newer, AppUpdates.selectUpdate("1.0.1", listOf(newer, windows, older)))
        assertNull(AppUpdates.selectUpdate("1.0.10", listOf(older, newer, windows)))
    }

    @Test
    fun prefersStableReleaseAndOrdersPreviewNumbers() {
        val earlier = apk("v1.0.2-preview.9")
        val later = apk("v1.0.2-preview.10")
        val stable = apk("v1.0.2", "GoyDPI-Android.apk")
        assertEquals(later, AppUpdates.selectUpdate("1.0.1", listOf(later, earlier)))
        assertEquals(stable, AppUpdates.selectUpdate("1.0.1", listOf(later, stable, earlier)))
    }

    @Test
    fun rejectsMissingDigestAndUnexpectedDownloadUrl() {
        val apk = apk("v1.0.2")
        assertNull(AppUpdates.selectUpdate("1.0.1", listOf(
            apk.copy(sha256 = ""),
            apk.copy(url = "https://example.com/${apk.name}"),
            apk.copy(size = 0)
        )))
    }

    private fun apk(tag: String, name: String = "GoyDPI-Android-preview.apk") = ReleaseApk(
        tag, name, "${AppUpdates.RELEASES_PAGE}/download/$tag/$name", 10_000L, "sha256:${"f".repeat(64)}"
    )
}
