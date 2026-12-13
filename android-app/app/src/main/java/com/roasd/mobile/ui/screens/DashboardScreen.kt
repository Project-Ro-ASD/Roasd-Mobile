package com.roasd.mobile.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.roasd.mobile.core.ModuleState
import com.roasd.mobile.core.ModuleStatusSnapshot
import com.roasd.mobile.core.TransportKind
import com.roasd.mobile.modules.TransportStatus

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(
    transportStatus: TransportStatus,
    moduleStatuses: List<ModuleStatusSnapshot>,
    webDavRunning: Boolean,
    onScanNetwork: () -> Unit,
    onFailover: (TransportKind?) -> Unit,
    onPingProbe: () -> Unit,
    onPickFileToSend: () -> Unit,
    onToggleWebDav: (Boolean) -> Unit,
    onOpenPairingTab: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            ConnectionHeroCard(
                status = transportStatus,
                onFailover = onFailover,
                onPingProbe = onPingProbe,
                onScanNetwork = onScanNetwork
            )
        }

        item {
            Text("Hızlı İşlemler", style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(onClick = onPickFileToSend) {
                    Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Dosya Gönder")
                }
                FilledTonalButton(onClick = { onToggleWebDav(!webDavRunning) }) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (webDavRunning) "WebDAV Durdur" else "WebDAV Başlat")
                }
                OutlinedButton(onClick = onOpenPairingTab) {
                    Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("QR Eşleştir")
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("20 Modül Durumu (M01–M20)", style = MaterialTheme.typography.titleMedium)
                val activeCount = moduleStatuses.count { it.state == ModuleState.Active }
                Text(
                    text = "$activeCount aktif / ${moduleStatuses.size}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        items(moduleStatuses, key = { it.id.wireName }) { snap ->
            ModuleStatusRow(snap)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConnectionHeroCard(
    status: TransportStatus,
    onFailover: (TransportKind?) -> Unit,
    onPingProbe: () -> Unit,
    onScanNetwork: () -> Unit
) {
    val containerColor = if (status.connected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = if (status.connected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (status.connected) {
                            status.peerDevice?.name ?: "Fedora Ana Bilgisayar"
                        } else {
                            "Fedora Bağlantısı Bekleniyor"
                        },
                        style = MaterialTheme.typography.headlineSmall,
                        color = contentColor
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = status.statusMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = contentColor.copy(alpha = 0.85f)
                    )
                }
                Icon(
                    imageVector = when (status.activeTransport) {
                        TransportKind.WifiLan -> Icons.Rounded.Wifi
                        TransportKind.UsbAdb -> Icons.Rounded.Usb
                        TransportKind.BluetoothRfcomm, TransportKind.BluetoothBle -> Icons.Rounded.Bluetooth
                    },
                    contentDescription = status.activeTransport.label,
                    tint = contentColor,
                    modifier = Modifier.size(34.dp)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AssistChip(
                    onClick = {},
                    label = { Text(status.activeTransport.label) }
                )
                AssistChip(
                    onClick = onPingProbe,
                    label = { Text("RTT ${"%.1f".format(status.rttMs)} ms") },
                    leadingIcon = { Icon(Icons.Rounded.NetworkCheck, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
                AssistChip(
                    onClick = {},
                    label = { Text("Jitter ${"%.1f".format(status.jitterMs)} ms") }
                )
                if (status.peerHost != null) {
                    AssistChip(
                        onClick = {},
                        label = { Text("${status.peerHost}:${status.peerPort}") }
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onFailover(null) }) {
                    Text("Otomatik Bağlan")
                }
                OutlinedButton(onClick = onScanNetwork) {
                    Icon(Icons.Rounded.Radar, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("LAN Tara")
                }
            }
        }
    }
}

@Composable
private fun ModuleStatusRow(snapshot: ModuleStatusSnapshot) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "M%02d · %s".format(snapshot.id.number, snapshot.id.title),
                    style = MaterialTheme.typography.titleSmall
                )
                if (snapshot.summary.isNotBlank()) {
                    Text(
                        text = snapshot.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            val badgeText = when (snapshot.state) {
                ModuleState.Active -> "Aktif"
                ModuleState.Ready -> "Hazır"
                ModuleState.Degraded -> "Kısıtlı"
                ModuleState.Error -> "Hata"
                ModuleState.Inactive -> "Kapalı"
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (snapshot.state == ModuleState.Active) {
                    Icon(
                        Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                }
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (snapshot.state == ModuleState.Active) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
    }
}
