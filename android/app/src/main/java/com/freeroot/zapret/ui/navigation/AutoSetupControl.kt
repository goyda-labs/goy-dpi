package com.freeroot.zapret.ui.navigation

import android.app.Activity
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.freeroot.zapret.engine.dpi.StrategyAutoSelectorState
import com.freeroot.zapret.engine.vpn.WarpGenerator
import com.freeroot.zapret.ui.viewmodel.RoutesAndListsViewModel
import com.freeroot.zapret.ui.viewmodel.SettingsViewModel
import com.freeroot.zapret.ui.viewmodel.StrategiesViewModel

@Composable
internal fun AutoSetupControl(
    settings: SettingsViewModel,
    strategies: StrategiesViewModel,
    lists: RoutesAndListsViewModel
) {
    val context = LocalContext.current
    val running by settings.autoSetupRunning.collectAsState()
    val status by settings.autoSetupStatus.collectAsState()
    val results by settings.autoSetupResults.collectAsState()
    val current by settings.autoSetupStage.collectAsState()
    val strategyState by strategies.autoSelectorState.collectAsState()
    var show by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    var permissionDenied by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) settings.startAutoSetup(context, strategies, lists)
        else permissionDenied = true
    }
    Button(onClick = {
        started = running || results.isNotEmpty()
        permissionDenied = false
        show = true
    }, modifier = Modifier.fillMaxWidth()) { Text("Автоматически настроить GoyDPI") }
    if (show) {
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text("Автонастройка GoyDPI") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val strategy = strategyState as? StrategyAutoSelectorState.Testing
                    Text(when {
                        permissionDenied -> "Разрешение VPN отклонено."
                        running && current == "ByeDPI" && strategy != null ->
                            (if (strategy.checkingDownload) "Финал ByeDPI" else if (strategy.retrying) "Повтор ByeDPI" else "ByeDPI") +
                                " · ${strategy.currentStrategyIndex}/${strategy.totalStrategies}"
                        started -> status.ifBlank { "Подготовка…" }
                        else -> "WARP Generation знает закрытый ключ выданного профиля."
                    })
                    if (started && !permissionDenied) {
                        LinearProgressIndicator(
                            progress = { results.size.toFloat() / settings.autoSetupStages.size },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    for (name in settings.autoSetupStages) {
                        val active = running && current == name
                        val result = if (started && !permissionDenied) results[name] else null
                        Surface(
                            color = if (active) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceContainerHighest,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                                Text(result ?: if (active) "Проверка" else "Ожидает",
                                    modifier = Modifier.weight(1.6f), style = MaterialTheme.typography.bodySmall)
                                if (started && !running && results.isNotEmpty() && !permissionDenied) {
                                    IconButton(onClick = { settings.startAutoSetup(context, strategies, lists, name) },
                                        modifier = Modifier.size(40.dp)) {
                                        Icon(Icons.Rounded.Refresh, contentDescription = "Повторить этап $name")
                                    }
                                }
                            }
                        }
                    }
                }
            },
            dismissButton = {
                if (started && !running && results.isNotEmpty()) {
                    TextButton(onClick = { settings.startAutoSetup(context, strategies, lists) }) { Text("Повторить всё") }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (running) settings.cancelAutoSetup()
                    else if (started) show = false
                    else {
                        started = true
                        val request = if (WarpGenerator.hasActiveVpn(context)) null else VpnService.prepare(context)
                        if (request == null) settings.startAutoSetup(context, strategies, lists)
                        else permission.launch(request)
                    }
                }) { Text(if (running) "Остановить" else if (started) "Закрыть" else "Начать") }
            }
        )
    }
}
