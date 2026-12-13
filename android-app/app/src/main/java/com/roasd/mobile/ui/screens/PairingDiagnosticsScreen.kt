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
    var hostInput by remember { mutableStateOf(transportStatus.peerHost ?: "192.168.1.106") }
    var qrInput by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Direct Wireless Connection
        item {
            OatCard {
                Text(
                    text = "Bilgisayara Bağlan",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Bilgisayarınızın yerel IP adresini yazın veya ağda otomatik arayın.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = hostInput,
                    onValueChange = { hostInput = it },
                    label = { Text("Bilgisayar IP Adresi") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (hostInput.isNotBlank()) {
                                onConnectHost(hostInput.trim(), RoasdPorts.CONTROL_TLS_TCP)
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("Bağlan")
                    }
                    OutlinedButton(
                        onClick = onScanNetwork,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("Ağı Tara")
                    }
                }

                if (transportStatus.discoveredPeers.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Bulunan Bilgisayarlar",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    transportStatus.discoveredPeers.forEach { peer ->
                        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(peer.name, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    peer.host,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = { onConnectHost(peer.host, peer.port) }) {
                                Text("Seç")
                            }
                        }
                    }
                }
            }
        }

        // 2. Connection Preference
        item {
            OatCard {
                Text(
                    text = "Bağlantı Türü",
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

        // 3. QR Pairing
        item {
            OatCard {
                Text(
                    text = "QR Kod ile Eşleştir",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Bilgisayar ekranındaki QR kod bağlantısını yapıştırın.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = qrInput,
                    onValueChange = { qrInput = it },
                    placeholder = { Text("Eşleştirme kodu...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        if (qrInput.isNotBlank()) {
                            onPairFromQr(qrInput.trim())
                            qrInput = ""
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Eşleştir")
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
