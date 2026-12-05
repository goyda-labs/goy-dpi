package com.freeroot.zapret.ui.profiles

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.freeroot.zapret.data.model.ConnectionMode
import com.freeroot.zapret.data.model.ConnectionProfile
import com.freeroot.zapret.data.model.TgWsProxyProfile
import com.freeroot.zapret.data.model.ZapretProfile
import com.freeroot.zapret.ui.viewmodel.ProfilesViewModel

@Composable
fun ProfilesScreen(
    viewModel: ProfilesViewModel,
    modifier: Modifier = Modifier
) {
    val amneziaProfiles by viewModel.amneziaProfiles.collectAsState()
    val zapretProfiles by viewModel.zapretProfiles.collectAsState()
    val tgWsProfiles by viewModel.tgWsProfiles.collectAsState()
    val connectionProfiles by viewModel.connectionProfiles.collectAsState()

    var selectedTabIndex by remember { mutableIntStateOf(0) }

    var showImportDialog by remember { mutableStateOf(false) }
    var editingAmneziaProfile by remember { mutableStateOf<AmneziaWgProfile?>(null) }
    var showAmneziaEditor by remember { mutableStateOf(false) }

    var editingZapretProfile by remember { mutableStateOf<ZapretProfile?>(null) }
    var showZapretEditor by remember { mutableStateOf(false) }

    var editingTgWsProfile by remember { mutableStateOf<TgWsProxyProfile?>(null) }
    var showTgWsEditor by remember { mutableStateOf(false) }

    var editingConnectionProfile by remember { mutableStateOf<ConnectionProfile?>(null) }
    var showConnectionEditor by remember { mutableStateOf(false) }

    val tabs = listOf(
        Triple("Связки", Icons.Rounded.Layers, 0),
        Triple("AmneziaWG", Icons.Rounded.VpnKey, 1),
        Triple("Zapret", Icons.Rounded.Tune, 2),
        Triple("Telegram", Icons.AutoMirrored.Rounded.Send, 3)
    )

    Scaffold(
        floatingActionButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (selectedTabIndex == 1) {
                    OutlinedButton(
                        onClick = { showImportDialog = true },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) {
                        Icon(imageVector = Icons.Rounded.FileDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.size(4.dp))
                        Text("Импорт", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }

                FloatingActionButton(
                    onClick = {
                        when (selectedTabIndex) {
                            0 -> { editingConnectionProfile = null; showConnectionEditor = true }
                            1 -> { editingAmneziaProfile = null; showAmneziaEditor = true }
                            2 -> { editingZapretProfile = null; showZapretEditor = true }
                            3 -> { editingTgWsProfile = null; showTgWsEditor = true }
                        }
                    },
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    shape = CircleShape,
                    modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                ) {
                    Icon(imageVector = Icons.Rounded.Add, contentDescription = "Добавить")
                }
            }
        },
        modifier = modifier
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            PrimaryTabRow(
                selectedTabIndex = selectedTabIndex,
                modifier = Modifier.fillMaxWidth()
            ) {
                tabs.forEachIndexed { index, (title, icon, _) ->
                    Tab(
                        selected = selectedTabIndex == index,
                        onClick = { selectedTabIndex = index },
                        icon = { Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        text = {
                            Text(
                                text = title,
                                fontWeight = if (selectedTabIndex == index) FontWeight.Bold else FontWeight.Normal,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp)
            ) {
                when (selectedTabIndex) {
                    0 -> ConnectionProfilesList(
                        profiles = connectionProfiles,
                        onEdit = { editingConnectionProfile = it; showConnectionEditor = true },
                        onDelete = { viewModel.deleteConnectionProfile(it) }
                    )
                    1 -> AmneziaProfilesList(
                        profiles = amneziaProfiles,
                        onEdit = { editingAmneziaProfile = it; showAmneziaEditor = true },
                        onDelete = { viewModel.deleteAmneziaProfile(it) }
                    )
                    2 -> ZapretProfilesList(
                        profiles = zapretProfiles,
                        onEdit = { editingZapretProfile = it; showZapretEditor = true },
                        onDelete = { viewModel.deleteZapretProfile(it) }
                    )
                    3 -> TgWsProfilesList(
                        profiles = tgWsProfiles,
                        onEdit = { editingTgWsProfile = it; showTgWsEditor = true },
                        onDelete = { viewModel.deleteTgWsProfile(it) }
                    )
                }
            }
        }
    }

    if (showImportDialog) {
        ImportConfigDialog(
            onDismiss = { showImportDialog = false },
            onImport = { text, name ->
                viewModel.importAmneziaConfig(text, name)
            }
        )
    }

    if (showAmneziaEditor) {
        AmneziaWgEditorDialog(
            profile = editingAmneziaProfile,
            onDismiss = { showAmneziaEditor = false },
            onSave = { viewModel.saveAmneziaProfile(it) }
        )
    }

    if (showZapretEditor) {
        ZapretEditorDialog(
            profile = editingZapretProfile,
            onDismiss = { showZapretEditor = false },
            onSave = { viewModel.saveZapretProfile(it) }
        )
    }

    if (showTgWsEditor) {
        TgWsProxyEditorDialog(
            profile = editingTgWsProfile,
            onDismiss = { showTgWsEditor = false },
            onSave = { viewModel.saveTgWsProfile(it) }
        )
    }

    if (showConnectionEditor) {
        ConnectionProfileEditorDialog(
            profile = editingConnectionProfile,
            amneziaProfiles = amneziaProfiles,
            zapretProfiles = zapretProfiles,
            tgWsProfiles = tgWsProfiles,
            onDismiss = { showConnectionEditor = false },
            onSave = { viewModel.saveConnectionProfile(it) }
        )
    }
}

@Composable
private fun ConnectionProfilesList(
    profiles: List<ConnectionProfile>,
    onEdit: (ConnectionProfile) -> Unit,
    onDelete: (String) -> Unit
) {
    if (profiles.isEmpty()) {
        EmptyProfilesPlaceholder("Нет сохраненных связок профилей")
    } else {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(profiles, key = { it.id }) { item ->
                var menuExpanded by remember { mutableStateOf(false) }

                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(imageVector = Icons.Rounded.Layers, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(20.dp))
                                }
                            }

                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = item.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(text = getModeTitle(item.mode), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }

                        Box {
                            IconButton(
                                onClick = { menuExpanded = true },
                                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            ) {
                                Icon(imageVector = Icons.Rounded.MoreVert, contentDescription = "Действия")
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Редактировать") },
                                    leadingIcon = { Icon(imageVector = Icons.Rounded.Edit, contentDescription = null) },
                                    onClick = {
                                        onEdit(item)
                                        menuExpanded = false
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Удалить", color = MaterialTheme.colorScheme.error) },
                                    leadingIcon = { Icon(imageVector = Icons.Rounded.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                                    onClick = {
                                        onDelete(item.id)
                                        menuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AmneziaProfilesList(
    profiles: List<AmneziaWgProfile>,
    onEdit: (AmneziaWgProfile) -> Unit,
    onDelete: (String) -> Unit
) {
    if (profiles.isEmpty()) {
        EmptyProfilesPlaceholder("Нет профилей AmneziaWG")
    } else {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(profiles, key = { it.id }) { item ->
                var menuExpanded by remember { mutableStateOf(false) }

                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(imageVector = Icons.Rounded.VpnKey, contentDescription = null, tint = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.size(20.dp))
                                }
                            }

                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = item.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = "Endpoint: ${item.endpoints.firstOrNull() ?: "n/a"} | Jc:${item.noiseParams.jc}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Box {
                            IconButton(
                                onClick = { menuExpanded = true },
                                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            ) {
                                Icon(imageVector = Icons.Rounded.MoreVert, contentDescription = "Действия")
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Редактировать") },
                                    leadingIcon = { Icon(imageVector = Icons.Rounded.Edit, contentDescription = null) },
                                    onClick = {
                                        onEdit(item)
                                        menuExpanded = false
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Удалить", color = MaterialTheme.colorScheme.error) },
                                    leadingIcon = { Icon(imageVector = Icons.Rounded.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                                    onClick = {
                                        onDelete(item.id)
                                        menuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ZapretProfilesList(
    profiles: List<ZapretProfile>,
    onEdit: (ZapretProfile) -> Unit,
    onDelete: (String) -> Unit
) {
    if (profiles.isEmpty()) {
        EmptyProfilesPlaceholder("Нет стратегий Zapret")
    } else {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(profiles, key = { it.id }) { item ->
                var menuExpanded by remember { mutableStateOf(false) }

                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(imageVector = Icons.Rounded.Tune, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(20.dp))
                                }
                            }

                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = item.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = "split:${item.splitPosition} | ttl:${item.fakePacketParams.fakeTtl} | ${item.strategyMode.name}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Box {
                            IconButton(
                                onClick = { menuExpanded = true },
                                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            ) {
                                Icon(imageVector = Icons.Rounded.MoreVert, contentDescription = "Действия")
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Редактировать") },
                                    leadingIcon = { Icon(imageVector = Icons.Rounded.Edit, contentDescription = null) },
                                    onClick = {
                                        onEdit(item)
                                        menuExpanded = false
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Удалить", color = MaterialTheme.colorScheme.error) },
                                    leadingIcon = { Icon(imageVector = Icons.Rounded.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                                    onClick = {
                                        onDelete(item.id)
                                        menuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TgWsProfilesList(
    profiles: List<TgWsProxyProfile>,
    onEdit: (TgWsProxyProfile) -> Unit,
    onDelete: (String) -> Unit
) {
    if (profiles.isEmpty()) {
        EmptyProfilesPlaceholder("Нет профилей Telegram Proxy")
    } else {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(profiles, key = { it.id }) { item ->
                val mtPort = if (item.listenPort == 1080) 1088 else item.listenPort + 8
                val secretHex = item.secret.ifBlank { "dd00000000000000000000000000000000" }
                var menuExpanded by remember { mutableStateOf(false) }

                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(40.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(imageVector = Icons.AutoMirrored.Rounded.Send, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(20.dp))
                                    }
                                }

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(text = item.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        text = "Port:${item.listenPort} | WS:${item.targetWsServer}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            Box {
                                IconButton(
                                    onClick = { menuExpanded = true },
                                    modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                ) {
                                    Icon(imageVector = Icons.Rounded.MoreVert, contentDescription = "Действия")
                                }
                                DropdownMenu(
                                    expanded = menuExpanded,
                                    onDismissRequest = { menuExpanded = false }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Редактировать") },
                                        leadingIcon = { Icon(imageVector = Icons.Rounded.Edit, contentDescription = null) },
                                        onClick = {
                                            onEdit(item)
                                            menuExpanded = false
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Удалить", color = MaterialTheme.colorScheme.error) },
                                        leadingIcon = { Icon(imageVector = Icons.Rounded.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                                        onClick = {
                                            onDelete(item.id)
                                            menuExpanded = false
                                        }
                                    )
                                }
                            }
                        }

                        com.freeroot.zapret.ui.components.TelegramProxyActions(
                            socksPort = item.listenPort,
                            mtprotoPort = mtPort,
                            secretHex = secretHex
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyProfilesPlaceholder(text: String) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun getModeTitle(mode: ConnectionMode): String {
    return when (mode) {
        ConnectionMode.VPN_WITH_ZAPRET -> "VPN + ByeDPI"
        ConnectionMode.ZAPRET_ONLY -> "Только ByeDPI"
        ConnectionMode.TG_WS_PROXY_ONLY -> "Только Telegram Proxy"
        ConnectionMode.VPN_ONLY -> "AmneziaWG VPN"
        ConnectionMode.COMBINED_ALL -> "Все вместе"
    }
}
