package com.roasd.mobile.features.m15

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.ui.CleanCard
import com.roasd.mobile.features.ui.CleanSliderRow
import com.roasd.mobile.features.ui.CleanStatusPill
import com.roasd.mobile.features.ui.CleanToggleRow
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
            runCatching { monitor.handleIncomingTelemetry(env.dataAsJsonObject()) }
        }
    }

    DisposableEffect(monitor) {
        runCatching { monitor.startMonitoring() }
        onDispose { runCatching { monitor.stopMonitoring() } }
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
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CleanCard(
            title = "Telefon Pili",
            subtitle = state.guardEvaluation.message,
            trailing = {
                CleanStatusPill(
                    label = if (phone.charging) "Şarj oluyor" else "Pilde",
                    active = phone.charging || state.guardEvaluation.alertKind != BatteryGuardAlertKind.NONE,
                    activeColor = alertColor,
                )
            },
        ) {
            Text(
                text = "%${phone.percent}",
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            LinearProgressIndicator(
                progress = { (phone.percent / 100f).coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp)),
            )
            Text(
                text = "Sıcaklık: ${"%.0f".format(phone.temperatureC)} °C",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        CleanCard(
            title = "Şarj Sınırı",
            subtitle = "Pil seçilen seviyeye ulaşınca telefon ve bilgisayar sizi uyarır",
        ) {
            CleanToggleRow(
                title = "%${state.chargeLimitPercent} Pil Koruması",
                checked = state.chargeGuardEnabled,
                onCheckedChange = { enabled -> monitor.setChargeGuard(enabled) },
            )
            CleanSliderRow(
                label = "Sınır",
                valueText = "%${state.chargeLimitPercent}",
                value = state.chargeLimitPercent.toFloat(),
                enabled = state.chargeGuardEnabled,
                onValueChange = { v -> monitor.setChargeGuard(state.chargeGuardEnabled, v.roundToInt()) },
                valueRange = 70f..95f,
                steps = 4,
            )
        }

        CleanCard(
            title = "Bilgisayar Pili",
        ) {
            val laptop = state.laptop
            if (laptop == null) {
                Text(
                    text = "Bilgisayar pil bilgisi henüz alınamadı.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "%${laptop.percent}",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    CleanStatusPill(
                        label = if (laptop.charging) "Şarjda" else "Pilde",
                        active = laptop.charging,
                    )
                }
                LinearProgressIndicator(
                    progress = { (laptop.percent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                )
            }
        }
    }
}
