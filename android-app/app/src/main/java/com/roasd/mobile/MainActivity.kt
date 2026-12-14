package com.roasd.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.roasd.mobile.core.RoasdCoreService
import com.roasd.mobile.core.RoasdServiceRegistry
import com.roasd.mobile.features.FeatureHubScreen
import com.roasd.mobile.features.FeatureModuleRoute
import com.roasd.mobile.features.bridge.FeatureBridge
import com.roasd.mobile.features.bridge.FeatureEnvelope
import com.roasd.mobile.features.m10.WaylandTouchpadScreen
import com.roasd.mobile.ui.RoasdNavHost
import com.roasd.mobile.ui.RoasdViewModel
import com.roasd.mobile.ui.screens.FeatureTabHooks
import com.roasd.mobile.ui.theme.RoasdMobileTheme
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * Main Samsung Galaxy S24 FE host activity.
 * Extends FragmentActivity so BiometricPrompt never throws ClassCastException.
 */
class MainActivity : FragmentActivity() {

    private val viewModel: RoasdViewModel by viewModels()
    private var userRequestedExit: Boolean = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (!userRequestedExit) {
            runCatching { RoasdCoreService.start(this) }
        }
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching { viewModel.sendFile(uri) }
        }
    }

    private val safTreePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            runCatching { viewModel.setWebDavSafTree(treeUri) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        requestRuntimePermissionsAndStartService()
        handlePairingIntent(intent)

        setContent {
            RoasdMobileTheme {
                val transportStatus by viewModel.transportStatus.collectAsState()

                val featureBridge = remember {
                    val incomingFlow = MutableSharedFlow<FeatureEnvelope>(
                        extraBufferCapacity = 64,
                        onBufferOverflow = BufferOverflow.DROP_OLDEST
                    )
                    val hostFlow = MutableStateFlow("127.0.0.1")
                    val connectedFlow = MutableStateFlow(false)
                    object : FeatureBridge {
                        override fun sendPayload(moduleId: String, type: String, jsonData: String) {
                            viewModel.dispatchFeaturePayload(moduleId, type, jsonData)
                        }

                        override val incomingEvents: SharedFlow<FeatureEnvelope> = incomingFlow.asSharedFlow()
                        override val peerHostAddress: StateFlow<String> = hostFlow.asStateFlow()
                        override val isConnected: StateFlow<Boolean> = connectedFlow.asStateFlow()

                        override fun signWithDeviceKey(message: ByteArray): String? =
                            viewModel.signWithDeviceKey(message)

                        fun updateConnection(connected: Boolean, host: String?) {
                            connectedFlow.value = connected
                            if (!host.isNullOrBlank()) hostFlow.value = host
                        }

                        fun pushIncoming(moduleId: String, type: String, jsonData: String) {
                            incomingFlow.tryEmit(
                                FeatureEnvelope(
                                    id = UUID.randomUUID().toString(),
                                    moduleId = moduleId,
                                    type = type,
                                    jsonData = jsonData
                                )
                            )
                        }
                    }
                }

                LaunchedEffect(Unit) {
                    RoasdServiceRegistry.shutdownEvents.collect {
                        userRequestedExit = true
                        finishAndRemoveTask()
                    }
                }
                LaunchedEffect(transportStatus.connected, transportStatus.peerHost) {
                    featureBridge.updateConnection(transportStatus.connected, transportStatus.peerHost)
                }
                LaunchedEffect(viewModel) {
                    viewModel.incomingFeatureEvents.collect { evt ->
                        featureBridge.pushIncoming(evt.moduleId, evt.type, evt.jsonData)
                    }
                }

                val featureTabHooks = remember(featureBridge) {
                    FeatureTabHooks(
                        touchpadContent = {
                            WaylandTouchpadScreen(bridge = featureBridge)
                        },
                        toolsHubContent = { requestedTool ->
                            val initial = when (requestedTool) {
                                "screen" -> FeatureModuleRoute.M06_SCREEN_MIRROR
                                "camera" -> FeatureModuleRoute.M07_WEBCAM
                                "touchpad" -> FeatureModuleRoute.M10_WAYLAND_INPUT
                                "audio" -> FeatureModuleRoute.M08_AUDIO_BRIDGE
                                else -> null
                            }
                            FeatureHubScreen(
                                bridge = featureBridge,
                                initialRoute = initial
                            )
                        }
                    )
                }

                RoasdNavHost(
                    viewModel = viewModel,
                    featureTabHooks = featureTabHooks,
                    onPickFileToSend = { runCatching { filePickerLauncher.launch(arrayOf("*/*")) } },
                    onPickWebDavFolder = { runCatching { safTreePickerLauncher.launch(null) } },
                    onExitApp = {
                        userRequestedExit = true
                        viewModel.shutdownApp(this@MainActivity)
                        finishAndRemoveTask()
                    }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!userRequestedExit) {
            runCatching { RoasdCoreService.start(this) }
            runCatching { viewModel.setAppForeground(true) }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            runCatching { viewModel.setAppForeground(false) }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !userRequestedExit) {
            runCatching { viewModel.syncClipboardOnFocus() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        userRequestedExit = false
        handlePairingIntent(intent)
    }

    private fun handlePairingIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme.equals("roasd", ignoreCase = true) && data.host.equals("pair", ignoreCase = true)) {
            runCatching { viewModel.pairFromQr(data.toString()) }
        }
    }

    private fun requestRuntimePermissionsAndStartService() {
        // Ask only for notification permission at startup — zero camera/mic/BT popups!
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }

        if (needed.isNotEmpty()) {
            runCatching { permissionLauncher.launch(needed.toTypedArray()) }
        } else {
            runCatching { RoasdCoreService.start(this) }
        }
    }
}
