package com.freeroot.zapret.ui.profiles

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.freeroot.zapret.data.model.TgWsProxyProfile
import com.freeroot.zapret.engine.tg.TgDomainCodec
import com.freeroot.zapret.engine.tg.TgRelayAutoSelector
import com.freeroot.zapret.engine.tg.TgRelayInfo
import com.freeroot.zapret.service.ZapretVpnService
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
fun TgWsProxyEditorDialog(
    profile: TgWsProxyProfile?,
    onDismiss: () -> Unit,
    onSave: (TgWsProxyProfile) -> Unit
) {
    val coroutineScope = rememberCoroutineScope()

    var name by remember { mutableStateOf(profile?.name ?: "Профиль Telegram Proxy") }
    var listenPort by remember { mutableStateOf(profile?.listenPort?.toString() ?: "1080") }
    var mtprotoPort by remember { mutableStateOf(profile?.mtprotoPort?.toString() ?: "1088") }
    var listenIp by remember { mutableStateOf(profile?.listenIp ?: "127.0.0.1") }
    var isAutoSelect by remember { mutableStateOf(profile?.isAutoSelect ?: true) }
    var selectedRelay by remember { mutableStateOf(profile?.selectedRelay ?: "virkgj.co.uk") }
    var targetWsServer by remember { mutableStateOf(profile?.targetWsServer ?: "wss://virkgj.co.uk/ws") }
    var hostHeader by remember { mutableStateOf(profile?.hostHeader ?: "discord.com") }
    var secret by remember { mutableStateOf(profile?.secret ?: "dd00000000000000000000000000000000") }

    var dropdownExpanded by remember { mutableStateOf(false) }

    var isBenchmarking by remember { mutableStateOf(false) }
    var benchmarkProgress by remember { mutableStateOf(0f) }
    var benchmarkResults by remember { mutableStateOf<List<TgRelayInfo>>(emptyList()) }

    val scrollState = rememberScrollState()

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.imePadding(),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (profile == null) "Создание Telegram Proxy" else "Редактирование Telegram Proxy",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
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
                    .heightIn(max = 420.dp)
                    .verticalScroll(scrollState)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Название профиля") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text("Режим выбора реле", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    FilterChip(
                        selected = isAutoSelect,
                        onClick = { isAutoSelect = true },
                        label = { Text("Автоподбор реле", fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp)
                    )
                    FilterChip(
                        selected = !isAutoSelect,
                        onClick = { isAutoSelect = false },
                        label = { Text("Ручной выбор", fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp)
                    )
                }

                if (!isAutoSelect) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = selectedRelay,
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
                                        selectedRelay = domain
                                        targetWsServer = "wss://$domain/ws"
                                        dropdownExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }

                OutlinedButton(
                    onClick = {
                        if (isBenchmarking) return@OutlinedButton
                        coroutineScope.launch {
                            isBenchmarking = true
                            benchmarkProgress = 0f
                            benchmarkResults = emptyList()

                            val results = TgRelayAutoSelector.benchmarkRelays(
                                onProgress = { testedCount, totalCount, _ ->
                                    benchmarkProgress = testedCount.toFloat() / totalCount.toFloat()
                                },
                                socketProtector = { socket -> ZapretVpnService.protectSocket(socket) }
                            )

                            benchmarkResults = results
                            isBenchmarking = false

                            val best = TgRelayAutoSelector.selectBestRelay(results)
                            if (best != null && isAutoSelect) {
                                selectedRelay = best
                                targetWsServer = "wss://$best/ws"
                            }
                        }
                    },
                    enabled = !isBenchmarking,
                    modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
                ) {
                    if (isBenchmarking) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Тестирование... (${(benchmarkProgress * 100).toInt()}%)", fontSize = 12.sp)
                    } else {
                        Icon(imageVector = Icons.Rounded.Speed, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Протестировать все реле", fontSize = 12.sp)
                    }
                }

                if (isBenchmarking) {
                    LinearProgressIndicator(progress = { benchmarkProgress }, modifier = Modifier.fillMaxWidth())
                }

                if (benchmarkResults.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 160.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        benchmarkResults.forEach { relay ->
                            val isSel = relay.domain == selectedRelay
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isSel) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f) else MaterialTheme.colorScheme.surfaceContainerHigh)
                                    .clickable {
                                        selectedRelay = relay.domain
                                        targetWsServer = "wss://${relay.domain}/ws"
                                    }
                                    .padding(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                        Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(if (relay.isAvailable) Color(0xFF4CAF50) else Color(0xFFF44336)))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(text = relay.domain, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                        selected = listenIp == "127.0.0.1",
                        onClick = { listenIp = "127.0.0.1" },
                        label = { Text("127.0.0.1") },
                        modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp)
                    )
                    FilterChip(
                        selected = listenIp == "0.0.0.0",
                        onClick = { listenIp = "0.0.0.0" },
                        label = { Text("0.0.0.0 (LAN)") },
                        modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp)
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = listenPort,
                        onValueChange = { listenPort = it },
                        label = { Text("SOCKS5 Порт") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = mtprotoPort,
                        onValueChange = { mtprotoPort = it },
                        label = { Text("MTProto Порт") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = { Text("Секретный токен MTProto") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                val portInt = listenPort.toIntOrNull() ?: 1080
                val mtPortInt = mtprotoPort.toIntOrNull() ?: 1088
                val secretHex = secret.ifBlank { "dd00000000000000000000000000000000" }

                Text(
                    text = "Быстрый запуск в Telegram:",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold
                )

                com.freeroot.zapret.ui.components.TelegramProxyActions(
                    host = listenIp,
                    socksPort = portInt,
                    mtprotoPort = mtPortInt,
                    secretHex = secretHex
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val pInt = listenPort.toIntOrNull() ?: 1080
                    val mtInt = mtprotoPort.toIntOrNull() ?: 1088
                    val newProfile = TgWsProxyProfile(
                        id = profile?.id ?: UUID.randomUUID().toString(),
                        name = name.ifBlank { "Telegram Proxy" },
                        listenPort = pInt,
                        mtprotoPort = mtInt,
                        listenIp = listenIp,
                        targetWsServer = if (targetWsServer.isNotBlank()) targetWsServer else "wss://$selectedRelay/ws",
                        hostHeader = hostHeader,
                        secret = secret,
                        isAutoSelect = isAutoSelect,
                        selectedRelay = selectedRelay,
                        isEnabled = true
                    )
                    onSave(newProfile)
                    onDismiss()
                },
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            ) {
                Text("Сохранить")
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
