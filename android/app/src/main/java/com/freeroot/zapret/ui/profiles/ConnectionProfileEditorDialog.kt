package com.freeroot.zapret.ui.profiles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.freeroot.zapret.data.model.ConnectionMode
import com.freeroot.zapret.data.model.ConnectionProfile
import com.freeroot.zapret.data.model.TgWsProxyProfile
import com.freeroot.zapret.data.model.ZapretProfile
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectionProfileEditorDialog(
    profile: ConnectionProfile?,
    amneziaProfiles: List<AmneziaWgProfile>,
    zapretProfiles: List<ZapretProfile>,
    tgWsProfiles: List<TgWsProxyProfile>,
    onDismiss: () -> Unit,
    onSave: (ConnectionProfile) -> Unit
) {
    var name by remember { mutableStateOf(profile?.name ?: "Новая связка профилей") }
    var mode by remember { mutableStateOf(profile?.mode ?: ConnectionMode.VPN_WITH_ZAPRET) }
    var selectedAmneziaId by remember { mutableStateOf(profile?.amneziaWgProfileId ?: amneziaProfiles.firstOrNull()?.id) }
    var selectedZapretId by remember { mutableStateOf(profile?.zapretProfileId ?: zapretProfiles.firstOrNull()?.id) }
    var selectedTgWsId by remember { mutableStateOf(profile?.tgWsProxyProfileId ?: tgWsProfiles.firstOrNull()?.id) }

    var expandedWg by remember { mutableStateOf(false) }
    var expandedZapret by remember { mutableStateOf(false) }
    var expandedTg by remember { mutableStateOf(false) }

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
                        imageVector = Icons.Rounded.Layers,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (profile == null) "Создание связки" else "Редактирование связки",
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
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(scrollState)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Название связки") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text(
                    text = "Режим работы",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ConnectionMode.entries.forEach { m ->
                        FilterChip(
                            selected = m == mode,
                            onClick = { mode = m },
                            label = { Text(getModeTitle(m), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
                        )
                    }
                }

                HorizontalDivider()

                // Выбор AmneziaWG
                Text(
                    text = "Профиль AmneziaWG VPN",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                ExposedDropdownMenuBox(
                    expanded = expandedWg,
                    onExpandedChange = { expandedWg = !expandedWg }
                ) {
                    val currentWgName = amneziaProfiles.find { it.id == selectedAmneziaId }?.name ?: "Не выбран"
                    OutlinedTextField(
                        value = currentWgName,
                        onValueChange = {},
                        readOnly = true,
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expandedWg) },
                        modifier = Modifier
                            .menuAnchor()
                            .fillMaxWidth()
                    )
                    ExposedDropdownMenu(
                        expanded = expandedWg,
                        onDismissRequest = { expandedWg = false }
                    ) {
                        amneziaProfiles.forEach { wg ->
                            DropdownMenuItem(
                                text = { Text(wg.name) },
                                onClick = {
                                    selectedAmneziaId = wg.id
                                    expandedWg = false
                                }
                            )
                        }
                    }
                }

                // Выбор Zapret
                Text(
                    text = "Стратегия ByeDPI",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                ExposedDropdownMenuBox(
                    expanded = expandedZapret,
                    onExpandedChange = { expandedZapret = !expandedZapret }
                ) {
                    val currentZapretName = zapretProfiles.find { it.id == selectedZapretId }?.name ?: "Не выбрана"
                    OutlinedTextField(
                        value = currentZapretName,
                        onValueChange = {},
                        readOnly = true,
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expandedZapret) },
                        modifier = Modifier
                            .menuAnchor()
                            .fillMaxWidth()
                    )
                    ExposedDropdownMenu(
                        expanded = expandedZapret,
                        onDismissRequest = { expandedZapret = false }
                    ) {
                        zapretProfiles.forEach { z ->
                            DropdownMenuItem(
                                text = { Text(z.name) },
                                onClick = {
                                    selectedZapretId = z.id
                                    expandedZapret = false
                                }
                            )
                        }
                    }
                }

                // Выбор Telegram Proxy
                Text(
                    text = "Профиль Telegram Proxy",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                ExposedDropdownMenuBox(
                    expanded = expandedTg,
                    onExpandedChange = { expandedTg = !expandedTg }
                ) {
                    val currentTgName = tgWsProfiles.find { it.id == selectedTgWsId }?.name ?: "Не выбран"
                    OutlinedTextField(
                        value = currentTgName,
                        onValueChange = {},
                        readOnly = true,
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expandedTg) },
                        modifier = Modifier
                            .menuAnchor()
                            .fillMaxWidth()
                    )
                    ExposedDropdownMenu(
                        expanded = expandedTg,
                        onDismissRequest = { expandedTg = false }
                    ) {
                        tgWsProfiles.forEach { tg ->
                            DropdownMenuItem(
                                text = { Text(tg.name) },
                                onClick = {
                                    selectedTgWsId = tg.id
                                    expandedTg = false
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val newProfile = ConnectionProfile(
                        id = profile?.id ?: UUID.randomUUID().toString(),
                        name = name.ifBlank { "Связка профилей" },
                        mode = mode,
                        amneziaWgProfileId = selectedAmneziaId,
                        zapretProfileId = selectedZapretId,
                        tgWsProxyProfileId = selectedTgWsId,
                        isDefault = profile?.isDefault ?: false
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

private fun getModeTitle(mode: ConnectionMode): String {
    return when (mode) {
        ConnectionMode.VPN_WITH_ZAPRET -> "VPN + ByeDPI"
        ConnectionMode.ZAPRET_ONLY -> "Только ByeDPI"
        ConnectionMode.TG_WS_PROXY_ONLY -> "Только Telegram Proxy"
        ConnectionMode.VPN_ONLY -> "AmneziaWG VPN"
        ConnectionMode.COMBINED_ALL -> "Все вместе"
    }
}
