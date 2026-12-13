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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import com.roasd.mobile.features.ui.CleanActionButton
import com.roasd.mobile.features.ui.CleanCard
import com.roasd.mobile.features.ui.CleanStatusPill
import com.roasd.mobile.features.ui.CleanToggleRow

@Composable
fun AutomationScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val manager = remember(context, bridge) { AutomationTriggersManager(context, bridge) }
    val state by manager.state.collectAsState()

    val phonePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        runCatching { manager.startWatching() }
    }

    LaunchedEffect(bridge) {
        bridge.incomingEvents.collect { env ->
            if (env.moduleId == FeatureModuleIds.M19_AUTOMATION_ENGINE) {
                runCatching { manager.handleIncomingEnvelope(env.type, env.dataAsJsonObject()) }
            }
        }
    }

    DisposableEffect(manager) {
        runCatching { manager.startWatching() }
        onDispose { runCatching { manager.stopWatching() } }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        CleanCard(
            title = "Otomasyon",
            subtitle = "Arama geldiğinde bilgisayar sesini kısar ve sessiz modu eşitler.",
            trailing = {
                CleanStatusPill(
                    label = when {
                        state.inPhoneCall -> "Aramada"
                        state.isWatchingTriggers -> "Aktif"
                        else -> "Kapalı"
                    },
                    active = state.isWatchingTriggers,
                )
            },
        ) {
            CleanActionButton(
                label = "Kuralları Bilgisayarla Eşitle",
                onClick = { runCatching { manager.syncRulesToFedora() } },
            )
            OutlinedButton(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    runCatching {
                        phonePermissionLauncher.launch(Manifest.permission.READ_PHONE_STATE)
                    }
                },
            ) {
                Text("Arama Algılama İznini Kontrol Et")
            }
        }

        CleanCard(
            title = "Kurallar",
            subtitle = "${state.rules.count { it.enabled }} kural açık",
        ) {
            state.rules.forEachIndexed { idx, rule ->
                if (idx > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                }
                CleanToggleRow(
                    title = rule.name,
                    subtitle = friendlyRuleHint(rule.trigger),
                    checked = rule.enabled,
                    onCheckedChange = { enabled -> runCatching { manager.toggleRule(rule.id, enabled) } },
                )
            }
        }

        if (state.recentTriggers.isNotEmpty()) {
            CleanCard(
                title = "Son İşlemler",
                subtitle = "Otomatik çalışan son eylemler",
            ) {
                state.recentTriggers.take(5).forEach { log ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = log.actionSummary,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        CleanStatusPill(label = "Uygulandı", active = true)
                    }
                }
            }
        }
    }
}

private fun friendlyRuleHint(trigger: String): String = when {
    trigger.equals("incoming_call", ignoreCase = true) ||
        trigger.contains("call_started", ignoreCase = true) -> "Telefon çaldığında bilgisayar sesi kısılır"
    trigger.equals("call_ended", ignoreCase = true) ||
        trigger.contains("call_ended", ignoreCase = true) -> "Görüşme bitince ses geri açılır"
    trigger.equals("fullscreen_entered", ignoreCase = true) -> "Bilgisayarda tam ekranda telefon sessize alınır"
    trigger.equals("fullscreen_exited", ignoreCase = true) -> "Tam ekrandan çıkınca sessiz mod kapanır"
    trigger.equals("device_connected", ignoreCase = true) -> "Bilgisayara bağlanınca otomatik çalışır"
    trigger.equals("device_disconnected", ignoreCase = true) -> "Bağlantı kesilince otomatik çalışır"
    trigger.equals("wifi_home_connected", ignoreCase = true) -> "Ev ağına bağlanınca otomatik çalışır"
    trigger.equals("battery_below_20", ignoreCase = true) -> "Pil %20 altına düşünce otomatik çalışır"
    else -> "Olay gerçekleştiğinde otomatik uygulanır"
}
