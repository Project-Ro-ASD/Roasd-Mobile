package com.roasd.mobile.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.roasd.mobile.modules.ClipboardHistoryItem
import com.roasd.mobile.modules.DropZoneState
import com.roasd.mobile.modules.TransferItemState
import com.roasd.mobile.modules.TransferStatus
import com.roasd.mobile.modules.WebDavServerState

@Composable
fun FilesSyncClipboardScreen(
    transfers: List<TransferItemState>,
    dropZones: List<DropZoneState>,
    webDavState: WebDavServerState,
    clipboardHistory: List<ClipboardHistoryItem>,
    privacyFilterEnabled: Boolean,
    blockedCount: Int,
    onPickFileToSend: () -> Unit,
    onCancelTransfer: (String) -> Unit,
    onRescanDropZones: () -> Unit,
    onPickWebDavFolder: () -> Unit,
    onToggleWebDav: (Boolean) -> Unit,
    onSetPrivacyFilter: (Boolean) -> Unit,
    onPushClipboardText: (String) -> Unit,
    onCopyClipboardItem: (String) -> Unit,
    onClearClipboardHistory: () -> Unit
) {
    var manualClipText by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // --- M02: Resumable File Transfer ---
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("M02 · Kaldığı Yerden Dosya Aktarımı", style = MaterialTheme.typography.titleMedium)
                        Button(onClick = onPickFileToSend) {
                            Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Dosya Seç")
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    if (transfers.isEmpty()) {
                        Text(
                            "Aktif veya geçmiş dosya aktarımı yok. 64 KiB bloklu SHA-256 doğrulamalı aktarım hazır.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            transfers.take(6).forEach { item ->
                                TransferRow(item = item, onCancel = { onCancelTransfer(item.transferId) })
                            }
                        }
                    }
                }
            }
        }

        // --- M03: Drop Zone Sync ---
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("M03 · Drop Zone Klasör Senkronu", style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(onClick = onRescanDropZones) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Tara")
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    dropZones.forEach { zone ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(zone.zoneName, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    zone.lastEvent,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                "${zone.fileCount} dosya",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }

        // --- M04: SAF WebDAV Server ---
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("M04 · Canlı Dosya Sistemi (WebDAV)", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Kök: ${webDavState.rootLabel}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = webDavState.running,
                            onCheckedChange = onToggleWebDav
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onPickWebDavFolder) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("SAF Klasörü Seç")
                        }
                        if (webDavState.running) {
                            OutlinedButton(onClick = { onCopyClipboardItem(webDavState.url) }) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("URL Kopyala")
                            }
                        }
                    }
                    if (webDavState.running) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            "URL: ${webDavState.url}\nBearer Token: ${webDavState.authToken.take(12)}… · İstek: ${webDavState.requestCount}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        // --- M05: Smart Clipboard & Privacy Shield ---
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary)
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text("M05 · Akıllı Pano (20 Geçmiş)", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "Şifre/EXTRA_IS_SENSITIVE kalkanı · $blockedCount engellendi",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(
                            checked = privacyFilterEnabled,
                            onCheckedChange = onSetPrivacyFilter
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = manualClipText,
                            onValueChange = { manualClipText = it },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            label = { Text("Fedora panosuna gönder") }
                        )
                        IconButton(
                            onClick = {
                                if (manualClipText.isNotBlank()) {
                                    onPushClipboardText(manualClipText)
                                    manualClipText = ""
                                }
                            }
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Gönder")
                        }
                        IconButton(onClick = onClearClipboardHistory) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = "Temizle")
                        }
                    }
                }
            }
        }

        items(clipboardHistory, key = { it.entryId }) { item ->
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !item.sensitiveBlocked && !item.text.isNullOrBlank()) {
                        item.text?.let(onCopyClipboardItem)
                    },
                colors = CardDefaults.cardColors(
                    containerColor = if (item.sensitiveBlocked) {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                    }
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (item.sensitiveBlocked) {
                        Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.text ?: "[Görsel: ${item.mimeType}]",
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2
                        )
                        Text(
                            text = if (item.fromRemote) "Fedora'dan geldi" else "S24 FE panosu",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferRow(
    item: TransferItemState,
    onCancel: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(item.relativePath, style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "${item.status.name} · ${item.transferredBytes}/${item.totalBytes} B" +
                        (item.error?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (item.status == TransferStatus.TRANSFERRING || item.status == TransferStatus.OFFERED) {
                IconButton(onClick = onCancel) {
                    Icon(Icons.Rounded.Cancel, contentDescription = "İptal")
                }
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        LinearProgressIndicator(
            progress = { item.progress },
            modifier = Modifier.fillMaxWidth()
        )
    }
}
