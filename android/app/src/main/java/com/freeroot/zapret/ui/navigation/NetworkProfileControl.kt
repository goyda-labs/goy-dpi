package com.freeroot.zapret.ui.navigation

import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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

@Composable
internal fun NetworkProfileControl(
    profiles: List<NetworkProfile>,
    activeId: String,
    canSwitch: Boolean,
    onSelect: (String) -> Unit,
    onCreate: (String) -> Unit,
    onRename: (String) -> Unit
) {
    val active = profiles.first { it.id == activeId }
    var showProfiles by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }

    OutlinedButton(onClick = { showProfiles = true }, modifier = Modifier.fillMaxWidth()) {
        Text(active.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Rounded.ArrowDropDown, contentDescription = "Профили сети")
    }

    if (showProfiles && !editing) {
        AlertDialog(
            onDismissRequest = { showProfiles = false },
            title = { Text("Профили сети") },
            text = {
                Column {
                    if (!canSwitch) {
                        Text("Для смены профиля отключите подключение и дождитесь завершения проверок.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()).selectableGroup()) {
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
