package com.freeroot.zapret.ui.navigation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.freeroot.zapret.data.local.NetworkProfile
import com.freeroot.zapret.data.local.ProfileNetwork

@Composable
internal fun NetworkProfileControl(
    profiles: List<NetworkProfile>,
    activeId: String,
    canSwitch: Boolean,
    automatic: Boolean,
    network: ProfileNetwork?,
    wifiName: String?,
    wifiHint: String?,
    wifiProfile: String?,
    suggestedId: String?,
    assignments: Map<ProfileNetwork, String>,
    onAutomatic: (Boolean) -> Unit,
    onAssign: (ProfileNetwork, String) -> Unit,
    onReadWifi: () -> Unit,
    onAssignWifi: (String?) -> Unit,
    onSelect: (String) -> Unit,
    onCreate: (String) -> Unit,
    onRename: (String) -> Unit
) {
    val active = profiles.first { it.id == activeId }
    var showProfiles by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var assigning by remember { mutableStateOf<ProfileNetwork?>(null) }
    var assigningWifi by remember { mutableStateOf(false) }
    var wifiBindingPending by remember { mutableStateOf(false) }
    LaunchedEffect(showProfiles, editing, automatic, wifiName) {
        if (!showProfiles || editing || !automatic) {
            wifiBindingPending = false
            assigningWifi = false
        } else if (wifiBindingPending && wifiName != null) {
            wifiBindingPending = false
            assigningWifi = true
        }
    }

    OutlinedButton(onClick = { showProfiles = true }, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(active.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (automatic && network != null) {
                val detail = if (activeId == suggestedId) "Автовыбор · ${network.title}"
                    else if (!canSwitch) "${network.title} · смена после отключения" else "${network.title} · вручную"
                Text(detail, style = MaterialTheme.typography.labelSmall)
            }
        }
        Icon(Icons.Rounded.ArrowDropDown, contentDescription = "Профили сети")
    }

    if (showProfiles && !editing) {
        AlertDialog(
            onDismissRequest = { showProfiles = false },
            title = { Text("Профили сети") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    if (!canSwitch) {
                        Text("Для смены профиля отключите подключение и дождитесь завершения проверок.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Column(Modifier.selectableGroup()) {
                        profiles.forEach { profile ->
                            val selected = profile.id == activeId
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .selectable(selected, enabled = canSwitch, role = Role.RadioButton) {
                                        onSelect(profile.id)
                                        showProfiles = false
                                    },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(selected, onClick = null, enabled = canSwitch)
                                Text(profile.name, Modifier.padding(start = 12.dp))
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Автовыбор по сети", Modifier.weight(1f))
                        Switch(checked = automatic, onCheckedChange = onAutomatic)
                    }
                    if (automatic) {
                        ProfileNetwork.entries.forEach { type ->
                            val assigned = profiles.firstOrNull { it.id == assignments[type] }
                            Box {
                                TextButton(onClick = { assigning = type }) {
                                    Text("${type.title} · ${assigned?.name.orEmpty()}")
                                }
                                DropdownMenu(expanded = assigning == type, onDismissRequest = { assigning = null }) {
                                    profiles.forEach { profile ->
                                        DropdownMenuItem(text = { Text(profile.name) }, onClick = {
                                            assigning = null
                                            onAssign(type, profile.id)
                                        })
                                    }
                                }
                            }
                        }
                        if (network == ProfileNetwork.WIFI) {
                            if (wifiName == null) {
                                TextButton(onClick = {
                                    wifiBindingPending = true
                                    onReadWifi()
                                }) { Text("Привязать текущий Wi-Fi") }
                                if (wifiHint != null) Text(wifiHint, style = MaterialTheme.typography.bodySmall)
                            } else {
                                Box {
                                    val profileName = profiles.firstOrNull { it.id == wifiProfile }?.name
                                    TextButton(onClick = { assigningWifi = true }) {
                                        Column {
                                            Text(if (profileName == null) "Привязать текущий Wi-Fi" else profileName)
                                            Text(wifiName, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                    DropdownMenu(expanded = assigningWifi, onDismissRequest = { assigningWifi = false }) {
                                        DropdownMenuItem(text = { Text("Общий профиль Wi-Fi") }, onClick = {
                                            assigningWifi = false
                                            onAssignWifi(null)
                                        })
                                        profiles.forEach { profile ->
                                            DropdownMenuItem(text = { Text(profile.name) }, onClick = {
                                                assigningWifi = false
                                                onAssignWifi(profile.id)
                                            })
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    name = active.name
                    renaming = true
                    editing = true
                }) { Text("Переименовать") }
            },
            confirmButton = {
                TextButton(onClick = {
                    name = ""
                    renaming = false
                    editing = true
                }) { Text("Создать") }
            }
        )
    }

    if (editing) {
        val trimmed = name.trim()
        val duplicate = profiles.any { (!renaming || it.id != activeId) && it.name.equals(trimmed, ignoreCase = true) }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(if (renaming) "Переименовать профиль" else "Новый профиль") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(60) },
                    label = { Text("Название") },
                    singleLine = true,
                    isError = duplicate,
                    supportingText = if (duplicate) {{ Text("Такое название уже есть") }} else null
                )
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("Назад") } },
            confirmButton = {
                TextButton(enabled = trimmed.isNotEmpty() && !duplicate, onClick = {
                    if (renaming) onRename(trimmed) else onCreate(trimmed)
                    editing = false
                    showProfiles = false
                }) { Text("Сохранить") }
            }
        )
    }
}
