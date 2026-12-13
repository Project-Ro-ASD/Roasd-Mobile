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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.dp
import com.roasd.mobile.core.RoasdPorts
import com.roasd.mobile.core.TransportKind
import com.roasd.mobile.modules.PairingDiagnosticsState
import com.roasd.mobile.modules.TransportStatus

@Composable
fun PairingDiagnosticsScreen(
    pairingState: PairingDiagnosticsState,
    transportStatus: TransportStatus,
    onPairFromQr: (String) -> Unit,
    onConnectHost: (String, Int) -> Unit,
    onSwitchTransport: (TransportKind) -> Unit,
    onScanNetwork: () -> Unit,
    onRemoveTrustedPeer: (String) -> Unit
) {
    var showManualIp by remember { mutableStateOf(false) }
    var hostInput by remember { mutableStateOf(transportStatus.peerHost ?: "192.168.1.106") }
    var pairingCodeInput by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Automatic 1-Tap Nearby Computers (Zero QR copy/paste!)
        item {
            OatCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Yakındaki Bilgisayarlar",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Aynı Wi-Fi ağındaki bilgisayarlar otomatik listelenir.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = onScanNetwork) {
                        Text("Yenile")
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                if (transportStatus.discoveredPeers.isEmpty()) {
                    Text(
                        text = "Henüz bilgisayar görünmedi. Bilgisayarınızda Roasd açıkken Yenile'ye dokunun.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = onScanNetwork,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Bilgisayar Ara")
                    }
                } else {
                    transportStatus.discoveredPeers.forEachIndexed { idx, peer ->
                        if (idx > 0) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                        }
                        val isThisConnected = transportStatus.connected && transportStatus.peerHost == peer.host
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = peer.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = peer.host,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (isThisConnected) {
                                StatusDotPill(label = "Bağlı", active = true)
                            } else {
                                Button(
                                    onClick = { onConnectHost(peer.host, peer.port) },
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text("Bağlan")
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2. Connection Type Preference
        item {
            OatCard {
                Text(
                    text = "Bağlantı Yöntemi",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = transportStatus.activeTransport == TransportKind.WifiLan,
                        onClick = { onSwitchTransport(TransportKind.WifiLan) },
                        label = { Text("Wi-Fi") }
                    )
                    FilterChip(
                        selected = transportStatus.activeTransport == TransportKind.BluetoothRfcomm,
                        onClick = { onSwitchTransport(TransportKind.BluetoothRfcomm) },
                        label = { Text("Bluetooth") }
                    )
                    FilterChip(
                        selected = transportStatus.activeTransport == TransportKind.UsbAdb,
                        onClick = { onSwitchTransport(TransportKind.UsbAdb) },
                        label = { Text("USB") }
                    )
                }
            }
        }

        // 3. Optional Manual IP (collapsed by default — only needed on isolated networks)
        item {
            OatCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Manuel IP ile Bağlan",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Otomatik keşif engelli ağlarda doğrudan bağlanın.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { showManualIp = !showManualIp }) {
                        Text(if (showManualIp) "Gizle" else "Aç")
                    }
                }

                if (showManualIp) {
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = hostInput,
                        onValueChange = { hostInput = it },
                        label = { Text("Bilgisayar IP Adresi") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = {
                            if (hostInput.isNotBlank()) {
                                onConnectHost(hostInput.trim(), RoasdPorts.CONTROL_TLS_TCP)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("IP ile Bağlan")
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = pairingCodeInput,
                        onValueChange = { pairingCodeInput = it },
                        label = { Text("Eşleştirme Bağlantısı") },
                        placeholder = { Text("roasd://pair?...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = {
                            val trimmed = pairingCodeInput.trim()
                            if (trimmed.isNotEmpty()) {
                                onPairFromQr(trimmed)
                                pairingCodeInput = ""
                            }
                        },
                        enabled = pairingCodeInput.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("Eşleştirme Koduyla Bağlan")
                    }
                    if (pairingState.pairingStatusMessage.isNotBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = pairingState.pairingStatusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (pairingState.trustedPeers.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Kayıtlı Bilgisayarlar",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    pairingState.trustedPeers.forEach { peer ->
                        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(peer.name, modifier = Modifier.weight(1f))
                            TextButton(onClick = { onRemoveTrustedPeer(peer.deviceId) }) {
                                Text("Kaldır")
                            }
                        }
                    }
                }
            }
        }
    }
}
