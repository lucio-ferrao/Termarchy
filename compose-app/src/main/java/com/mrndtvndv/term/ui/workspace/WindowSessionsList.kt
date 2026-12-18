package com.mrndtvndv.term.ui.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrndtvndv.term.AppContainer
import com.mrndtvndv.term.AppViewModel
import com.mrndtvndv.term.SessionWindow
import com.mrndtvndv.term.server.Server
import com.mrndtvndv.term.server.TerminalEntry
import com.mrndtvndv.term.skiff.SkiffPhase
import com.mrndtvndv.term.skiff.SkiffState
import com.mrndtvndv.term.ui.browser.FloatingBrowser
import com.mrndtvndv.term.workspace.Tab
import com.mrndtvndv.term.workspace.Workspace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf

/**
 * The sessions list of a window of its own (a session's, a browser tab's): the server's sessions, then its browser's
 * tabs, with the list's actions. A session chosen goes to [AppViewModel.selectTab] (the window takes it from
 * [AppViewModel.shownTab]), one floated to [onFloatTab], a browser tab floated to [onFloatBrowser]. [currentTabId] is
 * the session the window shows, if any. [scope] outlives the list, which goes away as it closes.
 */
@Suppress("LongParameterList")
@Composable
internal fun WindowSessionsList(
    serverId: String,
    server: Server,
    workspace: Workspace,
    terminals: Map<String, TerminalEntry>,
    skiffState: SkiffState,
    appViewModel: AppViewModel,
    container: AppContainer,
    sessions: SessionsDrawerState,
    currentTabId: String?,
    scope: CoroutineScope,
    setDialog: (WorkspaceDialogs?) -> Unit,
    onFloatTab: (String) -> Unit,
    onFloatBrowser: (String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val serverList by appViewModel.serverListState.collectAsStateWithLifecycle()
    val singleServer = serverList.servers.count { !it.isLocal } == 1
    // the tabs of the server's browser, in the list after the sessions
    val browserPages by container.browserTabs.pages(serverId).collectAsStateWithLifecycle()
    val cards = tabCards(workspace.tabs, terminals, currentTabId, singleServer, skiffState)
    val closeList = { visible: Boolean -> if (!visible) sessions.close() }
    val gridActions = WorkspaceGridController(
        appViewModel = appViewModel,
        workspace = workspace,
        server = server,
        setDialog = setDialog,
        setGridVisible = closeList,
    )
    val skiffActions = skiffGridActions(gridActions, cards, workspace, appViewModel, skiffState.collapsed)
    val cardActions = object : TabsGridActions by skiffActions {
        override fun onSelectTab(id: String) {
            sessions.close()
            if (id != currentTabId) appViewModel.selectTab(workspace.id, id)
        }

        override fun onFloatTab(id: String) {
            onFloatTab(id)
            sessions.close()
        }

        override fun onOpenSettings() {
            sessions.close()
            onOpenSettings()
        }
    }
    val listActions = withBrowserCards(cardActions, context, serverId, server.sshSession, scope) {
        onFloatBrowser(it)
        sessions.close()
    }
    SessionsSidebar(
        cards = desktopCards(server.config) + cards + browserCards(browserPages),
        collapsedGroups = skiffState.collapsed,
        actions = listActions,
        addOptions = TabAddOptions(
            canAddSftp = server.sftpClient != null,
            canAddGit = server.sshSession != null,
            sessionsOnly = true,
        ),
        onSelect = { id -> if (openBrowserCard(context, serverId, id)) sessions.close() else cardActions.onSelectTab(id) },
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
    )
}

/**
 * [content] (a browser tab's window) with the server's sessions list coming in from the left, as in a session's window:
 * [state] moves it. A session chosen opens in its window, as does one floated (a terminal does not float over a page);
 * a tab that is no session goes to the main window ([onOpenList]); a browser tab floated floats over the page.
 */
@Suppress("LongMethod")
@Composable
internal fun BrowserSessionsDrawer(
    serverId: String,
    appViewModel: AppViewModel,
    container: AppContainer,
    state: SessionsDrawerState,
    onOpenList: () -> Unit,
    onOpenSettings: () -> Unit,
    content: @Composable () -> Unit,
) {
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
    val workspace = workspaces.firstOrNull { space -> space.tabs.any { it is Tab.Terminal && it.skiffSession != null } }
        ?: workspaces.firstOrNull()
    val live = server?.skiff != null && skiffState.phase == SkiffPhase.Live
    // the sessions' tabs, as the main window makes them: there may be none, the app having ended
    if (live && workspace != null) {
        LaunchedEffect(workspace.id, server, skiffState.sessions.map { it.name }) {
            appViewModel.syncSkiffTabs(workspace.id, skiffState.sessions.map { it.name })
        }
    }
    val context = LocalContext.current
    val shownTab by appViewModel.shownTab.collectAsStateWithLifecycle()
    LaunchedEffect(shownTab, workspace?.tabs) {
        val id = shownTab ?: return@LaunchedEffect
        val shown = workspace?.tabs?.firstOrNull { it.id == id } ?: return@LaunchedEffect
        appViewModel.tabShown(id)
        val name = (shown as? Tab.Terminal)?.skiffSession
        if (name == null) onOpenList() else container.sessionWindows.open(context, SessionWindow(serverId, name))
    }
    // the keyboard would cover the list
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(state.open) {
        if (!state.open) return@LaunchedEffect
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }
    var dialog by remember { mutableStateOf<WorkspaceDialogs?>(null) }
    var floatedBrowser by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Box(modifier = Modifier.fillMaxSize()) {
        val connected = server
        if (connected != null && workspace != null) {
            WorkspaceDialogHost(
                dialog = dialog,
                actions = WorkspaceDialogController(
                    appViewModel = appViewModel,
                    serverId = serverId,
                    workspaceId = workspace.id,
                    setDialog = { dialog = it },
                    setGridVisible = { visible -> if (!visible) state.close() },
                ),
            )
        }
        SessionsDrawer(
            state = state,
            enabled = connected != null && workspace != null,
            list = {
                if (connected != null && workspace != null) {
                    WindowSessionsList(
                        serverId = serverId,
                        server = connected,
                        workspace = workspace,
                        terminals = terminals,
                        skiffState = skiffState,
                        appViewModel = appViewModel,
                        container = container,
                        sessions = state,
                        currentTabId = null,
                        scope = scope,
                        setDialog = { dialog = it },
                        onFloatTab = { id ->
                            val name = (workspace.tabs.firstOrNull { it.id == id } as? Tab.Terminal)?.skiffSession
                            if (name != null) container.sessionWindows.open(context, SessionWindow(serverId, name))
                        },
                        onFloatBrowser = { floatedBrowser = it },
                        onOpenSettings = onOpenSettings,
                    )
                }
            },
            content = content,
        )
        floatedBrowser?.let { pageId ->
            FloatingBrowser(serverId, pageId, container, onClose = { floatedBrowser = null })
        }
    }
}

/** How often the window looks for its server again, which a reconnection replaces. */
private const val SERVER_CHECK_MS = 1_000L
