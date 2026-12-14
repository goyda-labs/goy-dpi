package com.freeroot.zapret.ui.dashboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.freeroot.zapret.data.model.ConnectionMode
import com.freeroot.zapret.data.model.ConnectionState
import com.freeroot.zapret.data.model.ConnectionStatus
import com.freeroot.zapret.engine.dpi.ServiceAccessResult
import com.freeroot.zapret.ui.viewmodel.DashboardViewModel
import com.freeroot.zapret.ui.viewmodel.TestsViewModel
import com.freeroot.zapret.ui.viewmodel.TestState

@Composable
fun OverviewScreen(
    viewModel: DashboardViewModel,
    testsViewModel: TestsViewModel,
    onRequireVpnPermission: (android.content.Intent) -> Unit,
    autoSetup: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val connectionState by viewModel.connectionState.collectAsState()
    val activeMode by viewModel.connectionMode.collectAsState()
    val pingMs by viewModel.pingMs.collectAsState()
    val uptimeSeconds by viewModel.uptimeSeconds.collectAsState()
    val trafficStats by viewModel.trafficStats.collectAsState()
    val diagnosticState by testsViewModel.serviceResults.collectAsState()
    val diagnostics = (diagnosticState as? TestState.Success)?.data

    val tgPort by viewModel.tgWsPort.collectAsState()
    val tgMtPort by viewModel.tgWsMtprotoPort.collectAsState()
    val tgListenIp by viewModel.tgListenIp.collectAsState()
    val tgAutoSelect by viewModel.tgWsAutoSelect.collectAsState()
    val tgSelectedRelay by viewModel.tgWsSelectedRelay.collectAsState()
    val tgSecret by viewModel.tgWsSecret.collectAsState()

    val scrollState = rememberScrollState()

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        autoSetup()

        // 1. Состояние подключения (Header)
        ConnectionHeader(connectionState = connectionState)
        (connectionState as? ConnectionState.Error)?.let {
            Text(it.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        // 2. Кнопка подключения (1-Tap Connect)
        BigConnectButton(
            connectionState = connectionState,
            onClick = {
                viewModel.toggleConnection(context, onRequireVpnPermission)
            }
        )

        // 3. Панель метрик (Пинг, Время, Трафик)
        MetricsRow(
            connectionState = connectionState,
            pingMs = pingMs,
            uptimeSeconds = uptimeSeconds,
            bytesSent = trafficStats.first,
            bytesReceived = trafficStats.second
        )

        // 4. Селектор режимов (Mode Selector)
        ModeSelectorCard(
            currentMode = activeMode,
            onModeSelected = { mode -> viewModel.selectConnectionMode(mode, context) }
        )

        // 5. Быстрый статус сервисов (YouTube, Discord, Telegram, ChatGPT)
        QuickServicesStatusCard(
            services = diagnostics?.results.orEmpty().filter { it.serviceName in OVERVIEW_SERVICES },
            summary = diagnostics?.summary
                ?: (diagnosticState as? TestState.Error)?.message,
            isChecking = diagnosticState is TestState.Loading,
            onRefresh = testsViewModel::runServiceAccessTest
        )

        // 6. Статус WARP & Telegram Relay
        WarpAndTgStatusCard(
            activeMode = activeMode,
            connectionStatus = connectionState.status,
            tgListenIp = tgListenIp,
            tgPort = tgPort,
            tgMtPort = tgMtPort,
            tgAutoSelect = tgAutoSelect,
            tgSelectedRelay = tgSelectedRelay,
            tgSecret = tgSecret
        )
    }
}

@Composable
private fun ConnectionHeader(connectionState: ConnectionState) {
    val (statusText, statusColor) = when (connectionState.status) {
        ConnectionStatus.CONNECTED -> "Защита активна" to MaterialTheme.colorScheme.primary
        ConnectionStatus.CONNECTING -> "Подключение..." to MaterialTheme.colorScheme.tertiary
        ConnectionStatus.DISCONNECTING -> "Отключение..." to MaterialTheme.colorScheme.secondary
        ConnectionStatus.DISCONNECTED -> "Не защищено" to MaterialTheme.colorScheme.onSurfaceVariant
        ConnectionStatus.ERROR -> "Ошибка соединения" to MaterialTheme.colorScheme.error
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(
            imageVector = Icons.Rounded.Shield,
            contentDescription = null,
            tint = statusColor,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = statusText,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = statusColor
        )
    }
}

@Composable
private fun BigConnectButton(
    connectionState: ConnectionState,
    onClick: () -> Unit
) {
    val isConnected = connectionState.status == ConnectionStatus.CONNECTED
    val isConnecting = connectionState.status == ConnectionStatus.CONNECTING

    val infiniteTransition = rememberInfiniteTransition(label = "pulseTransition")

    val rotationAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isConnecting) 1500 else 4000, easing = LinearEasing)
        ),
        label = "rotationAngle"
    )

    val ringScale by infiniteTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = if (isConnecting) 1.15f else if (isConnected) 1.08f else 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isConnecting) 800 else 1800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ringScale"
    )

    val buttonBgColor by animateColorAsState(
        targetValue = when (connectionState.status) {
            ConnectionStatus.CONNECTED -> MaterialTheme.colorScheme.primaryContainer
            ConnectionStatus.CONNECTING -> MaterialTheme.colorScheme.tertiaryContainer
            ConnectionStatus.ERROR -> MaterialTheme.colorScheme.errorContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        },
        animationSpec = tween(400),
        label = "btnBgColor"
    )

    val iconColor by animateColorAsState(
        targetValue = when (connectionState.status) {
            ConnectionStatus.CONNECTED -> MaterialTheme.colorScheme.primary
            ConnectionStatus.CONNECTING -> MaterialTheme.colorScheme.tertiary
            ConnectionStatus.ERROR -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = tween(400),
        label = "iconColor"
    )

    val primaryColor = MaterialTheme.colorScheme.primary
    val tertiaryColor = MaterialTheme.colorScheme.tertiary
    val secondaryColor = MaterialTheme.colorScheme.secondary

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(190.dp)
    ) {
        if (isConnected || isConnecting) {
            Box(
                modifier = Modifier
                    .size(175.dp)
                    .scale(ringScale)
                    .rotate(rotationAngle)
                    .clip(CircleShape)
                    .background(
                        brush = Brush.sweepGradient(
                            listOf(
                                primaryColor.copy(alpha = 0.8f),
                                tertiaryColor.copy(alpha = 0.8f),
                                secondaryColor.copy(alpha = 0.8f),
                                primaryColor.copy(alpha = 0.8f)
                            )
                        )
                    )
            )
        }

        Surface(
            onClick = onClick,
            shape = CircleShape,
            color = buttonBgColor,
            shadowElevation = 12.dp,
            modifier = Modifier.size(155.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize()
            ) {
                if (isConnecting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(135.dp),
                        color = iconColor,
                        strokeWidth = 4.dp
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.PowerSettingsNew,
                    contentDescription = "Подключиться",
                    tint = iconColor,
                    modifier = Modifier.size(72.dp)
                )
            }
        }
    }
}

@Composable
private fun MetricsRow(
    connectionState: ConnectionState,
    pingMs: Int?,
    uptimeSeconds: Long,
    bytesSent: Long,
    bytesReceived: Long
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Max),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Пинг
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Icon(imageVector = Icons.Rounded.Speed, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    text = if (pingMs != null) "$pingMs ms" else "--",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1
                )
                Text(text = "Пинг", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        // Время
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Icon(imageVector = Icons.Rounded.Timer, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    text = formatUptime(uptimeSeconds),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1
                )
                Text(text = "Время", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        // Трафик
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row {
                    Icon(imageVector = Icons.Rounded.ArrowUpward, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                    Icon(imageVector = Icons.Rounded.ArrowDownward, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.secondary)
                }
                Text(
                    text = formatBytes(bytesSent + bytesReceived),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(text = "Трафик", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ModeSelectorCard(
    currentMode: ConnectionMode,
    onModeSelected: (ConnectionMode) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedItemFocus = remember { FocusRequester() }
    val (currentLabel, currentIcon) = connectionModeOption(currentMode)
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(imageVector = Icons.Rounded.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Режим подключения",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }

            BoxWithConstraints(Modifier.fillMaxWidth()) {
                FilledTonalButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(currentIcon, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(currentLabel, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(
                        Icons.Rounded.ExpandMore, contentDescription = null,
                        modifier = Modifier.rotate(if (expanded) 180f else 0f)
                    )
                }
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    modifier = Modifier.width(maxWidth)
                ) {
                    ConnectionMode.entries.forEach { mode ->
                        val isSelected = mode == currentMode
                        val (label, icon) = connectionModeOption(mode)
                        DropdownMenuItem(
                            text = { Text(label) },
                            onClick = {
                                expanded = false
                                if (!isSelected) onModeSelected(mode)
                            },
                            modifier = (if (isSelected) Modifier.focusRequester(selectedItemFocus) else Modifier)
                                .semantics { selected = isSelected },
                            leadingIcon = { Icon(icon, contentDescription = null) },
                            trailingIcon = if (isSelected) {
                                { Icon(Icons.Rounded.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary) }
                            } else null
                        )
                    }
                    LaunchedEffect(expanded) {
                        if (expanded) selectedItemFocus.requestFocus()
                    }
                }
            }
            if (currentMode == ConnectionMode.VPN_WITH_ZAPRET || currentMode == ConnectionMode.COMBINED_ALL) {
                Text("WARP — VPN, ByeDPI — SOCKS5 127.0.0.1:10808",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun connectionModeOption(mode: ConnectionMode) = when (mode) {
    ConnectionMode.VPN_ONLY -> "Только WARP" to Icons.Rounded.VpnKey
    ConnectionMode.ZAPRET_ONLY -> "Только ByeDPI" to Icons.Rounded.Tune
    ConnectionMode.TG_WS_PROXY_ONLY -> "Telegram Proxy" to Icons.AutoMirrored.Rounded.Send
    ConnectionMode.VPN_WITH_ZAPRET -> "VPN + ByeDPI" to Icons.Rounded.Layers
    ConnectionMode.COMBINED_ALL -> "Всё включено" to Icons.Rounded.CheckCircle
}

private val OVERVIEW_SERVICES = setOf("YouTube", "Discord", "Telegram", "ChatGPT", "Google Gemini")

@Composable
private fun QuickServicesStatusCard(
    services: List<ServiceAccessResult>,
    summary: String?,
    isChecking: Boolean,
    onRefresh: () -> Unit
) {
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
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(imageVector = Icons.Rounded.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Сервисы",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                IconButton(onClick = onRefresh, enabled = !isChecking) {
                    if (isChecking) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(imageVector = Icons.Rounded.Refresh, contentDescription = "Обновить")
                    }
                }
            }

            if (summary != null || services.isEmpty()) {
                Text(summary ?: if (isChecking) "Проверяю…" else "Нет результатов",
                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }

            if (services.isNotEmpty()) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val spacing = 8.dp
                    val width = ((maxWidth - spacing * (services.size - 1)) / services.size).coerceAtLeast(132.dp)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(spacing)) {
                        items(services, key = { it.serviceName }) { service ->
                            ServiceStatusBadge(service = service, modifier = Modifier.width(width))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ServiceStatusBadge(
    service: ServiceAccessResult,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isOk = service.status
    val statusText = service.statusText
    OutlinedCard(
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.clickable {
            val statusMsg = "${service.displayName} · $statusText\n${service.url}"
            Toast.makeText(context, statusMsg, Toast.LENGTH_SHORT).show()
        }
    ) {
        Column(
            modifier = Modifier
                .padding(10.dp)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = service.displayName,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = if (isOk) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = if (isOk) Color(0xFF4CAF50) else Color(0xFFF44336),
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun WarpAndTgStatusCard(
    activeMode: ConnectionMode,
    connectionStatus: ConnectionStatus,
    tgListenIp: String = "127.0.0.1",
    tgPort: Int = 1080,
    tgMtPort: Int = 1088,
    tgAutoSelect: Boolean = true,
    tgSelectedRelay: String = "virkgj.co.uk",
    tgSecret: String = "dd00000000000000000000000000000000"
) {
    val context = LocalContext.current
    val isVpnActiveMode = activeMode in listOf(
        ConnectionMode.VPN_ONLY,
        ConnectionMode.VPN_WITH_ZAPRET,
        ConnectionMode.COMBINED_ALL
    )
    val isWarpActive = isVpnActiveMode && connectionStatus == ConnectionStatus.CONNECTED

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // WARP Status Card
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.weight(1f).fillMaxHeight()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Security,
                            contentDescription = null,
                            tint = if (isWarpActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = "WARP Status", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    if (isWarpActive) {
                        Text(text = "Статус: Активен", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = Color(0xFF2E7D32), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(text = "Выход: Germany (WARP)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else {
                        Text(text = "Не используется", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(text = "В режиме ByeDPI/Telegram", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            // Telegram Relay Card
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable {
                        val info = "Telegram Relay\nРежим: ${if (tgAutoSelect) "Автоподбор" else "Ручной ($tgSelectedRelay)"}\nSOCKS5: $tgListenIp:$tgPort\nMTProto: $tgListenIp:$tgMtPort"
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("Telegram Relay Info", info))
                        Toast.makeText(context, "Параметры Telegram скопированы", Toast.LENGTH_SHORT).show()
                    }
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Send,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = "Telegram Relay", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (tgAutoSelect) "Режим: Автоподбор" else "Ручной: $tgSelectedRelay",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(text = "SOCKS5: $tgListenIp:$tgPort", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(text = "MTProto: $tgListenIp:$tgMtPort", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        // Telegram Proxy Actions buttons
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Подключение Telegram Реле",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                com.freeroot.zapret.ui.components.TelegramProxyActions(
                    host = tgListenIp,
                    socksPort = tgPort,
                    mtprotoPort = tgMtPort,
                    secretHex = tgSecret
                )
            }
        }
    }
}

private fun formatUptime(seconds: Long): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) String.format("%02d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format("%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format("%.1f MB", mb)
}
