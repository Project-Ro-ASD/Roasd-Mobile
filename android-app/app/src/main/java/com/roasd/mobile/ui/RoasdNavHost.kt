package com.roasd.mobile.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.FolderCopy
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.roasd.mobile.ui.screens.DashboardScreen
import com.roasd.mobile.ui.screens.FeatureTabHooks
import com.roasd.mobile.ui.screens.FilesSyncClipboardScreen
import com.roasd.mobile.ui.screens.MediaInputTabScreen
import com.roasd.mobile.ui.screens.PairingDiagnosticsScreen
import com.roasd.mobile.ui.screens.SmartAutomationTabScreen

enum class RoasdTab(
    val route: String,
    val label: String,
    val icon: ImageVector
) {
    Dashboard("dashboard", "Genel", Icons.Rounded.Dashboard),
    FilesSync("files_sync", "Dosya", Icons.Rounded.FolderCopy),
    MediaInput("media_input", "Medya", Icons.Rounded.Videocam),
    SmartAuto("smart_auto", "Akıllı", Icons.Rounded.AutoAwesome),
    PairingDiag("pairing_diag", "Eşleştir", Icons.Rounded.QrCodeScanner)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoasdNavHost(
    viewModel: RoasdViewModel,
    featureTabHooks: FeatureTabHooks = FeatureTabHooks(),
    onPickFileToSend: () -> Unit,
    onPickWebDavFolder: () -> Unit
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination

    val transportStatus by viewModel.transportStatus.collectAsState()
    val moduleStatuses by viewModel.moduleStatuses.collectAsState()
    val transfers by viewModel.transfers.collectAsState()
    val dropZones by viewModel.dropZones.collectAsState()
    val webDavState by viewModel.webDavState.collectAsState()
    val clipboardHistory by viewModel.clipboardHistory.collectAsState()
    val clipboardPrivacy by viewModel.clipboardPrivacyEnabled.collectAsState()
    val clipboardBlocked by viewModel.clipboardBlockedCount.collectAsState()
    val pairingState by viewModel.pairingState.collectAsState()
    val lastFeatureEvent by viewModel.incomingFeatureEvent.collectAsState()

    val currentTab = RoasdTab.entries.firstOrNull { tab ->
        currentDestination?.hierarchy?.any { it.route == tab.route } == true
    } ?: RoasdTab.Dashboard

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when (currentTab) {
                            RoasdTab.Dashboard -> "Roasd-Mobile · S24 FE"
                            RoasdTab.FilesSync -> "Dosya, Senkron ve Pano"
                            RoasdTab.MediaInput -> "Medya ve Wayland Giriş"
                            RoasdTab.SmartAuto -> "Akıllı Özellikler"
                            RoasdTab.PairingDiag -> "Eşleştirme ve Teşhis"
                        }
                    )
                }
            )
        },
        bottomBar = {
            NavigationBar {
                RoasdTab.entries.forEach { tab ->
                    val selected = currentDestination?.hierarchy?.any { it.route == tab.route } == true
                    NavigationBarItem(
                        selected = selected,
                        onClick = {
                            navController.navigate(tab.route) {
                                popUpTo(navController.graph.findStartDestination().id) {
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) }
                    )
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = RoasdTab.Dashboard.route,
            modifier = Modifier.padding(innerPadding)
        ) {
            composable(RoasdTab.Dashboard.route) {
                DashboardScreen(
                    transportStatus = transportStatus,
                    moduleStatuses = moduleStatuses,
                    webDavRunning = webDavState.running,
                    onScanNetwork = viewModel::scanNetwork,
                    onFailover = viewModel::requestFailover,
                    onPingProbe = viewModel::runPingProbe,
                    onPickFileToSend = onPickFileToSend,
                    onToggleWebDav = viewModel::toggleWebDav,
                    onOpenPairingTab = {
                        navController.navigate(RoasdTab.PairingDiag.route) {
                            launchSingleTop = true
                        }
                    }
                )
            }

            composable(RoasdTab.FilesSync.route) {
                FilesSyncClipboardScreen(
                    transfers = transfers,
                    dropZones = dropZones,
                    webDavState = webDavState,
                    clipboardHistory = clipboardHistory,
                    privacyFilterEnabled = clipboardPrivacy,
                    blockedCount = clipboardBlocked,
                    onPickFileToSend = onPickFileToSend,
                    onCancelTransfer = viewModel::cancelTransfer,
                    onRescanDropZones = viewModel::rescanDropZones,
                    onPickWebDavFolder = onPickWebDavFolder,
                    onToggleWebDav = viewModel::toggleWebDav,
                    onSetPrivacyFilter = viewModel::setClipboardPrivacy,
                    onPushClipboardText = viewModel::pushClipboardText,
                    onCopyClipboardItem = viewModel::copyClipboardItem,
                    onClearClipboardHistory = viewModel::clearClipboardHistory
                )
            }

            composable(RoasdTab.MediaInput.route) {
                MediaInputTabScreen(
                    hooks = featureTabHooks,
                    lastEvent = lastFeatureEvent,
                    onDispatchPayload = viewModel::dispatchFeaturePayload
                )
            }

            composable(RoasdTab.SmartAuto.route) {
                SmartAutomationTabScreen(
                    hooks = featureTabHooks,
                    lastEvent = lastFeatureEvent,
                    onDispatchPayload = viewModel::dispatchFeaturePayload
                )
            }

            composable(RoasdTab.PairingDiag.route) {
                PairingDiagnosticsScreen(
                    pairingState = pairingState,
                    transportStatus = transportStatus,
                    onPairFromQr = viewModel::pairFromQr,
                    onConnectHost = viewModel::connectHost,
                    onSwitchTransport = { kind -> viewModel.requestFailover(kind) },
                    onRunPingProbe = viewModel::runPingProbe,
                    onRemoveTrustedPeer = viewModel::removeTrustedPeer
                )
            }
        }
    }
}
