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
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import com.freeroot.zapret.data.model.FakePacketParams
import com.freeroot.zapret.data.model.StrategyMode
import com.freeroot.zapret.data.model.ZapretProfile
import java.util.UUID

@Composable
fun ZapretEditorDialog(
    profile: ZapretProfile?,
    onDismiss: () -> Unit,
    onSave: (ZapretProfile) -> Unit
) {
    var name by remember { mutableStateOf(profile?.name ?: "Новая стратегия ByeDPI") }
    var strategyMode by remember { mutableStateOf(profile?.strategyMode ?: StrategyMode.BYE_DPI) }
    var splitPosition by remember { mutableStateOf(profile?.splitPosition?.toString() ?: "2") }
    var ttl by remember { mutableStateOf(profile?.ttl?.toString() ?: "8") }

    val initialFake = profile?.fakePacketParams ?: FakePacketParams()
    var fakeTtl by remember { mutableStateOf(initialFake.fakeTtl.toString()) }
    var fakeSize by remember { mutableStateOf(initialFake.fakeSize.toString()) }
    var fakePayloadHex by remember { mutableStateOf(initialFake.fakePayloadHex ?: "") }
    var repeats by remember { mutableStateOf(initialFake.repeats.toString()) }

    var hostListText by remember { mutableStateOf(profile?.hostList?.joinToString("\n") ?: "googlevideo.com\nyoutube.com\ndiscord.com") }
    var customCommandFlags by remember { mutableStateOf(profile?.customCommandFlags ?: "--split-pos 2 --fake-ttl 8 --disorder") }
    var isDisorder by remember { mutableStateOf(true) }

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
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (profile == null) "Создание ByeDPI" else "Редактирование ByeDPI",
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
                    label = { Text("Название стратегии") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text(
                    text = "Режим стратегии",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StrategyMode.entries.forEach { mode ->
                        FilterChip(
                            selected = mode == strategyMode,
                            onClick = { strategyMode = mode },
                            label = { Text(mode.name) },
                            modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                        )
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                Text(
                    text = "Параметры фрагментации и фейков",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = splitPosition,
                        onValueChange = { splitPosition = it },
                        label = { Text("split-pos") },
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = ttl,
                        onValueChange = { ttl = it },
                        label = { Text("TTL") },
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = fakeTtl,
                        onValueChange = { fakeTtl = it },
                        label = { Text("fake TTL") },
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = fakeSize,
                        onValueChange = { fakeSize = it },
                        label = { Text("fake Size") },
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = repeats,
                        onValueChange = { repeats = it },
                        label = { Text("Повторы") },
                        modifier = Modifier.weight(1f)
                    )
                }

                OutlinedTextField(
                    value = fakePayloadHex,
                    onValueChange = { fakePayloadHex = it },
                    label = { Text("fake payload (Hex)") },
                    placeholder = { Text("160301...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Перестановка сегментов (disorder)",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(
                        checked = isDisorder,
                        onCheckedChange = { isDisorder = it },
                        modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    )
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                Text(
                    text = "Список хостов (hostlists)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                OutlinedTextField(
                    value = hostListText,
                    onValueChange = { hostListText = it },
                    label = { Text("Домены (по одному на строку)") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 90.dp)
                )

                OutlinedTextField(
                    value = customCommandFlags,
                    onValueChange = { customCommandFlags = it },
                    label = { Text("Кастомные флаги командной строки") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val updatedFake = FakePacketParams(
                        fakeTtl = fakeTtl.toIntOrNull() ?: 8,
                        fakeSize = fakeSize.toIntOrNull() ?: 64,
                        fakePayloadHex = fakePayloadHex.ifBlank { null },
                        repeats = repeats.toIntOrNull() ?: 1
                    )
                    val hosts = hostListText.lines().map { it.trim() }.filter { it.isNotEmpty() }

                    val newProfile = ZapretProfile(
                        id = profile?.id ?: UUID.randomUUID().toString(),
                        name = name.ifBlank { "Стратегия ByeDPI" },
                        strategyMode = strategyMode,
                        splitPosition = splitPosition.toIntOrNull() ?: 2,
                        ttl = ttl.toIntOrNull() ?: 8,
                        fakePacketParams = updatedFake,
                        hostList = hosts,
                        customCommandFlags = customCommandFlags,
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
