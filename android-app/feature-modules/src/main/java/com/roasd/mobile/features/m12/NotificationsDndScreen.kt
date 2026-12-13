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
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner
import com.roasd.mobile.features.ui.StatusPill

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
    var testSmsInput by remember { mutableStateOf("Garanti BBVA doğrulama kodunuz: 482910. 60 sn geçerlidir.") }
    var replyDrafts by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    LaunchedEffect(Unit) {
        RoasdNotificationBridge.refreshDndState(context)
        hasPolicyAccess = RoasdNotificationBridge.hasDndPolicyAccess(context)
    }

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId == FeatureModuleIds.M12_SMART_NOTIFICATIONS) {
            RoasdNotificationBridge.handleIncomingEnvelope(context, env.type, env.dataAsJsonObject())
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ModuleHeaderBanner(
            moduleCode = "M12 + M13 · NOTIFICATIONS, DND & 2FA OTP",
            title = "Bildirim Arşivi, Çift Yönlü DND & OTP",
            description = "Görselli bildirim senkronizasyonu, Fedora↔S24 FE Rahatsız Etme modu ve operatörsüz 60sn TTL 2FA/OTP yakalayıcı.",
            statusLabel = if (dndEnabled) "DND Açık" else "Normal",
            isActive = dndEnabled || autoOtp,
        )

        FeatureCard(
            title = "Çift Yönlü Rahatsız Etme (DND)",
            subtitle = "S24 FE ile Fedora GNOME/KDE DND durumunu eşzamanlı tutar",
            trailing = {
                Switch(
                    checked = dndEnabled,
                    onCheckedChange = { target ->
                        val ok = RoasdNotificationBridge.setDndEnabled(context, target, bridge)
                        hasPolicyAccess = RoasdNotificationBridge.hasDndPolicyAccess(context)
                        if (!ok) {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        }
                    },
                )
            },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    },
                ) {
                    Text("Bildirim Erişimi")
                }
                if (!hasPolicyAccess) {
                    FilledTonalButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                    ) {
                        Text("DND İzni Ver")
                    }
                }
            }
        }

        // M13: Operator-free 2FA/OTP Capture Card
        FeatureCard(
            title = "M13 · Operatörsüz 2FA/OTP Yakalayıcı",
            subtitle = "TR/EN doğrulama kodlarını yerel olarak algılar ve 60 sn TTL ile Fedora panosuna gönderir",
            trailing = {
                Switch(
                    checked = autoOtp,
                    onCheckedChange = { RoasdNotificationBridge.setAutoOtpCapture(it) },
                )
            },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = testSmsInput,
                    onValueChange = { testSmsInput = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("OTP test metni") },
                )
                Button(
                    onClick = {
                        OtpExtractor.extractAndDispatch(
                            bridge = bridge,
                            title = "SMS Test",
                            body = testSmsInput,
                            sourcePackage = "com.samsung.android.messaging",
                            appName = "Mesajlar",
                        )
                    },
                ) {
                    Text("Tara")
                }
            }

            if (recentOtps.isNotEmpty()) {
                recentOtps.take(4).forEach { otp ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(
                                text = otp.code,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "${otp.issuer} · ${otp.ttlSeconds}sn TTL",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        StatusPill(label = "Gönderildi", active = true)
                    }
                }
            }
        }

        // Recent notification archive with inline reply
        FeatureCard(
            title = "Son Bildirimler (${notifications.size})",
            subtitle = "Doğrudan yanıt destekli bildirimler anında yanıtlanabilir",
        ) {
            if (notifications.isEmpty()) {
                Text(
                    text = "Henüz yakalanan bildirim yok. Bildirim Erişimi izni aktif olduğunda yeni bildirimler Fedora'ya aktarılır.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                notifications.take(15).forEach { notif ->
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "${notif.appName} — ${notif.title}",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (notif.dismissed) {
                                StatusPill(label = "Kapatıldı", active = false)
                            }
                        }
                        Text(
                            text = notif.body,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (notif.canReply && !notif.dismissed) {
                            val draft = replyDrafts[notif.notifId].orEmpty()
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = draft,
                                    onValueChange = { replyDrafts = replyDrafts + (notif.notifId to it) },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    label = { Text("Hızlı yanıt") },
                                )
                                FilledTonalButton(
                                    enabled = draft.isNotBlank(),
                                    onClick = {
                                        RoasdNotificationBridge.sendInlineReply(
                                            context = context,
                                            notifId = notif.notifId,
                                            replyText = draft,
                                            bridge = bridge,
                                        )
                                        replyDrafts = replyDrafts - notif.notifId
                                    },
                                ) {
                                    Text("Gönder")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
