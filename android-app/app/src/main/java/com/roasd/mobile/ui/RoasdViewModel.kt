package com.roasd.mobile.ui

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roasd.mobile.core.IncomingFeatureEvent
import com.roasd.mobile.core.ModuleId
import com.roasd.mobile.core.ModuleState
import com.roasd.mobile.core.ModuleStatusSnapshot
import com.roasd.mobile.core.RoasdCoreService
import com.roasd.mobile.core.RoasdPorts
import com.roasd.mobile.core.RoasdServiceRegistry
import com.roasd.mobile.core.TransportKind
import com.roasd.mobile.modules.ClipboardHistoryItem
import com.roasd.mobile.modules.DropZoneState
import com.roasd.mobile.modules.PairingDiagnosticsState
import com.roasd.mobile.modules.TransferItemState
import com.roasd.mobile.modules.TransportStatus
import com.roasd.mobile.modules.WebDavServerState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class RoasdViewModel : ViewModel() {

    private val serviceFlow = RoasdServiceRegistry.service

    val transportStatus: StateFlow<TransportStatus> = serviceFlow
        .flatMapLatest { svc -> svc?.transportManager?.status ?: flowOf(TransportStatus()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TransportStatus())

    val moduleStatuses: StateFlow<List<ModuleStatusSnapshot>> = serviceFlow
        .flatMapLatest { svc ->
            svc?.moduleStatuses ?: flowOf(
                ModuleId.entries.map { ModuleStatusSnapshot(it, ModuleState.Ready, true, "Servis bağlanıyor") }
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val transfers: StateFlow<List<TransferItemState>> = serviceFlow
        .flatMapLatest { svc -> svc?.transferModule?.transfers ?: flowOf(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val dropZones: StateFlow<List<DropZoneState>> = serviceFlow
        .flatMapLatest { svc -> svc?.dropZoneModule?.zones ?: flowOf(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val webDavState: StateFlow<WebDavServerState> = serviceFlow
        .flatMapLatest { svc -> svc?.webDavModule?.state ?: flowOf(WebDavServerState()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WebDavServerState())

    val clipboardHistory: StateFlow<List<ClipboardHistoryItem>> = serviceFlow
        .flatMapLatest { svc -> svc?.clipboardModule?.history ?: flowOf(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val clipboardPrivacyEnabled: StateFlow<Boolean> = serviceFlow
        .flatMapLatest { svc -> svc?.clipboardModule?.privacyFilterEnabled ?: flowOf(true) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val clipboardBlockedCount: StateFlow<Int> = serviceFlow
        .flatMapLatest { svc -> svc?.clipboardModule?.blockedCount ?: flowOf(0) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val pairingState: StateFlow<PairingDiagnosticsState> = serviceFlow
        .flatMapLatest { svc -> svc?.pairingDiagnostics?.state ?: flowOf(PairingDiagnosticsState()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PairingDiagnosticsState())

    val incomingFeatureEvents: Flow<IncomingFeatureEvent> = serviceFlow
        .flatMapLatest { svc -> svc?.incomingFeatureEvents ?: emptyFlow() }

    fun setAppForeground(inForeground: Boolean) {
        RoasdServiceRegistry.updateAppForeground(inForeground)
    }

    fun shutdownApp(context: Context) {
        RoasdCoreService.stopCompletely(context)
    }

    fun scanNetwork() {
        val tm = serviceFlow.value?.transportManager ?: return
        tm.resumeFromSleep()
        tm.triggerUdpDiscoveryBroadcast()
    }

    fun requestFailover(preferred: TransportKind? = null) {
        serviceFlow.value?.requestFailover(preferred)
    }

    fun connectHost(host: String, port: Int = RoasdPorts.CONTROL_TLS_TCP) {
        serviceFlow.value?.connectToHost(host, port)
    }

    fun runPingProbe() {
        serviceFlow.value?.runPingProbe()
    }

    fun sendFile(uri: Uri) {
        serviceFlow.value?.sendFileUri(uri)
    }

    fun cancelTransfer(transferId: String) {
        serviceFlow.value?.transferModule?.cancelTransfer(transferId)
    }

    fun rescanDropZones() {
        serviceFlow.value?.ensureDropZoneStartedAndRescan()
    }

    fun setWebDavSafTree(uri: Uri) {
        serviceFlow.value?.setWebDavSafTree(uri)
    }

    fun toggleWebDav(enable: Boolean) {
        serviceFlow.value?.toggleWebDavServer(enable)
    }

    fun setClipboardPrivacy(enabled: Boolean) {
        serviceFlow.value?.clipboardModule?.setPrivacyFilterEnabled(enabled)
    }

    fun pushClipboardText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            serviceFlow.value?.clipboardModule?.pushCurrentClipboardNow()
        } else {
            serviceFlow.value?.clipboardModule?.pushLocalClipManually(trimmed)
        }
    }

    fun syncClipboardOnFocus() {
        serviceFlow.value?.clipboardModule?.syncClipboardOnFocus()
    }

    fun signWithDeviceKey(message: ByteArray): String? =
        serviceFlow.value?.signWithDeviceKey(message)

    fun copyClipboardItem(text: String) {
        serviceFlow.value?.clipboardModule?.copyAndSyncText(text)
    }

    fun clearClipboardHistory() {
        serviceFlow.value?.clipboardModule?.clearHistory()
    }

    fun pairFromQr(rawQr: String) {
        viewModelScope.launch {
            serviceFlow.value?.pairingDiagnostics?.pairFromQrRaw(rawQr)
        }
    }

    fun removeTrustedPeer(deviceId: String) {
        serviceFlow.value?.pairingDiagnostics?.removeTrustedPeer(deviceId)
    }

    fun dispatchFeaturePayload(moduleIdWire: String, type: String, jsonData: String) {
        serviceFlow.value?.dispatchExternalPayload(moduleIdWire, type, jsonData)
    }
}
