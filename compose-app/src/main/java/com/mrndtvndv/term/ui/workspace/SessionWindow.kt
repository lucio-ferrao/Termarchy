package com.mrndtvndv.term.ui.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.Typeface as ComposeTypeface
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mrndtvndv.term.AppContainer
import com.mrndtvndv.term.AppViewModel
import com.mrndtvndv.term.SessionWindow
import com.mrndtvndv.term.ui.browser.FloatingBrowser
import com.mrndtvndv.term.ui.browser.rememberFloatedBrowserTab
import com.mrndtvndv.term.clipboard.UploadController
import com.mrndtvndv.term.navigation.LocalAnimationsEnabled
import com.mrndtvndv.term.server.TerminalEntry
import com.mrndtvndv.term.skiff.SkiffPhase
import com.mrndtvndv.term.skiff.SkiffSessionState
import com.mrndtvndv.term.skiff.SkiffState
import com.mrndtvndv.term.skiff.shownName
import com.mrndtvndv.term.ui.keyboard.KeyBarTitle
import com.mrndtvndv.term.ui.keyboard.LocalKeyBarTitle
import com.mrndtvndv.term.ui.notification.InAppNotificationBanner
import com.mrndtvndv.term.ui.notification.NotificationDestination
import com.mrndtvndv.term.ui.theme.TerminalThemeSync
import com.mrndtvndv.term.ui.theme.TermuxGhosttyTheme
import com.mrndtvndv.term.ui.theme.resolveAppTheme
import com.mrndtvndv.term.workspace.Tab
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf

/**
 * What a skiff session's own window shows: its terminal and key bar, the session's name on it (a tap goes to the
 * list, [onOpenList]). A swipe to the right brings the sessions in from the left, as in the main window: another one
 * chosen opens in its window, one floated floats over this one. The name goes to the recents through [onTitle]; the
 * session ending calls [onEnded].
 */
@Suppress("LongParameterList", "LongMethod")
@Composable
fun SessionWindowScreen(
    window: SessionWindow,
    appViewModel: AppViewModel,
    container: AppContainer,
    uploads: UploadController,
    onActiveTerminalSessionChanged: (TerminalSession?) -> Unit,
    onOpenUrl: (String) -> Unit,
    onTitle: (String) -> Unit,
    onOpenList: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenNotification: (NotificationDestination) -> Unit,
    onEnded: () -> Unit,
) {
    val serverId = window.serverId
    val preferences = container.preferences
    val settings by preferences.settings.collectAsStateWithLifecycle()
    // brought back from the recents after the app ended, it connects again
    LaunchedEffect(serverId) { appViewModel.connectInPlace(serverId) }
    // a reconnection makes a new server
    val server by produceState(appViewModel.getServer(serverId), serverId) {
        while (true) {
            value = appViewModel.getServer(serverId)
            delay(SERVER_CHECK_MS)
        }
    }
    val terminals by (server?.terminals ?: flowOf(emptyMap<String, TerminalEntry>()))
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    val skiffState by (server?.skiff?.state ?: flowOf(SkiffState())).collectAsStateWithLifecycle(SkiffState())
    val workspaceState by appViewModel.workspaces.collectAsStateWithLifecycle()
    val workspaces = workspaceState.workspacesFor(serverId)
    val isOurs = { tab: Tab -> tab is Tab.Terminal && tab.skiffSession == window.name }
    val workspace = workspaces.firstOrNull { it.tabs.any(isOurs) } ?: workspaces.firstOrNull()
    val tab = workspace?.tabs?.firstOrNull(isOurs) as? Tab.Terminal
    val session = skiffState.sessions.firstOrNull { it.name == window.name }
    val live = server?.skiff != null && skiffState.phase == SkiffPhase.Live
    // the sessions' tabs, as the main window makes them: there may be none, the app having ended
    if (live && workspace != null) {
        LaunchedEffect(workspace.id, server, skiffState.sessions.map { it.name }) {
            appViewModel.syncSkiffTabs(workspace.id, skiffState.sessions.map { it.name })
        }
    }
    // the session ended: once listed, a new one is not yet
    var listed by remember { mutableIntStateOf(0) }
    LaunchedEffect(session != null) { if (session != null) listed++ }
    if (live && session == null && listed > 0) LaunchedEffect(Unit) { onEnded() }
    val title = session?.shownName ?: window.name
    LaunchedEffect(title) { onTitle(title) }
    // another session chosen here, or made: it opens in its window; a tab that is no session, in the main window
    val context = LocalContext.current
    val shownTab by appViewModel.shownTab.collectAsStateWithLifecycle()
    LaunchedEffect(shownTab, workspace?.tabs) {
        val id = shownTab ?: return@LaunchedEffect
        val shown = workspace?.tabs?.firstOrNull { it.id == id } ?: return@LaunchedEffect
        appViewModel.tabShown(id)
        val name = (shown as? Tab.Terminal)?.skiffSession
        when (name) {
            window.name -> Unit
            null -> onOpenList()
            else -> container.sessionWindows.open(context, SessionWindow(serverId, name))
        }
    }
    val sessions = rememberSessionsDrawerState()
    // the keyboard would cover the list
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(sessions.open) {
        if (!sessions.open) return@LaunchedEffect
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }
    var dialog by remember { mutableStateOf<WorkspaceDialogs?>(null) }
    var floatedTab by rememberSaveable { mutableStateOf<String?>(null) }
    val floatingTab = workspace?.tabs?.firstOrNull { it.id == floatedTab && it.id != tab?.id } as? Tab.Terminal
    // its shell ended (exit): it closes
    val floatingEnded = floatingTab?.let { terminals[it.id]?.running == false } == true
    LaunchedEffect(floatingEnded) { if (floatingEnded) floatedTab = null }
    val serverList by appViewModel.serverListState.collectAsStateWithLifecycle()
    // the tabs of the server's browser, in the list after the sessions
    val browserPages by container.browserTabs.pages(serverId).collectAsStateWithLifecycle()
    val browserScope = rememberCoroutineScope()
    // the tab an agent navigates floats over the terminal, as a session it types into does; or one floated from the list
    val floatedBrowser = rememberFloatedBrowserTab(serverId, container)
    val singleServer = serverList.servers.count { !it.isLocal } == 1

    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
    val started = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    // on the phone's screen, for the display of Viewarchy, which leaves it out; staying there, it is the one worked in,
    // which goes to the display once left
    LaunchedEffect(started) {
        if (!started) return@LaunchedEffect container.displayWindows.hidden(serverId, window.name)
        container.displayWindows.showing(serverId, window.name)
        delay(FOCUS_SETTLE_MS)
        container.displayWindows.worked(serverId, window.name)
    }
    val entry = tab?.let { terminals[it.id] }
    val currentSession = entry?.takeIf { it.running }?.session
    // Back on screen with the session at another size (it floated elsewhere meanwhile), the terminal is made anew and
    // sizes it again: this one, measured before, would not tell it.
    var returns by remember { mutableIntStateOf(0) }
    val sizedSession by rememberUpdatedState(currentSession)
    DisposableEffect(lifecycleOwner) {
        var left: Pair<Int, Int>? = null
        val observer = LifecycleEventObserver { _, event ->
            val size = sizedSession?.let { it.columns to it.rows }
            when (event) {
                Lifecycle.Event.ON_STOP -> left = size
                Lifecycle.Event.ON_START -> {
                    if (left != null && size != left) returns++
                    left = null
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(currentSession) { onActiveTerminalSessionChanged(currentSession) }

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
    val terminalTypeface = remember(settings.customFontName) { container.fontStore.loadTerminalTypeface() }
    val appTheme = resolveAppTheme(settings.theme)
    TermuxGhosttyTheme(theme = appTheme, amoledBlack = settings.amoledBlack, customFontFamily = customFontFamily) {
        CompositionLocalProvider(LocalAnimationsEnabled provides settings.animationsEnabled) {
            Surface(modifier = Modifier.fillMaxSize()) {
                TerminalThemeSync(termSession = currentSession, appTheme = appTheme)
                val appearance = TerminalAppearance(
                    typeface = terminalTypeface,
                    fontSizeRange = preferences.fontSizeRange,
                    wallpaper = rememberTerminalWallpaperConfig(
                        uri = settings.wallpaperUri,
                        id = settings.wallpaperId,
                        enabled = settings.wallpaperEnabled,
                        backgroundOpacity = settings.wallpaperOpacity,
                        scaling = settings.wallpaperScaling,
                        predecoded = wallpaperController.predecoded,
                    ),
                )
                val host = TerminalHostCallbacks(
                    onCommitContent = uploads::handleCommittedContent,
                    onRequestMediaUpload = uploads::requestMediaUpload,
                    onRequestFileUpload = uploads::requestFileUpload,
                    onOpenUrl = onOpenUrl,
                )
                Box(modifier = Modifier.fillMaxSize()) {
                    val connected = server
                    if (connected != null && workspace != null && tab != null) {
                        val workspaceViewModel = viewModel(viewModelStoreOwner = appViewModel.connectionStore(serverId)) {
                            WorkspaceViewModel(sessionManager = container.sessionManager)
                        }
                        val paneCallbacks = { terminal: TerminalSession -> host.paneCallbacks(terminal, preferences::update) }
                        val closeList = { visible: Boolean -> if (!visible) sessions.close() }
                        val dialogActions = WorkspaceDialogController(
                            appViewModel = appViewModel,
                            serverId = serverId,
                            workspaceId = workspace.id,
                            setDialog = { dialog = it },
                            setGridVisible = closeList,
                        )
                        WorkspaceDialogHost(dialog = dialog, actions = dialogActions)
                        val cards = tabCards(workspace.tabs, terminals, tab.id, singleServer, skiffState)
                        val gridActions = WorkspaceGridController(
                            appViewModel = appViewModel,
                            workspace = workspace,
                            server = connected,
                            setDialog = { dialog = it },
                            setGridVisible = closeList,
                        )
                        val skiffActions = skiffGridActions(gridActions, cards, workspace, appViewModel, skiffState.collapsed)
                        val cardActions = object : TabsGridActions by skiffActions {
                            override fun onSelectTab(id: String) {
                                sessions.close()
                                if (id != tab.id) appViewModel.selectTab(workspace.id, id)
                            }

                            override fun onFloatTab(id: String) {
                                floatedTab = id
                                sessions.close()
                            }

                            override fun onOpenSettings() {
                                sessions.close()
                                onOpenSettings()
                            }
                        }
                        val listActions = withBrowserCards(cardActions, context, serverId, connected.sshSession, browserScope) {
                            floatedBrowser.value = it
                            sessions.close()
                        }
                        SessionsDrawer(
                            state = sessions,
                            enabled = true,
                            list = {
                                SessionsSidebar(
                                    cards = cards + browserCards(browserPages),
                                    collapsedGroups = skiffState.collapsed,
                                    actions = listActions,
                                    addOptions = TabAddOptions(
                                        canAddSftp = connected.sftpClient != null,
                                        canAddGit = connected.sshSession != null,
                                        sessionsOnly = true,
                                    ),
                                    onSelect = { id ->
                                        if (openBrowserCard(context, serverId, id)) sessions.close() else cardActions.onSelectTab(id)
                                    },
                                    modifier = Modifier.fillMaxSize(),
                                    verticalArrangement = Arrangement.Center,
                                )
                            },
                        ) {
                            // a pager of this session alone: a swipe to the right, which it cannot take, brings the list
                            WorkspacePager(tabs = listOf(tab), currentTabId = tab.id, onSelectTab = {}, empty = {}) { _, paged ->
                                CompositionLocalProvider(
                                    LocalKeyBarTitle provides KeyBarTitle(
                                        title = title,
                                        onOpen = onOpenList,
                                        claudeUrl = session?.claudeUrl,
                                        claudeWorking = session?.state == SkiffSessionState.Working,
                                    ),
                                ) {
                                    key(returns) {
                                        TerminalTab(
                                            serverId = serverId,
                                            tab = tab,
                                            entry = entry,
                                            isActive = started && paged && floatingTab == null && !sessions.visible,
                                            appViewModel = appViewModel,
                                            workspaceViewModel = workspaceViewModel,
                                            settings = settings,
                                            appearance = appearance,
                                            paneCallbacks = paneCallbacks,
                                            tabsButton = null,
                                        )
                                    }
                                }
                            }
                        }
                        if (floatingTab != null) {
                            val floating = floatingTab.skiffSession?.let { name -> skiffState.sessions.firstOrNull { it.name == name } }
                            FloatingTerminal(
                                title = floating?.shownName ?: floatingTab.name ?: "terminal",
                                asking = floating?.input == "password",
                                onClose = { floatedTab = null },
                            ) {
                                FloatingTerminalTab(
                                    serverId, floatingTab, terminals[floatingTab.id], appViewModel, workspaceViewModel,
                                    settings, appearance, paneCallbacks,
                                )
                            }
                        }
                        val browserPage = floatedBrowser.value
                        if (browserPage != null) {
                            FloatingBrowser(serverId, browserPage, container, onClose = { floatedBrowser.value = null })
                        }
                    } else {
                        WorkspaceLoading()
                    }
                    InAppNotificationBanner(
                        activeNotification = notification,
                        onDismiss = { appViewModel.notificationState.dismiss() },
                        onClick = {
                            notification?.destination?.let(onOpenNotification)
                            appViewModel.notificationState.dismiss()
                        },
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                    if (uploadInProgress) {
                        FileUploadBlockingOverlay(onCancel = uploads::cancel, modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
}

/** How often the window looks for its server again, which a reconnection replaces. */
private const val SERVER_CHECK_MS = 1_000L
