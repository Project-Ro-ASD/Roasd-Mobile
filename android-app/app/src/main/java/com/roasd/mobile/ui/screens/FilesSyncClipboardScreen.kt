package com.roasd.mobile.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
    var quickClipText by remember { mutableStateOf("") }
    var showAdvancedStorage by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Showcase Feature #2: Instant Verified File Transfer
        item {
            OatCard {
                Text(
                    text = "Anlık Dosya Gönderimi",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "SHA-256 doğrulamalı aktarım. Dosya ulaştığında bilgisayarda klasör otomatik açılır.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = onPickFileToSend,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Dosya Seç ve Bilgisayara Gönder")
                }

                if (transfers.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    transfers.take(5).forEach { item ->
                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.relativePath,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                val statusText = when (item.status) {
                                    TransferStatus.COMPLETED -> "Tamamlandı · Bilgisayarda klasör açıldı"
                                    TransferStatus.TRANSFERRING -> "Gönderiliyor..."
                                    TransferStatus.VERIFYING -> "SHA-256 doğrulanıyor..."
                                    TransferStatus.FAILED -> "Aktarım başarısız"
                                    TransferStatus.CANCELLED -> "İptal edildi"
                                    else -> "Hazırlanıyor..."
                                }
                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (item.status == TransferStatus.FAILED) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                            Text(
                                text = "${(item.progress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = item.progress.coerceIn(0f, 1f),
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (item.status == TransferStatus.OFFERED ||
                            item.status == TransferStatus.TRANSFERRING ||
                            item.status == TransferStatus.VERIFYING
                        ) {
                            TextButton(onClick = { onCancelTransfer(item.transferId) }) {
                                Text("İptal")
                            }
                        }
                    }
                }
            }
        }

        // 2. Showcase Feature #3: Smart Shared Clipboard with Privacy Shield
        item {
            OatCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Akıllı Ortak Pano",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (blockedCount > 0) {
                                "Gizlilik Kalkanı aktif · $blockedCount gizli içerik engellendi"
                            } else {
                                "Şifre ve API anahtarları otomatik engellenir"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = privacyFilterEnabled,
                        onCheckedChange = onSetPrivacyFilter
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = { onPushClipboardText("") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Telefondaki Panoyu Bilgisayara Gönder")
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = quickClipText,
                        onValueChange = { quickClipText = it },
                        placeholder = { Text("Bilgisayara anında metin gönder...") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            if (quickClipText.isNotBlank()) {
                                onPushClipboardText(quickClipText)
                                quickClipText = ""
                            } else {
                                onPushClipboardText("")
                            }
                        },
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("Gönder")
                    }
                }

                if (clipboardHistory.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    clipboardHistory.take(8).forEach { entry ->
                        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                val displayPreview = when {
                                    entry.sensitiveBlocked -> "Gizli içerik engellendi (ağa gönderilmedi)"
                                    !entry.text.isNullOrBlank() -> entry.text
                                    !entry.imageB64.isNullOrBlank() -> "Görsel (${entry.mimeType})"
                                    else -> entry.mimeType
                                }
                                Text(
                                    text = displayPreview,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (entry.sensitiveBlocked) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 2
                                )
                                Text(
                                    text = if (entry.fromRemote) "Bilgisayar → Telefon" else "Telefon → Bilgisayar",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            val raw = entry.text
                            if (!raw.isNullOrBlank() && !entry.sensitiveBlocked) {
                                TextButton(onClick = { onCopyClipboardItem(raw) }) {
                                    Text("Kopyala")
                                }
                            }
                        }
                    }
                    TextButton(onClick = onClearClipboardHistory) {
                        Text("Geçmişi Temizle")
                    }
                }
            }
        }

        // 3. Optional Folder & WebDAV Access (collapsed & off by default = 0 battery usage)
        item {
            OatCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "İsteğe Bağlı Klasör Erişimi",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (webDavState.running) "WebDAV paylaşımı açık" else "Kapalı · Güç tüketmez",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { showAdvancedStorage = !showAdvancedStorage }) {
                        Text(if (showAdvancedStorage) "Gizle" else "Aç")
                    }
                }

                if (showAdvancedStorage) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Bilgisayardan Dosyalara Göz At", style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = webDavState.running,
                            onCheckedChange = onToggleWebDav
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onPickWebDavFolder,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Klasör Seç")
                        }
                        OutlinedButton(
                            onClick = onRescanDropZones,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Eşitle (${dropZones.size})")
                        }
                    }
                }
            }
        }
    }
}
