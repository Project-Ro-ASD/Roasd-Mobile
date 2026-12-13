package com.roasd.mobile.features.m12

import android.content.Intent
import android.provider.Settings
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.m13.OtpExtractor
import com.roasd.mobile.features.ui.CleanActionButton
import com.roasd.mobile.features.ui.CleanCard
import com.roasd.mobile.features.ui.CleanStatusPill
import com.roasd.mobile.features.ui.CleanToggleRow

@Composable
fun NotificationsDndScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val dndEnabled by RoasdNotificationBridge.dndEnabled.collectAsState()
    val autoOtp by RoasdNotificationBridge.autoOtpCapture.collectAsState()
    val notifications by RoasdNotificationBridge.notifications.collectAsState()
    val recentOtps by OtpExtractor.recentOtps.collectAsState()
    val incoming by bridge.incomingEvents.collectAsState()

    var hasPolicyAccess by remember { mutableStateOf(RoasdNotificationBridge.hasDndPolicyAccess(context)) }
    var replyDrafts by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    fun openSettings(action: String) {
        runCatching {
            context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    LaunchedEffect(Unit) {
        runCatching { RoasdNotificationBridge.refreshDndState(context) }
        hasPolicyAccess = RoasdNotificationBridge.hasDndPolicyAccess(context)
    }

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId == FeatureModuleIds.M12_SMART_NOTIFICATIONS) {
            runCatching {
                RoasdNotificationBridge.handleIncomingEnvelope(context, env.type, env.dataAsJsonObject())
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CleanCard(
            title = "Ayarlar",
            subtitle = "Telefon ve bilgisayar arasında bildirim akışı",
        ) {
            CleanToggleRow(
                title = "Sessiz Mod",
                subtitle = "Telefon ve bilgisayarda birlikte açılır",
                checked = dndEnabled,
                onCheckedChange = { target ->
                    val ok = runCatching {
                        RoasdNotificationBridge.setDndEnabled(context, target, bridge)
                    }.getOrDefault(false)
                    hasPolicyAccess = RoasdNotificationBridge.hasDndPolicyAccess(context)
                    if (!ok) openSettings(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            CleanToggleRow(
                title = "Doğrulama Kodlarını Gönder",
                subtitle = "SMS kodları bilgisayara kısa süreliğine kopyalanır",
                checked = autoOtp,
                onCheckedChange = { RoasdNotificationBridge.setAutoOtpCapture(it) },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CleanActionButton(
                    label = "Bildirim İzni",
                    isSecondary = true,
                    modifier = Modifier.weight(1f),
                    onClick = { openSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) },
                )
                if (!hasPolicyAccess) {
                    CleanActionButton(
                        label = "Sessiz Mod İzni",
                        isSecondary = true,
                        modifier = Modifier.weight(1f),
                        onClick = { openSettings(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS) },
                    )
                }
            }
        }

        if (recentOtps.isNotEmpty()) {
            CleanCard(
                title = "Son Doğrulama Kodları",
                subtitle = "Bilgisayara gönderildi",
            ) {
                recentOtps.take(3).forEach { otp ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(
                                text = otp.code,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = otp.issuer,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        CleanStatusPill(label = "Gönderildi", active = true)
                    }
                }
            }
        }

        CleanCard(
            title = "Son Bildirimler",
            subtitle = if (notifications.isEmpty()) {
                "Bildirim erişimi verildiğinde burada görünür"
            } else {
                "${notifications.size} bildirim"
            },
        ) {
            if (notifications.isEmpty()) {
                Text(
                    text = "Henüz bildirim yok.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                notifications.take(8).forEachIndexed { idx, notif ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "${notif.appName} · ${notif.title}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = notif.body,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 3,
                        )
                        if (notif.canReply && !notif.dismissed) {
                            val draft = replyDrafts[notif.notifId].orEmpty()
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedTextField(
                                    value = draft,
                                    onValueChange = { replyDrafts = replyDrafts + (notif.notifId to it) },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    label = { Text("Yanıt yaz") },
                                )
                                CleanActionButton(
                                    label = "Gönder",
                                    enabled = draft.isNotBlank(),
                                    onClick = {
                                        runCatching {
                                            RoasdNotificationBridge.sendInlineReply(
                                                context = context,
                                                notifId = notif.notifId,
                                                replyText = draft,
                                                bridge = bridge,
                                            )
                                        }
                                        replyDrafts = replyDrafts - notif.notifId
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
