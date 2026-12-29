package com.mrndtvndv.term.browser

import com.mrndtvndv.term.domain.SshSession
import com.mrndtvndv.term.domain.SshStreamChannel
import com.mrndtvndv.term.domain.SshStreamChannelException
import com.mrndtvndv.term.herdr.HerdrLineReader
import com.mrndtvndv.term.server.ServerCoordinatorAccess
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/*
 * The browser the agents drive on the server: the Camoucat that ~/.local/share/camoufox-lira/controlo.py keeps open.
 * Besides the agents' socket, the controller listens on $XDG_RUNTIME_DIR/[WATCH_SOCKET] for watchers: a JSON line with
 * the tabs whenever they change, and the pictures, dialogs and text of the tabs a watcher follows, only when they
 * change; the watcher writes JSON lines with what to do in them. One connection per server, reached through the SSH
 * connection's streamlocal channel, so that nothing listens on the phone.
 */

/** The controller's socket for watchers, in the server's runtime directory. */
private const val WATCH_SOCKET = "camoufox-lira-watch.sock"

/** A tab of the browser. */
data class BrowserPage(val id: String, val title: String, val url: String)

/**
 * One line of the page as text: a heading, a run of text, an image, or something to act on, by the reference [ref]
 * the controller gave it.
 */
class TextLine(
    val role: String,
    val name: String,
    val value: String?,
    val level: Int?,
    val checked: Boolean?,
    val ref: String?,
)

/** What the controller tells of a tab followed. */
sealed interface PageEvent {
    val page: String
}

/** A new picture of the page, and the size of the page's viewport it shows, in CSS pixels. */
class FrameEvent(override val page: String, val jpeg: ByteArray, val width: Float, val height: Float) : PageEvent

/** A dialog the page opened (alert, confirm, prompt, beforeunload), waiting for an answer here or the agent's. */
class DialogEvent(override val page: String, val type: String, val message: String, val defaultPrompt: String) :
    PageEvent

class DialogClosedEvent(override val page: String) : PageEvent

/** The page as text, again after it changed. */
class TextEvent(override val page: String, val lines: List<TextLine>) : PageEvent

/** Something asked of the page that failed. */
class ErrorEvent(override val page: String, val message: String) : PageEvent

/** The browser of each server: one [BrowserConnection], kept while something shows its tabs. */
class BrowserTabs(private val servers: ServerCoordinatorAccess) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val byServer = ConcurrentHashMap<String, BrowserConnection>()

    fun connection(serverId: String): BrowserConnection =
        byServer.getOrPut(serverId) { BrowserConnection(serverId, servers, scope) }

    /** The tabs of [serverId]'s browser; null while not known: not connected, or no browser there. */
    fun pages(serverId: String): StateFlow<List<BrowserPage>?> = connection(serverId).pages

    /** Closes [serverId]'s browser tab [pageId]. */
    fun close(serverId: String, pageId: String) = connection(serverId).act(pageId, "close")
}

/**
 * The connection to one server's browser controller, open while [pages] is collected and made again when it ends.
 * What the windows follow, and their text views, are told again to each new connection.
 */
class BrowserConnection internal constructor(
    private val serverId: String,
    private val servers: ServerCoordinatorAccess,
    scope: CoroutineScope,
) {
    private val outgoing = Channel<String>(Channel.UNLIMITED)
    private val follows = ConcurrentHashMap<String, Int>()
    private val texts = ConcurrentHashMap<String, Int>()

    private val _events = MutableSharedFlow<PageEvent>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** What the controller tells of the tabs followed, as it comes. */
    val events: SharedFlow<PageEvent> = _events

    private val _problem = MutableStateFlow<String?>(null)

    /** Why there is no connection, while there is none. */
    val problem: StateFlow<String?> = _problem.asStateFlow()

    val pages: StateFlow<List<BrowserPage>?> = channelFlow {
        while (true) {
            val ssh = servers.getServer(serverId)?.sshSession
            if (ssh == null || !ssh.isAlive) {
                _problem.value = "Not connected to the server"
                send(null)
                delay(RETRY_MS)
                continue
            }
            var opened: SshStreamChannel? = null
            var writer: Job? = null
            try {
                val channel = ssh.openUnixSocketChannel(socketPath(ssh)).also { opened = it }
                _problem.value = null
                // what was asked while not connected is not done late; what the windows follow is told again
                while (outgoing.tryReceive().isSuccess) Unit
                follows.keys.forEach { channel.write(line(it, "follow")) }
                texts.keys.forEach { channel.write(line(it, "text") { put("on", true) }) }
                writer = launch { for (text in outgoing) channel.write((text + "\n").toByteArray()) }
                val reader = HerdrLineReader(channel, MAX_LINE_BYTES)
                while (true) {
                    val text = reader.readLine() ?: break
                    val message = Json.parseToJsonElement(text).jsonObject
                    if (message.string("t") == "pages") send(pagesOf(message)) else eventOf(message)?.let(_events::tryEmit)
                }
                _problem.value = "The browser's controller closed the connection"
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _problem.value = if ((error as? SshStreamChannelException)?.reason == SshStreamChannelException.Reason.UNREACHABLE) {
                    "The browser (Camoucat) is not running on the server"
                } else {
                    error.message ?: "The browser connection failed"
                }
            } finally {
                writer?.cancel()
                opened?.close()
            }
            send(null)
            delay(RETRY_MS)
        }
    }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** Asks for tab [pageId]'s pictures and dialogs, until as many [unfollow]s. */
    fun follow(pageId: String) {
        if (follows.merge(pageId, 1, Int::plus) == 1) outgoing.trySend(message(pageId, "follow"))
    }

    fun unfollow(pageId: String) {
        if (follows.computeIfPresent(pageId) { _, count -> if (count > 1) count - 1 else null } == null) {
            outgoing.trySend(message(pageId, "unfollow"))
        }
    }

    /** Asks for tab [pageId]'s text too, again whenever it changes, until as many [stopText]s. */
    fun startText(pageId: String) {
        if (texts.merge(pageId, 1, Int::plus) == 1) outgoing.trySend(message(pageId, "text") { put("on", true) })
    }

    fun stopText(pageId: String) {
        if (texts.computeIfPresent(pageId) { _, count -> if (count > 1) count - 1 else null } == null) {
            outgoing.trySend(message(pageId, "text") { put("on", false) })
        }
    }

    /** Does [action] in tab [pageId], after what was asked before it; nothing while not connected. */
    fun act(pageId: String, action: String, details: JsonObjectBuilder.() -> Unit = {}) {
        outgoing.trySend(message(pageId, action, details))
    }

    private fun message(pageId: String, action: String, details: JsonObjectBuilder.() -> Unit = {}): String =
        buildJsonObject {
            put("a", action)
            put("page", pageId)
            details()
        }.toString()

    private fun line(pageId: String, action: String, details: JsonObjectBuilder.() -> Unit = {}): ByteArray =
        (message(pageId, action, details) + "\n").toByteArray()

    private suspend fun socketPath(ssh: SshSession): String {
        val runtime = ssh.execCommand("printf %s \"\${XDG_RUNTIME_DIR:-/run/user/\$(id -u)}\"").trim()
        check(runtime.startsWith("/")) { "No runtime directory on the server" }
        return "$runtime/$WATCH_SOCKET"
    }

    private fun pagesOf(message: JsonObject): List<BrowserPage> =
        message["pages"]?.jsonArray.orEmpty().mapNotNull { element ->
            val page = element.jsonObject
            BrowserPage(page.string("id") ?: return@mapNotNull null, page.string("title").orEmpty(), page.string("url").orEmpty())
        }

    private fun eventOf(message: JsonObject): PageEvent? {
        val page = message.string("page") ?: return null
        return when (message.string("t")) {
            "frame" -> FrameEvent(
                page,
                Base64.getDecoder().decode(message.string("jpeg") ?: return null),
                message.number("w")?.toFloat() ?: return null,
                message.number("h")?.toFloat() ?: return null,
            )
            "dialog" -> DialogEvent(
                page,
                message.string("type").orEmpty(),
                message.string("message").orEmpty(),
                message.string("default").orEmpty(),
            )
            "dialog_closed" -> DialogClosedEvent(page)
            "text" -> TextEvent(page, message["lines"]?.jsonArray.orEmpty().map { element ->
                val line = element.jsonObject
                TextLine(
                    role = line.string("role").orEmpty(),
                    name = line.string("name").orEmpty(),
                    value = line.string("value"),
                    level = line["level"]?.jsonPrimitive?.intOrNull,
                    checked = line["checked"]?.jsonPrimitive?.booleanOrNull,
                    ref = line.string("ref"),
                )
            })
            "error" -> ErrorEvent(page, message.string("message").orEmpty())
            else -> null
        }
    }

    private companion object {
        const val RETRY_MS = 3_000L
        const val STOP_AFTER_MS = 5_000L

        /** The longest line taken: a picture of the page is a few hundred kilobytes in base64. */
        const val MAX_LINE_BYTES = 16 shl 20
    }
}

private fun JsonObject.string(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull

private fun JsonObject.number(name: String): Double? = this[name]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
