package com.roasd.mobile.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roasd.mobile.core.TransportKind
import com.roasd.mobile.modules.TransportStatus

@Composable
fun DashboardScreen(
    transportStatus: TransportStatus,
    transferCount: Int,
    clipboardBlockedCount: Int,
    onPickFileToSend: () -> Unit,
    onPushClipboardNow: () -> Unit,
    onConnectPeer: (String, Int) -> Unit,
    onScanNetwork: () -> Unit,
    onOpenConnect: () -> Unit,
    onOpenTouchpad: () -> Unit,
    onOpenTransfer: () -> Unit,
    onOpenMoreTools: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Clean Connection & Low-Power Card
        item {
            OatCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (transportStatus.connected) {
                                transportStatus.peerDevice?.name ?: "Bilgisayara Bağlı"
                            } else if (transportStatus.discoveredPeers.isNotEmpty()) {
                                transportStatus.discoveredPeers.first().name
                            } else {
                                "Bilgisayar Aranıyor..."
                            },
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = if (transportStatus.connected) {
                                val via = when (transportStatus.activeTransport) {
                                    TransportKind.WifiLan -> "Wi-Fi"
                                    TransportKind.UsbAdb -> "USB"
                                    TransportKind.BluetoothRfcomm, TransportKind.BluetoothBle -> "Bluetooth"
                                }
                                val rttPart = if (transportStatus.rttMs > 0f) {
                                    " · ${transportStatus.rttMs.toInt()} ms"
                                } else ""
                                "$via · ${transportStatus.peerHost.orEmpty()}$rttPart"
                            } else if (transportStatus.discoveredPeers.isNotEmpty()) {
                                "Ağda bulundu · ${transportStatus.discoveredPeers.first().host}"
                            } else {
                                "Aynı Wi-Fi ağındaki bilgisayar otomatik görünür."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    StatusDotPill(
                        label = if (transportStatus.connected) "Bağlı"
                        else if (transportStatus.discoveredPeers.isNotEmpty()) "Bulundu"
                        else "Aranıyor",
                        active = transportStatus.connected || transportStatus.discoveredPeers.isNotEmpty()
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Subtle Deep-Sleep Power Guard indicator
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.BatterySaver,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Akıllı Güç Tasarrufu · Kullanılmadığında otomatik derin uyku",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                val firstPeer = transportStatus.discoveredPeers.firstOrNull()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = {
                            when {
                                transportStatus.connected -> onPickFileToSend()
                                firstPeer != null -> onConnectPeer(firstPeer.host, firstPeer.port)
                                else -> onScanNetwork()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            when {
                                transportStatus.connected -> "Dosya Gönder"
                                firstPeer != null -> "Tek Dokunuşla Bağlan"
                                else -> "Ağı Tara"
                            }
                        )
                    }
                    OutlinedButton(
                        onClick = if (transportStatus.connected) onPushClipboardNow else onOpenConnect,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(if (transportStatus.connected) "Panoyu Gönder" else "Bağlantı")
                    }
                }

                if (!transportStatus.connected && transportStatus.discoveredPeers.size > 1) {
                    Spacer(modifier = Modifier.height(10.dp))
                    transportStatus.discoveredPeers.drop(1).take(3).forEach { peer ->
                        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(peer.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(peer.host, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            OutlinedButton(
                                onClick = { onConnectPeer(peer.host, peer.port) },
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text("Bağlan")
                            }
                        }
                    }
                }
            }
        }

        // 2. The 3 Core Concurrent Low-Power Features
        item {
            Text(
                text = "Öne Çıkan Özellikler",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FeatureHighlightCard(
                    title = "Touchpad & Hızlı Kumanda",
                    subtitle = "Akıcı dokunmatik fare, çift parmak kaydırma, ekran görüntüsü ve medya tuşları",
                    badge = "Düşük Gecikme",
                    icon = Icons.Rounded.TouchApp,
                    onClick = onOpenTouchpad
                )
                FeatureHighlightCard(
                    title = "Anlık Dosya Gönderimi",
                    subtitle = "SHA-256 doğrulamalı aktarım · Bilgisayarda klasör otomatik açılır",
                    badge = if (transferCount > 0) "$transferCount aktarım" else "Hazır",
                    icon = Icons.Rounded.UploadFile,
                    onClick = onPickFileToSend
                )
                FeatureHighlightCard(
                    title = "Akıllı Ortak Pano",
                    subtitle = "Bilgisayar ↔ Telefon çift yönlü metin ve görsel · Şifreler otomatik engellenir",
                    badge = if (clipboardBlockedCount > 0) "$clipboardBlockedCount korundu" else "Gizlilik Açık",
                    icon = Icons.Rounded.ContentPaste,
                    onClick = onOpenTransfer
                )
            }
        }

        // 3. Subtle link to extra tools (zero background cost unless opened)
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                TextButton(onClick = onOpenMoreTools) {
                    Icon(
                        imageVector = Icons.Rounded.GridView,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Diğer Araçlar")
                }
            }
        }
    }
}

@Composable
private fun FeatureHighlightCard(
    title: String,
    subtitle: String,
    badge: String,
    icon: ImageVector,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                modifier = Modifier.size(44.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = title,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    StatusDotPill(label = badge, active = true)
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
internal fun OatCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        tonalElevation = 0.dp
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            content()
        }
    }
}

@Composable
internal fun StatusDotPill(label: String, active: Boolean) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (active) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        }
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (active) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}
