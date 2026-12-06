package com.freeroot.zapret.data.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class UpdateFileProvider : FileProvider()

internal data class ReleaseApk(
    val tag: String,
    val name: String,
    val url: String,
    val size: Long,
    val sha256: String
)

internal sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data object UpToDate : AppUpdateState
    data class Available(val release: ReleaseApk) : AppUpdateState
    data class Downloading(val percent: Int) : AppUpdateState
    data class Ready(val file: File) : AppUpdateState
    data class Error(val message: String, val retry: ReleaseApk? = null) : AppUpdateState
}

internal class AppUpdates {
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    suspend fun check(currentVersion: String): ReleaseApk? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("https://api.github.com/repos/goyda-labs/goy-dpi/releases?per_page=30")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "GoyDPI-Android")
            .build()
        http.newBuilder().callTimeout(20, TimeUnit.SECONDS).build().newCall(request).execute().use { reply ->
            if (!reply.isSuccessful) throw UpdateException("GitHub ответил HTTP ${reply.code}.")
            val source = reply.body?.source() ?: throw UpdateException("GitHub не прислал список релизов.")
            if (source.request(2L * 1024 * 1024)) throw UpdateException("Список релизов слишком большой.")
            val releases = JSONArray(source.readUtf8())
            val candidates = buildList {
                for (i in 0 until releases.length()) {
                    val release = releases.getJSONObject(i)
                    if (release.optBoolean("draft")) continue
                    val tag = release.optString("tag_name")
                    val assets = release.optJSONArray("assets") ?: continue
                    for (j in 0 until assets.length()) {
                        val asset = assets.getJSONObject(j)
                        if (asset.optString("state") != "uploaded") continue
                        add(ReleaseApk(
                            tag = tag,
                            name = asset.optString("name"),
                            url = asset.optString("browser_download_url"),
                            size = asset.optLong("size"),
                            sha256 = asset.optString("digest")
                        ))
                    }
                }
            }
            selectUpdate(currentVersion, candidates)
        }
    }

    suspend fun download(context: Context, release: ReleaseApk, progress: (Int) -> Unit): File =
        withContext(Dispatchers.IO) {
            val directory = File(context.cacheDir, "app-updates")
            if (!directory.isDirectory && !directory.mkdirs()) {
                throw UpdateException("Не удалось создать папку для обновления.")
            }
            val partial = File.createTempFile("goydpi-", ".part", context.cacheDir)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                val request = Request.Builder().url(release.url).build()
                http.newCall(request).execute().use { reply ->
                    if (!reply.isSuccessful) throw UpdateException("GitHub ответил HTTP ${reply.code}.")
                    val body = reply.body ?: throw UpdateException("GitHub не прислал APK.")
                    val reported = body.contentLength()
                    if (reported >= 0 && reported != release.size) {
                        throw UpdateException("Размер APK отличается от указанного в релизе.")
                    }
                    var written = 0L
                    var lastPercent = -1
                    val buffer = ByteArray(64 * 1024)
                    body.byteStream().use { input ->
                        partial.outputStream().buffered().use { output ->
                            while (true) {
                                coroutineContext.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                written += count
                                if (written > release.size) throw UpdateException("APK превышает размер из релиза.")
                                output.write(buffer, 0, count)
                                digest.update(buffer, 0, count)
                                val percent = (written * 100 / release.size).toInt()
                                if (percent != lastPercent) {
                                    progress(percent)
                                    lastPercent = percent
                                }
                            }
                        }
                    }
                    if (written != release.size) throw UpdateException("APK скачан не полностью.")
                }
                val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                if (!release.sha256.equals("sha256:$sha256", ignoreCase = true)) {
                    throw UpdateException("Контрольная сумма APK не совпала. Скачайте обновление повторно.")
                }
                // Android's archive reader needs an APK filename to parse the package.
                val apk = File(directory, "GoyDPI.apk")
                if (!partial.renameTo(apk)) throw UpdateException("Не удалось сохранить APK.")
                try {
                    verifyPackage(context, apk)
                    apk
                } catch (e: Exception) {
                    apk.delete()
                    throw e
                }
            } finally {
                partial.delete()
            }
        }

    @Suppress("DEPRECATION")
    private fun verifyPackage(context: Context, apk: File) {
        val manager = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val installed = manager.getPackageInfo(context.packageName, flags)
        val candidate = manager.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: throw UpdateException("Android не смог прочитать APK.")
        if (candidate.packageName != installed.packageName || candidate.longVersionCode <= installed.longVersionCode) {
            throw UpdateException("APK не подходит для обновления установленной версии.")
        }
        val expected = installed.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        val actual = candidate.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        if (expected.isEmpty() || actual != expected) {
            throw UpdateException("Подпись APK отличается от подписи установленного GoyDPI.")
        }
    }

    companion object {
        const val RELEASES_PAGE = "https://github.com/goyda-labs/goy-dpi/releases"
        private val versions = Regex("""v?(\d{1,5})\.(\d{1,5})(?:\.(\d{1,5}))?(?:-preview\.(\d{1,5}))?""")
        private val sha256 = Regex("sha256:[0-9a-f]{64}", RegexOption.IGNORE_CASE)
        private val apkNames = setOf("GoyDPI-Android.apk", "GoyDPI-Android-preview.apk")

        fun selectUpdate(currentVersion: String, candidates: List<ReleaseApk>): ReleaseApk? {
            val current = versionOrder(currentVersion)?.first
                ?: throw UpdateException("Не удалось определить версию установленного GoyDPI.")
            return candidates.mapNotNull { apk ->
                val order = versionOrder(apk.tag) ?: return@mapNotNull null
                if (order.first <= current || apk.name !in apkNames || apk.size !in 1..256L * 1024 * 1024 ||
                    !sha256.matches(apk.sha256) || apk.url != "$RELEASES_PAGE/download/${apk.tag}/${apk.name}"
                ) return@mapNotNull null
                apk to order
            }.maxWithOrNull(compareBy({ it.second.first }, { it.second.second }, { it.first.name == "GoyDPI-Android.apk" }))
                ?.first
        }

        private fun versionOrder(value: String): Pair<Long, Int>? {
            val groups = versions.matchEntire(value)?.groupValues ?: return null
            val version = groups[1].toLong() * 10_000_000_000L + groups[2].toLong() * 100_000 +
                (groups[3].toLongOrNull() ?: 0L)
            return version to (groups[4].toIntOrNull() ?: Int.MAX_VALUE)
        }

        fun installIntent(context: Context, file: File): Intent {
            if (!file.isFile) throw UpdateException("Скачанный APK больше недоступен. Загрузите его повторно.")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
            return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}

internal class UpdateException(message: String) : IOException(message)
