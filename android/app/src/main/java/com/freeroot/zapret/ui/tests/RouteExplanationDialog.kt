package com.freeroot.zapret.ui.tests

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun RouteExplanationDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    var host by remember { mutableStateOf("www.youtube.com") }
    var requested by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf("") }
    LaunchedEffect(requested) {
        val target = requested ?: return@LaunchedEffect
        result = "Проверяю…"
        result = withContext(Dispatchers.IO) { explainRoute(context, target) }
        requested = null
    }
    AlertDialog(
        onDismissRequest = onClose,
        modifier = Modifier.imePadding(),
        title = { Text("Маршрут сайта") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Системный маршрут для GoyDPI")
                OutlinedTextField(host, { host = it.take(253) }, label = { Text("Домен или IP") },
                    singleLine = true, enabled = requested == null)
                if (result.isNotEmpty()) Text(result)
            }
        },
        confirmButton = {
            TextButton(onClick = { requested = host.trim() }, enabled = host.isNotBlank() && requested == null) {
                Text("Проверить")
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Закрыть") } }
    )
}

private fun explainRoute(context: Context, host: String): String {
    if (!host.matches(Regex("[\\p{L}\\p{N}_.:-]+"))) return "Введите домен или IP"
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val network = manager.activeNetwork ?: return "Нет активной сети"
    val link = manager.getLinkProperties(network) ?: return "Маршрут недоступен"
    val vpn = manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    val addresses = try { InetAddress.getAllByName(host).distinct().take(4) }
    catch (_: UnknownHostException) { return "DNS не вернул адрес" }
    if (manager.activeNetwork != network) return "Сеть сменилась, повторите проверку"
    return addresses.joinToString("\n") { address ->
        val matched = link.routes.filter { it.destination.contains(address) }.maxByOrNull { it.destination.prefixLength }
        val description = matched?.let { "${it.destination} · ${if (vpn) "VPN" else it.`interface` ?: "напрямую"}" }
            ?: if (vpn) "Вне маршрутов VPN" else "Маршрут не найден"
        "${address.hostAddress} → $description"
    }
}
