package com.roasd.mobile.features.m16

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureModuleIds
import com.roasd.mobile.features.bridge.optStringOrNull
import com.roasd.mobile.features.bridge.sendJson
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner
import com.roasd.mobile.features.ui.StatusPill
import org.json.JSONObject

data class ActivePortTunnel(
    val localPort: Int,
    val label: String,
    val previewUrl: String,
)

private val QuickDevPorts = listOf(
    3000 to "React / Next",
    5173 to "Vite Dev",
    8000 to "FastAPI / Django",
    8080 to "Backend HTTP",
    47892 to "Roasd Web UI",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LocalhostPreviewScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val host by bridge.peerHostAddress.collectAsState()
    val incoming by bridge.incomingEvents.collectAsState()

    var portText by remember { mutableStateOf("5173") }
    var labelText by remember { mutableStateOf("Vite Frontend") }
    var qrUrlInput by remember { mutableStateOf("") }
    var tunnels by remember { mutableStateOf<List<ActivePortTunnel>>(emptyList()) }

    fun openUrlInBrowser(url: String) {
        val safeUrl = if (url.startsWith("http://") || url.startsWith("https://")) url else "http://$url"
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId == FeatureModuleIds.M16_LOCALHOST_TUNNEL && env.type == "tunnel_control") {
            val data = env.dataAsJsonObject()
            val action = data.optString("action")
            val port = data.optInt("local_port", 0)
            val label = data.optString("label", "Port $port")
            val previewUrl = data.optStringOrNull("preview_url") ?: "http://$host:$port"
            when (action) {
                "open" -> if (port > 0) {
                    val item = ActivePortTunnel(port, label, previewUrl)
                    tunnels = listOf(item) + tunnels.filterNot { it.localPort == port }
                }
                "close" -> tunnels = tunnels.filterNot { it.localPort == port }
            }
        }
    }

    fun requestOpenTunnel(port: Int, label: String) {
        val preview = "http://${host.ifBlank { "127.0.0.1" }}:$port"
        bridge.sendJson(FeatureModuleIds.M16_LOCALHOST_TUNNEL, "tunnel_control") {
            put("action", "open")
            put("local_port", port)
            put("label", label.ifBlank { "Port $port" })
            put("preview_url", preview)
        }
        val item = ActivePortTunnel(port, label.ifBlank { "Port $port" }, preview)
        tunnels = listOf(item) + tunnels.filterNot { it.localPort == port }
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
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ModuleHeaderBanner(
            moduleCode = "M16 · LOCALHOST TUNNEL",
            title = "Localhost Port Önizleme",
            description = "Fedora üzerindeki 127.0.0.1:<port> geliştirme sunucularını tek tıkla veya QR URL ile S24 FE tarayıcısında açın.",
            statusLabel = "${tunnels.size} Aktif Tünel",
            isActive = tunnels.isNotEmpty(),
        )

        FeatureCard(
            title = "Yeni Port Tüneli Başlat",
            subtitle = "Hedef Fedora sunucusu: ${host.ifBlank { "127.0.0.1" }}",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                QuickDevPorts.forEach { (port, name) ->
                    FilterChip(
                        selected = portText == port.toString(),
                        onClick = {
                            portText = port.toString()
                            labelText = name
                        },
                        label = { Text(":$port $name") },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                    modifier = Modifier.weight(0.4f),
                    singleLine = true,
                    label = { Text("Port") },
                )
                OutlinedTextField(
                    value = labelText,
                    onValueChange = { labelText = it },
                    modifier = Modifier.weight(0.6f),
                    singleLine = true,
                    label = { Text("Etiket") },
                )
            }

            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = (portText.toIntOrNull() ?: 0) in 1..65535,
                onClick = {
                    val p = portText.toIntOrNull() ?: return@Button
                    requestOpenTunnel(p, labelText)
                },
            ) {
                Text("Tüneli Aç")
            }
        }

        FeatureCard(
            title = "QR / Hızlı Önizleme Linki",
            subtitle = "Fedora Desktop UI'daki QR kodundan gelen linki doğrudan açın",
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = qrUrlInput,
                    onValueChange = { qrUrlInput = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("http://192.168.x.x:5173/?token=…") },
                )
                FilledTonalButton(
                    enabled = qrUrlInput.isNotBlank(),
                    onClick = { openUrlInBrowser(qrUrlInput.trim()) },
                ) {
                    Text("Aç")
                }
            }
        }

        FeatureCard(
            title = "Aktif Tüneller (${tunnels.size})",
            subtitle = "Fedora `roasd-smart` üzerinden paylaşılan portlar",
        ) {
            if (tunnels.isEmpty()) {
                Text(
                    text = "Açık tünel bulunmuyor. Yukarıdan bir port seçip tünel açabilirsiniz.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                tunnels.forEach { tunnel ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column {
                                Text(
                                    text = "${tunnel.label} (:${tunnel.localPort})",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = tunnel.previewUrl,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            StatusPill(label = "Açık", active = true)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = { openUrlInBrowser(tunnel.previewUrl) }) {
                                Text("Tarayıcıda Önizle")
                            }
                            OutlinedButton(onClick = { requestCloseTunnel(tunnel.localPort) }) {
                                Text("Kapat")
                            }
                        }
                    }
                }
            }
        }
    }
}
