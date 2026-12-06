package com.mrndtvndv.term.display

import android.content.Context
import android.util.Base64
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * The tablet display: a browser on the phone's Wi-Fi (an iPad, say) shows the skiff sessions worked in on the phone
 * before the one on its screen, side by side as many as the page fits, only to be looked at. When another session is
 * taken up on the phone, the one left behind goes to the tablet in its place. The phone opens each tile's session on
 * its own SSH connection, as the tile's own client that leads it at the tile's size, and passes the screen to the page
 * and the terminal's answers back.
 */
class TabletDisplay(context: Context, private val servers: ServerCoordinatorAccess) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("display", Context.MODE_PRIVATE)

    /** The secret the page shows to be let in, kept from one run to the next so a saved page keeps working. */
    private val key: String = prefs.getString(KEY, null) ?: ByteArray(KEY_BYTES)
        .also(SecureRandom()::nextBytes)
        .let { Base64.encodeToString(it, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP) }
        .also { prefs.edit().putString(KEY, it).apply() }

    // Everything below is touched on [scope]'s one thread, but for what the tiles and pages say they are.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var webServer: DisplayServer? = null
    private var watchJob: Job? = null
    private var serverId: String? = null
    private var host: Server? = null
    private var hostJob: Job? = null
    private var sessions: List<SkiffSession> = emptyList()
    private var current: String? = null

    /** The sessions worked in on the phone, by server, the latest first. */
    private val recent = mutableMapOf<String, MutableList<String>>()
    private var page: Page? = null
    private var placed: List<String?> = emptyList()

    /** The page's tiles cleared, with no session in them. */
    private val cleared = mutableSetOf<Int>()

    @Volatile
    private var tiles: List<Tile?> = emptyList()
    private var generation = 0

    /** The address to open in the tablet's browser, with the secret after #, or null without a Wi-Fi address. */
    fun address(): String? = wifiAddress()?.let { "http://$it:${DisplayServer.PORT}/#$key" }

    fun setEnabled(enabled: Boolean) {
        scope.launch {
            if (enabled == (webServer != null)) return@launch
            if (enabled) {
                val server = DisplayServer(appContext.assets, key, ::runPage)
                try {
                    server.start()
                } catch (_: IOException) {
                    return@launch
                }
                webServer = server
                watchJob = scope.launch { watchHost() }
            } else {
                webServer?.stop()
                webServer = null
                watchJob?.cancel()
                page?.stop()
                closeTiles()
                page = null
            }
        }
    }

    /** The phone's screen shows [session] of the server [serverId] (null: a terminal that is no skiff session). */
    fun showing(serverId: String, session: String?) {
        scope.launch {
            this@TabletDisplay.serverId = serverId
            current = session
            follow(servers.getServer(serverId))
            update()
        }
    }

    /** [session] stayed on the phone's screen: it is worked in there, and it comes to the tablet once left. */
    fun worked(serverId: String, session: String) {
        scope.launch {
            val list = recent.getOrPut(serverId) { mutableListOf() }
            list.remove(session)
            list.add(0, session)
            if (list.size > MAX_RECENT) list.removeAt(list.lastIndex)
            update()
        }
    }

    /** A new connection to the server (one that dropped, made again) comes with new terminals for the tiles. */
    private suspend fun watchHost() {
        while (scope.isActive) {
            delay(HOST_CHECK_MS)
            val id = serverId ?: continue
            val server = servers.getServer(id)
            if (server !== host) {
                follow(server)
                update()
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
                update()
            }
        }
    }

    /** Places the sessions in the page's tiles, opening and closing their terminals as they come and go. */
    private fun update() {
        val page = page ?: return
        val host = host
        val count = page.sizes.size
        val names = if (host == null) {
            List(count) { null }
        } else {
            // the latest state change first: without history, the sessions in use fill the tiles
            val byActivity = sessions.sortedByDescending { it.since ?: 0 }.map { it.name }
            displayTiles(placed, byActivity, recent[host.config.id].orEmpty(), current, count)
        }
        placed = names
        val byName = sessions.associateBy { it.name }
        val old = tiles
        val opening = mutableListOf<Tile>()
        val next = List(count) { index ->
            val session = names[index]?.let(byName::get)
            val kept = old.getOrNull(index)?.takeIf { it.name == session?.name && it.host === host }
            when {
                kept != null -> kept.also { it.resize(page.sizes[index]) }
                session == null || host == null -> {
                    old.getOrNull(index)?.close()
                    // an empty tile is cleared once
                    if (old.getOrNull(index) != null || index !in cleared) page.send(header(index, ++generation, null))
                    cleared += index
                    null
                }
                else -> {
                    old.getOrNull(index)?.close()
                    cleared -= index
                    Tile(index, ++generation, session.name, host, page.sizes[index]).also { opening += it }
                }
            }
        }
        old.drop(count).forEach { it?.close() }
        cleared.removeAll { it >= count }
        tiles = next
        // the header first: a new generation clears the page's tile before the session's screen comes
        next.forEachIndexed { index, tile ->
            if (tile == null) return@forEachIndexed
            val header = header(index, tile.generation, byName[tile.name])
            if (header != tile.header) {
                tile.header = header
                page.send(header)
            }
        }
        opening.forEach { open(it, page) }
    }

    private fun header(index: Int, generation: Int, session: SkiffSession?): String = buildJsonObject {
        put("type", "tile")
        put("tile", index)
        put("gen", generation)
        if (session != null) {
            put("title", session.shownName)
            put("state", session.state.wire)
        }
    }.toString()

    private fun open(tile: Tile, page: Page) {
        scope.launch(Dispatchers.IO) {
            val ssh = tile.host.sshSession ?: return@launch
            val size = tile.size
            val channel = try {
                ssh.openShellChannel(TERM_TYPE, size.columns, size.rows, skiffDisplayCommand(tile.name))
            } catch (_: Exception) {
                return@launch
            }
            val handle = (channel as? NativeSshShellChannel)?.handle
            if (handle == null || !tile.attach(channel, size)) {
                channel.close()
                return@launch
            }
            GhosttyNative.nativeSshSetOutputCallback(handle, TileOutput(tile, page))
        }
    }

    private fun closeTiles() {
        tiles.forEach { it?.close() }
        tiles = emptyList()
        placed = emptyList()
        cleared.clear()
    }

    /** A page, on its connection's thread until it goes: one at a time, a new one takes the place of the last. */
    private fun runPage(socket: DisplayWebSocket) {
        val page = Page(socket)
        scope.launch {
            this@TabletDisplay.page?.stop()
            closeTiles()
            this@TabletDisplay.page = page
        }
        try {
            while (true) {
                val message = socket.receive() ?: break
                message.text?.let { text -> scope.launch { onText(page, text) } }
                message.binary?.let { answer(it) }
            }
        } catch (_: IOException) {
            // gone
        } catch (_: IllegalArgumentException) {
            // not the page
        } finally {
            page.stop()
            scope.launch {
                if (this@TabletDisplay.page === page) {
                    closeTiles()
                    this@TabletDisplay.page = null
                }
            }
        }
    }

    /** The page's tiles, as many as it fits, each with its size in cells. */
    private fun onText(page: Page, text: String) {
        if (this.page !== page) return
        val message = runCatching { Json.parseToJsonElement(text) as JsonObject }.getOrNull() ?: return
        if (message["type"]?.jsonPrimitive?.content != "tiles") return
        val sizes = (message["sizes"] as? JsonArray)?.mapNotNull { size ->
            runCatching {
                val (columns, rows) = size.jsonArray.map { it.jsonPrimitive.int }
                TileSize(columns.coerceIn(MIN_COLUMNS, MAX_COLUMNS), rows.coerceIn(MIN_ROWS, MAX_ROWS))
            }.getOrNull()
        }.orEmpty().take(MAX_TILES)
        page.sizes = sizes
        update()
    }

    /** What the page's terminal answers to the program in a tile, as a terminal does: on to the session. */
    private fun answer(frame: ByteArray) {
        if (frame.size <= FRAME_HEADER) return
        val tile = tiles.getOrNull(frame[0].toInt() and 0xff) ?: return
        if (tile.generation != readGeneration(frame)) return
        tile.write(frame.copyOfRange(FRAME_HEADER, frame.size))
    }

    /** The tablet's connection: what goes to the page waits in [outbox] for its own thread. */
    internal class Page(private val socket: DisplayWebSocket) {
        @Volatile
        var sizes: List<TileSize> = emptyList()
        private val outbox = LinkedBlockingQueue<Any>()
        private val queued = AtomicLong()

        @Volatile
        private var stopped = false
        private val writer = thread(name = "DisplayPage", isDaemon = true) {
            try {
                while (!stopped) {
                    when (val item = outbox.take()) {
                        is String -> socket.sendText(item).also { queued.addAndGet(-item.length.toLong()) }
                        is ByteArray -> socket.sendBinary(item).also { queued.addAndGet(-item.size.toLong()) }
                    }
                }
            } catch (_: InterruptedException) {
                // stopped
            } catch (_: IOException) {
                // gone
            } finally {
                socket.close()
            }
        }

        /** Queues [item]; a page that does not keep up (its Wi-Fi gone, say) is let go. */
        fun send(item: Any) {
            if (stopped) return
            val size = if (item is ByteArray) item.size.toLong() else (item as String).length.toLong()
            if (queued.addAndGet(size) > MAX_QUEUED) return stop()
            outbox.put(item)
        }

        fun stop() {
            stopped = true
            writer.interrupt()
            socket.close()
        }
    }

    internal data class TileSize(val columns: Int, val rows: Int)

    /** A tile of the page and the terminal of its session, attached once the channel opens. */
    internal class Tile(
        val index: Int,
        val generation: Int,
        val name: String,
        val host: Server,
        size: TileSize,
    ) {
        var header: String? = null

        @Volatile
        var size: TileSize = size
            private set
        private var channel: SshShellChannel? = null
        private var closed = false

        /** False when the tile was closed while its channel, opened at [openedAt], opened. */
        @Synchronized
        fun attach(opened: SshShellChannel, openedAt: TileSize): Boolean {
            if (closed) return false
            channel = opened
            if (size != openedAt) opened.resizeWindow(size.columns, size.rows, 0, 0)
            return true
        }

        @Synchronized
        fun resize(to: TileSize) {
            if (to == size) return
            size = to
            channel?.resizeWindow(to.columns, to.rows, 0, 0)
        }

        @Synchronized
        fun write(data: ByteArray) {
            channel?.outputStream?.write(data)
        }

        @Synchronized
        fun close() {
            closed = true
            channel?.close()
            channel = null
        }
    }

    private companion object {
        const val KEY = "key"
        const val KEY_BYTES = 18
        const val TERM_TYPE = "xterm-256color"
        const val HOST_CHECK_MS = 5_000L
        const val MAX_TILES = 4
        const val MAX_RECENT = 50
        const val MIN_COLUMNS = 20
        const val MAX_COLUMNS = 500
        const val MIN_ROWS = 5
        const val MAX_ROWS = 300

        /** What may wait for a page before it is let go, in bytes. */
        const val MAX_QUEUED = 8L shl 20
    }
}

/** The tile's index and generation before the bytes, in the frames both ways. */
internal const val FRAME_HEADER = 5

internal fun frame(index: Int, generation: Int, data: ByteArray, offset: Int, length: Int): ByteArray =
    ByteArray(FRAME_HEADER + length).also { frame ->
        frame[0] = index.toByte()
        for (i in 0 until 4) frame[1 + i] = (generation ushr (24 - 8 * i)).toByte()
        System.arraycopy(data, offset, frame, FRAME_HEADER, length)
    }

internal fun readGeneration(frame: ByteArray): Int =
    (1..4).fold(0) { value, i -> (value shl 8) or (frame[i].toInt() and 0xff) }

/**
 * The terminal of a tile, as the native SSH channel calls it (onNativeSshOutput, onNativeSshClosed, kept from R8):
 * the size zmx reports goes to the page apart from the screen.
 */
internal class TileOutput(private val tile: TabletDisplay.Tile, private val page: TabletDisplay.Page) : RemoteSizeScanner.Sink {
    private val scanner = RemoteSizeScanner()
    private var sizes = 0

    fun onNativeSshOutput(data: ByteArray) {
        scanner.feed(data, 0, data.size, this)
    }

    /** The session ended, or the connection: the list of sessions, or the next connection, changes the tile. */
    fun onNativeSshClosed() = Unit

    override fun output(data: ByteArray, offset: Int, length: Int) {
        page.send(frame(tile.index, tile.generation, data, offset, length))
    }

    override fun size(columns: Int, rows: Int) {
        // zmx sends the screen twice as the tile attaches, each after the size: once attached, again as the tile takes
        // the lead. The page starts afresh before the second, or its history would keep the first.
        if (++sizes == 2) {
            page.send(
                buildJsonObject {
                    put("type", "reset")
                    put("tile", tile.index)
                    put("gen", tile.generation)
                }.toString(),
            )
        }
        page.send(
            buildJsonObject {
                put("type", "size")
                put("tile", tile.index)
                put("gen", tile.generation)
                put("cols", columns)
                put("rows", rows)
            }.toString(),
        )
    }
}

private val SkiffSessionState.wire: String
    get() = when (this) {
        SkiffSessionState.Idle -> "idle"
        SkiffSessionState.Working -> "working"
        SkiffSessionState.Asking -> "asking"
        SkiffSessionState.Ready -> "ready"
    }

/**
 * The sessions of [count] tiles: those worked in on the phone most recently ([recent], the latest first) but the one
 * on its screen ([current]), and after them the others in the order of [sessions]. A session still among them keeps
 * its tile from [previous]; one coming in takes a free one.
 */
internal fun displayTiles(
    previous: List<String?>,
    sessions: List<String>,
    recent: List<String>,
    current: String?,
    count: Int,
): List<String?> {
    val wanted = (recent.filter { it in sessions } + sessions).distinct().filter { it != current }.take(count)
    val kept = List(count) { previous.getOrNull(it)?.takeIf { name -> name in wanted } }
    val incoming = wanted.filter { it !in kept }.iterator()
    return kept.map { it ?: if (incoming.hasNext()) incoming.next() else null }
}

/** The phone's IPv4 address on its Wi-Fi, else on another local network. */
private fun wifiAddress(): String? {
    val candidates = runCatching { NetworkInterface.getNetworkInterfaces().toList() }.getOrNull().orEmpty()
        .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
        .flatMap { network ->
            network.inetAddresses.toList().filterIsInstance<Inet4Address>()
                .filter { it.isSiteLocalAddress }
                .map { network.name to it.hostAddress }
        }
    return (candidates.firstOrNull { it.first.startsWith("wlan") } ?: candidates.firstOrNull())?.second
}
