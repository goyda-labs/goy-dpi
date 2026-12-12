package com.freeroot.zapret.ui.navigation

import android.app.Activity
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
    var show by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    var permissionDenied by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) settings.startAutoSetup(context, strategies, lists)
        else permissionDenied = true
    }
    Button(onClick = {
        started = running
        permissionDenied = false
        show = true
    }, modifier = Modifier.fillMaxWidth()) { Text("Автоматически настроить GoyDPI") }
    if (show) {
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text("Автонастройка GoyDPI") },
            text = { Text(when {
                permissionDenied -> "Разрешение VPN отклонено."
                started -> status.ifBlank { "Подготовка…" }
                else -> "WARP Generation выдаёт профиль и знает его закрытый ключ."
            }) },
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
