@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.mrndtvndv.term.ui

import android.util.Log
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.Typeface as ComposeTypeface
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.mrndtvndv.term.AppContainer
import com.mrndtvndv.term.AppViewModel
import com.mrndtvndv.term.clipboard.UploadController
import com.mrndtvndv.term.navigation.AppNavDisplay
import com.mrndtvndv.term.navigation.AppRoute
import com.mrndtvndv.term.navigation.LocalAnimationsEnabled
import com.mrndtvndv.term.server.TerminalEntry
import com.mrndtvndv.term.ui.workspace.LocalSingleRemoteServer
import com.mrndtvndv.term.ui.addserver.AddServerScreen
import com.mrndtvndv.term.ui.addserver.FocusBridgeControls
import com.mrndtvndv.term.ui.notification.InAppNotificationBanner
import com.mrndtvndv.term.ui.serverlist.HostKeyDialog
import com.mrndtvndv.term.ui.serverlist.ServerListScreen
import com.mrndtvndv.term.ui.settings.KeyBarEditorRoute
import com.mrndtvndv.term.ui.settings.KeyBarItemEditorRoute
import com.mrndtvndv.term.ui.settings.SettingsCategoryRoute
import com.mrndtvndv.term.ui.settings.SettingsRoute
import com.mrndtvndv.term.ui.settings.SettingsViewModel
import com.mrndtvndv.term.ui.theme.TerminalThemeSync
import com.mrndtvndv.term.ui.theme.TermuxGhosttyTheme
import com.mrndtvndv.term.ui.theme.resolveAppTheme
import com.mrndtvndv.term.ui.workspace.DebugHud
import com.mrndtvndv.term.ui.workspace.FileUploadBlockingOverlay
import com.mrndtvndv.term.ui.workspace.HerdrSessionRoute
import com.mrndtvndv.term.ui.workspace.TerminalAppearance
import com.mrndtvndv.term.ui.workspace.TerminalHostCallbacks
import com.mrndtvndv.term.ui.workspace.WallpaperController
import com.mrndtvndv.term.ui.workspace.WorkspaceRoute
import com.mrndtvndv.term.ui.workspace.rememberTerminalWallpaperConfig
import com.mrndtvndv.term.ui.workspace.retainedPredecodedWallpaper
import com.mrndtvndv.term.workspace.Tab
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.flow.flowOf

@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
@Composable
fun TermApp(
    appViewModel: AppViewModel,
    container: AppContainer,
    uploads: UploadController,
    onActiveTerminalSessionChanged: (TerminalSession?) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val navigator = appViewModel.navigator
    val serverListState by appViewModel.serverListState.collectAsStateWithLifecycle()
    val preferences = container.preferences
    val settings by preferences.settings.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val onBack = {
        focusManager.clearFocus()
        keyboardController?.hide()
        navigator.goBack()
        if (navigator.currentWorkspaceId == null) appViewModel.leaveWorkspace()
    }
    val workspaceState by appViewModel.workspaces.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) appViewModel.syncTerminalCwds()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val notification by appViewModel.notificationState.notification.collectAsStateWithLifecycle()
    val uploadInProgress by uploads.inProgress.collectAsStateWithLifecycle()
    val wallpaperController = remember { WallpaperController() }
    val customFontFamily = remember(settings.customFontName, settings.useCustomFontForWholeUi) {
        if (settings.useCustomFontForWholeUi && settings.customFontName != null) {
            container.fontStore.loadTypeface()?.let { FontFamily(ComposeTypeface(it)) }
        } else {
            null
        }
    }
    val terminalTypeface = remember(settings.customFontName) {
        container.fontStore.loadTerminalTypeface()
    }

    val appTheme = resolveAppTheme(settings.theme)
    TermuxGhosttyTheme(theme = appTheme, amoledBlack = settings.amoledBlack, customFontFamily = customFontFamily) {
        CompositionLocalProvider(
            LocalAnimationsEnabled provides settings.animationsEnabled,
            LocalSingleRemoteServer provides (serverListState.servers.count { !it.isLocal } == 1),
        ) {
            Surface(modifier = Modifier.fillMaxSize()) {
                // Drop the in-memory decoded wallpaper once wallpapering is disabled so its
                // bitmap can be reclaimed. The saved URI/name/id and its persisted grant stay
                // intact, so re-enabling reloads from the saved URI.
                LaunchedEffect(settings.wallpaperEnabled) {
                    if (!settings.wallpaperEnabled) {
                        wallpaperController.predecoded =
                            retainedPredecodedWallpaper(wallpaperController.predecoded, enabled = false)
                    }
                }

                val wallpaperConfig = rememberTerminalWallpaperConfig(
                    uri = settings.wallpaperUri,
                    id = settings.wallpaperId,
                    enabled = settings.wallpaperEnabled,
                    backgroundOpacity = settings.wallpaperOpacity,
                    scaling = settings.wallpaperScaling,
                    predecoded = wallpaperController.predecoded,
                )

                val currentWorkspace = navigator.currentWorkspaceId?.let { id ->
                    workspaceState.workspaces.firstOrNull { it.id == id }
                }
                val activeTab = currentWorkspace?.let { workspace ->
                    workspace.tabs.firstOrNull { it.id == workspace.activeTabId }
                }
                val currentServer = currentWorkspace?.let { appViewModel.getServer(it.serverId) }
                val terminals by (currentServer?.terminals ?: flowOf(emptyMap<String, TerminalEntry>()))
                    .collectAsStateWithLifecycle(initialValue = emptyMap())
                // a skiff session's terminal is in its own window, not here
                val currentSession = (activeTab as? Tab.Terminal)
                    ?.takeIf { it.skiffSession == null || currentServer?.skiff == null }
                    ?.let { terminals[it.id] }
                    ?.takeIf { it.running }
                    ?.session
                LaunchedEffect(currentSession) {
                    onActiveTerminalSessionChanged(currentSession)
                }
                TerminalThemeSync(termSession = currentSession, appTheme = appTheme)

                val terminalAppearance = TerminalAppearance(
                    typeface = terminalTypeface,
                    fontSizeRange = preferences.fontSizeRange,
                    wallpaper = wallpaperConfig,
                )
                val terminalHost = TerminalHostCallbacks(
                    onCommitContent = uploads::handleCommittedContent,
                    onRequestMediaUpload = uploads::requestMediaUpload,
                    onRequestFileUpload = uploads::requestFileUpload,
                    onOpenUrl = onOpenUrl,
                )

                Box(modifier = Modifier.fillMaxSize()) {
                    AppNavDisplay(
                        backStack = navigator.backStack,
                        onBack = onBack,
                        entryDecorators = listOf(
                            rememberSaveableStateHolderNavEntryDecorator(),
                            rememberViewModelStoreNavEntryDecorator(),
                        ),
                        entryProvider = entryProvider {
                            entry<AppRoute.ServerList> {
                                ServerListScreen(
                                    servers = serverListState.servers,
                                    activeIds = serverListState.activeIds,
                                    disconnectingId = serverListState.disconnectingId,
                                    connectingId = serverListState.connectingId,
                                    onTap = appViewModel::connect,
                                    onDelete = appViewModel::deleteServer,
                                    onEdit = { serverId -> navigator.navigate(AppRoute.EditServer(serverId)) },
                                    onDisconnect = appViewModel::disconnect,
                                    onAdd = { navigator.navigate(AppRoute.AddServer) },
                                    onSettingsClick = { navigator.navigate(AppRoute.Settings) },
                                    onStartLocal = if (settings.localTerminal) appViewModel::startLocalTerminal else null,
                                    localConfig = serverListState.localConfig,
                                    storageError = serverListState.storageError,
                                    onSetStartupCommand = appViewModel::setLocalStartupCommand,
                                    onUpdateLocalConfig = { cmd, enabled, dir, autoCleanup, maxFiles ->
                                        appViewModel.updateLocalConfig(cmd, enabled, dir, autoCleanup, maxFiles)
                                    },
                                )
                                serverListState.hostKeyPrompt?.let { prompt ->
                                    HostKeyDialog(
                                        prompt = prompt,
                                        onTrust = appViewModel::trustHostKey,
                                        onDismiss = appViewModel::dismissHostKeyPrompt,
                                    )
                                }
                            }

                            entry<AppRoute.AddServer> {
                                AddServerScreen(
                                    onSave = { config ->
                                        appViewModel.saveServer(config)
                                        onBack()
                                    },
                                    onBack = onBack,
                                )
                            }

                            entry<AppRoute.EditServer> { editServer ->
                                val focusBridgeStatus by appViewModel
                                    .focusBridgeStatus(editServer.serverId)
                                    .collectAsStateWithLifecycle()
                                AddServerScreen(
                                    initialConfig = serverListState.servers.find { it.id == editServer.serverId },
                                    focusBridge = FocusBridgeControls(
                                        status = focusBridgeStatus,
                                        connected = editServer.serverId in serverListState.activeIds,
                                        onInstall = { appViewModel.installFocusBridge(editServer.serverId) },
                                        onRemove = { appViewModel.removeFocusBridge(editServer.serverId) },
                                    ),
                                    onSave = { config ->
                                        appViewModel.updateServer(config)
                                        onBack()
                                    },
                                    onBack = onBack,
                                )
                            }

                            entry<AppRoute.Settings> {
                                SettingsRoute(
                                    onOpenCategory = { navigator.navigate(AppRoute.SettingsCategory(it)) },
                                    onBack = onBack,
                                )
                            }

                            entry<AppRoute.SettingsCategory> { route ->
                                val settingsViewModel = viewModel {
                                    SettingsViewModel(container.preferences, container.fontStore)
                                }
                                SettingsCategoryRoute(
                                    category = route.category,
                                    viewModel = settingsViewModel,
                                    wallpaperController = wallpaperController,
                                    notificationState = appViewModel.notificationState,
                                    onEditKeyBar = { navigator.navigate(AppRoute.KeyBarEditor) },
                                    onBack = onBack,
                                )
                            }

                            entry<AppRoute.KeyBarEditor> {
                                KeyBarEditorRoute(
                                    settingsViewModel = viewModel {
                                        SettingsViewModel(container.preferences, container.fontStore)
                                    },
                                    onCreateCustom = { start ->
                                        navigator.navigate(AppRoute.KeyBarItemEditor(start = start))
                                    },
                                    onEditItem = { itemId -> navigator.navigate(AppRoute.KeyBarItemEditor(itemId)) },
                                    onBack = onBack,
                                )
                            }

                            entry<AppRoute.KeyBarItemEditor> { route ->
                                KeyBarItemEditorRoute(
                                    settingsViewModel = viewModel {
                                        SettingsViewModel(container.preferences, container.fontStore)
                                    },
                                    itemId = route.itemId,
                                    start = route.start,
                                    onBack = onBack,
                                )
                            }

                            entry<AppRoute.Workspace>(
                                metadata = if (settings.animationsEnabled) SurfaceSafeTransitions else emptyMap(),
                            ) { route ->
                                WorkspaceRoute(
                                    workspaceId = route.workspaceId,
                                    appViewModel = appViewModel,
                                    container = container,
                                    settings = settings,
                                    appearance = terminalAppearance,
                                    host = terminalHost,
                                    onBack = onBack,
                                )
                            }

                            entry<AppRoute.HerdrSession>(
                                metadata = if (settings.animationsEnabled) SurfaceSafeTransitions else emptyMap(),
                            ) { route ->
                                HerdrSessionRoute(
                                    serverId = route.serverId,
                                    appViewModel = appViewModel,
                                    container = container,
                                    settings = settings,
                                    appearance = terminalAppearance,
                                    host = terminalHost,
                                    onOpenServerList = onBack,
                                    onOpenSettings = { navigator.navigate(AppRoute.Settings) },
                                )
                            }
                        },
                    )

                    val topRoute = navigator.backStack.lastOrNull()
                    val terminalRoute = topRoute is AppRoute.Workspace || topRoute is AppRoute.HerdrSession
                    if (settings.debugHudEnabled && terminalRoute) {
                        DebugHud(modifier = Modifier.align(Alignment.TopEnd))
                    }

                    InAppNotificationBanner(
                        activeNotification = notification,
                        onDismiss = { appViewModel.notificationState.dismiss() },
                        onClick = {
                            notification?.destination?.let {
                                Log.i("NotifRoute", "in-app tap destination=$it")
                                appViewModel.openNotification(it)
                            }
                            appViewModel.notificationState.dismiss()
                        },
                        modifier = Modifier.align(Alignment.TopCenter),
                    )

                    if (uploadInProgress) {
                        FileUploadBlockingOverlay(
                            onCancel = uploads::cancel,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}

// The terminal draws into a GLSurfaceView, which ignores alpha: the default cross-fade
// leaves it opaque on top until the transition ends. Slides move the surface with the page.
private val SurfaceSafeTransitions =
    NavDisplay.transitionSpec {
        slideInHorizontally { it } togetherWith slideOutHorizontally { -it }
    } + NavDisplay.popTransitionSpec {
        slideInHorizontally { -it } togetherWith slideOutHorizontally { it }
    } + NavDisplay.predictivePopTransitionSpec {
        slideInHorizontally { -it } togetherWith slideOutHorizontally { it }
    }
