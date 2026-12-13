package com.roasd.mobile.features.m19

import android.Manifest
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
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner
import com.roasd.mobile.features.ui.StatusPill

@Composable
fun AutomationScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val manager = remember(context, bridge) { AutomationTriggersManager(context, bridge) }
    val state by manager.state.collectAsState()
    val incoming by bridge.incomingEvents.collectAsState()

    val phonePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        manager.startWatching()
    }

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId == FeatureModuleIds.M19_AUTOMATION_ENGINE) {
            manager.handleIncomingEnvelope(env.type, env.dataAsJsonObject())
        }
    }

    DisposableEffect(manager) {
        manager.startWatching()
        onDispose { manager.stopWatching() }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ModuleHeaderBanner(
            moduleCode = "M19 · AUTOMATION ENGINE",
            title = "Yerel Olay-Eylem Otomasyon Motoru",
            description = "Çağrı geldiğinde Fedora PipeWire sesini otomatik kısar (Audio Ducking), bağlantı ve tam ekran olaylarını senkronize eder.",
            statusLabel = if (state.inPhoneCall) "Çağrı Aktif" else if (state.isWatchingTriggers) "Dinliyor" else "Kapalı",
            isActive = state.isWatchingTriggers,
        )

        FeatureCard(
            title = "Tetikleyici İzleyici & Hızlı Test",
            subtitle = "TelephonyCallback + AudioManager.MODE_IN_CALL dinleyici",
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    onClick = { manager.simulateCallAudioDuckTest() },
                ) {
                    Text("Çağrı Ducking Testi")
                }
                FilledTonalButton(
                    onClick = { manager.syncRulesToFedora() },
                ) {
                    Text("Kuralları Senkronla")
                }
            }
            OutlinedButton(
                modifier = Modifier.fillMaxWidth(),
                onClick = { phonePermissionLauncher.launch(Manifest.permission.READ_PHONE_STATE) },
            ) {
                Text("Telefon Durumu İznini (READ_PHONE_STATE) Yenile")
            }
        }

        FeatureCard(
            title = "Otomasyon Kuralları (${state.rules.count { it.enabled }}/${state.rules.size})",
            subtitle = "Açık kurallar anında Fedora roasd-smart motoruyla eşlenir",
        ) {
            state.rules.forEach { rule ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = rule.name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "${rule.trigger}  →  ${rule.action}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = rule.enabled,
                        onCheckedChange = { enabled -> manager.toggleRule(rule.id, enabled) },
                    )
                }
            }
        }

        if (state.recentTriggers.isNotEmpty()) {
            FeatureCard(
                title = "Son Tetiklenen Olaylar",
                subtitle = "Fedora'ya iletilen otomasyon olay günlüğü",
            ) {
                state.recentTriggers.take(8).forEach { log ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = log.actionSummary,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "${log.ruleId} · ${log.trigger}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        StatusPill(label = "Tetiklendi", active = true)
                    }
                }
            }
        }
    }
}
