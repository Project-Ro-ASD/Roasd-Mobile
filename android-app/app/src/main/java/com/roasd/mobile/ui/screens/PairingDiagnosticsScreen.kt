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
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.roasd.mobile.core.RoasdPorts
import com.roasd.mobile.core.TransportKind
import com.roasd.mobile.modules.PairingDiagnosticsState
import com.roasd.mobile.modules.TransportStatus

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PairingDiagnosticsScreen(
    pairingState: PairingDiagnosticsState,
    transportStatus: TransportStatus,
    onPairFromQr: (String) -> Unit,
    onConnectHost: (String, Int) -> Unit,
    onSwitchTransport: (TransportKind) -> Unit,
    onRunPingProbe: () -> Unit,
    onRemoveTrustedPeer: (String) -> Unit
) {
    var qrInput by remember { mutableStateOf("") }
    var manualIp by remember { mutableStateOf("192.168.1.") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // --- Local S24 FE Ed25519 Identity ---
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.Fingerprint,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            "S24 FE Ed25519 Kimliği (Android KeyStore)",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    val dev = pairingState.localDevice
                    Text(
                        text = "Cihaz ID: ${dev?.deviceId ?: "—"}\nParmak İzi: ${dev?.fingerprint ?: "—"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
        }

        // --- M20 QR Pairing ---
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.QrCode2, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("M20 · QR TLS/Ed25519 Eşleştirme", style = MaterialTheme.typography.titleMedium)
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        pairingState.pairingStatusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = qrInput,
                        onValueChange = { qrInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 4,
                        label = { Text("Fedora QR JSON veya roasd://pair?... yükü") }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = {
                            if (qrInput.isNotBlank()) {
                                onPairFromQr(qrInput)
                            }
                        }
                    ) {
                        Text("Doğrula ve Eşleştir")
                    }
                }
            }
        }

        // --- M01 Manual IP & Multi-Transport Switcher ---
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Taşıyıcı Failover ve Manuel Bağlantı", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(onClick = { onSwitchTransport(TransportKind.WifiLan) }) {
                            Icon(Icons.Rounded.Wifi, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Wi-Fi LAN")
                        }
                        FilledTonalButton(onClick = { onSwitchTransport(TransportKind.UsbAdb) }) {
                            Icon(Icons.Rounded.Usb, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("USB-ADB")
                        }
                        FilledTonalButton(onClick = { onSwitchTransport(TransportKind.BluetoothRfcomm) }) {
                            Icon(Icons.Rounded.Bluetooth, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("BT RFCOMM")
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = manualIp,
                            onValueChange = { manualIp = it },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            label = { Text("Fedora IP (Port ${RoasdPorts.CONTROL_TLS_TCP})") }
                        )
                        Button(onClick = { onConnectHost(manualIp.trim(), RoasdPorts.CONTROL_TLS_TCP) }) {
                            Text("Bağlan")
                        }
                    }

                    if (transportStatus.discoveredPeers.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text("Keşfedilen Fedora Cihazları", style = MaterialTheme.typography.labelLarge)
                        transportStatus.discoveredPeers.forEach { peer ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(peer.name, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        "${peer.host}:${peer.port} (${peer.source})",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                OutlinedButton(onClick = { onConnectHost(peer.host, peer.port) }) {
                                    Text("Bağlan")
                                }
                            }
                        }
                    }
                }
            }
        }

        // --- Live Diagnostics & Ports 47890-47896 ---
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Bağlantı Teşhisi & Portlar", style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(onClick = onRunPingProbe) {
                            Icon(Icons.Rounded.NetworkCheck, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Ping Ölç")
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    val diag = pairingState.lastDiagnostics
                    Text(
                        text = "Aktif Taşıyıcı: ${transportStatus.activeTransport.label}\n" +
                            "RTT: ${"%.2f".format(transportStatus.rttMs)} ms · Jitter: ${"%.2f".format(transportStatus.jitterMs)} ms\n" +
                            "firewalld Durumu: ${if (diag?.firewalldOk == true) "OK" else "Kontrol bekleniyor"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        RoasdPorts.ALL_PORTS.forEach { port ->
                            AssistChip(onClick = {}, label = { Text(":$port") })
                        }
                    }
                }
            }
        }

        // --- Trusted Peers ---
        item {
            Text(
                "Güvenilir Eşleştirilmiş Cihazlar (${pairingState.trustedPeers.size})",
                style = MaterialTheme.typography.titleMedium
            )
        }

        if (pairingState.trustedPeers.isEmpty()) {
            item {
                Text(
                    "Henüz eşleştirilmiş Fedora bilgisayarı yok.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(pairingState.trustedPeers, key = { it.deviceId }) { peer ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(peer.name, style = MaterialTheme.typography.titleSmall)
                            Text(
                                "${peer.os} · ${peer.fingerprint}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { onRemoveTrustedPeer(peer.deviceId) }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Kaldır")
                        }
                    }
                }
            }
        }
    }
}
