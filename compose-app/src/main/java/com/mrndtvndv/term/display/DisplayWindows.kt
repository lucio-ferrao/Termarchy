package com.mrndtvndv.term.display

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.mrndtvndv.term.data.ssh.native.NativeSshShellChannel
import com.mrndtvndv.term.domain.SshShellChannel
import com.mrndtvndv.term.server.Server
import com.mrndtvndv.term.server.ServerCoordinatorAccess
import com.mrndtvndv.term.skiff.SkiffSession
import com.mrndtvndv.term.skiff.SkiffSessionState
import com.mrndtvndv.term.skiff.shownName
import com.mrndtvndv.term.workspace.skiffDisplayCommand
import com.termux.terminal.GhosttyNative
import com.termux.terminal.RemoteSizeScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.FileOutputStream

/** A skiff session as the display of Viewarchy is told of it ([WindowsProvider]). */
data class DisplayWindow(
    val id: String,
    val title: String,
    val state: String,
    /** When it was last left on the phone's screen, having been worked in there, in Unix milliseconds; 0 if never. */
    val left: Long,
    /** When its state last changed, in Unix milliseconds. */
    val since: Long,
    /** On the phone's screen now. */
    val front: Boolean,
)

/**
 * The skiff sessions for the display of Viewarchy, the app that shows on a tablet the windows last left on the phone:
 * the sessions of the server on the phone's screen, when each was last left there and which one is there now, for
 * [WindowsProvider] to tell; and a session opened for a tile of the display, on its own SSH channel as the tile's own
 * client, its screen passed on and the terminal's answers back. The tile leads the session, at its size, when the
 * session has just come to the display, or once written in.
 */
class DisplayWindows(context: Context, private val servers: ServerCoordinatorAccess) {
    private val appContext = context.applicationContext

    // Everything below is touched on [scope]'s one thread, but [windows].
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val tiles = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverId: String? = null
    private var host: Server? = null
    private var hostJob: Job? = null
    private var sessions: List<SkiffSession> = emptyList()

    /** The session on the phone's screen, by its window id, and whether it stayed there long enough to be worked in. */
    private var current: String? = null
    private var settled = false

    /** When each session was last left on the phone, having been worked in, by window id. */
    private val left = mutableMapOf<String, Long>()

    @Volatile
    var windows: List<DisplayWindow> = emptyList()
        private set

    init {
        scope.launch { watchHost() }
    }

    /** The phone's screen shows [session] of the server [serverId] (null: a terminal that is no skiff session). */
    fun showing(serverId: String, session: String?) {
        scope.launch {
            val id = session?.let { windowId(serverId, it) }
            if (id != current) leave()
            this@DisplayWindows.serverId = serverId
            current = id
            follow(servers.getServer(serverId))
            publish()
        }
    }

    /** [session] stayed on the phone's screen: it is worked in there, and it goes to the display once left. */
    fun worked(serverId: String, session: String) {
        scope.launch {
            if (current == windowId(serverId, session)) settled = true
        }
    }

    /** The phone's screen no longer shows [session] (another app, the screen off). */
    fun hidden(serverId: String, session: String?) {
        scope.launch {
            if (session == null || current != windowId(serverId, session)) return@launch
            leave()
            current = null
            publish()
        }
    }

    private fun leave() {
        val id = current ?: return
        if (settled) left[id] = System.currentTimeMillis()
        settled = false
    }

    /** A new connection to the server (one that dropped, made again) comes with its sessions. */
    private suspend fun watchHost() {
        while (scope.isActive) {
            delay(HOST_CHECK_MS)
            val id = serverId ?: continue
            val server = servers.getServer(id)
            if (server !== host) {
                follow(server)
                publish()
            }
        }
    }

    private fun follow(server: Server?) {
        if (server === host) return
        host = server
        hostJob?.cancel()
        sessions = emptyList()
        val skiff = server?.skiff ?: return
        hostJob = scope.launch {
            skiff.state.collect { state ->
                sessions = state.sessions
                publish()
            }
        }
    }

    private fun publish() {
        val serverId = serverId
        val next = if (host == null || serverId == null) {
            emptyList()
        } else {
            sessions.map { session ->
                val id = windowId(serverId, session.name)
                DisplayWindow(id, session.shownName, session.state.wire, left[id] ?: 0L, session.since ?: 0L, id == current)
            }
        }
        if (next == windows) return
        windows = next
        WindowsProvider.notifyChanged(appContext)
    }

    /**
     * The session [id] opened for a tile of [columns] by [rows] cells, taking its lead when [lead]: a socket with
     * [WindowFrames] both ways, or null without a connection to its server.
     */
    fun open(id: String, columns: Int, rows: Int, lead: Boolean): ParcelFileDescriptor? {
        val serverId = id.substringBefore('/')
        val name = id.substringAfter('/', "")
        if (name.isEmpty()) return null
        val ssh = servers.getServer(serverId)?.sshSession ?: return null
        val (ours, theirs) = ParcelFileDescriptor.createSocketPair()
        val tile = Tile(ours, lead)
        tiles.launch {
            val channel = try {
                ssh.openShellChannel(TERM_TYPE, columns, rows, skiffDisplayCommand(name, lead))
            } catch (_: Exception) {
                return@launch tile.close()
            }
            tile.run(channel)
        }
        return theirs
    }

    /** A tile of the display and the terminal of its session, whose lead it took as it attached when [lead]. */
    internal class Tile(private val socket: ParcelFileDescriptor, val lead: Boolean) {
        private val output = FileOutputStream(socket.fileDescriptor)
        private val input = DataInputStream(BufferedInputStream(FileInputStream(socket.fileDescriptor)))
        private var channel: SshShellChannel? = null
        private var closed = false

        /** Passes [opened]'s screen on and what comes back to it, until either end closes. */
        fun run(opened: SshShellChannel) {
            val handle = (opened as? NativeSshShellChannel)?.handle
            if (handle == null || !attach(opened)) {
                opened.close()
                return close()
            }
            GhosttyNative.nativeSshSetOutputCallback(handle, TileOutput(this))
            try {
                while (true) {
                    val (type, data) = WindowFrames.read(input) ?: break
                    when (type) {
                        WindowFrames.BYTES -> opened.outputStream.write(data)
                        WindowFrames.JSON -> resize(opened, data.toString(Charsets.UTF_8))
                    }
                }
            } catch (_: Exception) {
                // the display went away, or the channel
            } finally {
                close()
            }
        }

        private fun attach(opened: SshShellChannel): Boolean = synchronized(this) {
            if (closed) return false
            channel = opened
            true
        }

        private fun resize(channel: SshShellChannel, text: String) {
            val message = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
            if (message["type"]?.jsonPrimitive?.content != "resize") return
            val columns = message["cols"]?.jsonPrimitive?.int ?: return
            val rows = message["rows"]?.jsonPrimitive?.int ?: return
            channel.resizeWindow(columns, rows, 0, 0)
        }

        fun send(type: Int, data: ByteArray, offset: Int = 0, length: Int = data.size) {
            try {
                WindowFrames.write(output, type, data, offset, length)
            } catch (_: Exception) {
                close()
            }
        }

        fun close() {
            // the channel closed outside the lock: its native thread may be calling here as it ends
            val opened = synchronized(this) {
                if (closed) return
                closed = true
                channel.also { channel = null }
            }
            opened?.close()
            // the display sees the window closed, and the reading above ends
            runCatching { Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { socket.close() }
        }
    }

    private companion object {
        const val TERM_TYPE = "xterm-256color"
        const val HOST_CHECK_MS = 5_000L
    }
}

/** A session's window id: its server and its zmx name. */
private fun windowId(serverId: String, session: String) = "$serverId/$session"

/**
 * The terminal of a tile, as the native SSH channel calls it (onNativeSshOutput, onNativeSshClosed, kept from R8):
 * the size zmx reports goes to the display apart from the screen.
 */
internal class TileOutput(private val tile: DisplayWindows.Tile) : RemoteSizeScanner.Sink {
    private val scanner = RemoteSizeScanner()
    private var sizes = 0

    fun onNativeSshOutput(data: ByteArray) {
        scanner.feed(data, 0, data.size, this)
    }

    /** The session ended, or the connection: the display opens the window again while it still shows it. */
    fun onNativeSshClosed() = tile.close()

    override fun output(data: ByteArray, offset: Int, length: Int) {
        tile.send(WindowFrames.BYTES, data, offset, length)
    }

    override fun size(columns: Int, rows: Int) {
        // Taking the lead as it attaches, the tile gets the screen twice from zmx, each after the size: once attached,
        // again as it leads. The display starts afresh before the second, or its history would keep the first.
        if (++sizes == 2 && tile.lead) tile.send(WindowFrames.JSON, """{"type":"reset"}""".toByteArray())
        tile.send(WindowFrames.JSON, """{"type":"size","cols":$columns,"rows":$rows}""".toByteArray())
    }
}

private val SkiffSessionState.wire: String
    get() = when (this) {
        SkiffSessionState.Idle -> "idle"
        SkiffSessionState.Working -> "working"
        SkiffSessionState.Asking -> "asking"
        SkiffSessionState.Ready -> "ready"
    }
