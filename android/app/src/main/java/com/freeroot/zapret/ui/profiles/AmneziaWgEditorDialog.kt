package com.freeroot.zapret.ui.profiles

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import com.freeroot.zapret.data.model.AmneziaWgNoiseParams
import com.freeroot.zapret.data.model.AmneziaWgProfile
import java.util.UUID

@Composable
fun AmneziaWgEditorDialog(
    profile: AmneziaWgProfile?,
    onDismiss: () -> Unit,
    onSave: (AmneziaWgProfile) -> Unit
) {
    var name by remember { mutableStateOf(profile?.name ?: "Новый AmneziaWG") }
    var endpoint by remember { mutableStateOf(profile?.endpoints?.joinToString(", ") ?: "1.2.3.4:51820") }
    var address by remember { mutableStateOf(profile?.addresses?.joinToString(", ") ?: "10.0.0.2/32") }
    var privateKey by remember { mutableStateOf(profile?.privateKey ?: "") }
    var publicKey by remember { mutableStateOf(profile?.publicKey ?: "") }
    var presharedKey by remember { mutableStateOf(profile?.presharedKey ?: "") }
    var dnsServers by remember { mutableStateOf(profile?.dnsServers?.joinToString(", ") ?: "1.1.1.1, 8.8.8.8") }
    var mtu by remember { mutableStateOf(profile?.mtu?.toString() ?: "1420") }

    val initialNoise = profile?.noiseParams ?: AmneziaWgNoiseParams()
    var jc by remember { mutableStateOf(initialNoise.jc.toString()) }
    var jmin by remember { mutableStateOf(initialNoise.jmin.toString()) }
    var jmax by remember { mutableStateOf(initialNoise.jmax.toString()) }
    var s1 by remember { mutableStateOf(initialNoise.s1.toString()) }
    var s2 by remember { mutableStateOf(initialNoise.s2.toString()) }
    var h1 by remember { mutableStateOf(initialNoise.headerRanges.getOrNull(0)?.takeIf { it.isNotBlank() } ?: initialNoise.h1.toString()) }
    var h2 by remember { mutableStateOf(initialNoise.headerRanges.getOrNull(1)?.takeIf { it.isNotBlank() } ?: initialNoise.h2.toString()) }
    var h3 by remember { mutableStateOf(initialNoise.headerRanges.getOrNull(2)?.takeIf { it.isNotBlank() } ?: initialNoise.h3.toString()) }
    var h4 by remember { mutableStateOf(initialNoise.headerRanges.getOrNull(3)?.takeIf { it.isNotBlank() } ?: initialNoise.h4.toString()) }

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
                        imageVector = Icons.Rounded.VpnKey,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.padding(start = 8.dp))
                    Text(
                        text = if (profile == null) "Создание AmneziaWG" else "Редактирование AmneziaWG",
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
                Text(
                    text = "Основные параметры",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Название профиля") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = endpoint,
                    onValueChange = { endpoint = it },
                    label = { Text("Endpoint (IP:Порт)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it },
                    label = { Text("Адреса (Address)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = privateKey,
                    onValueChange = { privateKey = it },
                    label = { Text("Private Key") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = publicKey,
                    onValueChange = { publicKey = it },
                    label = { Text("Public Key") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = presharedKey,
                    onValueChange = { presharedKey = it },
                    label = { Text("Preshared Key") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = dnsServers,
                    onValueChange = { dnsServers = it },
                    label = { Text("DNS-серверы") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = mtu,
                    onValueChange = { mtu = it },
                    label = { Text("MTU") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                Text(
                    text = "Параметры шума AmneziaWG",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = jc, onValueChange = { jc = it }, label = { Text("Jc") }, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = jmin, onValueChange = { jmin = it }, label = { Text("Jmin") }, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = jmax, onValueChange = { jmax = it }, label = { Text("Jmax") }, modifier = Modifier.weight(1f))
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = s1, onValueChange = { s1 = it }, label = { Text("S1") }, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = s2, onValueChange = { s2 = it }, label = { Text("S2") }, modifier = Modifier.weight(1f))
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = h1, onValueChange = { h1 = it }, label = { Text("H1") }, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = h2, onValueChange = { h2 = it }, label = { Text("H2") }, modifier = Modifier.weight(1f))
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = h3, onValueChange = { h3 = it }, label = { Text("H3") }, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = h4, onValueChange = { h4 = it }, label = { Text("H4") }, modifier = Modifier.weight(1f))
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val updatedNoise = AmneziaWgNoiseParams(
                        jc = jc.toIntOrNull() ?: 4,
                        jmin = jmin.toIntOrNull() ?: 40,
                        jmax = jmax.toIntOrNull() ?: 70,
                        s1 = s1.toIntOrNull() ?: 15,
                        s2 = s2.toIntOrNull() ?: 30,
                        s3 = initialNoise.s3,
                        s4 = initialNoise.s4,
                        h1 = h1.toLongOrNull() ?: 1L,
                        h2 = h2.toLongOrNull() ?: 2L,
                        h3 = h3.toLongOrNull() ?: 3L,
                        h4 = h4.toLongOrNull() ?: 4L,
                        headerRanges = listOf(h1, h2, h3, h4).map { value ->
                            value.trim().takeIf(com.freeroot.zapret.data.parser.AmneziaWgConfigParser::isMagicHeaderRange).orEmpty()
                        },
                        i5 = initialNoise.i5,
                        i1 = initialNoise.i1,
                        i2 = initialNoise.i2,
                        i3 = initialNoise.i3,
                        i4 = initialNoise.i4,
                        f1 = initialNoise.f1,
                        f2 = initialNoise.f2,
                        f3 = initialNoise.f3,
                        p1 = initialNoise.p1,
                        p2 = initialNoise.p2,
                        p3 = initialNoise.p3,
                        p4 = initialNoise.p4
                    )
                    val newProfile = AmneziaWgProfile(
                        id = profile?.id ?: UUID.randomUUID().toString(),
                        name = name.ifBlank { "AmneziaWG" },
                        endpoints = endpoint.split(",").map { it.trim() }.filter { it.isNotEmpty() },
                        addresses = address.split(",").map { it.trim() }.filter { it.isNotEmpty() },
                        privateKey = privateKey,
                        publicKey = publicKey,
                        presharedKey = presharedKey.ifBlank { null },
                        dnsServers = dnsServers.split(",").map { it.trim() }.filter { it.isNotEmpty() },
                        mtu = mtu.toIntOrNull() ?: 1420,
                        allowedIPs = profile?.allowedIPs ?: listOf("0.0.0.0/0", "::/0"),
                        persistentKeepalive = profile?.persistentKeepalive,
                        noiseParams = updatedNoise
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
