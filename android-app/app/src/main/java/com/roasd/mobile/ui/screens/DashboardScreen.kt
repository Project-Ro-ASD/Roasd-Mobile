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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
    webDavRunning: Boolean,
    onPickFileToSend: () -> Unit,
    onConnectPeer: (String, Int) -> Unit,
    onScanNetwork: () -> Unit,
    onOpenConnect: () -> Unit,
    onOpenTransfer: () -> Unit,
    onOpenTool: (String) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Single clean connection card with instant 1-tap connect for discovered PCs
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
                                    TransportKind.WifiLan -> "Wi-Fi ile bağlı"
                                    TransportKind.UsbAdb -> "USB ile bağlı"
                                    TransportKind.BluetoothRfcomm, TransportKind.BluetoothBle -> "Bluetooth ile bağlı"
                                }
                                "$via · ${transportStatus.peerHost.orEmpty()}"
                            } else if (transportStatus.discoveredPeers.isNotEmpty()) {
                                "Ağda bulundu · ${transportStatus.discoveredPeers.first().host}"
                            } else {
                                "Aynı Wi-Fi ağındaki bilgisayarınız otomatik görünür."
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
                        onClick = onOpenConnect,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(if (transportStatus.connected) "Ayarlar" else "Diğer")
                    }
                }

                // If multiple PCs are nearby and not yet connected, show 1-tap rows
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

        // 2. Quick Actions grid
        item {
            Text(
                text = "Hızlı İşlemler",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    QuickTile(
                        title = "Touchpad",
                        subtitle = "Fare ve sunum",
                        icon = Icons.Rounded.TouchApp,
                        onClick = { onOpenTool("touchpad") },
                        modifier = Modifier.weight(1f)
                    )
                    QuickTile(
                        title = "Dosya Gönder",
                        subtitle = "Hızlı aktarım",
                        icon = Icons.Rounded.UploadFile,
                        onClick = onPickFileToSend,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    QuickTile(
                        title = "Ekran Yansıt",
                        subtitle = "Bilgisayarda izle",
                        icon = Icons.Rounded.Cast,
                        onClick = { onOpenTool("screen") },
                        modifier = Modifier.weight(1f)
                    )
                    QuickTile(
                        title = "Pano",
                        subtitle = "Metin ve görsel",
                        icon = Icons.Rounded.ContentPaste,
                        onClick = onOpenTransfer,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    QuickTile(
                        title = "Telefon Kamerası",
                        subtitle = "Web kamerası yap",
                        icon = Icons.Rounded.PhotoCamera,
                        onClick = { onOpenTool("camera") },
                        modifier = Modifier.weight(1f)
                    )
                    QuickTile(
                        title = "Dosya Erişimi",
                        subtitle = if (webDavRunning) "Açık" else "Kapalı",
                        icon = Icons.Rounded.UploadFile,
                        onClick = onOpenTransfer,
                        modifier = Modifier.weight(1f)
                    )
                }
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

@Composable
private fun QuickTile(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
