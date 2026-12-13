package com.roasd.mobile.features.m16

import android.content.Intent
import android.net.Uri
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.optStringOrNull
import com.roasd.mobile.features.bridge.sendJson
import com.roasd.mobile.features.ui.CleanActionButton
import com.roasd.mobile.features.ui.CleanCard
import com.roasd.mobile.features.ui.CleanChoiceRow
import com.roasd.mobile.features.ui.CleanStatusPill
import org.json.JSONObject

data class ActivePortTunnel(
    val localPort: Int,
    val label: String,
    val previewUrl: String? = null,
)

private val QuickSitePorts = listOf(3000, 5173, 8000, 8080)

@Composable
fun LocalhostPreviewScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val host by bridge.peerHostAddress.collectAsState()

    var portText by remember { mutableStateOf("5173") }
    var tunnels by remember { mutableStateOf<List<ActivePortTunnel>>(emptyList()) }

    fun openUrlInBrowser(url: String) {
        val safeUrl = if (url.startsWith("http://") || url.startsWith("https://")) url else "http://$url"
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    LaunchedEffect(Unit) {
        bridge.sendJson(FeatureModuleIds.M16_LOCALHOST_TUNNEL, "tunnel_control") {
            put("action", "list")
            put("local_port", 0)
            put("label", "")
            put("preview_url", JSONObject.NULL)
        }
    }

    LaunchedEffect(bridge) {
        bridge.incomingEvents.collect { env ->
            if (env.moduleId == FeatureModuleIds.M16_LOCALHOST_TUNNEL && env.type == "tunnel_control") {
                val data = env.dataAsJsonObject()
                val action = data.optString("action")
                val port = data.optInt("local_port", 0)
                val label = data.optString("label").ifBlank { "Site $port" }
                val rawPreviewUrl = data.optStringOrNull("preview_url")?.takeIf { it.isNotBlank() }
                val publicPort = data.optInt("public_port", 0)
                val resolvedUrl = when {
                    rawPreviewUrl != null -> rawPreviewUrl
                    publicPort > 0 && host.isNotBlank() -> "http://$host:$publicPort"
                    else -> null
                }
                when (action) {
                    "open", "list" -> if (port > 0) {
                        val item = ActivePortTunnel(port, label, resolvedUrl)
                        tunnels = listOf(item) + tunnels.filterNot { it.localPort == port }
                    }
                    "close" -> tunnels = tunnels.filterNot { it.localPort == port }
                }
            }
        }
    }

    fun requestOpenTunnel(port: Int) {
        val label = "Site $port"
        bridge.sendJson(FeatureModuleIds.M16_LOCALHOST_TUNNEL, "tunnel_control") {
            put("action", "open")
            put("local_port", port)
            put("label", label)
            put("preview_url", JSONObject.NULL)
        }
        tunnels = listOf(ActivePortTunnel(port, label, previewUrl = null)) + tunnels.filterNot { it.localPort == port }
    }

    fun requestCloseTunnel(port: Int) {
        bridge.sendJson(FeatureModuleIds.M16_LOCALHOST_TUNNEL, "tunnel_control") {
            put("action", "close")
            put("local_port", port)
            put("label", "")
            put("preview_url", JSONObject.NULL)
        }
        tunnels = tunnels.filterNot { it.localPort == port }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CleanCard(
            title = "Yerel Site Önizleme",
            subtitle = "Bilgisayarda geliştirdiğiniz siteyi telefonda açın",
            trailing = {
                CleanStatusPill(
                    label = if (tunnels.isEmpty()) "Kapalı" else "${tunnels.size} açık",
                    active = tunnels.isNotEmpty(),
                )
            },
        ) {
            CleanChoiceRow(
                options = QuickSitePorts,
                selected = portText.toIntOrNull() ?: -1,
                labelOf = { it.toString() },
                onSelect = { portText = it.toString() },
            )

            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Site numarası") },
            )

            CleanActionButton(
                label = "Başlat",
                modifier = Modifier.fillMaxWidth(),
                enabled = (portText.toIntOrNull() ?: 0) in 1..65535,
                onClick = {
                    val p = portText.toIntOrNull() ?: return@CleanActionButton
                    requestOpenTunnel(p)
                },
            )
        }

        CleanCard(
            title = "Açık Siteler",
            subtitle = if (tunnels.isEmpty()) "Henüz açık site yok" else "Telefonda önizleyebilirsiniz",
        ) {
            if (tunnels.isEmpty()) {
                Text(
                    text = "Yukarıdan bir site numarası seçip başlatın.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                tunnels.forEachIndexed { idx, tunnel ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = tunnel.label,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val resolvedPreviewUrl = tunnel.previewUrl
                        Text(
                            text = resolvedPreviewUrl ?: "Açılıyor...",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (resolvedPreviewUrl != null) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CleanActionButton(
                                label = "Önizle",
                                modifier = Modifier.weight(1f),
                                enabled = resolvedPreviewUrl != null,
                                onClick = { resolvedPreviewUrl?.let { openUrlInBrowser(it) } },
                            )
                            CleanActionButton(
                                label = "Durdur",
                                isSecondary = true,
                                onClick = { requestCloseTunnel(tunnel.localPort) },
                            )
                        }
                    }
                }
            }
        }
    }
}
