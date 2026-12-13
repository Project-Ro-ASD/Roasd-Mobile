package com.roasd.mobile.features.m17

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
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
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
import com.roasd.mobile.features.bridge.optLongOrNull
import com.roasd.mobile.features.bridge.sendJson
import com.roasd.mobile.features.ui.FeatureCard
import com.roasd.mobile.features.ui.ModuleHeaderBanner
import com.roasd.mobile.features.ui.StatusPill
import org.json.JSONObject
import java.util.UUID

data class HandoffReadingItem(
    val itemId: String,
    val url: String,
    val title: String,
    val mediaTimestampSecs: Long? = null,
    val queueForLater: Boolean = false,
)

@Composable
fun SmartHandoffScreen(
    bridge: FeatureBridge,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val incoming by bridge.incomingEvents.collectAsState()

    var urlInput by remember { mutableStateOf("") }
    var titleInput by remember { mutableStateOf("") }
    var timestampInput by remember { mutableStateOf("") }
    var readingQueue by remember {
        mutableStateOf(
            listOf(
                HandoffReadingItem(
                    itemId = UUID.randomUUID().toString(),
                    url = "https://docs.fedoraproject.org/",
                    title = "Fedora Workstation Documentation",
                    mediaTimestampSecs = null,
                    queueForLater = true,
                ),
            ),
        )
    }

    LaunchedEffect(incoming) {
        val env = incoming ?: return@LaunchedEffect
        if (env.moduleId == FeatureModuleIds.M17_SMART_HANDOFF && env.type == "handoff_item") {
            val data = env.dataAsJsonObject()
            val item = HandoffReadingItem(
                itemId = data.optString("item_id", UUID.randomUUID().toString()),
                url = data.optString("url"),
                title = data.optString("title", "Paylaşılan Bağlantı"),
                mediaTimestampSecs = data.optLongOrNull("media_timestamp_secs"),
                queueForLater = data.optBoolean("queue_for_later", true),
            )
            if (item.url.isNotBlank()) {
                readingQueue = listOf(item) + readingQueue.filterNot { it.itemId == item.itemId }
            }
        }
    }

    fun parseTimestampSeconds(raw: String): Long? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (":" in trimmed) {
            val parts = trimmed.split(":").mapNotNull { it.toLongOrNull() }
            return when (parts.size) {
                2 -> parts[0] * 60 + parts[1]
                3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
                else -> null
            }
        }
        return trimmed.toLongOrNull()
    }

    fun sendHandoff(queueForLater: Boolean) {
        val cleanUrl = urlInput.trim()
        if (cleanUrl.isEmpty()) return
        val id = UUID.randomUUID().toString()
        val secs = parseTimestampSeconds(timestampInput)
        val cleanTitle = titleInput.trim().ifBlank { cleanUrl.removePrefix("https://").removePrefix("http://").take(42) }

        val item = HandoffReadingItem(
            itemId = id,
            url = cleanUrl,
            title = cleanTitle,
            mediaTimestampSecs = secs,
            queueForLater = queueForLater,
        )

        bridge.sendJson(FeatureModuleIds.M17_SMART_HANDOFF, "handoff_item") {
            put("item_id", item.itemId)
            put("url", item.url)
            put("title", item.title)
            put("media_timestamp_secs", item.mediaTimestampSecs ?: JSONObject.NULL)
            put("queue_for_later", item.queueForLater)
        }

        if (queueForLater) {
            readingQueue = listOf(item) + readingQueue
        }
        urlInput = ""
        titleInput = ""
        timestampInput = ""
    }

    fun openOnPhone(item: HandoffReadingItem) {
        val finalUrl = if (item.mediaTimestampSecs != null &&
            (item.url.contains("youtube.com") || item.url.contains("youtu.be")) &&
            !item.url.contains("t=")
        ) {
            val sep = if ("?" in item.url) "&" else "?"
            "${item.url}${sep}t=${item.mediaTimestampSecs}"
        } else {
            item.url
        }
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(finalUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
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
            moduleCode = "M17 · SMART HANDOFF & READING QUEUE",
            title = "Zaman Damgalı Devam Et & Kuyruk",
            description = "YouTube veya makaleyi tam kaldığınız saniyeden Fedora'ya gönderin veya çevrimdışı okuma kuyruğunda saklayın.",
            statusLabel = "${readingQueue.size} Öğe",
            isActive = true,
        )

        FeatureCard(
            title = "Fedora'ya Handoff Gönder",
            subtitle = "Video saniyesi (örn. 125 veya 2:05) korunarak aktarılır",
        ) {
            OutlinedTextField(
                value = urlInput,
                onValueChange = { urlInput = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("URL (https://youtube.com/watch?v=…)") },
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = titleInput,
                    onValueChange = { titleInput = it },
                    modifier = Modifier.weight(0.65f),
                    singleLine = true,
                    label = { Text("Başlık (isteğe bağlı)") },
                )
                OutlinedTextField(
                    value = timestampInput,
                    onValueChange = { timestampInput = it },
                    modifier = Modifier.weight(0.35f),
                    singleLine = true,
                    label = { Text("Saniye / dk:sn") },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = urlInput.isNotBlank(),
                    onClick = { sendHandoff(queueForLater = false) },
                ) {
                    Text("Fedora'da Aç")
                }
                FilledTonalButton(
                    modifier = Modifier.weight(1f),
                    enabled = urlInput.isNotBlank(),
                    onClick = { sendHandoff(queueForLater = true) },
                ) {
                    Text("Kuyruğa Ekle")
                }
            }
        }

        FeatureCard(
            title = "Çevrimdışı Okuma Kuyruğu (${readingQueue.size})",
            subtitle = "İstediğiniz zaman telefonda veya Fedora'da devam edin",
        ) {
            if (readingQueue.isEmpty()) {
                Text(
                    text = "Okuma kuyruğu boş.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                readingQueue.forEach { item ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = item.url,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                            item.mediaTimestampSecs?.let { ts ->
                                StatusPill(label = "${ts / 60}:${"%02d".format(ts % 60)}", active = true)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = { openOnPhone(item) }) {
                                Text("Telefonda Aç")
                            }
                            OutlinedButton(
                                onClick = {
                                    bridge.sendJson(FeatureModuleIds.M17_SMART_HANDOFF, "handoff_item") {
                                        put("item_id", item.itemId)
                                        put("url", item.url)
                                        put("title", item.title)
                                        put("media_timestamp_secs", item.mediaTimestampSecs ?: JSONObject.NULL)
                                        put("queue_for_later", false)
                                    }
                                },
                            ) {
                                Text("PC'ye Gönder")
                            }
                        }
                    }
                }
            }
        }
    }
}
