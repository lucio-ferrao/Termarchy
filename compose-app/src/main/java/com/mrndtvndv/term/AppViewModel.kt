package com.mrndtvndv.term

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import android.util.Log
import com.mrndtvndv.term.skiff.shownName
import com.mrndtvndv.term.skiff.skiffSessionId
import com.mrndtvndv.term.domain.HostKeyException
import com.mrndtvndv.term.domain.ServerConfig
import com.mrndtvndv.term.herdr.FocusBridgeMaintenance
import com.mrndtvndv.term.herdr.FocusBridgeUiState
import com.mrndtvndv.term.herdr.HerdrActionFailure
import com.mrndtvndv.term.herdr.HerdrActionResult
import com.mrndtvndv.term.herdr.HerdrActions
import com.mrndtvndv.term.herdr.HerdrControlClient
import com.mrndtvndv.term.herdr.HerdrFreshSnapshot
import com.mrndtvndv.term.navigation.AppNavigator
import com.mrndtvndv.term.navigation.AppRoute
import com.mrndtvndv.term.server.AppSessionManagerAccess
import com.mrndtvndv.term.server.SavedServersLoad
import com.mrndtvndv.term.server.Server
import com.mrndtvndv.term.server.ServerCoordinatorAccess
import com.mrndtvndv.term.server.ServerRepositoryAccess
import com.mrndtvndv.term.ui.notification.NotificationDestination
import com.mrndtvndv.term.ui.notification.NotificationRoute
import com.mrndtvndv.term.ui.notification.NotificationState
import com.mrndtvndv.term.ui.notification.notificationRoute
import com.mrndtvndv.term.workspace.HerdrFileContext
import com.mrndtvndv.term.workspace.HerdrFileScope
import com.mrndtvndv.term.workspace.Tab
import com.mrndtvndv.term.workspace.Workspace
import com.mrndtvndv.term.workspace.WorkspaceRepository
import com.mrndtvndv.term.workspace.WorkspaceState
import com.mrndtvndv.term.workspace.herdrControlSocketPath
import com.mrndtvndv.term.workspace.herdrFileContext
import com.mrndtvndv.term.workspace.herdrFileScopeFromKey
import com.mrndtvndv.term.workspace.isHerdrFullUiTab
import com.mrndtvndv.term.workspace.isHerdrSessionWorkspace
import com.mrndtvndv.term.workspace.newId
import com.mrndtvndv.term.workspace.viewerTabsFor
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

data class ServerListUiState(
    val servers: List<ServerConfig> = emptyList(),
    val activeIds: Set<String> = emptySet(),
    val connectingId: String? = null,
    val disconnectingId: String? = null,
    val error: String? = null,
    val localConfig: ServerConfig? = null,
    /** Why saved servers cannot be read or written, shown in place of the list. Null when storage is healthy. */
    val storageError: String? = null,
    /** A server whose host key is new or changed, waiting for the user to trust it or not. */
    val hostKeyPrompt: HostKeyPrompt? = null,
)

/** The host key [seen] on [server], which is not the saved one: [expected] is null on the first connection. */
data class HostKeyPrompt(val server: ServerConfig, val seen: String, val expected: String?)

/** Tab kinds that can be added from the workspace tab strip. */
enum class TabType { Terminal, Sftp, Git }

@Suppress("TooManyFunctions")
class AppViewModel(
    private val sessionManager: AppSessionManagerAccess,
    val notificationState: NotificationState,
    private val repository: WorkspaceRepository,
    private val logEvent: (String) -> Unit = { Log.i("NotifRoute", it) },
    /** Whether the local terminal is on in the settings. */
    private val localTerminalEnabled: () -> Boolean = { true },
    /**
     * The main window's: it reopens the workspace the app was in and follows the servers' ends. A skiff session's own
     * window ([com.mrndtvndv.term.SessionActivity]) has neither.
     */
    private val main: Boolean = true,
) : ViewModel() {

    private val coordinator: ServerCoordinatorAccess get() = sessionManager.coordinator
    private val serverRepository: ServerRepositoryAccess get() = sessionManager.serverRepository
    private val connectionStores get() = sessionManager.connectionStores

    /** Focused-workspace context per server. Written by [refreshHerdrContext]'s collector, read by sheets once. */
    private val herdrContextStores = HashMap<String, MutableStateFlow<HerdrFileContext>>()

    /** One collector per server, tied to the control client it reads. A reconnect replaces both. */
    private val herdrContextCollectors = HashMap<String, Pair<HerdrControlClient, Job>>()

    /** Viewer flows per server and collection key, so a composable gets the same flow on each call. */
    private val herdrViewerFlows = HashMap<String, StateFlow<List<Tab.Viewer>>>()

    val workspaces: StateFlow<WorkspaceState> = repository.state
    val navigator = AppNavigator(repository.state)

    /**
     * The tab last asked to be shown (chosen in the list, from a notification, a new session) until the workspace takes
     * it: a skiff session's opens in its own window.
     */
    private val _shownTab = MutableStateFlow<String?>(null)
    val shownTab: StateFlow<String?> = _shownTab.asStateFlow()

    /** The workspace took [tabId], asked to be shown. */
    fun tabShown(tabId: String) {
        _shownTab.compareAndSet(tabId, null)
    }

    /** Bumped by each navigation, so a late connection or Herdr action never navigates over a newer one. */
    private var navigationIntent = 0L

    private val _serverListState = MutableStateFlow(ServerListUiState())
    val serverListState: StateFlow<ServerListUiState> = _serverListState.asStateFlow()

    init {
        reloadServers()
        _serverListState.update { it.copy(activeIds = coordinator.activeIds) }
        if (main) {
            observeSessionFinishes()
            restoreActiveWorkspace()
        }
    }

    /**
     * Sessions outlive this ViewModel (owned by the app-scoped
     * AppSessionManager), so when one finishes on its own we only need to
     * reflect that in the UI.
     */
    private fun observeSessionFinishes() {
        viewModelScope.launch {
            sessionManager.sessionFinished.collect { serverId ->
                if (coordinator.getServer(serverId) != null) return@collect
                _serverListState.update { it.copy(activeIds = it.activeIds - serverId) }
                closeServerWorkspaces(serverId)
            }
        }
    }

    /**
     * If the app was in a workspace when it was killed, reconnect to that
     * workspace's server and reopen that workspace.
     *
     * If the session is still alive in the app-scoped manager (dismissed
     * from recents), connect is a no-op re-attach: the live session is
     * returned immediately without a new SSH connection.
     */
    private fun restoreActiveWorkspace() {
        val workspace = repository.state.value.activeWorkspace ?: return
        val config = serverRepository.get(workspace.serverId) ?: return
        // With the local terminal off in the settings, the app opens on the server list, not on a local workspace.
        if (config.isLocal && !localTerminalEnabled()) {
            repository.deactivate()
            return
        }
        connectServer(workspace.serverId) { server ->
            // A Herdr server always opens through its session, so an older saved workspace is not reopened directly.
            if (server.config.herdrEnabled || isHerdrSessionWorkspace(workspace)) {
                openServer(server)
            } else {
                openWorkspace(workspace.id)
            }
        }
    }

    /** Called when the workspace route is popped back to the server list. */
    fun leaveWorkspace() {
        navigationIntent++
        syncTerminalCwds()
        repository.deactivate()
    }

    /** Copies each live terminal's current working directory onto its tab so new shells start there. */
    fun syncTerminalCwds() {
        repository.state.value.workspaces.forEach { workspace ->
            val server = coordinator.getServer(workspace.serverId) ?: return@forEach
            workspace.tabs.filterIsInstance<Tab.Terminal>().forEach { tab ->
                val entry = server.terminals.value[tab.id] ?: return@forEach
                val cwd = if (server.config.isLocal) entry.session.cwd else entry.session.reportedCwd
                if (cwd != null && cwd != tab.cwd) repository.setTerminalCwd(tab.id, cwd)
            }
        }
    }

    // ── Server management ─────────────────────────────────────────────

    private fun reloadServers() {
        // An unreadable stored list shows no servers and says why. It never shows a partial list as complete.
        val (servers, storageError) = when (val loaded = serverRepository.load()) {
            is SavedServersLoad.Loaded -> loaded.servers to null
            is SavedServersLoad.Unreadable -> emptyList<ServerConfig>() to loaded.message
        }
        _serverListState.update {
            it.copy(
                servers = servers,
                localConfig = servers.find { config -> config.id == LOCAL_TERMINAL_ID },
                storageError = storageError,
            )
        }
    }

    /** Reloads after a write. A refused or failed write is shown in the list and as a notification, never dropped. */
    private fun afterWrite(result: Result<Unit>) {
        reloadServers()
        result.exceptionOrNull()?.let { failure ->
            val message = failure.message ?: "Saved servers could not be written."
            _serverListState.update { it.copy(storageError = message) }
            notificationState.post("Saved servers", message)
        }
    }

    /** A server that cannot be opened. An unreadable stored list is the reason to show, not "unknown server". */
    private fun reportUnknownServer() {
        val reason = (serverRepository.load() as? SavedServersLoad.Unreadable)?.message
        if (reason != null) _serverListState.update { it.copy(storageError = reason) }
        notificationState.post("Couldn't open server", reason ?: "This server is no longer saved.")
    }

    fun saveServer(config: ServerConfig) {
        afterWrite(serverRepository.add(config))
    }

    fun updateServer(config: ServerConfig) {
        // The focus helper opt-in belongs to Install and Remove. A form save keeps the stored value, so a save never
        // reverts an install or removal that happened while the form was open.
        val existing = serverRepository.get(config.id)
        val stored = existing?.herdrFocusBridgeEnabled ?: config.herdrFocusBridgeEnabled
        // The trusted host key belongs to that host and port: another address must be trusted again.
        val hostKey = existing?.takeIf { it.host == config.host && it.port == config.port }?.hostKeySha256
        afterWrite(serverRepository.update(config.copy(herdrFocusBridgeEnabled = stored, hostKeySha256 = hostKey)))
    }

    fun deleteServer(id: String) {
        sessionManager.disconnect(id)
        _serverListState.update { it.copy(activeIds = it.activeIds - id) }
        closeServerWorkspaces(id)
        repository.deleteServer(id)
        afterWrite(serverRepository.remove(id))
    }

    private val focusBridgeStatuses = HashMap<String, MutableStateFlow<FocusBridgeUiState>>()

    /** Install and Remove progress for one server. It survives leaving and reopening that server's settings. */
    fun focusBridgeStatus(serverId: String): StateFlow<FocusBridgeUiState> =
        focusBridgeStatusFlow(serverId).asStateFlow()

    private fun focusBridgeStatusFlow(serverId: String): MutableStateFlow<FocusBridgeUiState> =
        focusBridgeStatuses.getOrPut(serverId) { MutableStateFlow(FocusBridgeUiState.Idle) }

    /**
     * Saves the focus-helper opt-in. A failed save returns the error, which callers report as a failure, and the
     * storage error is shown too. Callers change the runtime flag only after this succeeds, so runtime and saved
     * settings agree.
     */
    private fun saveFocusBridgeFlag(serverId: String, enabled: Boolean): Result<Unit> {
        val stored = serverRepository.get(serverId)
            ?: return Result.failure(IllegalStateException("This server is no longer saved."))
        val written = serverRepository.update(stored.copy(herdrFocusBridgeEnabled = enabled))
        if (written.isFailure) {
            afterWrite(written)
            return written
        }
        // Writes are applied in the background, so read the value back before reporting success. A success does not
        // reload the list, which would reset an open form.
        return if (serverRepository.get(serverId)?.herdrFocusBridgeEnabled == enabled) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("The setting could not be read back after saving."))
        }
    }

    /**
     * Installs the focus helper on a connected server. Opt-in is saved only after the helper answers its handshake.
     * Runs only from the explicit Install action, never from a focus.
     */
    fun installFocusBridge(serverId: String) {
        val status = focusBridgeStatusFlow(serverId)
        if (status.value is FocusBridgeUiState.Working) return
        val server = coordinator.getServer(serverId)
        val focusBridge = server?.focusBridge
        if (server == null || focusBridge == null) {
            status.value = FocusBridgeUiState.Failed("Connect to this server to install the focus helper.")
            return
        }
        status.value = FocusBridgeUiState.Working("Starting")
        viewModelScope.launch {
            focusBridge.installer.install { stage -> status.value = FocusBridgeUiState.Working(stage) }
                .onSuccess {
                    // Enabled at runtime only once it is saved, so a failed save leaves both off.
                    saveFocusBridgeFlag(serverId, enabled = true)
                        .onSuccess {
                            focusBridge.markEnabled(true)
                            status.value = FocusBridgeUiState.Done("Focus helper installed.")
                            viewModelScope.launch { focusBridge.warmUp() }
                        }
                        .onFailure { failure ->
                            status.value = FocusBridgeUiState.Failed(
                                "The helper is installed, but its setting was not saved, so focus still uses " +
                                    "the herdr socket. ${failure.message.orEmpty()}".trim(),
                            )
                        }
                }
                .onFailure { failure ->
                    status.value = FocusBridgeUiState.Failed(failure.message ?: "Install failed.")
                }
        }
    }

    /**
     * Removes the focus helper from a connected server. The app's own channel closes first, then the helper's processes
     * stop and its files are deleted. Opt-in is cleared only after all of that succeeds. Runs only from the explicit
     * Remove action.
     */
    fun removeFocusBridge(serverId: String) {
        val status = focusBridgeStatusFlow(serverId)
        if (status.value is FocusBridgeUiState.Working) return
        val server = coordinator.getServer(serverId)
        val session = server?.sshSession
        if (server == null || session == null) {
            status.value = FocusBridgeUiState.Failed("Connect to this server to remove the focus helper.")
            return
        }
        status.value = FocusBridgeUiState.Working("Closing channel")
        viewModelScope.launch {
            server.focusBridge?.closeChannel()
            FocusBridgeMaintenance.remove(session, server.homeDir) { stage ->
                status.value = FocusBridgeUiState.Working(stage)
            }
                .onSuccess {
                    // Disabled at runtime only once the saved setting is off. A failed save keeps both on, which
                    // matches.
                    saveFocusBridgeFlag(serverId, enabled = false)
                        .onSuccess {
                            server.focusBridge?.markEnabled(false)
                            status.value = FocusBridgeUiState.Done("Focus helper removed.")
                        }
                        .onFailure { failure ->
                            status.value = FocusBridgeUiState.Failed(
                                "The helper was removed, but its setting was not saved. " +
                                    "${failure.message.orEmpty()}".trim(),
                            )
                        }
                }
                .onFailure { failure ->
                    status.value = FocusBridgeUiState.Failed(failure.message ?: "Removal failed.")
                }
        }
    }

    fun getServer(serverId: String): Server? = coordinator.getServer(serverId)

    fun connectionStore(serverId: String, tabId: String? = null): ViewModelStoreOwner =
        connectionStores.owner(serverId, tabId)

    /**
     * Opens a tapped notification. Pane-aware endpoint events focus their stable terminal identity; plain OSC
     * notifications still open only the Herdr session because their origin is unknown.
     */
    fun openNotification(destination: NotificationDestination) {
        val serverId = destination.serverId
        logEvent("route start destination=$destination")
        val open: (Server) -> Unit = { server ->
            val socket = herdrControlSocketPath(server.config.herdrSocketPath, server.homeDir)
            val route = notificationRoute(destination, server.config, socket, repository.state.value)
            logEvent("route resolved server=$serverId route=$route")
            when (route) {
                is NotificationRoute.WorkspaceTab -> openWorkspace(route.workspaceId, route.tabId)
                NotificationRoute.HerdrSession -> {
                    sessionManager.herdrActions(serverId)?.supersede()
                    ensureHerdrSession(serverId)?.let { openWorkspace(it, herdrFullUiTab(serverId)?.id) }
                }
                is NotificationRoute.HerdrPane -> {
                    ensureHerdrSession(serverId)?.let { workspaceId ->
                        openWorkspace(workspaceId, herdrFullUiTab(serverId)?.id)
                        val stillExists = server.herdr?.state?.value?.snapshot?.panes
                            ?.any { it.terminalId == route.terminalId } == true
                        if (stillExists) focusHerdrTerminal(serverId, route.terminalId)
                    }
                }
                NotificationRoute.Server -> openServer(server)
            }
        }
        val server = coordinator.getServer(serverId)
        logEvent("server lookup connected=${server != null} server=$serverId")
        if (server != null) open(server) else connectServer(serverId, open)
    }

    /**
     * Update configuration for the local terminal (startup command and upload settings).
     * Creates the config first if it doesn't exist yet.
     */
    fun updateLocalConfig(
        command: String,
        imagePasteEnabled: Boolean = false,
        imagePasteDirectory: String? = null,
        imagePasteAutoCleanup: Boolean = true,
        maxFiles: Int = 20,
    ) {
        val trimmed = command.trim()
        val existing = serverRepository.get(LOCAL_TERMINAL_ID)
        val updated = (existing ?: ServerConfig(
            id = LOCAL_TERMINAL_ID,
            label = "Local Terminal",
            isLocal = true,
        )).copy(
            startupCommand = trimmed.ifEmpty { null },
            imagePasteEnabled = imagePasteEnabled,
            imagePasteDirectory = imagePasteDirectory?.trim()?.ifEmpty { null },
            imagePasteAutoCleanup = imagePasteAutoCleanup,
            imagePasteMaxFiles = maxFiles.coerceAtLeast(1),
        )
        afterWrite(if (existing != null) serverRepository.update(updated) else serverRepository.add(updated))
    }

    /**
     * Update the startup command for the local terminal.
     * Creates the config first if it doesn't exist yet.
     */
    fun setLocalStartupCommand(command: String) {
        val existing = serverRepository.get(LOCAL_TERMINAL_ID)
        updateLocalConfig(
            command = command,
            imagePasteEnabled = existing?.imagePasteEnabled ?: false,
            imagePasteDirectory = existing?.imagePasteDirectory,
            imagePasteAutoCleanup = existing?.imagePasteAutoCleanup ?: true,
            maxFiles = existing?.safeImagePasteMaxFiles ?: ServerConfig.DEFAULT_IMAGE_PASTE_MAX_FILES,
        )
    }

    // ── Connection ────────────────────────────────────────────────────

    fun connect(serverId: String) {
        connectServer(serverId, ::openServer)
    }

    /** Connects to [serverId] when it is not, opening nothing: a session's window brought back after the app ended. */
    fun connectInPlace(serverId: String) {
        if (getServer(serverId) == null) connectServer(serverId) {}
    }

    private fun connectServer(serverId: String, onConnected: (Server) -> Unit) {
        if (serverRepository.get(serverId) == null) {
            reportUnknownServer()
            return
        }
        _serverListState.update { it.copy(connectingId = serverId, error = null) }
        val navigation = ++navigationIntent

        viewModelScope.launch {
            val result = sessionManager.connect(serverId)
            result.fold(
                onSuccess = { server ->
                    _serverListState.update {
                        it.copy(connectingId = null, activeIds = it.activeIds + serverId)
                    }
                    // A navigation started while connecting is newer, so this one no longer opens anything.
                    if (navigationIntent == navigation) onConnected(server)
                },
                onFailure = { error ->
                    val server = serverRepository.get(serverId)
                    if (error is HostKeyException && server != null) {
                        _serverListState.update {
                            it.copy(connectingId = null, hostKeyPrompt = HostKeyPrompt(server, error.seen, error.expected))
                        }
                    } else {
                        _serverListState.update { it.copy(connectingId = null, error = error.message) }
                        notificationState.post("Couldn't connect", error.message)
                    }
                    // Don't reopen a dead connection's workspace on every launch.
                    if (repository.state.value.activeWorkspace?.serverId == serverId) repository.deactivate()
                },
            )
        }
    }

    /**
     * Start a local terminal shell.
     * Uses a singleton config with a well-known ID so tapping "Local Terminal"
     * always reuses the same entry (no duplicates in saved servers).
     */
    fun startLocalTerminal() {
        var config = serverRepository.get(LOCAL_TERMINAL_ID)
        if (config == null) {
            config = ServerConfig(
                id = LOCAL_TERMINAL_ID,
                label = "Local Terminal",
                isLocal = true,
            )
            saveServer(config)
        }
        connect(config.id)
    }

    /** Saves the host key of [HostKeyPrompt] as this server's and connects again. */
    fun trustHostKey() {
        val prompt = _serverListState.value.hostKeyPrompt ?: return
        _serverListState.update { it.copy(hostKeyPrompt = null) }
        val server = serverRepository.get(prompt.server.id) ?: return reportUnknownServer()
        afterWrite(serverRepository.update(server.copy(hostKeySha256 = prompt.seen)))
        connect(server.id)
    }

    fun dismissHostKeyPrompt() {
        _serverListState.update { it.copy(hostKeyPrompt = null) }
    }

    fun disconnect(id: String) {
        _serverListState.update { it.copy(disconnectingId = id) }
        sessionManager.disconnect(id)
        _serverListState.update { it.copy(disconnectingId = null, activeIds = it.activeIds - id) }
        closeServerWorkspaces(id)
    }

    // ── Workspace ─────────────────────────────────────────────────────

    /**
     * Opens the server's workspace. A Herdr-enabled server opens its session workspace, created when missing. Any other
     * server opens its most recent workspace, creating one rooted at the server's home if none exists.
     */
    private fun openServer(server: Server) {
        val serverId = server.config.id
        if (server.config.herdrEnabled) {
            ensureHerdrSession(serverId)?.let { openWorkspace(it) }
            return
        }
        // A session workspace is Herdr's. Plain mode picks another workspace and never opens the full-UI tab.
        val workspace = repository.state.value.workspacesFor(serverId).firstOrNull { !isHerdrSessionWorkspace(it) }
            ?: repository.createWorkspace(serverId, server.config.label, server.homeDir)
        openWorkspace(workspace.id)
    }

    private fun openWorkspace(workspaceId: String, tabId: String? = null) {
        if (repository.state.value.workspaces.none { it.id == workspaceId }) return
        navigationIntent++
        if (tabId != null) repository.activateTab(tabId) else repository.activateWorkspace(workspaceId)
        _shownTab.value = tabId
        navigator.openWorkspace(workspaceId)
    }

    /** Drops the open route and per-tab state of every workspace of [serverId]. */
    private fun closeServerWorkspaces(serverId: String) {
        repository.state.value.workspacesFor(serverId).forEach { navigator.closeWorkspace(it.id) }
        if (repository.state.value.activeWorkspace?.serverId == serverId) repository.deactivate()
    }

    fun createWorkspace(serverId: String, name: String, root: String) {
        if (herdrEnabled(serverId)) return
        val workspace = repository.createWorkspace(serverId, name, root)
        openWorkspace(workspace.id)
    }

    fun switchWorkspace(workspaceId: String) {
        val target = workspaceOf(workspaceId) ?: return
        // A Herdr-enabled server shows only its session workspace.
        if (herdrEnabled(target.serverId) && !isHerdrSessionWorkspace(target)) return
        openWorkspace(workspaceId)
    }

    fun renameWorkspace(workspaceId: String, name: String) {
        repository.renameWorkspace(workspaceId, name)
    }

    fun deleteWorkspace(workspaceId: String) {
        val workspace = repository.state.value.workspaces.firstOrNull { it.id == workspaceId } ?: return
        // The session workspace belongs to the server's Herdr session. Only the server ends that session.
        if (isHerdrSessionWorkspace(workspace)) return
        val wasOpen = navigator.currentWorkspaceId == workspaceId
        workspace.tabs.forEach { tab ->
            if (tab is Tab.Terminal) sessionManager.closeTerminal(workspace.serverId, tab)
            connectionStores.clearTab(workspace.serverId, tab.id)
        }
        navigator.closeWorkspace(workspaceId)
        repository.deleteWorkspace(workspaceId)
        if (wasOpen) {
            repository.state.value.workspacesFor(workspace.serverId).firstOrNull()?.let { openWorkspace(it.id) }
        }
    }

    fun addTab(workspaceId: String, type: TabType) {
        val workspace = workspaceOf(workspaceId) ?: return
        // Herdr owns the terminals of a Herdr-enabled server. The app creates none, locally or remotely.
        if (type == TabType.Terminal && herdrEnabled(workspace.serverId)) return
        val root = workspace.root
        val tab = when (type) {
            TabType.Terminal -> Tab.Terminal(newId(), cwd = root)
            TabType.Sftp -> Tab.Sftp(newId(), dir = root)
            TabType.Git -> Tab.Git(newId(), repoDir = root)
        }
        navigationIntent++
        repository.openTab(workspaceId, tab)
    }

    /** Shows the tab of skiff session [name], opening one when this workspace has none. */
    private fun openSkiffSession(workspaceId: String, name: String) {
        val workspace = workspaceOf(workspaceId) ?: return
        val open = workspace.tabs.firstOrNull { it is Tab.Terminal && it.skiffSession == name }
        if (open != null) {
            activateTab(open.id)
            return
        }
        navigationIntent++
        val tab = Tab.Terminal(newId(), name = name, cwd = workspace.root, skiffSession = name)
        repository.openTab(workspaceId, tab)
        _shownTab.value = tab.id
    }

    /**
     * Creates a skiff session called [title] in [space] (none if null) and opens it; the session starts with its tab. Its zmx name comes from
     * the title and only identifies it.
     */
    fun newSkiffSession(workspaceId: String, title: String, space: String?) {
        val workspace = workspaceOf(workspaceId) ?: return
        val skiff = getServer(workspace.serverId)?.skiff ?: return
        val taken = skiff.state.value.sessions.mapTo(mutableSetOf()) { it.name }
        val name = skiffSessionId(title, taken)
        skiff.requested += name
        viewModelScope.launch {
            skiff.forget(name)
            if (title != name) skiff.rename(name, title)
            if (space != null) skiff.move(name, space)
            openSkiffSession(workspaceId, name)
        }
    }

    /**
     * Gives every skiff session on the server a tab in [workspaceId] and connects it, and drops the tabs of sessions
     * that ended.
     */
    fun syncSkiffTabs(workspaceId: String, sessions: List<String>) {
        val workspace = workspaceOf(workspaceId) ?: return
        val requested = getServer(workspace.serverId)?.skiff?.requested ?: mutableSetOf()
        requested.removeAll(sessions.toSet())
        val tabs = workspace.tabs.filterIsInstance<Tab.Terminal>().filter { it.skiffSession != null }
        val open = tabs.mapNotNullTo(mutableSetOf()) { it.skiffSession }
        sessions.filterNot { it in open }.forEach { name ->
            repository.openTab(
                workspaceId,
                Tab.Terminal(newId(), name = name, cwd = workspace.root, skiffSession = name),
                activate = false,
            )
        }
        tabs.filter { it.skiffSession !in sessions && it.skiffSession !in requested }
            .forEach { removeTab(workspace, it) }
        // every session connected at once, not when first shown; opens already under way are shared
        val server = getServer(workspace.serverId) ?: return
        val unconnected = workspaceOf(workspaceId)?.tabs.orEmpty().filterIsInstance<Tab.Terminal>().filter {
            it.skiffSession in sessions && server.terminals.value[it.id]?.running != true
        }
        viewModelScope.launch {
            unconnected.forEach { tab ->
                sessionManager.openTerminal(workspace.serverId, tab).onSuccess { sizeLikeShown(server, it) }
            }
        }
    }

    /**
     * Starts the terminal of a session nobody has shown yet at the size of one on screen. Until it has a size it
     * keeps no screen and answers none of its program's queries, and the server's terminal stays at 80x24.
     */
    private suspend fun sizeLikeShown(server: Server, session: TerminalSession) {
        if (session.hasActiveTerminalBackend()) return
        var shown: TerminalSession? = null
        withTimeoutOrNull(SHOWN_TERMINAL_WAIT_MILLIS) {
            while (shown == null) {
                shown = server.terminals.value.values.map { it.session }
                    .firstOrNull { it !== session && it.hasActiveTerminalBackend() && it.columns > 0 }
                if (shown == null) delay(100)
            }
        }
        val size = shown ?: return
        if (session.hasActiveTerminalBackend()) return
        // the first call starts the terminal, the second tells the server its size
        repeat(2) { session.updateSize(size.columns, size.rows, size.cellWidthPixels, size.cellHeightPixels) }
    }

    /** Names skiff session [name] (and the Claude conversation in it) and puts it in [space], where they changed. */
    fun updateSkiffSession(serverId: String, name: String, title: String, space: String?) {
        val skiff = getServer(serverId)?.skiff ?: return
        val session = skiff.state.value.sessions.firstOrNull { it.name == name } ?: return
        viewModelScope.launch {
            if (title != session.shownName) skiff.rename(name, title.takeIf { it != name })
            if (space != session.space) skiff.move(name, space)
        }
    }

    /** Puts skiff session [name] in [space]; null leaves it without one. */
    fun moveSkiffSession(serverId: String, name: String, space: String?) {
        val skiff = getServer(serverId)?.skiff ?: return
        viewModelScope.launch { skiff.move(name, space) }
    }

    fun setSkiffSpaceCollapsed(serverId: String, space: String, collapsed: Boolean) {
        val skiff = getServer(serverId)?.skiff ?: return
        viewModelScope.launch { skiff.setCollapsed(space, collapsed) }
    }

    /** Puts the skiff spaces in [order]. */
    fun arrangeSkiffSpaces(serverId: String, order: List<String>) {
        val skiff = getServer(serverId)?.skiff ?: return
        viewModelScope.launch { skiff.arrangeSpaces(order) }
    }

    /** Ends the session on the server; its tab goes with it when the list no longer has it. */
    fun endSkiffSession(serverId: String, name: String) {
        val skiff = getServer(serverId)?.skiff ?: return
        viewModelScope.launch { skiff.kill(name) }
    }

    fun openTerminalHere(dir: String) {
        val workspaceId = navigator.currentWorkspaceId ?: return
        val workspace = workspaceOf(workspaceId) ?: return
        if (herdrEnabled(workspace.serverId)) return
        navigationIntent++
        repository.openTab(workspaceId, Tab.Terminal(newId(), cwd = dir))
    }

    /** Opens an ordinary preview in the current workspace. Herdr sessions take [openHerdrViewer] only. */
    fun openViewer(path: String) {
        val workspaceId = navigator.currentWorkspaceId ?: return
        val workspace = workspaceOf(workspaceId) ?: return
        if (isHerdrSessionWorkspace(workspace)) return
        navigationIntent++
        repository.openTab(workspaceId, Tab.Viewer(newId(), path))
    }

    fun closeTab(tabId: String) {
        val workspace = repository.state.value.workspaceOf(tabId) ?: return
        val tab = workspace.tabs.firstOrNull { it.id == tabId } ?: return
        // The Herdr session terminal stays open: it is the server's session, not a local tab to close.
        if (isHerdrFullUiTab(tab)) return
        // A skiff session's tab stands for the session, which lives on: closing only disconnects it.
        if (tab is Tab.Terminal && tab.skiffSession != null) {
            sessionManager.closeTerminal(workspace.serverId, tab)
            return
        }
        removeTab(workspace, tab)
    }

    private fun removeTab(workspace: Workspace, tab: Tab) {
        val tabId = tab.id
        navigationIntent++
        if (tab is Tab.Terminal) sessionManager.closeTerminal(workspace.serverId, tab)
        navigator.workspace(workspace.id)?.dropTab(tabId)
        connectionStores.clearTab(workspace.serverId, tabId)
        repository.closeTab(tabId)
    }

    fun moveTab(tabId: String, toIndex: Int) {
        repository.moveTab(tabId, toIndex)
    }

    fun activateTab(tabId: String) {
        navigationIntent++
        repository.activateTab(tabId)
        _shownTab.value = tabId
    }

    /** Selects a tab of [workspaceId]. Selection is local only and never focuses anything on a Herdr server. */
    fun selectTab(workspaceId: String, tabId: String) {
        if (workspaceOf(workspaceId)?.tabs?.any { it.id == tabId } != true) return
        activateTab(tabId)
    }

    fun renameTerminal(tabId: String, name: String?) {
        repository.renameTerminal(tabId, name?.trim()?.ifEmpty { null })
    }

    suspend fun openTerminal(serverId: String, tab: Tab.Terminal): Result<TerminalSession> =
        sessionManager.openTerminal(serverId, tab)

    fun restartTerminal(serverId: String, tab: Tab.Terminal) {
        syncTerminalCwds()
        sessionManager.closeTerminal(serverId, tab)
    }

    // ── Herdr session ─────────────────────────────────────────────────

    /** True for a Herdr-enabled server, which runs Herdr only: one full-UI session, no app workspaces or terminals. */
    private fun herdrEnabled(serverId: String): Boolean = serverRepository.get(serverId)?.herdrEnabled == true

    private fun herdrSessionWorkspace(serverId: String): Workspace? =
        repository.state.value.workspacesFor(serverId).firstOrNull(::isHerdrSessionWorkspace)

    /**
     * The session workspace id of a Herdr-enabled server, created when missing. Null when the server is not
     * Herdr-enabled or not connected. Does not navigate: the caller shows the workspace on its route.
     */
    fun ensureHerdrSession(serverId: String): String? {
        if (!herdrEnabled(serverId)) return null
        return herdrSessionWorkspace(serverId)?.id ?: coordinator.getServer(serverId)?.let { server ->
            repository.createHerdrSessionWorkspace(serverId, server.config.label, server.homeDir).id
        }
    }

    /** Id of the server's session workspace, or null when it has none yet. Lookup only. */
    fun herdrSessionWorkspaceId(serverId: String): String? = herdrSessionWorkspace(serverId)?.id

    fun setHerdrAgentWorkspaceCollapsed(serverId: String, workspaceId: String, collapsed: Boolean) {
        repository.setHerdrAgentWorkspaceCollapsed(serverId, workspaceId, collapsed)
    }

    /** The server-unique terminal that runs Herdr's full UI. Its tab id is stable, so open and restart reuse it. */
    fun herdrFullUiTab(serverId: String): Tab.Terminal? =
        herdrSessionWorkspace(serverId)?.tabs?.filterIsInstance<Tab.Terminal>()?.firstOrNull(::isHerdrFullUiTab)

    /**
     * Focused remote workspace of the server's Herdr session. Sheets read a Ready value once, when they open.
     * Only global snapshot focus is used, not this client's presented pane, so the UI must label it as limited.
     */
    fun herdrContext(serverId: String): StateFlow<HerdrFileContext> = herdrContextStore(serverId).asStateFlow()

    /**
     * Asks the control client to refresh and keeps [herdrContext] updated from its state. Starts one collector per
     * control client. The refresh is an invalidate into the client's existing coalesced loop.
     */
    fun refreshHerdrContext(serverId: String) {
        val store = herdrContextStore(serverId)
        val server = coordinator.getServer(serverId)
        val herdr = server?.herdr
        if (server == null || herdr == null) {
            store.value = HerdrFileContext.Unavailable("Herdr is not connected")
            return
        }
        herdr.refresh()
        val running = herdrContextCollectors[serverId]
        if (running != null && running.first === herdr && running.second.isActive) return
        running?.second?.cancel()
        val socket = herdrControlSocketPath(server.config.herdrSocketPath, server.homeDir)
        val job = viewModelScope.launch {
            herdr.state.collect { state -> store.value = herdrFileContext(serverId, socket, state) }
        }
        herdrContextCollectors[serverId] = herdr to job
    }

    /**
     * The focused remote workspace from a snapshot fetched after this call and after every Herdr action submitted
     * before it, so a sheet opens where a just-requested focus landed. Null when a newer focus intent arrives
     * meanwhile: the caller then opens nothing.
     */
    suspend fun captureHerdrContext(serverId: String): HerdrFileContext? {
        val navigation = navigationIntent
        val server = coordinator.getServer(serverId)
        val actions = sessionManager.herdrActions(serverId)
        if (server == null || actions == null) return HerdrFileContext.Unavailable("Herdr is not connected")
        val socket = herdrControlSocketPath(server.config.herdrSocketPath, server.homeDir)
        val fresh = actions.awaitSettledSnapshot() ?: return null
        return if (navigationIntent != navigation) {
            null
        } else {
            when (fresh) {
                is HerdrFreshSnapshot.Ready -> herdrFileContext(serverId, socket, fresh.state)
                is HerdrFreshSnapshot.Unavailable -> HerdrFileContext.Unavailable(fresh.error.message)
            }
        }
    }

    private fun herdrContextStore(serverId: String): MutableStateFlow<HerdrFileContext> =
        herdrContextStores.getOrPut(serverId) {
            MutableStateFlow(HerdrFileContext.Unavailable("Herdr context has not loaded yet"))
        }

    /** Viewer tabs of one captured remote workspace collection. Other collections of the server never appear. */
    fun herdrViewers(serverId: String, scopeKey: String): StateFlow<List<Tab.Viewer>> =
        herdrViewerFlows.getOrPut("$serverId|$scopeKey") {
            val scope = herdrFileScopeFromKey(scopeKey)?.takeIf { it.serverId == serverId }
            repository.state
                .map { state -> herdrViewerTabs(state, serverId, scope) }
                .stateIn(
                    viewModelScope,
                    SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
                    herdrViewerTabs(repository.state.value, serverId, scope),
                )
        }

    /**
     * Opens a file preview in the captured collection [scopeKey] and returns its new tab id. Every call makes a new
     * tab. Returns null when refused: the key does not belong to [serverId], or the server has no Herdr session.
     * A download that finishes later still lands in the collection it was captured from.
     */
    fun openHerdrViewer(serverId: String, scopeKey: String, path: String): String? {
        val scope = herdrFileScopeFromKey(scopeKey)
            ?.takeIf { it.serverId == serverId && herdrEnabled(serverId) } ?: return null
        val session = herdrSessionWorkspace(serverId) ?: return null
        val tab = Tab.Viewer(newId(), path, scope = scope)
        repository.openTab(session.id, tab, activate = false)
        return tab.id
    }

    /** Closes a scoped viewer tab. Ordinary tabs are ignored. */
    fun closeHerdrViewer(tabId: String) {
        val tab = repository.state.value.tab(tabId) as? Tab.Viewer ?: return
        if (tab.scope == null) return
        closeTab(tabId)
    }

    /** Focuses the pane running [terminalId]. Pane IDs are resolved when the action runs, not when tapped. */
    fun focusHerdrTerminal(serverId: String, terminalId: String) =
        submitHerdrAction(serverId, "Couldn't focus pane") { it.focusTerminal(terminalId) }

    /** Focuses the tab that holds [anchorTerminalId]. Tab IDs are positional, so a pane of the tab anchors it. */
    fun focusHerdrTabOf(serverId: String, anchorTerminalId: String) =
        submitHerdrAction(serverId, "Couldn't focus tab") { it.focusTabOf(anchorTerminalId) }

    /** Closes the pane running [terminalId]. True once it is gone, including when it had already closed. */
    suspend fun closeHerdrPane(serverId: String, terminalId: String): Boolean {
        val ticket = submitHerdrAction(serverId, "Couldn't close pane", showSession = false) {
            it.closePane(terminalId)
        }
        val result = ticket?.result?.await() ?: return false
        return result == HerdrActionResult.Done ||
            (result as? HerdrActionResult.Failed)?.reason == HerdrActionFailure.TargetGone
    }

    fun createHerdrTab(serverId: String, workspaceId: String) =
        submitHerdrAction(serverId, "Couldn't create tab") { it.createTab(workspaceId) }

    fun createHerdrWorkspace(serverId: String, sourceWorkspaceId: String) =
        submitHerdrAction(serverId, "Couldn't create workspace") { it.createWorkspace(sourceWorkspaceId) }

    fun splitHerdrPane(serverId: String, terminalId: String, direction: String) =
        submitHerdrAction(serverId, "Couldn't split pane") { it.splitPane(terminalId, direction) }

    /**
     * Local selection follows the user's tap immediately, before an activity can be replaced. The remote action
     * belongs to [HerdrActions], and its eventual completion never changes local selection over a newer intent.
     */
    private fun submitHerdrAction(
        serverId: String,
        title: String,
        showSession: Boolean = true,
        submit: (HerdrActions) -> HerdrActions.Ticket,
    ): HerdrActions.Ticket? {
        val actions = sessionManager.herdrActions(serverId)
        if (actions == null) {
            notificationState.post(title, "Herdr is not connected")
            return null
        }
        val ticket = submit(actions)
        logEvent("$title submitted server=$serverId intent=${ticket.intent}")
        if (showSession) showHerdrSessionTerminal(serverId)
        viewModelScope.launch {
            val result = ticket.result.await()
            logEvent("$title result server=$serverId intent=${ticket.intent} result=$result")
        }
        return ticket
    }

    /** Activates the full-UI terminal, only while this server's Herdr session is the shown workspace. */
    private fun showHerdrSessionTerminal(serverId: String) {
        val sessionId = herdrSessionWorkspaceId(serverId) ?: return
        if (navigator.backStack.lastOrNull() != AppRoute.HerdrSession(serverId)) return
        if (navigator.currentWorkspaceId != sessionId) return
        herdrFullUiTab(serverId)?.let { activateTab(it.id) }
    }

    /**
     * Restarts the control client after a failure and waits for its first outcome, bounded. Only the user's explicit
     * Retry calls this. Throws on a missing client, a closed client or a timeout; external cancellation propagates.
     */
    suspend fun restartHerdr(serverId: String) {
        val herdr = checkNotNull(coordinator.getServer(serverId)?.herdr) { "Herdr is not available" }
        checkNotNull(withTimeoutOrNull(HERDR_RESTART_TIMEOUT_MS) { herdr.start() }) {
            "Timed out restarting Herdr control"
        }
    }

    private fun herdrViewerTabs(state: WorkspaceState, serverId: String, scope: HerdrFileScope?): List<Tab.Viewer> {
        if (scope == null) return emptyList()
        val session = state.workspacesFor(serverId).firstOrNull(::isHerdrSessionWorkspace) ?: return emptyList()
        return viewerTabsFor(session.tabs, scope)
    }

    private fun workspaceOf(workspaceId: String): Workspace? =
        repository.state.value.workspaces.firstOrNull { it.id == workspaceId }

    private companion object {
        const val LOCAL_TERMINAL_ID = "local_terminal"
        const val STOP_TIMEOUT_MS = 5_000L
        const val HERDR_RESTART_TIMEOUT_MS = 10_000L
        const val SHOWN_TERMINAL_WAIT_MILLIS = 10_000L
    }
}
