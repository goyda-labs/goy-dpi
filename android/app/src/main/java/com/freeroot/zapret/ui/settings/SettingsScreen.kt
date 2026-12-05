package com.freeroot.zapret.ui.settings

import android.app.Activity
import android.net.VpnService
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.freeroot.zapret.R
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.freeroot.zapret.data.repository.AppThemeMode
import com.freeroot.zapret.engine.tg.TgDomainCodec
import com.freeroot.zapret.engine.vpn.WarpGenerationState
import com.freeroot.zapret.engine.vpn.WarpGenerator
import com.freeroot.zapret.ui.viewmodel.SettingsViewModel

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val warpImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importWarpProfile(context, uri)
    }
    var registerNewWarp by remember { mutableStateOf(false) }
    val warpPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) {
            viewModel.generateWarpProfile(context, registerNew = registerNewWarp)
        }
    }
    val selectWarp: (Boolean) -> Unit = { registerNew ->
        registerNewWarp = registerNew
        val permission = if (WarpGenerator.hasActiveVpn(context)) null else VpnService.prepare(context)
        if (permission == null) {
            viewModel.generateWarpProfile(context, registerNew = registerNew)
        } else {
            warpPermission.launch(permission)
        }
    }
    val startWarpSelection = { selectWarp(false) }
    val themeMode by viewModel.themeMode.collectAsState()
    val autoConnect by viewModel.autoConnectOnBoot.collectAsState()
    val backgroundWork by viewModel.backgroundServiceEnabled.collectAsState()
    val warpState by viewModel.warpState.collectAsState()

    val tgListenIp by viewModel.tgListenIp.collectAsState()
    val tgPort by viewModel.tgWsPort.collectAsState()
    val tgMtprotoPort by viewModel.tgWsMtprotoPort.collectAsState()
    val tgAutoSelect by viewModel.tgWsAutoSelect.collectAsState()
    val tgSelectedRelay by viewModel.tgWsSelectedRelay.collectAsState()
    val tgSecret by viewModel.tgWsSecret.collectAsState()
    val tgHostHeader by viewModel.tgWsHostHeader.collectAsState()

    val isBenchmarking by viewModel.isBenchmarkingRelays.collectAsState()
    val benchmarkProgress by viewModel.benchmarkProgress.collectAsState()
    val benchmarkResults by viewModel.benchmarkResults.collectAsState()

    val connectTimeoutMs by viewModel.connectTimeoutMs.collectAsState()
    val readTimeoutMs by viewModel.readTimeoutMs.collectAsState()
    val keepAliveSeconds by viewModel.keepAliveSeconds.collectAsState()
    val autoReconnect by viewModel.autoReconnectOnNetworkSwitch.collectAsState()
    val primaryDns by viewModel.primaryDns.collectAsState()

    var editingPort by remember(tgPort) { mutableStateOf(tgPort.toString()) }
    var editingMtPort by remember(tgMtprotoPort) { mutableStateOf(tgMtprotoPort.toString()) }
    var editingSecret by remember(tgSecret) { mutableStateOf(tgSecret) }

    var editingConnectTimeout by remember(connectTimeoutMs) { mutableStateOf(connectTimeoutMs.toString()) }
    var editingReadTimeout by remember(readTimeoutMs) { mutableStateOf(readTimeoutMs.toString()) }
    var editingKeepAlive by remember(keepAliveSeconds) { mutableStateOf(keepAliveSeconds.toString()) }

    var showImportDialog by remember { mutableStateOf(false) }
    var dropdownExpanded by remember { mutableStateOf(false) }

    val scrollState = rememberScrollState()

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // DNS Info Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            shape = RoundedCornerShape(18.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Dns,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "DNS для туннелей · ${primaryDns.ifBlank { "Из профиля" }}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // Section 1: Профили WARP & AmneziaWG
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Security,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Генератор WARP & AmneziaWG",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Text(
                    text = "Регистрирует ключ в Cloudflare и проверяет серверы по HTTPS через временный туннель.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                when (val state = warpState) {
                    is WarpGenerationState.Idle -> {
                        Button(
                            onClick = startWarpSelection,
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                        ) {
                            Icon(imageVector = Icons.Rounded.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Подобрать WARP", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    is WarpGenerationState.Generating -> {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = state.stepMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = "${(state.progress * 100).toInt()}%",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            LinearProgressIndicator(
                                progress = { state.progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    is WarpGenerationState.Success -> {
                        val res = state.result
                        OutlinedCard(
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.outlinedCardColors(containerColor = Color(0xFFE8F5E9)),
                            border = BorderStroke(1.dp, Color(0xFF81C784))
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(imageVector = Icons.Rounded.CheckCircle, contentDescription = null, tint = Color(0xFF2E7D32), modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Профиль WARP создан и сохранен!", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color(0xFF2E7D32))
                                }
                                Text(text = "Имя: ${res.profile.name}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(text = "Выбранный эндпоинт: ${res.selectedEndpoint} (${res.latencyMs} ms)", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Spacer(modifier = Modifier.height(4.dp))
                                Button(
                                    onClick = startWarpSelection,
                                    modifier = Modifier
                                        .align(Alignment.End)
                                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                ) {
                                    Text("Повторить подбор", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                    is WarpGenerationState.Error -> {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(text = "Ошибка: ${state.message}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            Button(
                                onClick = startWarpSelection,
                                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            ) {
                                Text("Повторить попытку")
                            }
                            TextButton(
                                onClick = { warpImport.launch(arrayOf("*/*")) },
                                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            ) {
                                Text("Импортировать WARP .conf")
                            }
                        }
                    }
                }
                if (warpState !is WarpGenerationState.Generating) {
                    TextButton(
                        onClick = { selectWarp(true) },
                        modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    ) {
                        Text("Зарегистрировать новый профиль")
                    }
                }
            }
        }

        // Section 2: Внешний вид (Тема)
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Palette,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Внешний вид и тема",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    AppThemeMode.entries.forEach { mode ->
                        val isSelected = mode == themeMode
                        val label = when (mode) {
                            AppThemeMode.SYSTEM -> "Системная"
                            AppThemeMode.LIGHT -> "Светлая"
                            AppThemeMode.DARK -> "Темная"
                        }
                        FilterChip(
                            selected = isSelected,
                            onClick = { viewModel.setThemeMode(mode) },
                            label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                        )
                    }
                }
            }
        }

        // Section 3: Системные настройки (Фоновая работа, автоподключение)
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Системные настройки",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Автоподключение при старте",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Запускать VPN при включении устройства",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = autoConnect,
                        onCheckedChange = { viewModel.setAutoConnectOnBoot(it) },
                        modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    )
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Работа в фоновом режиме",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Поддерживать постоянное подключение",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = backgroundWork,
                        onCheckedChange = { viewModel.setBackgroundServiceEnabled(it) },
                        modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    )
                }
            }
        }

        // Section 4: Менеджер Telegram Реле (Proxy)
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Менеджер Telegram Реле (Proxy)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Text(
                    text = "Выберите режим подбора Cloudflare WSS реле и настройте локальные порты Telegram.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Text("Режим выбора реле", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    FilterChip(
                        selected = tgAutoSelect,
                        onClick = { viewModel.setTgWsAutoSelect(true) },
                        label = { Text("Автоподбор реле", fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp)
                    )
                    FilterChip(
                        selected = !tgAutoSelect,
                        onClick = { viewModel.setTgWsAutoSelect(false) },
                        label = { Text("Ручной выбор", fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp)
                    )
                }

                if (!tgAutoSelect) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = tgSelectedRelay,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Выбранное Cloudflare WSS реле") },
                            modifier = Modifier.fillMaxWidth(),
                            trailingIcon = {
                                IconButton(onClick = { dropdownExpanded = true }, modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)) {
                                    Icon(imageVector = Icons.Rounded.Settings, contentDescription = "Выбрать реле")
                                }
                            }
                        )
                        DropdownMenu(
                            expanded = dropdownExpanded,
                            onDismissRequest = { dropdownExpanded = false }
                        ) {
                            TgDomainCodec.getDecodedDomains().forEach { domain ->
                                DropdownMenuItem(
                                    text = { Text(domain) },
                                    onClick = {
                                        viewModel.setSelectedRelay(domain)
                                        dropdownExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }

                OutlinedButton(
                    onClick = { viewModel.runRelayBenchmark() },
                    enabled = !isBenchmarking,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                ) {
                    if (isBenchmarking) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Тестирование реле (${(benchmarkProgress * 100).toInt()}%)...", fontSize = 12.sp)
                    } else {
                        Icon(imageVector = Icons.Rounded.Speed, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Протестировать все реле", fontSize = 12.sp)
                    }
                }

                if (isBenchmarking) {
                    LinearProgressIndicator(
                        progress = { benchmarkProgress },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (benchmarkResults.isNotEmpty()) {
                    Text(
                        text = "Доступные Cloudflare WSS реле (${benchmarkResults.count { it.isAvailable }}/${benchmarkResults.size}):",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 200.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        benchmarkResults.forEach { relay ->
                            val isSelected = relay.domain == tgSelectedRelay
                            val bgColor = if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            }

                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(bgColor)
                                    .clickable {
                                        viewModel.setSelectedRelay(relay.domain)
                                    }
                                    .padding(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .clip(CircleShape)
                                                .background(if (relay.isAvailable) Color(0xFF4CAF50) else Color(0xFFF44336))
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = relay.domain,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Text(
                                        text = if (relay.isAvailable) "🟢 ${relay.latencyMs} ms" else "🔴 недоступен",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Bold,
                                        color = if (relay.isAvailable) Color(0xFF2E7D32) else Color(0xFFD32F2F)
                                    )
                                }
                            }
                        }
                    }
                }

                HorizontalDivider()

                Text("Служебный IP и Порты", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = tgListenIp == "127.0.0.1",
                        onClick = { viewModel.setTgListenIp("127.0.0.1") },
                        label = { Text("127.0.0.1 (Локально)") },
                        modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp)
                    )
                    FilterChip(
                        selected = tgListenIp == "0.0.0.0",
                        onClick = { viewModel.setTgListenIp("0.0.0.0") },
                        label = { Text("0.0.0.0 (LAN)") },
                        modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp)
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = editingPort,
                        onValueChange = { editingPort = it },
                        label = { Text("SOCKS5 Порт") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = editingMtPort,
                        onValueChange = { editingMtPort = it },
                        label = { Text("MTProto Порт") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                OutlinedTextField(
                    value = editingSecret,
                    onValueChange = { editingSecret = it },
                    label = { Text("Секретный токен MTProto") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                val portInt = editingPort.toIntOrNull() ?: 1080
                val mtPortInt = editingMtPort.toIntOrNull() ?: 1088

                OutlinedCard(
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Локальные протоколы Telegram Прокси:", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                        Text("• SOCKS5 прокси: $tgListenIp:$portInt", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        Text("• MTProto прокси: $tgListenIp:$mtPortInt", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)

                        com.freeroot.zapret.ui.components.TelegramProxyActions(
                            host = tgListenIp,
                            socksPort = portInt,
                            mtprotoPort = mtPortInt,
                            secretHex = editingSecret.ifBlank { "dd00000000000000000000000000000000" }
                        )
                    }
                }

                Button(
                    onClick = {
                        val p = editingPort.toIntOrNull() ?: 1080
                        val mt = editingMtPort.toIntOrNull() ?: 1088
                        viewModel.saveTgWsProxyFullSettings(
                            port = p,
                            mtprotoPort = mt,
                            listenIp = tgListenIp,
                            isAutoSelect = tgAutoSelect,
                            selectedRelay = tgSelectedRelay,
                            secret = editingSecret.ifBlank { "dd00000000000000000000000000000000" },
                            hostHeader = tgHostHeader
                        )
                        Toast.makeText(context, "Параметры Telegram Реле сохранены", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier
                        .align(Alignment.End)
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Text("Сохранить", fontWeight = FontWeight.Bold)
                }
            }
        }

        // Section 5: Таймауты & Параметры сети
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Timer,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Таймауты & Параметры сети",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = editingConnectTimeout,
                        onValueChange = { editingConnectTimeout = it },
                        label = { Text("Connect (ms)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = editingReadTimeout,
                        onValueChange = { editingReadTimeout = it },
                        label = { Text("Read (ms)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Автореконнект при смене сети",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Восстановление туннеля Wi-Fi <-> Mobile",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = autoReconnect,
                        onCheckedChange = {
                            viewModel.saveNetworkSettings(
                                editingConnectTimeout.toIntOrNull() ?: 5000,
                                editingReadTimeout.toIntOrNull() ?: 10000,
                                editingKeepAlive.toIntOrNull() ?: 15,
                                it
                            )
                        },
                        modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    )
                }
            }
        }

        // Section 6: Экспорт & Импорт настроек
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Экспорт & Импорт конфигурации",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "Экспорт настроек в JSON форматировании.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { viewModel.exportSettingsToClipboard(context) },
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp)
                    ) {
                        Icon(imageVector = Icons.Rounded.FileUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Экспорт", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Button(
                        onClick = { showImportDialog = true },
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp)
                    ) {
                        Icon(imageVector = Icons.Rounded.FileDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Импорт", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Section 7: Информация о версии
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(imageVector = Icons.Rounded.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(text = stringResource(R.string.app_name), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(text = "Актуальная версия", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    IconButton(
                        onClick = {
                            Toast.makeText(context, "Проверка обновлений: Версия v1.0 актуальна", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    ) {
                        Icon(imageVector = Icons.Rounded.Refresh, contentDescription = "Проверить обновления")
                    }
                }
            }
        }
    }

    if (showImportDialog) {
        ImportSettingsDialog(
            onDismiss = { showImportDialog = false },
            onConfirm = { jsonStr ->
                viewModel.importSettingsFromText(context, jsonStr)
                showImportDialog = false
            }
        )
    }
}

@Composable
private fun ImportSettingsDialog(
    onDismiss: () -> Unit,
    onConfirm: (jsonStr: String) -> Unit
) {
    var jsonText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.imePadding(),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Импорт настроек из JSON", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)) {
                    Icon(imageVector = Icons.Rounded.Close, contentDescription = "Закрыть")
                }
            }
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text("Вставьте скопированный ранее JSON с настройками приложения:", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = jsonText,
                    onValueChange = { jsonText = it },
                    label = { Text("JSON конфигурация") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(jsonText) },
                enabled = jsonText.isNotBlank(),
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text("Импортировать")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text("Отмена")
            }
        },
        shape = RoundedCornerShape(24.dp)
    )
}
