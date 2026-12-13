package com.roasd.mobile.features.m15

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner
import com.roasd.mobile.features.ui.StatusPill
import kotlin.math.roundToInt

@Composable
fun BatteryGuardScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val monitor = remember(context, bridge) { BatteryThermalMonitor(context, bridge) }
    val state by monitor.state.collectAsState()
    val incoming by bridge.incomingEvents.collectAsState()

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId == FeatureModuleIds.M15_BATTERY_THERMAL && env.type == "battery_telemetry") {
            monitor.handleIncomingTelemetry(env.dataAsJsonObject())
        }
    }

    DisposableEffect(monitor) {
        monitor.startMonitoring()
        onDispose { monitor.stopMonitoring() }
    }

    val phone = state.phone
    val alertColor = when (state.guardEvaluation.alertKind) {
        BatteryGuardAlertKind.OVERHEAT -> MaterialTheme.colorScheme.error
        BatteryGuardAlertKind.CHARGE_LIMIT_REACHED -> MaterialTheme.colorScheme.tertiary
        BatteryGuardAlertKind.LOW_BATTERY -> MaterialTheme.colorScheme.error
        BatteryGuardAlertKind.NONE -> MaterialTheme.colorScheme.primary
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ModuleHeaderBanner(
            moduleCode = "M15 · BATTERY & THERMAL GUARD",
            title = "Pil, Termal & %80 Şarj Koruması",
            description = "Galaxy S24 FE anlık akım (mA), voltaj (mV), sıcaklık (°C) telemetrisi ve Samsung %80 pil koruma uyarısı.",
            statusLabel = "%${phone.percent} ${if (phone.charging) "⚡" else ""}",
            isActive = true,
        )

        FeatureCard(
            title = "Galaxy S24 FE Pil Telemetrisi",
            subtitle = state.guardEvaluation.message,
            trailing = {
                StatusPill(
                    label = if (phone.charging) "Şarj Oluyor" else "Pilde",
                    active = state.guardEvaluation.alertKind != BatteryGuardAlertKind.NONE || phone.charging,
                    activeColor = alertColor,
                )
            },
        ) {
            LinearProgressIndicator(
                progress = { (phone.percent / 100f).coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10.dp),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                MetricCol("Akım", "${phone.currentMa} mA")
                MetricCol("Voltaj", "${phone.voltageMv} mV")
                MetricCol("Sıcaklık", "${"%.1f".format(phone.temperatureC)} °C")
            }

            FilledTonalButton(
                modifier = Modifier.fillMaxWidth(),
                onClick = { monitor.pollNowAndDispatch() },
            ) {
                Text("Anlık Ölçüm Gönder")
            }
        }

        FeatureCard(
            title = "Samsung %${state.chargeLimitPercent} Pil Koruması",
            subtitle = "Hedef şarj yüzdesine ulaşıldığında hem telefonda hem Fedora'da uyarı verir",
            trailing = {
                Switch(
                    checked = state.chargeGuardEnabled,
                    onCheckedChange = { enabled -> monitor.setChargeGuard(enabled) },
                )
            },
        ) {
            Column {
                Text(
                    text = "Koruma Sınırı: %${state.chargeLimitPercent}",
                    style = MaterialTheme.typography.labelLarge,
                )
                Slider(
                    value = state.chargeLimitPercent.toFloat(),
                    enabled = state.chargeGuardEnabled,
                    onValueChange = { v ->
                        monitor.setChargeGuard(state.chargeGuardEnabled, v.roundToInt())
                    },
                    valueRange = 70f..95f,
                    steps = 4,
                )
            }
        }

        FeatureCard(
            title = "Fedora Bilgisayar Pili",
            subtitle = if (state.laptop != null) {
                "roasd-smart üzerinden canlı pil verisi"
            } else {
                "Fedora tarafında pil sensörü veya canlı bağlantı bekleniyor"
            },
        ) {
            val laptop = state.laptop
            if (laptop == null) {
                Text(
                    text = "Masaüstü/VM veya henüz telemetri alınmadı.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LinearProgressIndicator(
                    progress = { (laptop.percent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                )
                Text(
                    text = "%${laptop.percent}  •  ${if (laptop.charging) "Şarjda" else "Pilde"}  •  ${"%.1f".format(laptop.temperatureC)}°C",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun MetricCol(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}
