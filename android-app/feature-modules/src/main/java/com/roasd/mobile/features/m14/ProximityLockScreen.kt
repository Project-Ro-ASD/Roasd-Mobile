package com.roasd.mobile.features.m14

import android.Manifest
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.ui.CleanActionButton
import com.roasd.mobile.features.ui.CleanCard
import com.roasd.mobile.features.ui.CleanStatusPill

private fun ProximityZone.friendlyLabel(): String = when (this) {
    ProximityZone.IMMEDIATE -> "Çok yakın"
    ProximityZone.NEAR -> "Yakın"
    ProximityZone.FAR -> "Uzak"
    ProximityZone.LOST -> "Menzil dışı"
}

@Composable
fun ProximityLockScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val controller = remember(context, bridge) { BleProximityBiometric(context, bridge) }
    val state by controller.state.collectAsState()
    var awaitingManualChallenge by remember { mutableStateOf(false) }

    val blePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        if (results.values.all { it }) {
            runCatching { controller.startBeacon() }
        }
    }

    LaunchedEffect(bridge) {
        bridge.incomingEvents.collect { env ->
            if (env.moduleId == FeatureModuleIds.M14_BLE_PROXIMITY_LOCK) {
                runCatching { controller.handleIncomingEnvelope(env.type, env.dataAsJsonObject()) }
            }
        }
    }

    LaunchedEffect(state.pendingChallengeNonce, awaitingManualChallenge) {
        val nonce = state.pendingChallengeNonce
        if (awaitingManualChallenge && !nonce.isNullOrBlank()) {
            awaitingManualChallenge = false
            runCatching { controller.promptBiometricUnlock(context, nonce) }
        }
    }

    DisposableEffect(controller) {
        onDispose { runCatching { controller.stopBeacon() } }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CleanCard(
            title = "Yakınlık Kilidi",
            subtitle = if (state.isAdvertising) {
                "Telefonunuz yakınlığı bilgisayara bildiriyor"
            } else {
                "Telefonunuzla uzaklaşınca bilgisayar otomatik kilitlenir"
            },
            trailing = {
                CleanStatusPill(
                    label = if (state.isAdvertising) state.zone.friendlyLabel() else "Kapalı",
                    active = state.isAdvertising &&
                        (state.zone == ProximityZone.IMMEDIATE || state.zone == ProximityZone.NEAR),
                )
            },
        ) {
            CleanActionButton(
                label = if (state.isAdvertising) "Durdur" else "Başlat",
                isDestructive = state.isAdvertising,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (state.isAdvertising) {
                        runCatching { controller.stopBeacon() }
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        runCatching {
                            blePermissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.BLUETOOTH_ADVERTISE,
                                    Manifest.permission.BLUETOOTH_CONNECT,
                                ),
                            )
                        }
                    } else {
                        runCatching { controller.startBeacon() }
                    }
                },
            )

            state.lastError?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        CleanCard(
            title = "Parmak İzi ile Kilit Açma",
            subtitle = state.lastAuthResult,
        ) {
            val activeNonce = state.pendingChallengeNonce

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CleanActionButton(
                    label = "Parmak İzi ile Aç",
                    modifier = Modifier.weight(1f),
                    enabled = controller.isBiometricAvailable(),
                    onClick = {
                        if (activeNonce != null) {
                            runCatching { controller.promptBiometricUnlock(context, activeNonce) }
                        } else {
                            awaitingManualChallenge = true
                            runCatching { controller.requestUnlockChallenge() }
                        }
                    },
                )
                if (activeNonce != null) {
                    CleanActionButton(
                        label = "Reddet",
                        isSecondary = true,
                        onClick = { runCatching { controller.dispatchApproval(activeNonce, approved = false) } },
                    )
                }
            }

            if (!controller.isBiometricAvailable()) {
                Text(
                    text = "Bu cihazda parmak izi tanımlı değil.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
