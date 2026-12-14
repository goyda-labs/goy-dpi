package com.freeroot.zapret.engine.dpi

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.freeroot.zapret.data.model.ConnectionState
import com.freeroot.zapret.data.model.SplitTunnelMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DiagnosticSummary(
    val timestampMs: Long = System.currentTimeMillis(),
    val connectionStateStr: String,
    val activeNetwork: String,
    val splitTunnelSummary: String,
    val exitCountrySummary: String,
    val dnsStatusSummary: String,
    val servicesSummary: String,
    val dpiStatsSummary: String
)

class DiagnosticReportManager {

    fun generateReport(
        context: Context,
        connectionState: ConnectionState,
        splitTunnelMode: SplitTunnelMode,
        selectedPackagesCount: Int,
        exitCountryResult: ExitCountryResult?,
        dnsResults: List<DnsResolverTestResult>,
        serviceDiagnostics: ServiceDiagnostics?,
        dpiEngine: DpiBypassEngine?
    ): String {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val dateStr = dateFormat.format(Date())
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNetworkInfo = getActiveNetworkInfo(connectivityManager)

        val stateStr = when (connectionState) {
            is ConnectionState.Connected -> "Подключено (Профиль: ${connectionState.profileName})"
            is ConnectionState.Connecting -> "Подключение... (${connectionState.profileName})"
            is ConnectionState.Disconnecting -> "Отключение... (${connectionState.profileName})"
            is ConnectionState.Disconnected -> "Отключено"
            is ConnectionState.Error -> "Ошибка: ${connectionState.message}"
        }

        val splitModeStr = when (splitTunnelMode) {
            SplitTunnelMode.ALL_APPS -> "Выключено (Все приложения идут через туннель)"
            SplitTunnelMode.ONLY_SELECTED -> "Только выбранные ($selectedPackagesCount прилож.)"
            SplitTunnelMode.EXCLUDE_SELECTED -> "Все кроме выбранных ($selectedPackagesCount прилож.)"
        }

        val exitStr = if (exitCountryResult != null) {
            val warp = when {
                exitCountryResult.latencyMs < 0 -> "НЕТ ОТВЕТА"
                exitCountryResult.isWarpConfirmed -> "АКТИВЕН"
                else -> "ВЫКЛ"
            }
            "IP: ${exitCountryResult.ip} | Страна: ${exitCountryResult.countryCode} (${exitCountryResult.countryName}) | WARP: $warp"
        } else {
            "Не протестировано"
        }

        val dnsStr = if (dnsResults.isNotEmpty()) {
            dnsResults.joinToString("\n  ") { "- ${it.name} (${it.address}): ${it.medianLatencyMs} мс (Стабильность ${it.stabilityPercent.toInt()}%)" }
        } else {
            "Нет данных"
        }

        val servicesStr = serviceDiagnostics?.let { diagnostics ->
            diagnostics.summary + "\n  " + diagnostics.results.joinToString("\n  ") { service ->
                val http = if (service.httpCode > 0 && !service.statusText.startsWith("HTTP ")) " · HTTP ${service.httpCode}" else ""
                "- ${service.displayName} · ${service.statusText}$http"
            }
        } ?: "Нет данных"

        val dpiStr = if (dpiEngine != null) {
            "Обработано пакетов: ${dpiEngine.packetsProcessed} | Изменено DPI: ${dpiEngine.packetsBypassed} | Объём: ${dpiEngine.bytesProcessed / 1024} КБ"
        } else {
            "Движок DPI остановлен"
        }

        return """
=================================================
       ZAPRET ANDROID - ДИАГНОСТИЧЕСКИЙ ОТЧЁТ
=================================================
Дата проверки: $dateStr
Версия приложения: $version (API ${Build.VERSION.SDK_INT})
Устройство: ${Build.MANUFACTURER} ${Build.MODEL}

1. СТАТУС VPN & ПОДКЛЮЧЕНИЯ:
   Состояние: $stateStr
   Активная сеть: $activeNetworkInfo

2. РАЗДЕЛЬНОЕ ТУННЕЛИРОВАНИЕ (SPLIT TUNNELING):
   Режим: $splitModeStr

3. ВЫХОДНОЙ IP & СТРАНА НАЗНАЧЕНИЯ:
   $exitStr

4. DNS СЕРВЕРЫ И РЕЗОЛВЕРЫ:
  $dnsStr

5. ДОСТУПНОСТЬ КЛЮЧЕВЫХ СЕРВИСОВ ПО HTTPS:
  $servicesStr

6. СТАТИСТИКА ДВИЖКА ОБХОДА DPI:
   $dpiStr
=================================================
""".trimIndent()
    }

    private fun getActiveNetworkInfo(cm: ConnectivityManager?): String {
        if (cm == null) return "Неизвестно"
        val activeNetwork = cm.activeNetwork ?: return "Нет подключения"
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return "Нет данных сети"

        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi (Высокоскоростная)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Мобильная сеть (Cellular)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Другое подключение"
        }
    }
}
