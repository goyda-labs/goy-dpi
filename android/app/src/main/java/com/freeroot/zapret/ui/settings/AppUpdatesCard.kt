package com.freeroot.zapret.ui.settings

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.freeroot.zapret.data.update.AppUpdateState
import com.freeroot.zapret.data.update.AppUpdates
import com.freeroot.zapret.data.update.UpdateException
import com.freeroot.zapret.ui.viewmodel.SettingsViewModel

@Composable
internal fun AppUpdatesCard(viewModel: SettingsViewModel) {
    val context = LocalContext.current
    val version = remember(context) {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }
    val state by viewModel.appUpdateState.collectAsState()
    fun open(intent: () -> Intent) {
        try {
            context.startActivity(intent())
        } catch (e: Exception) {
            val message = (e as? UpdateException)?.message ?: "Android не смог открыть этот экран."
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }
    fun install() {
        val ready = state as? AppUpdateState.Ready ?: return
        open { AppUpdates.installIntent(context, ready.file) }
    }
    val installPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) install()
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Обновления GoyDPI", style = MaterialTheme.typography.titleMedium)
            Text("Установлена версия ${version.ifBlank { "не определена" }}", style = MaterialTheme.typography.bodySmall)
            when (val update = state) {
                AppUpdateState.Idle -> Unit
                AppUpdateState.Checking -> {
                    Text("Проверяю GitHub…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                AppUpdateState.UpToDate -> Text("Более новой версии нет.")
                is AppUpdateState.Available -> {
                    val megabytes = (update.release.size + 524_288) / 1_048_576
                    Text("Доступна ${update.release.tag} · $megabytes МБ")
                    Button(onClick = { viewModel.downloadAppUpdate(context, update.release) }) {
                        Text("Скачать обновление")
                    }
                }
                is AppUpdateState.Downloading -> {
                    Text(if (update.percent < 100) "Загрузка · ${update.percent}%" else "Проверяю APK…")
                    LinearProgressIndicator(
                        progress = { update.percent / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                is AppUpdateState.Ready -> {
                    Text("APK проверен. Подтвердите обновление в установщике Android.")
                    Button(onClick = {
                        if (context.packageManager.canRequestPackageInstalls()) {
                            install()
                        } else {
                            try {
                                installPermission.launch(Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    "package:${context.packageName}".toUri()
                                ))
                            } catch (_: Exception) {
                                Toast.makeText(context, "Не удалось открыть разрешение на установку.", Toast.LENGTH_LONG).show()
                            }
                        }
                    }) { Text("Установить обновление") }
                }
                is AppUpdateState.Error -> {
                    Text(update.message, color = MaterialTheme.colorScheme.error)
                    update.retry?.let { release ->
                        Button(onClick = { viewModel.downloadAppUpdate(context, release) }) {
                            Text("Скачать повторно")
                        }
                    }
                }
            }
            if (state !is AppUpdateState.Checking && state !is AppUpdateState.Downloading &&
                state !is AppUpdateState.Available
            ) {
                OutlinedButton(onClick = { viewModel.checkAppUpdate(version) }) {
                    Text("Проверить обновления")
                }
            }
            TextButton(onClick = { open { Intent(Intent.ACTION_VIEW, AppUpdates.RELEASES_PAGE.toUri()) } }) {
                Text("Релизы на GitHub")
            }
        }
    }
}
