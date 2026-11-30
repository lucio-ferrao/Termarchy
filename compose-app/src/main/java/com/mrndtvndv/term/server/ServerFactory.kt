package com.mrndtvndv.term.server

import android.content.Context
import android.os.Build
import com.mrndtvndv.term.data.ssh.native.NativeSshSession
import com.mrndtvndv.term.data.ssh.native.NativeSshShellChannel
import com.mrndtvndv.term.domain.ServerConfig
import com.mrndtvndv.term.data.ssh.DeviceSshKey
import com.mrndtvndv.term.herdr.FocusBridgeArtifact
import com.mrndtvndv.term.herdr.FocusBridgeClient
import com.mrndtvndv.term.herdr.FocusBridgeInstaller
import com.mrndtvndv.term.herdr.FocusBridgePaths
import com.mrndtvndv.term.herdr.HerdrControlClient
import com.mrndtvndv.term.skiff.SkiffClient
import com.mrndtvndv.term.skiff.SkiffPhase
import com.mrndtvndv.term.skiff.SkiffShortcutPublisher
import com.mrndtvndv.term.herdr.HerdrShortcutPublisher
import com.mrndtvndv.term.workspace.Tab
import com.mrndtvndv.term.workspace.herdrAttachCommand
import com.mrndtvndv.term.workspace.herdrControlSocketPath
import com.mrndtvndv.term.workspace.herdrFullUiCommand
import com.mrndtvndv.term.workspace.isHerdrFullUiTab
import com.mrndtvndv.term.workspace.plainShellCommand
import com.mrndtvndv.term.workspace.skiffOpenCommand
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Orchestrates the creation of a Server from a ServerConfig and the terminals it opens.
 * Accepts [context] for resolving local shell paths and building environment.
 */
class ServerFactory(
    private val context: Context,
    private val onSessionClientCreated: () -> TermuxTerminalSessionClientBase,
    private val onServiceBind: (TerminalSession, serverId: String) -> Unit,
    /** True with only one remote server saved: shell titles then drop their "user@host:" (see paneTitle). */
    private val singleServer: () -> Boolean,
) {
    /**
     * Connect to the server and return a Server with no terminals yet.
     * Throws on failure.
     */
    suspend fun create(config: ServerConfig): Server {
        if (config.isLocal) {
            return Server(config = config, homeDir = context.filesDir.absolutePath)
        }

        // 1. Open TCP socket and init native SSH, authenticating with the phone's key and a fingerprint
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) { "SSH needs Android 9 or later" }
        val key = DeviceSshKey(context)
        check(key.exists) { "This phone has no SSH key yet: make one in the server settings" }
        val session = NativeSshSession()

        withContext(Dispatchers.IO) {
            session.connect(config.toSshConfig())
            try {
                session.authenticate(key.publicKeyBlob(), key::sign, config.hostKeySha256)
            } catch (e: java.io.IOException) {
                throw key.signFailure?.let { java.io.IOException(it, e) } ?: e
            }
        }

        // 2. Open SFTP client
        val sftpClient = withContext(Dispatchers.IO) {
            session.openSftpClient()
        }

        val homeDir = runCatching { session.execCommand("printf %s \"\$HOME\"").trim() }
            .getOrNull()
            ?.takeIf { it.startsWith("/") }
            ?: "/"

        // Herdr control runs in its own scope. A failed or unsupported control connection is reported through
        // its state and never blocks the SSH connection or plain tabs.
        val herdrScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val herdr = if (config.herdrEnabled) {
            HerdrControlClient(session, herdrControlSocketPath(config.herdrSocketPath, homeDir), herdrScope)
        } else {
            null
        }
        // The focus helper client exists whenever Herdr is on, but it stays idle until the helper is installed and
        // enabled. Install and Remove are explicit actions, so connecting never installs anything. The installer reuses
        // this connection's SFTP client, because opening another SFTP client would close the one the file tabs use.
        // Unusable paths leave the client out, so a bad home directory never blocks the connection.
        val focusBridge = if (config.herdrEnabled) {
            runCatching { FocusBridgePaths(homeDir, herdrControlSocketPath(config.herdrSocketPath, homeDir)) }
                .getOrNull()
                ?.let { paths ->
                    val installer = FocusBridgeInstaller(
                        session = session,
                        sftp = sftpClient,
                        paths = paths,
                        openAsset = { context.assets.open(FocusBridgeArtifact.ASSET_PATH) },
                        cacheDir = context.cacheDir,
                    )
                    FocusBridgeClient(session, installer, enabled = config.herdrFocusBridgeEnabled)
                }
        } else {
            null
        }
        val skiff = if (config.skiffEnabled) SkiffClient(session) else null
        val server = Server(
            config = config,
            sshSession = session,
            sftpClient = sftpClient,
            homeDir = homeDir,
            herdr = herdr,
            focusBridge = focusBridge,
            skiff = skiff,
        )
        server.onDisconnect { herdrScope.cancel() }
        if (herdr != null) herdrScope.launch { runCatching { herdr.start() } }
        if (skiff != null) herdrScope.launch { skiff.start() }
        // A launcher shortcut per Herdr pane, kept while connected; they stay after disconnecting, but not the state of
        // their agents, no longer known.
        if (herdr != null) {
            val shortcuts = HerdrShortcutPublisher(
                context, config.id, herdrControlSocketPath(config.herdrSocketPath, homeDir), singleServer,
            )
            herdrScope.launch { herdr.state.mapNotNull { it.snapshot }.distinctUntilChanged().collect(shortcuts::publish) }
            server.onDisconnect { shortcuts.forget() }
        }
        // shortcuts to the panes of a Herdr no longer used would only take the places of the sessions'
        if (herdr == null) HerdrShortcutPublisher.removeAll(context, config.id)
        // the same for each skiff session outside a folded space
        if (skiff != null) {
            val shortcuts = SkiffShortcutPublisher(context, config.id)
            herdrScope.launch {
                skiff.state.filter { it.phase == SkiffPhase.Live }.map { it.sessions to it.collapsed }
                    .distinctUntilChanged().collect { (sessions, collapsed) -> shortcuts.publish(sessions, collapsed) }
            }
            server.onDisconnect { shortcuts.forget() }
        }
        if (focusBridge?.enabled == true) herdrScope.launch { focusBridge.warmUp() }
        return server
    }

    /**
     * Opens a terminal for [tab] on [server]: a new shell channel for SSH, a local process otherwise.
     * [onFinished] runs when the shell or process exits on its own, not when it is closed.
     * Call on the main thread.
     */
    suspend fun openTerminal(
        server: Server,
        tab: Tab.Terminal,
        onFinished: (TerminalSession) -> Unit,
    ): TerminalSession {
        if (server.config.isLocal) return openLocalTerminal(server, tab, onFinished)

        val ssh = checkNotNull(server.sshSession) { "SSH session is not connected" }
        val remote = tab.herdrTerminal
        val socket = herdrControlSocketPath(server.config.herdrSocketPath, server.homeDir)
        val command = when {
            // The session tab runs Herdr's full UI on the configured socket. A missing binary or a failed launch ends
            // the shell and the tab reports it. There is no plain-shell fallback.
            isHerdrFullUiTab(tab) -> {
                check(server.config.herdrEnabled) { "herdr is off for this server" }
                herdrFullUiCommand(socket)
            }
            // A projected herdr card attaches directly. A missing binary or a rejected attach ends the shell,
            // which the tab reports as an ended attachment; no exec probe runs per open.
            remote != null -> herdrAttachCommand(remote.terminalId, socket)
            tab.skiffSession != null -> skiffOpenCommand(tab.skiffSession)
            // A plain tab is a login shell in its directory. Nothing is kept alive on the server for it.
            else -> plainShellCommand(tab)
        }
        val channel = withContext(Dispatchers.IO) {
            ssh.openShellChannel(
                termType = server.config.termType,
                cols = 80,
                rows = 24,
                command = command,
            )
        }

        // Build the TerminalSession on the main thread; close the channel if that fails.
        val termSession = runCatching {
            val sessionClient = onSessionClientCreated()
            val sessionIo = TerminalSessionIOBridge(channel = channel)
            val built = TerminalSession(2000, sessionClient, sessionIo)
            built.setSshShellHandle((channel as NativeSshShellChannel).handle)
            // a read-only screen's sessions are shown, never typed in
            if (tab.skiffSession != null && server.config.skiffReaderTiles > 0) built.setReadOnly(true)
            val wrappedClient = wrapSessionClient(sessionClient) { onFinished(built) }
            built.updateTerminalSessionClient(wrappedClient)
            onServiceBind(built, server.config.id)
            built
        }.onFailure { channel.close() }.getOrThrow()

        if (tab.skiffSession != null) server.markSkiffTab(tab.id)
        server.putTerminal(tab.id, termSession, channel)
        return termSession
    }

    // ── Session client wrapper ───────────────────────────────────────

    /**
     * Wrap a [TermuxTerminalSessionClientBase] so that [onSessionFinished]
     * also invokes the [onFinished] callback, while delegating every other
     * callback to [original] unchanged.
     */
    private fun wrapLocalSessionClient(
        sessionClient: TermuxTerminalSessionClientBase,
        onFinished: () -> Unit,
        startupCommand: String?,
        session: TerminalSession,
    ): TermuxTerminalSessionClientBase {
        return object : TermuxTerminalSessionClientBase() {
            override fun onSessionFinished(finishedSession: TerminalSession) {
                sessionClient.onSessionFinished(finishedSession)
                onFinished()
            }

            override fun onFrameAvailable(changedSession: TerminalSession) {
                sessionClient.onFrameAvailable(changedSession)
            }

            override fun onTerminalReady(readySession: TerminalSession) {
                sessionClient.onTerminalReady(readySession)
            }

            override fun onTitleChanged(updatedSession: TerminalSession) {
                sessionClient.onTitleChanged(updatedSession)
            }

            override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
                sessionClient.onCopyTextToClipboard(session, text)
            }

            override fun onPasteTextFromClipboard(session: TerminalSession?) {
                sessionClient.onPasteTextFromClipboard(session)
            }

            override fun onBell(session: TerminalSession) {
                sessionClient.onBell(session)
            }

            override fun onColorsChanged(changedSession: TerminalSession) {
                sessionClient.onColorsChanged(changedSession)
            }

            override fun onTerminalProtocolNotification(session: TerminalSession, title: String?, body: String?) {
                sessionClient.onTerminalProtocolNotification(session, title, body)
            }

            override fun onTerminalProgressChanged(session: TerminalSession) {
                sessionClient.onTerminalProgressChanged(session)
            }

            override fun onTerminalProgramStatusChanged(session: TerminalSession) {
                sessionClient.onTerminalProgramStatusChanged(session)
            }

            override fun onTerminalCursorStateChange(state: Boolean) {
                sessionClient.onTerminalCursorStateChange(state)
            }

            override fun setTerminalShellPid(session: TerminalSession, pid: Int) {
                sessionClient.setTerminalShellPid(session, pid)
                // Write startup command once the shell subprocess is alive
                if (!startupCommand.isNullOrBlank()) {
                    try {
                        val cmd = (startupCommand + "\n").toByteArray(Charsets.UTF_8)
                        session.write(cmd, 0, cmd.size)
                    } catch (_: Exception) { }
                }
            }

            override fun getTerminalCursorStyle(): Int? {
                return sessionClient.getTerminalCursorStyle()
            }

            override fun logError(tag: String, message: String) {
                sessionClient.logError(tag, message)
            }

            override fun logWarn(tag: String, message: String) {
                sessionClient.logWarn(tag, message)
            }

            override fun logInfo(tag: String, message: String) {
                sessionClient.logInfo(tag, message)
            }

            override fun logDebug(tag: String, message: String) {
                sessionClient.logDebug(tag, message)
            }

            override fun logVerbose(tag: String, message: String) {
                sessionClient.logVerbose(tag, message)
            }

            override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
                sessionClient.logStackTraceWithMessage(tag, message, e)
            }

            override fun logStackTrace(tag: String, e: Exception) {
                sessionClient.logStackTrace(tag, e)
            }
        }
    }

    /**
     * Wraps a session client for SSH sessions — adds onSessionFinished callback.
     */
    private fun wrapSessionClient(
        original: TermuxTerminalSessionClientBase,
        onFinished: () -> Unit,
    ): TermuxTerminalSessionClientBase {
        return object : TermuxTerminalSessionClientBase() {
            override fun onSessionFinished(finishedSession: TerminalSession) {
                original.onSessionFinished(finishedSession)
                onFinished()
            }

            override fun onFrameAvailable(changedSession: TerminalSession) {
                original.onFrameAvailable(changedSession)
            }

            override fun onTitleChanged(updatedSession: TerminalSession) {
                original.onTitleChanged(updatedSession)
            }

            override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
                original.onCopyTextToClipboard(session, text)
            }

            override fun onPasteTextFromClipboard(session: TerminalSession?) {
                original.onPasteTextFromClipboard(session)
            }

            override fun onBell(session: TerminalSession) {
                original.onBell(session)
            }

            override fun onColorsChanged(changedSession: TerminalSession) {
                original.onColorsChanged(changedSession)
            }

            override fun onTerminalProtocolNotification(session: TerminalSession, title: String?, body: String?) {
                original.onTerminalProtocolNotification(session, title, body)
            }

            override fun onTerminalProgressChanged(session: TerminalSession) {
                original.onTerminalProgressChanged(session)
            }

            override fun onTerminalProgramStatusChanged(session: TerminalSession) {
                original.onTerminalProgramStatusChanged(session)
            }

            override fun onTerminalCursorStateChange(state: Boolean) {
                original.onTerminalCursorStateChange(state)
            }

            override fun setTerminalShellPid(session: TerminalSession, pid: Int) {
                original.setTerminalShellPid(session, pid)
            }

            override fun getTerminalCursorStyle(): Int? {
                return original.getTerminalCursorStyle()
            }

            override fun logError(tag: String, message: String) {
                original.logError(tag, message)
            }

            override fun logWarn(tag: String, message: String) {
                original.logWarn(tag, message)
            }

            override fun logInfo(tag: String, message: String) {
                original.logInfo(tag, message)
            }

            override fun logDebug(tag: String, message: String) {
                original.logDebug(tag, message)
            }

            override fun logVerbose(tag: String, message: String) {
                original.logVerbose(tag, message)
            }

            override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
                original.logStackTraceWithMessage(tag, message, e)
            }

            override fun logStackTrace(tag: String, e: Exception) {
                original.logStackTrace(tag, e)
            }
        }
    }

    // ── Local path ───────────────────────────────────────────────────

    private fun openLocalTerminal(
        server: Server,
        tab: Tab.Terminal,
        onFinished: (TerminalSession) -> Unit,
    ): TerminalSession {
        val shellPath = resolveLocalShell()
            ?: throw IllegalStateException("No shell binary found on device")

        val cwd = tab.cwd.takeIf { File(it).isDirectory } ?: server.homeDir
        val args = arrayOf(shellPath, "-l")
        val env = buildLocalEnvironment()
        val transcriptRows = 2000

        val sessionClient = onSessionClientCreated()
        val terminalSession = TerminalSession(
            shellPath, cwd, args, env, transcriptRows, sessionClient,
        )
        val wrappedClient = wrapLocalSessionClient(
            sessionClient = sessionClient,
            onFinished = { onFinished(terminalSession) },
            startupCommand = server.config.startupCommand,
            session = terminalSession,
        )
        terminalSession.updateTerminalSessionClient(wrappedClient)
        onServiceBind(terminalSession, server.config.id)

        server.putTerminal(tab.id, terminalSession, null)
        return terminalSession
    }

    private fun resolveLocalShell(): String? {
        // 1. Termux prefix (shared Termux install)
        val termuxBash = "/data/data/com.termux/files/usr/bin/bash"
        if (File(termuxBash).canExecute()) return termuxBash

        // 2. System shell
        val systemSh = "/system/bin/sh"
        if (File(systemSh).canExecute()) return systemSh

        return null
    }

    private fun buildLocalEnvironment(): Array<String> {
        val homeDir = context.filesDir.absolutePath
        val tmpDir = context.cacheDir.absolutePath
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val prefixBin = File(nativeLibDir).parentFile?.let {
            File(it, "files/usr/bin").absolutePath
        } ?: ""

        val env = mutableListOf(
            "TERM=xterm-ghostty",
            "COLORTERM=truecolor",
            "TERM_PROGRAM=ghostty",
            "HOME=$homeDir",
            "TMPDIR=$tmpDir",
            "PATH=/system/bin:/system/xbin:/vendor/bin:$prefixBin",
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            env.add("ANDROID_SDK_VERSION=${Build.VERSION.SDK_INT}")
        }

        return env.toTypedArray()
    }
}

/**
 * Converts a ServerConfig to a domain SshConfig for connecting NativeSshSession.
 * Need to keep SshConfig around since SshSession.connect() still uses it.
 */
private fun ServerConfig.toSshConfig() =
    com.mrndtvndv.term.domain.SshConfig(
        host = host,
        port = port,
        username = username,
    )
