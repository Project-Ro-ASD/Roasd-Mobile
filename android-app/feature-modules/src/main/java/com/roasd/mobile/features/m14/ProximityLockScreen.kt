package com.roasd.mobile.features.m14

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner
import com.roasd.mobile.features.ui.StatusPill
import java.util.UUID

@Composable
fun ProximityLockScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findFragmentActivity() }
    val controller = remember(context, bridge) { BleProximityBiometric(context, bridge) }
    val state by controller.state.collectAsState()
    val incoming by bridge.incomingEvents.collectAsState()
    var simulatedRssi by remember { mutableFloatStateOf(state.rssiDbm.toFloat()) }

    val blePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        if (results.values.all { it }) {
            controller.startBeacon()
        }
    }

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId == FeatureModuleIds.M14_BLE_PROXIMITY_LOCK) {
            controller.handleIncomingEnvelope(env.type, env.dataAsJsonObject())
        }
    }

    DisposableEffect(controller) {
        onDispose { controller.stopBeacon() }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ModuleHeaderBanner(
            moduleCode = "M14 · BLE PROXIMITY & BIOMETRIC",
            title = "BLE Yakınlık & Biyometrik Kilit",
            description = "Bluetooth LE RSSI sinyali ile uzaklaştığınızda Fedora oturumunu kilitler, S24 FE parmak izi ile güvenli şekilde açar.",
            statusLabel = if (state.isAdvertising) "Beacon Aktif" else "Kapalı",
            isActive = state.isAdvertising,
        )

        FeatureCard(
            title = "BLE Yakınlık İşaretçisi",
            subtitle = "Service UUID: ${BleProximityBiometric.ROASD_BLE_SERVICE_UUID}",
            trailing = {
                StatusPill(
                    label = state.zone.label,
                    active = state.zone == ProximityZone.IMMEDIATE || state.zone == ProximityZone.NEAR,
                )
            },
        ) {
            Text(
                text = "Ham RSSI: ${state.rssiDbm} dBm  •  Düzleştirilmiş: ${"%.1f".format(state.smoothedRssi)} dBm",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )

            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (state.isAdvertising) {
                        controller.stopBeacon()
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        blePermissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.BLUETOOTH_ADVERTISE,
                                Manifest.permission.BLUETOOTH_CONNECT,
                            ),
                        )
                    } else {
                        controller.startBeacon()
                    }
                },
                colors = if (state.isAdvertising) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) {
                Text(if (state.isAdvertising) "BLE Beacon'ı Durdur" else "BLE Beacon'ı Başlat")
            }

            Column {
                Text(
                    text = "RSSI Test Simülasyonu (${simulatedRssi.toInt()} dBm)",
                    style = MaterialTheme.typography.labelMedium,
                )
                Slider(
                    value = simulatedRssi,
                    onValueChange = { v ->
                        simulatedRssi = v
                        controller.reportRssiSample(v.toInt())
                    },
                    valueRange = -100f..-40f,
                )
            }

            state.lastError?.let { err ->
                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }

        FeatureCard(
            title = "Parmak İzi ile Kilit Açma Onayı",
            subtitle = state.lastAuthResult,
        ) {
            val activeNonce = state.pendingChallengeNonce
            if (activeNonce != null) {
                Text(
                    text = "Bekleyen Fedora challenge: ${activeNonce.take(12)}…",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val nonce = activeNonce ?: UUID.randomUUID().toString()
                        controller.promptBiometricUnlock(activity, nonce)
                    },
                ) {
                    Text("Parmak İzi ile Aç")
                }
                OutlinedButton(
                    onClick = {
                        val nonce = activeNonce ?: "manual_lock"
                        controller.dispatchApproval(nonce, approved = false)
                    },
                ) {
                    Text("Reddet")
                }
            }

            if (!controller.isBiometricAvailable()) {
                FilledTonalButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = false,
                    onClick = {},
                ) {
                    Text("Cihazda biyometrik kilit kayıtlı değil")
                }
            }
        }
    }
}

private tailrec fun Context.findFragmentActivity(): FragmentActivity? = when (this) {
    is FragmentActivity -> this
    is ContextWrapper -> baseContext.findFragmentActivity()
    else -> null
}
