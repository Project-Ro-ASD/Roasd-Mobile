package com.roasd.mobile.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Decoupled hook mounting the unified Araçlar hub from `:feature-modules`.
 */
data class FeatureTabHooks(
    val toolsHubContent: (@Composable (initialToolKey: String?) -> Unit)? = null
)

@Composable
fun ToolsTabScreen(
    hooks: FeatureTabHooks,
    initialToolKey: String? = null
) {
    val content = hooks.toolsHubContent
    if (content != null) {
        content(initialToolKey)
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Araçlar hazırlanıyor...",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
