package com.mrndtvndv.term.ui.browser

import android.graphics.BitmapFactory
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
import androidx.compose.runtime.remember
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
import com.mrndtvndv.term.ui.theme.TermuxGhosttyTheme
import com.mrndtvndv.term.ui.theme.resolveAppTheme
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import androidx.compose.ui.input.pointer.util.VelocityTracker
import com.mrndtvndv.term.AppViewModel
import com.mrndtvndv.term.ui.workspace.BrowserSessionsDrawer
import com.mrndtvndv.term.ui.workspace.SessionsDrawerState
import com.mrndtvndv.term.ui.workspace.rememberSessionsDrawerState
import kotlin.math.abs
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put
import com.mrndtvndv.term.browser.BrowserConnection
import com.mrndtvndv.term.browser.DialogClosedEvent
import com.mrndtvndv.term.browser.DialogEvent
import com.mrndtvndv.term.browser.ErrorEvent
import com.mrndtvndv.term.browser.FrameEvent
import com.mrndtvndv.term.browser.TextEvent
import com.mrndtvndv.term.browser.TextLine
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.JsonObjectBuilder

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

/**
 * The page followed through [connection]: its frames, a dialog, its text when asked, and what to do in it. Keys, text
 * and clicks reach the page one after another, in the order given.
 */
@Stable
internal class FollowedPage(val pageId: String, private val connection: BrowserConnection) {
    var frame by mutableStateOf<PageFrame?>(null)
    var dialog by mutableStateOf<PageDialog?>(null)
    var text by mutableStateOf<List<TextLine>?>(null)

    /** Why the page is not followed: no connection, or what failed last. */
    var connectionProblem by mutableStateOf<String?>(null)
    var failed by mutableStateOf<String?>(null)
    val problem: String? get() = connectionProblem ?: failed

    fun act(action: String, details: JsonObjectBuilder.() -> Unit = {}) = connection.act(pageId, action, details)

    /** Presses the key [name] (as the browser names it: Enter, Backspace). */
    fun key(name: String) = act("key") { put("key", name) }

    /** Presses Backspace [backspaces] times, then types [text] where the page has its focus; a line break is an Enter. */
    fun type(text: String, backspaces: Int = 0) {
        repeat(backspaces) { key("Backspace") }
        text.split('\n').forEachIndexed { index, line ->
            if (index > 0) key("Enter")
            if (line.isNotEmpty()) act("type") { put("text", line) }
        }
    }

    /** Clicks the page at [x],[y], in its CSS pixels. */
    fun click(x: Float, y: Float) = act("click") {
        put("x", x)
        put("y", y)
    }

    /** Scrolls the page by [dx],[dy] CSS pixels, at [x],[y]. */
    fun wheel(x: Float, y: Float, dx: Float, dy: Float) = act("wheel") {
        put("x", x)
        put("y", y)
        put("dx", dx)
        put("dy", dy)
    }

    /** Follows the page until cancelled: what the controller tells of it comes here. */
    suspend fun follow() {
        connection.follow(pageId)
        try {
            connection.events.collect { event ->
                if (event.page != pageId) return@collect
                when (event) {
                    is FrameEvent -> {
                        val image = withContext(Dispatchers.Default) {
                            BitmapFactory.decodeByteArray(event.jpeg, 0, event.jpeg.size)?.asImageBitmap()
                        } ?: return@collect
                        frame = PageFrame(image, event.width, event.height)
                        failed = null
                    }
                    is DialogEvent -> dialog = PageDialog(event.type, event.message, event.defaultPrompt)
                    is DialogClosedEvent -> dialog = null
                    is TextEvent -> text = event.lines
                    is ErrorEvent -> failed = event.message
                }
            }
        } finally {
            connection.unfollow(pageId)
        }
    }

    /** The page's text, kept up to date while [readText] runs. */
    suspend fun readText() {
        connection.startText(pageId)
        try {
            awaitCancellation()
        } finally {
            connection.stopText(pageId)
        }
    }
}

/** Tab [pageId] of [serverId]'s browser, followed while the window showing it is started. */
@Composable
internal fun rememberFollowedPage(serverId: String, pageId: String, container: AppContainer): FollowedPage {
    val connection = remember(serverId) { container.browserTabs.connection(serverId) }
    // the connection is open while its tabs are looked at
    connection.pages.collectAsStateWithLifecycle()
    val problem by connection.problem.collectAsStateWithLifecycle()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val started = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val page = remember(pageId, connection) { FollowedPage(pageId, connection) }
    page.connectionProblem = problem
    LaunchedEffect(page, started) {
        if (started) page.follow()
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
                            page.wheel(at.x, at.y, -delta.x, -delta.y)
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
            page.act("dialog") {
                put("accept", accept)
                if (dialog.type == "prompt") put("text", answer)
            }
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
            page.key("Enter")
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
        val url = listed?.url.orEmpty()
        var address by remember(url) { mutableStateOf(url) }
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { page.act("back") }) {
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
                        page.act("navigate") { put("url", url) }
                    }
                }),
            )
            IconButton(onClick = { page.act("reload") }) {
                Icon(Icons.Default.Refresh, contentDescription = "Reload")
            }
            IconButton(onClick = { asText = !asText }) {
                if (asText) {
                    Icon(Icons.Default.Image, contentDescription = "Show the page")
                } else {
                    Icon(Icons.AutoMirrored.Filled.Article, contentDescription = "Show the page as text")
                }
            }
            IconButton(onClick = {
                page.act("close")
                onClosed()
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
            IconButton(onClick = { page.key("Backspace") }) {
                Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = "Backspace")
            }
            IconButton(onClick = {
                sendTyped()
                page.key("Enter")
            }) {
                Icon(Icons.AutoMirrored.Filled.KeyboardReturn, contentDescription = "Enter")
            }
        }
    }
}

private const val MAX_ZOOM = 5f

/** What the hidden typing field holds between keys: a deletion takes it away, so that it is seen. */
private const val TYPING_BASE = "​"
