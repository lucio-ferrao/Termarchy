package com.mrndtvndv.term.ui.browser

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.mrndtvndv.term.AppContainer
import com.mrndtvndv.term.browser.CDP_PORT
import com.mrndtvndv.term.browser.CdpSession
import com.mrndtvndv.term.browser.number
import com.mrndtvndv.term.browser.string
import com.mrndtvndv.term.domain.SshSession
import com.mrndtvndv.term.ui.theme.TermuxGhosttyTheme
import com.mrndtvndv.term.ui.theme.resolveAppTheme
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import androidx.compose.ui.input.pointer.util.VelocityTracker
import com.mrndtvndv.term.AppViewModel
import com.mrndtvndv.term.browser.closeCdpPage
import com.mrndtvndv.term.ui.workspace.BrowserSessionsDrawer
import com.mrndtvndv.term.ui.workspace.SessionsDrawerState
import com.mrndtvndv.term.ui.workspace.rememberSessionsDrawerState
import kotlin.math.abs
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * What a browser tab's own window shows: its page live, as the browser paints it for the agent that drives it, and the
 * means to act on it alongside the agent ([BrowserPageView]), with the address above and a field to type below. The
 * page's title goes to the recents through [onTitle]; the tab closing calls [onClosed].
 */
@Composable
fun BrowserWindowScreen(
    serverId: String,
    pageId: String,
    container: AppContainer,
    appViewModel: AppViewModel,
    onTitle: (String) -> Unit,
    onOpenList: () -> Unit,
    onOpenSettings: () -> Unit,
    onClosed: () -> Unit,
) {
    val settings by container.preferences.settings.collectAsStateWithLifecycle()
    TermuxGhosttyTheme(theme = resolveAppTheme(settings.theme), amoledBlack = settings.amoledBlack) {
        Surface(modifier = Modifier.fillMaxSize()) {
            val sessions = rememberSessionsDrawerState()
            BrowserSessionsDrawer(serverId, appViewModel, container, sessions, onOpenList, onOpenSettings) {
                BrowserPage(serverId, pageId, container, sessions, onTitle, onClosed)
            }
        }
    }
}

/** A frame of the page, and the size of the page's viewport it shows, in CSS pixels. */
internal class PageFrame(val image: ImageBitmap, val width: Float, val height: Float)

/** A dialog the page opened (alert, confirm, prompt, beforeunload), waiting for an answer here or the agent's. */
internal class PageDialog(val type: String, val message: String, val defaultPrompt: String)

/** The page followed: its frames, its address, a dialog, and the session that drives it from here. */
@Stable
internal class FollowedPage(private val pageId: String, private val scope: CoroutineScope) {
    /** Keys, text and clicks reach the page one after another, in the order given. */
    private val inputs = Mutex()

    var frame by mutableStateOf<PageFrame?>(null)
    var url by mutableStateOf("")
    var dialog by mutableStateOf<PageDialog?>(null)
    var problem by mutableStateOf<String?>(null)
    var session by mutableStateOf<CdpSession?>(null)

    /** Runs [method] on the page, when connected, without waiting for it. */
    fun post(method: String, params: JsonObject = JsonObject(emptyMap())) {
        session?.post(scope, method, params)
    }

    /** Runs [action] on the connected page after the inputs given before it. */
    private fun input(action: suspend (CdpSession) -> Unit) {
        val connected = session ?: return
        scope.launch { inputs.withLock { runCatching { action(connected) } } }
    }

    private suspend fun pressKey(connected: CdpSession, name: String, code: Int, text: String?) {
        for (type in listOf("keyDown", "keyUp")) {
            connected.call("Input.dispatchKeyEvent", buildJsonObject {
                put("type", type)
                put("key", name)
                put("code", name)
                put("windowsVirtualKeyCode", code)
                if (type == "keyDown" && text != null) put("text", text)
            })
        }
    }

    /** Presses the key [name] (its Windows code [code]), typing [text] with it. */
    fun key(name: String, code: Int, text: String? = null) = input { pressKey(it, name, code, text) }

    /** Presses Backspace [backspaces] times, then types [text] where the page has its focus; a line break is an Enter. */
    fun type(text: String, backspaces: Int = 0) = input { connected ->
        repeat(backspaces) { pressKey(connected, "Backspace", KEY_BACKSPACE, null) }
        text.split('\n').forEachIndexed { index, line ->
            if (index > 0) pressKey(connected, "Enter", KEY_ENTER, "\r")
            if (line.isNotEmpty()) connected.call("Input.insertText", buildJsonObject { put("text", line) })
        }
    }

    /** Clicks the page at [x],[y], in its CSS pixels. */
    fun click(x: Float, y: Float) = input { connected ->
        for (type in listOf("mouseMoved", "mousePressed", "mouseReleased")) {
            connected.call("Input.dispatchMouseEvent", buildJsonObject {
                put("type", type)
                put("x", x)
                put("y", y)
                if (type != "mouseMoved") {
                    put("button", "left")
                    put("clickCount", 1)
                }
            })
        }
    }

    /** Follows the page on [ssh] until the connection ends, its frames at most [maxWidth] pixels wide. */
    suspend fun follow(ssh: SshSession, maxWidth: Int, scope: CoroutineScope) {
        val events = Channel<Pair<String, JsonObject>>(Channel.UNLIMITED)
        val opened = try {
            CdpSession.open(
                ssh,
                pageId,
                scope,
                onEvent = { method, params -> events.trySend(method to params) },
                onClosed = { events.close() },
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            problem = "No browser on the server's port $CDP_PORT: ${error.message}"
            return
        }
        session = opened
        problem = null
        lastImageAt = 0L
        lastCapture = null
        val capturing = scope.launch { captureWhileStill(opened, maxWidth) }
        try {
            opened.call("Page.enable")
            // a tab behind others is not painted: it comes to the front of the browser's window
            opened.call("Page.bringToFront")
            opened.call(
                "Page.startScreencast",
                buildJsonObject {
                    put("format", "jpeg")
                    put("quality", JPEG_QUALITY)
                    put("maxWidth", maxWidth)
                    put("maxHeight", maxWidth * 4)
                },
            )
            for ((method, params) in events) {
                when (method) {
                    "Page.screencastFrame" -> {
                        params["sessionId"]?.let { id ->
                            opened.post(scope, "Page.screencastFrameAck", buildJsonObject { put("sessionId", id) })
                        }
                        val data = params.string("data") ?: continue
                        val metadata = params["metadata"]?.jsonObject ?: continue
                        lastImageAt = SystemClock.elapsedRealtime()
                        val image = withContext(Dispatchers.Default) { decode(data) } ?: continue
                        frame = PageFrame(
                            image,
                            metadata.number("deviceWidth")?.toFloat() ?: image.width.toFloat(),
                            metadata.number("deviceHeight")?.toFloat() ?: image.height.toFloat(),
                        )
                    }
                    "Page.frameNavigated" -> {
                        val navigated = params["frame"]?.jsonObject ?: continue
                        if (navigated["parentId"] == null) url = navigated.string("url").orEmpty()
                    }
                    "Page.javascriptDialogOpening" -> dialog = PageDialog(
                        params.string("type").orEmpty(),
                        params.string("message").orEmpty(),
                        params.string("defaultPrompt").orEmpty(),
                    )
                    "Page.javascriptDialogClosed" -> dialog = null
                }
            }
            problem = "The browser closed the connection"
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            problem = error.message ?: "The browser connection failed"
        } finally {
            capturing.cancel()
            session = null
            opened.close()
        }
    }

    /** When the last image came, from the screencast or a capture ([SystemClock.elapsedRealtime]). */
    @Volatile
    private var lastImageAt = 0L

    /** The last capture's data, so that the same picture is not decoded again. */
    private var lastCapture: String? = null

    /**
     * Captures the page whenever [STILL_MS] pass without an image: the screencast only sends what the browser paints,
     * and a still page, or a browser on a locked computer with its screens off, paints nothing.
     */
    private suspend fun captureWhileStill(opened: CdpSession, maxWidth: Int) {
        while (true) {
            val waited = SystemClock.elapsedRealtime() - lastImageAt
            if (waited < STILL_MS) {
                delay(STILL_MS - waited)
                continue
            }
            val started = SystemClock.elapsedRealtime()
            runCatching { capture(opened, maxWidth, started) }
            if (lastImageAt < started) lastImageAt = started
        }
    }

    private suspend fun capture(opened: CdpSession, maxWidth: Int, started: Long) {
        val viewport = opened.call("Page.getLayoutMetrics")["cssVisualViewport"]?.jsonObject ?: return
        val width = viewport.number("clientWidth") ?: return
        val height = viewport.number("clientHeight") ?: return
        val ratio = opened.call("Runtime.evaluate", buildJsonObject {
            put("expression", "devicePixelRatio")
            put("returnByValue", true)
        })["result"]?.jsonObject?.number("value") ?: 1.0
        // the clip's scale counts the page's device pixels: 1 is the picture the computer's screen shows
        val scale = (maxWidth / (width * ratio)).coerceAtMost(1.0)
        val data = opened.call("Page.captureScreenshot", buildJsonObject {
            put("format", "jpeg")
            put("quality", JPEG_QUALITY)
            put("clip", buildJsonObject {
                put("x", viewport.number("pageX") ?: 0.0)
                put("y", viewport.number("pageY") ?: 0.0)
                put("width", width)
                put("height", height)
                put("scale", scale)
            })
        }).string("data") ?: return
        // a screencast frame that came meanwhile is newer
        if (lastImageAt > started || data == lastCapture) return
        lastCapture = data
        val image = withContext(Dispatchers.Default) { decode(data) } ?: return
        if (lastImageAt > started) return
        frame = PageFrame(image, width.toFloat(), height.toFloat())
    }

    private fun decode(base64: String): ImageBitmap? {
        val bytes = Base64.decode(base64, Base64.DEFAULT)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }
}

/**
 * Tab [pageId] of [serverId]'s browser, followed while the window showing it is started: connected again after the
 * server's connection or the browser's comes back.
 */
@Composable
internal fun rememberFollowedPage(serverId: String, pageId: String, container: AppContainer): FollowedPage {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val coordinator = container.sessionManager.coordinator
    // a reconnection makes a new connection
    val ssh by produceState(coordinator.getServer(serverId)?.sshSession, serverId) {
        while (true) {
            value = coordinator.getServer(serverId)?.sshSession
            delay(SERVER_CHECK_MS)
        }
    }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val started = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val page = remember(pageId) { FollowedPage(pageId, scope) }
    val maxWidth = remember { context.resources.displayMetrics.widthPixels }
    LaunchedEffect(page, ssh, started) {
        val connection = ssh
        if (!started) return@LaunchedEffect
        if (connection == null) {
            page.problem = "Not connected to the server"
            return@LaunchedEffect
        }
        while (isActive) {
            page.follow(connection, maxWidth, this)
            delay(RETRY_MS)
        }
    }
    return page
}

/**
 * The page live, fitting the width: a tap clicks, one finger scrolls the page, two pinch and move the picture here
 * only; with a [drawer], a drag that sets off to the right brings it in instead. Its dialogs come up to be answered.
 */
@Suppress("LongMethod")
@Composable
internal fun BrowserPageView(page: FollowedPage, modifier: Modifier = Modifier, drawer: SessionsDrawerState? = null) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var view by remember { mutableStateOf(IntSize.Zero) }
    // how many screen pixels a CSS pixel of the page takes: the page fits the width, times the pinch
    fun scale(frame: PageFrame) = view.width / frame.width * zoom
    fun clamp(at: Offset, frame: PageFrame): Offset {
        val scale = scale(frame)
        val minX = minOf(0f, view.width - frame.width * scale)
        val minY = minOf(0f, view.height - frame.height * scale)
        return Offset(at.x.coerceIn(minX, 0f), at.y.coerceIn(minY, 0f))
    }
    fun pagePoint(at: Offset, frame: PageFrame): Offset = (at - pan) / scale(frame)

    Box(
        modifier = modifier
            .clipToBounds()
            .onSizeChanged { view = it }
            .pointerInput(page, drawer) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var moved = false
                    var pinched = false
                    var last = down.position
                    // the drawer moves this view: the finger is followed on the screen, where it is plus the drawer
                    var drawing = false
                    var lastScreenX = down.position.x + (drawer?.offset ?: 0f)
                    val velocity = VelocityTracker()
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        val frame = page.frame
                        if (pressed.size > 1) {
                            pinched = true
                            if (frame != null) {
                                val centroid = event.calculateCentroid()
                                val before = zoom
                                zoom = (zoom * event.calculateZoom()).coerceIn(1f, MAX_ZOOM)
                                pan = clamp(centroid - (centroid - pan) * (zoom / before) + event.calculatePan(), frame)
                            }
                            event.changes.forEach { it.consume() }
                            continue
                        }
                        if (pinched) continue
                        val finger = pressed.first()
                        if (!moved && (finger.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                            moved = true
                            val start = finger.position - down.position
                            drawing = drawer != null && start.x > 0f && abs(start.x) > abs(start.y)
                        }
                        if (drawing && drawer != null) {
                            val screenX = finger.position.x + drawer.offset
                            drawer.dragBy(screenX - lastScreenX)
                            lastScreenX = screenX
                            velocity.addPosition(finger.uptimeMillis, Offset(screenX, finger.position.y))
                            finger.consume()
                        } else if (moved && frame != null) {
                            val at = pagePoint(finger.position, frame)
                            val delta = (finger.position - last) / scale(frame)
                            page.post("Input.dispatchMouseEvent", buildJsonObject {
                                put("type", "mouseWheel")
                                put("x", at.x)
                                put("y", at.y)
                                put("deltaX", -delta.x)
                                put("deltaY", -delta.y)
                            })
                            finger.consume()
                        }
                        last = finger.position
                    }
                    if (drawing) {
                        drawer?.settle(velocity.calculateVelocity().x)
                        return@awaitEachGesture
                    }
                    val frame = page.frame
                    if (!moved && !pinched && frame != null) {
                        val at = pagePoint(down.position, frame)
                        page.click(at.x, at.y)
                    }
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val frame = page.frame ?: return@Canvas
            val scale = size.width / frame.width * zoom
            drawImage(
                frame.image,
                dstOffset = IntOffset(pan.x.roundToInt(), pan.y.roundToInt()),
                dstSize = IntSize((frame.width * scale).roundToInt(), (frame.height * scale).roundToInt()),
                filterQuality = FilterQuality.Medium,
            )
        }
        val problem = page.problem
        if (page.frame == null || problem != null) {
            Text(
                text = problem ?: "Connecting…",
                modifier = Modifier.align(if (page.frame == null) Alignment.Center else Alignment.TopCenter).padding(16.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }

    val dialog = page.dialog
    if (dialog != null) {
        var answer by remember(dialog) { mutableStateOf(dialog.defaultPrompt) }
        val reply = { accept: Boolean ->
            page.post("Page.handleJavaScriptDialog", buildJsonObject {
                put("accept", accept)
                if (dialog.type == "prompt") put("promptText", answer)
            })
            page.dialog = null
        }
        AlertDialog(
            onDismissRequest = { reply(false) },
            title = { Text(dialog.type.replaceFirstChar { it.uppercase() }) },
            text = {
                Column {
                    Text(dialog.message)
                    if (dialog.type == "prompt") {
                        OutlinedTextField(value = answer, onValueChange = { answer = it }, singleLine = true)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { reply(true) }) { Text("OK") } },
            dismissButton = { if (dialog.type != "alert") TextButton(onClick = { reply(false) }) { Text("Cancel") } },
        )
    }
}

/**
 * The phone's keyboard typing straight into the page, through a field no one sees, a password's so that the keyboard
 * neither composes words nor learns what is typed (logins). What the field gains goes to where the page has its focus,
 * what it loses goes as Backspace (one more when it is already empty), and its Enter is Enter. [focus] brings the
 * keyboard up.
 */
@Composable
internal fun PageTyping(page: FollowedPage, focus: FocusRequester) {
    val empty = TextFieldValue(TYPING_BASE, TextRange(TYPING_BASE.length))
    var value by remember { mutableStateOf(empty) }
    // what the page has been given of the field's text
    var sent by remember { mutableStateOf(TYPING_BASE) }
    BasicTextField(
        value = value,
        onValueChange = { next ->
            value = next
            // a word being composed is given once the keyboard commits it
            if (next.composition != null) return@BasicTextField
            if (!next.text.startsWith(TYPING_BASE)) {
                // deleted with nothing typed here: a key back in the page all the same
                page.type("", backspaces = 1)
                value = empty
                sent = TYPING_BASE
                return@BasicTextField
            }
            val kept = sent.commonPrefixWith(next.text).length
            page.type(next.text.substring(kept), backspaces = sent.length - kept)
            sent = next.text
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Send,
        ),
        keyboardActions = KeyboardActions(onSend = {
            page.key("Enter", KEY_ENTER, "\r")
            value = empty
            sent = TYPING_BASE
        }),
        modifier = Modifier.size(1.dp).alpha(0f).focusRequester(focus),
    )
}

@Suppress("LongMethod")
@Composable
private fun BrowserPage(
    serverId: String,
    pageId: String,
    container: AppContainer,
    sessions: SessionsDrawerState,
    onTitle: (String) -> Unit,
    onClosed: () -> Unit,
) {
    val pages by container.browserTabs.pages(serverId).collectAsStateWithLifecycle()
    val listed = pages?.firstOrNull { it.id == pageId }
    // the tab closed: listed before, no longer in a list that was read
    var seen by remember { mutableStateOf(false) }
    LaunchedEffect(listed != null) { if (listed != null) seen = true }
    if (seen && pages != null && listed == null) LaunchedEffect(Unit) { onClosed() }
    val title = listed?.title?.ifBlank { listed.url } ?: "Browser"
    LaunchedEffect(title) { onTitle(title) }
    val page = rememberFollowedPage(serverId, pageId, container)
    var asText by rememberSaveable { mutableStateOf(false) }
    // the field writing into the page: a field of the page tapped in the text brings it up
    val typing = remember { FocusRequester() }

    Column(modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        var address by remember(page.url) { mutableStateOf(page.url) }
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { page.post("Runtime.evaluate", buildJsonObject { put("expression", "history.back()") }) }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = {
                    val target = address.trim()
                    if (target.isNotEmpty()) {
                        val url = if ("://" in target) target else "https://$target"
                        page.post("Page.navigate", buildJsonObject { put("url", url) })
                    }
                }),
            )
            IconButton(onClick = { page.post("Page.reload") }) {
                Icon(Icons.Default.Refresh, contentDescription = "Reload")
            }
            IconButton(onClick = { asText = !asText }) {
                if (asText) {
                    Icon(Icons.Default.Image, contentDescription = "Show the page")
                } else {
                    Icon(Icons.AutoMirrored.Filled.Article, contentDescription = "Show the page as text")
                }
            }
            val scope = rememberCoroutineScope()
            IconButton(onClick = {
                val ssh = container.sessionManager.coordinator.getServer(serverId)?.sshSession ?: return@IconButton
                scope.launch(Dispatchers.IO) {
                    runCatching { closeCdpPage(ssh, pageId) }.onSuccess { withContext(Dispatchers.Main) { onClosed() } }
                }
            }) {
                Icon(Icons.Default.Close, contentDescription = "Close tab")
            }
        }
        if (asText) {
            // a swipe to the right brings the sessions in here too; the list scrolls up and down
            PageTextView(
                page,
                onTypeInto = { runCatching { typing.requestFocus() } },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .draggable(
                        state = rememberDraggableState { sessions.dragBy(it) },
                        orientation = Orientation.Horizontal,
                        onDragStopped = { velocity -> sessions.settle(velocity) },
                    ),
            )
        } else {
            BrowserPageView(page, Modifier.weight(1f).fillMaxWidth(), drawer = sessions)
        }
        var typed by remember { mutableStateOf("") }
        val sendTyped = {
            page.type(typed)
            typed = ""
        }
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it },
                modifier = Modifier.weight(1f).focusRequester(typing),
                singleLine = true,
                placeholder = { Text("Type into the page") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { sendTyped() }),
            )
            IconButton(onClick = { page.key("Backspace", KEY_BACKSPACE) }) {
                Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = "Backspace")
            }
            IconButton(onClick = {
                sendTyped()
                page.key("Enter", KEY_ENTER, "\r")
            }) {
                Icon(Icons.AutoMirrored.Filled.KeyboardReturn, contentDescription = "Enter")
            }
        }
    }
}

/** How often the window looks for its server again, which a reconnection replaces. */
private const val SERVER_CHECK_MS = 1_000L

/** How long before following the page again once its connection ended. */
private const val RETRY_MS = 3_000L

private const val JPEG_QUALITY = 60

/** How long the page may go without an image before it is captured. */
private const val STILL_MS = 500L
private const val MAX_ZOOM = 5f
private const val KEY_BACKSPACE = 8
private const val KEY_ENTER = 13

/** What the hidden typing field holds between keys: a deletion takes it away, so that it is seen. */
private const val TYPING_BASE = "​"
