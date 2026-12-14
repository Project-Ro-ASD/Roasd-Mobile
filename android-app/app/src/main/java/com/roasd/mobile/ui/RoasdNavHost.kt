package com.roasd.mobile.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.roasd.mobile.ui.screens.DashboardScreen
import com.roasd.mobile.ui.screens.FeatureTabHooks
import com.roasd.mobile.ui.screens.FilesSyncClipboardScreen
import com.roasd.mobile.ui.screens.PairingDiagnosticsScreen
import com.roasd.mobile.ui.screens.ToolsTabScreen
import com.roasd.mobile.ui.screens.TouchpadTabScreen

enum class RoasdTab(
    val route: String,
    val label: String,
    val icon: ImageVector
) {
    Home("home", "Ana Sayfa", Icons.Rounded.Home),
    Touchpad("touchpad", "Touchpad", Icons.Rounded.TouchApp),
    Transfer("transfer", "Dosya & Pano", Icons.Rounded.SwapHoriz)
}

private const val ROUTE_CONNECT = "connect"
private const val ROUTE_MORE_TOOLS = "more_tools"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoasdNavHost(
    viewModel: RoasdViewModel,
    featureTabHooks: FeatureTabHooks = FeatureTabHooks(),
    onPickFileToSend: () -> Unit,
    onPickWebDavFolder: () -> Unit,
    onExitApp: () -> Unit = {}
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    var pendingToolKey by remember { mutableStateOf<String?>(null) }

    val transportStatus by viewModel.transportStatus.collectAsState()
    val transfers by viewModel.transfers.collectAsState()
    val dropZones by viewModel.dropZones.collectAsState()
    val webDavState by viewModel.webDavState.collectAsState()
    val clipboardHistory by viewModel.clipboardHistory.collectAsState()
    val clipboardPrivacy by viewModel.clipboardPrivacyEnabled.collectAsState()
    val clipboardBlocked by viewModel.clipboardBlockedCount.collectAsState()
    val pairingState by viewModel.pairingState.collectAsState()

    val isSubScreen = currentRoute == ROUTE_CONNECT || currentRoute == ROUTE_MORE_TOOLS

    fun navigateToTab(tab: RoasdTab) {
        navController.navigate(tab.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                navigationIcon = {
                    if (isSubScreen) {
                        IconButton(onClick = { navController.popBackStack() }) {
                            Icon(Icons.Rounded.ArrowBack, contentDescription = "Geri")
                        }
                    }
                },
                title = {
                    Text(
                        text = when (currentRoute) {
                            RoasdTab.Touchpad.route -> "Touchpad & Kumanda"
                            RoasdTab.Transfer.route -> "Dosya & Ortak Pano"
                            ROUTE_CONNECT -> "Bağlantı"
                            ROUTE_MORE_TOOLS -> "Diğer Araçlar"
                            else -> "Roasd"
                        },
                        fontWeight = FontWeight.SemiBold
                    )
                },
                actions = {
                    if (!isSubScreen) {
                        TextButton(
                            onClick = {
                                navController.navigate(ROUTE_CONNECT) { launchSingleTop = true }
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Link,
                                contentDescription = null
                            )
                            Text(
                                text = if (transportStatus.connected) " Bağlı" else " Bağlan",
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    IconButton(onClick = onExitApp) {
                        Icon(
                            imageVector = Icons.Rounded.PowerSettingsNew,
                            contentDescription = "Uygulamayı Kapat",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            )
        },
        bottomBar = {
            if (!isSubScreen) {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface
                ) {
                    RoasdTab.entries.forEach { tab ->
                        val selected = backStackEntry?.destination?.hierarchy?.any { it.route == tab.route } == true
                        NavigationBarItem(
                            selected = selected,
                            onClick = { navigateToTab(tab) },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = RoasdTab.Home.route,
            modifier = Modifier.padding(innerPadding)
        ) {
            composable(RoasdTab.Home.route) {
                DashboardScreen(
                    transportStatus = transportStatus,
                    transferCount = transfers.size,
                    clipboardBlockedCount = clipboardBlocked,
                    onPickFileToSend = onPickFileToSend,
                    onPushClipboardNow = { viewModel.pushClipboardText("") },
                    onConnectPeer = viewModel::connectHost,
                    onScanNetwork = viewModel::scanNetwork,
                    onOpenConnect = {
                        navController.navigate(ROUTE_CONNECT) { launchSingleTop = true }
                    },
                    onOpenTouchpad = { navigateToTab(RoasdTab.Touchpad) },
                    onOpenTransfer = { navigateToTab(RoasdTab.Transfer) },
                    onOpenMoreTools = {
                        pendingToolKey = null
                        navController.navigate(ROUTE_MORE_TOOLS) { launchSingleTop = true }
                    }
                )
            }

            composable(RoasdTab.Touchpad.route) {
                TouchpadTabScreen(hooks = featureTabHooks)
            }

            composable(RoasdTab.Transfer.route) {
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

            composable(ROUTE_MORE_TOOLS) {
                ToolsTabScreen(
                    hooks = featureTabHooks,
                    initialToolKey = pendingToolKey
                )
            }

            composable(ROUTE_CONNECT) {
                PairingDiagnosticsScreen(
                    pairingState = pairingState,
                    transportStatus = transportStatus,
                    onPairFromQr = viewModel::pairFromQr,
                    onConnectHost = viewModel::connectHost,
                    onSwitchTransport = { kind -> viewModel.requestFailover(kind) },
                    onScanNetwork = viewModel::scanNetwork,
                    onRemoveTrustedPeer = viewModel::removeTrustedPeer
                )
            }
        }
    }
}
