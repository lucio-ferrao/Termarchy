package com.mrndtvndv.term.ui.workspace

import android.view.Display
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.mrndtvndv.term.TabType
import com.mrndtvndv.term.ui.topBarsPadding
import kotlin.math.abs

/** The narrowest window, in dp, that gets the sessions beside the terminal. */
private const val SIDEBAR_MIN_WINDOW_DP = 600
internal val SIDEBAR_WIDTH = 220.dp

/** The window is on an external display (desktop mode) and wide enough: the sessions go beside the terminal. */
@Composable
internal fun sessionsSidebarShown(): Boolean {
    // read for its changes: moving or resizing the window changes the configuration
    val widthDp = LocalConfiguration.current.screenWidthDp
    val displayId = LocalView.current.display?.displayId ?: Display.DEFAULT_DISPLAY
    return displayId != Display.DEFAULT_DISPLAY && widthDp >= SIDEBAR_MIN_WINDOW_DP
}

/**
 * The sessions of the grid in its order, one line each with its state mark, under their spaces as headings, in the
 * look of herdr's sidebar; the one on screen is highlighted and a tap goes to another. The grid's actions are here
 * too: a long press opens a session's menu (rename, float, close) or, dragged, moves it beside another or, past the
 * list's right edge onto the terminal, floats it; the last lines create one and open the settings. A tap on a space's
 * heading folds it, its sessions left out (those in [collapsedGroups]), or opens it; a long press drags it among the
 * other spaces. Beside the terminal in desktop mode, [SIDEBAR_WIDTH] wide; on the phone, half the screen beside it
 * (see [SessionsDrawer]), its lines laid out by [verticalArrangement].
 */
@Composable
internal fun SessionsSidebar(
    cards: List<TabCard>,
    actions: TabsGridActions,
    collapsedGroups: Set<String> = emptySet(),
    addOptions: TabAddOptions,
    onSelect: (id: String) -> Unit,
    modifier: Modifier = Modifier,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
) {
    val palette = herdrStatusColors()
    val listState = rememberLazyListState()
    val reorder = remember(listState) { SessionListReorder(listState) }
    SideEffect {
        reorder.knownIds = cards.filter { it.group !in collapsedGroups }.map { it.id }
        reorder.knownGroups = cards.mapNotNull { it.group }.distinct()
        reorder.onMove = actions::onMoveTab
        reorder.onFloat = actions::onFloatTab
        reorder.onArrangeGroups = actions::onArrangeGroups
    }
    val floatColor = palette.text
    LazyColumn(
        state = listState,
        verticalArrangement = verticalArrangement,
        modifier = modifier
            .fillMaxHeight()
            // a line dragged onto the terminal beside: a bar on the edge it goes past
            .drawWithContent {
                drawContent()
                if (!reorder.floating) return@drawWithContent
                val x = size.width - 1.dp.toPx()
                drawLine(floatColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
            }
            .background(palette.panel)
            .topBarsPadding()
            .navigationBarsPadding()
            .onGloballyPositioned { reorder.viewport = it },
    ) {
        cards.forEachIndexed { index, card ->
            val group = card.group
            if (group != null && group != cards.getOrNull(index - 1)?.group) {
                item(key = groupKey(group)) {
                    GroupHeading(
                        group = group,
                        folded = group in collapsedGroups,
                        reorder = reorder,
                        onToggle = { actions.onToggleGroup(group) },
                    )
                }
            }
            // a folded space shows its heading alone
            if (group in collapsedGroups) return@forEachIndexed
            item(key = card.id) {
                SessionRow(card = card, reorder = reorder, actions = actions, onSelect = { onSelect(card.id) })
            }
        }
        item(key = "new") {
            // a space dragged past the last one: a bar under the last line
            Box(
                modifier = Modifier.drawWithContent {
                    drawContent()
                    if (reorder.groupTarget?.let { it.before == null } != true) return@drawWithContent
                    drawLine(palette.text, Offset.Zero, Offset(size.width, 0f), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                },
            ) {
                NewSessionRow(addOptions = addOptions, onNew = actions::onNewTab)
            }
        }
        item(key = "settings") {
            Box(modifier = Modifier.fillMaxWidth().clickable(onClick = actions::onOpenSettings)) {
                SessionLine(
                    mark = {
                        Icon(
                            Icons.Rounded.Settings,
                            contentDescription = null,
                            tint = palette.unknown,
                            modifier = Modifier.size(14.dp),
                        )
                    },
                    text = "Settings",
                    color = palette.unknown,
                )
            }
        }
    }
}

/**
 * A session's line: a tap goes to it; a long press lifts it to drag, and released where it was, opens its menu, as a
 * card of the grid does. Remote lines, whose order is shared, only open the menu.
 */
@Composable
private fun SessionRow(card: TabCard, reorder: SessionListReorder, actions: TabsGridActions, onSelect: () -> Unit) {
    val palette = herdrStatusColors()
    val dragging = reorder.draggingId == card.id
    val dropColor = palette.text
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    val slopPx = with(LocalDensity.current) { 8.dp.toPx() }
    DisposableEffect(card.id) { onDispose { reorder.release(card.id) } }
    Box(
        modifier = Modifier
            .then(if (dragging) Modifier.zIndex(1f) else Modifier)
            .graphicsLayer {
                val moved = reorder.translationOf(card.id)
                translationX = moved.x
                translationY = moved.y
            }
            .fillMaxWidth()
            // where the dragged line would land: a bar above or below this line
            .drawWithContent {
                drawContent()
                val target = reorder.target?.takeIf { it.id == card.id } ?: return@drawWithContent
                val y = if (target.after) size.height else 0f
                drawLine(dropColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
            }
            .background(if (card.current || dragging) palette.focusedRow else Color.Transparent)
            .onGloballyPositioned { coords = it }
            .pointerInput(card.id) { detectTapGestures(onTap = { onSelect() }) }
            .pointerInput(card.id, card.remote) {
                var travelled = 0f
                detectDragGesturesAfterLongPress(
                    onDragStart = { at ->
                        travelled = 0f
                        if (card.remote) menuOpen = true else reorder.start(card.id, card.kind == TabKind.Terminal, coords, at)
                    },
                    onDrag = { change, amount ->
                        change.consume()
                        travelled += amount.getDistance()
                        if (!card.remote) reorder.move(coords, change.position)
                    },
                    onDragEnd = {
                        // held without moving: the menu, not a drop
                        if (travelled < slopPx) {
                            reorder.cancel()
                            menuOpen = true
                        } else {
                            reorder.drop()
                        }
                    },
                    onDragCancel = { reorder.cancel() },
                )
            },
    ) {
        SessionLine(
            mark = {
                if (card.kind == TabKind.Browser || card.kind == TabKind.Desktop) {
                    Icon(
                        if (card.kind == TabKind.Browser) Icons.Default.Language else Icons.Default.DesktopWindows,
                        contentDescription = null,
                        tint = palette.unknown,
                        modifier = Modifier.size(14.dp),
                    )
                } else {
                    card.status?.let { StatusMark(it) }
                }
            },
            text = card.title,
            color = palette.text,
        )
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            if (card.kind == TabKind.Terminal && !card.remote) {
                DropdownMenuItem(text = { Text("Rename") }, onClick = {
                    menuOpen = false
                    actions.onRenameTab(card.id)
                })
            }
            if (card.kind == TabKind.Terminal || card.kind == TabKind.Browser) {
                DropdownMenuItem(text = { Text("Float") }, onClick = {
                    menuOpen = false
                    actions.onFloatTab(card.id)
                })
            }
            DropdownMenuItem(text = { Text("Close") }, onClick = {
                menuOpen = false
                actions.onCloseTab(card.id)
            })
        }
    }
}

/** The key of [group]'s heading in the list. */
private fun groupKey(group: String) = "group:$group"

/**
 * A space's heading: a tap folds it, or opens it; a long press lifts it to drag among the other spaces, which, as the
 * sessions, only move on drop.
 */
@Composable
private fun GroupHeading(group: String, folded: Boolean, reorder: SessionListReorder, onToggle: () -> Unit) {
    val palette = herdrStatusColors()
    val key = groupKey(group)
    val dragging = reorder.draggingId == key
    val dropColor = palette.text
    // the tap is set up once: it calls the latest, which knows whether the space is folded now
    val toggle by rememberUpdatedState(onToggle)
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    DisposableEffect(key) { onDispose { reorder.release(key) } }
    Box(
        modifier = Modifier
            .then(if (dragging) Modifier.zIndex(1f) else Modifier)
            .graphicsLayer {
                val moved = reorder.translationOf(key)
                translationX = moved.x
                translationY = moved.y
            }
            .fillMaxWidth()
            // where the dragged space would land: a bar above this heading
            .drawWithContent {
                drawContent()
                if (dragging || reorder.groupTarget?.before != group) return@drawWithContent
                drawLine(dropColor, Offset.Zero, Offset(size.width, 0f), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
            }
            .background(if (dragging) palette.focusedRow else Color.Transparent)
            .onGloballyPositioned { coords = it }
            .pointerInput(key) { detectTapGestures(onTap = { toggle() }) }
            .pointerInput(key) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { at -> reorder.startGroup(group, coords, at) },
                    onDrag = { change, _ ->
                        change.consume()
                        reorder.move(coords, change.position)
                    },
                    onDragEnd = { reorder.drop() },
                    onDragCancel = { reorder.cancel() },
                )
            },
    ) {
        Text(
            (if (folded) "▸ " else "▾ ") + group,
            modifier = Modifier.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 4.dp),
            color = palette.unknown,
            fontFamily = herdrFont(),
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The last line: a new session, or on a server without skiff, the grid's choice of a terminal, SFTP or Git tab. */
@Composable
private fun NewSessionRow(addOptions: TabAddOptions, onNew: (TabType) -> Unit) {
    val palette = herdrStatusColors()
    var menuOpen by remember { mutableStateOf(false) }
    // a little apart from the sessions
    Box(modifier = Modifier.padding(top = 8.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { if (addOptions.sessionsOnly) onNew(TabType.Terminal) else menuOpen = true },
        ) {
            SessionLine(
                mark = { Text("+", color = palette.unknown, fontFamily = herdrFont(), fontSize = 14.sp) },
                text = if (addOptions.sessionsOnly) "New session" else "New tab",
                color = palette.unknown,
            )
        }
        AddTabMenu(
            expanded = menuOpen,
            onDismiss = { menuOpen = false },
            canAddSftp = addOptions.canAddSftp,
            canAddGit = addOptions.canAddGit,
            onAdd = onNew,
        )
    }
}

/**
 * One line of the list: a fixed width for the mark, so the names line up whatever the state, then the text. The mark's
 * height is its own: a mark in the text's font (the "+") then lines up with the text, which a box shorter than the
 * line, with a larger font scale, would push down.
 */
@Composable
private fun SessionLine(mark: @Composable () -> Unit, text: String, color: Color) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(modifier = Modifier.width(18.dp), contentAlignment = Alignment.Center) { mark() }
        Text(text, color = color, fontFamily = herdrFont(), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Where a dragged space would land: before the space [before], or after them all when it is null. */
private data class GroupDropTarget(val before: String?)

/**
 * Drag-to-move for the list, as [TabReorderState] is for the grid: the dragged line follows the pointer and nothing
 * else moves; it only marks the [target] it would land above or below. The model only changes on drop. A terminal's
 * line taken past the list's right edge, onto the terminal beside it, is [floating] instead: dropped there, it floats.
 * A space's heading dragged the same way marks the [groupTarget] where the space would go.
 */
private class SessionListReorder(private val listState: LazyListState) {
    /** The list's viewport. Drag positions arrive relative to the line and are converted through it. */
    var viewport: LayoutCoordinates? = null

    /** Session ids in display order. Refreshed on every composition. */
    var knownIds: List<String> = emptyList()

    /** Reports a drop to the model. Refreshed on every composition. */
    var onMove: (id: String, targetId: String, after: Boolean) -> Unit = { _, _, _ -> }

    /** Floats the session dropped past the right edge. Refreshed on every composition. */
    var onFloat: (id: String) -> Unit = {}

    /** The spaces in display order. Refreshed on every composition. */
    var knownGroups: List<String> = emptyList()

    /** Reports a space dropped among the others, with the order it leaves. Refreshed on every composition. */
    var onArrangeGroups: (order: List<String>) -> Unit = {}

    var draggingId by mutableStateOf<String?>(null)
        private set

    var target by mutableStateOf<DropTarget?>(null)
        private set

    /** The dragged line is past the list's right edge: dropped, it floats. */
    var floating by mutableStateOf(false)
        private set

    var groupTarget by mutableStateOf<GroupDropTarget?>(null)
        private set

    /** The space whose heading is dragged. */
    private var draggingGroup: String? = null
    private var startGroups: List<String> = emptyList()
    private var startIds: List<String> = emptyList()
    private var floatable = false
    private var pointer by mutableStateOf(Offset.Zero)
    private var start = Offset.Zero

    fun start(id: String, floatable: Boolean, source: LayoutCoordinates?, at: Offset) {
        val position = toViewport(source, at) ?: return
        draggingId = id
        startIds = knownIds
        this.floatable = floatable
        start = position
        pointer = position
        target = null
        floating = false
    }

    fun startGroup(group: String, source: LayoutCoordinates?, at: Offset) {
        val position = toViewport(source, at) ?: return
        draggingId = groupKey(group)
        draggingGroup = group
        startGroups = knownGroups
        floatable = false
        start = position
        pointer = position
        target = null
        groupTarget = null
        floating = false
    }

    fun move(source: LayoutCoordinates?, at: Offset) {
        val id = draggingId ?: return
        pointer = toViewport(source, at) ?: return
        draggingGroup?.let { group ->
            groupTarget = groupTargetUnderPointer(id, group)
            return
        }
        floating = floatable && pointer.x > (viewport?.size?.width ?: Int.MAX_VALUE)
        target = if (floating) null else targetUnderPointer(id)
    }

    fun translationOf(id: String): Offset = if (id == draggingId) pointer - start else Offset.Zero

    /** Ends the drag. Floats the session past the edge, or reports the drop when there is a target and the session set is unchanged. */
    fun drop() {
        val id = draggingId ?: return
        draggingGroup?.let { group ->
            val order = groupTarget?.takeIf { knownGroups == startGroups }?.let { arranged(group, it) }
            reset()
            if (order != null) onArrangeGroups(order)
            return
        }
        val float = floating
        val dropped = target?.takeIf { knownIds.toSet() == startIds.toSet() && it.id in knownIds }
        reset()
        if (float) onFloat(id) else if (dropped != null) onMove(id, dropped.id, dropped.after)
    }

    fun cancel() = reset()

    /** Ends the drag if [id] is the one being dragged, e.g. its line left composition mid-drag. */
    fun release(id: String) {
        if (draggingId == id) reset()
    }

    /**
     * The other line nearest the dragged line's middle; over a heading, the line lands by the closest, and so moves
     * to that space. It lands after that line when its middle is below that line's middle.
     */
    private fun targetUnderPointer(id: String): DropTarget? {
        val layout = listState.layoutInfo.visibleItemsInfo
        val dragged = layout.firstOrNull { it.key == id } ?: return null
        val middle = dragged.offset + (pointer.y - start.y) + dragged.size / 2f
        val lines = layout.filter { it.key != id && it.key in knownIds }
        val nearest = lines.minByOrNull { abs(it.offset + it.size / 2f - middle) } ?: return null
        return DropTarget(nearest.key as String, after = middle > nearest.offset + nearest.size / 2f)
    }

    /**
     * Before the first other heading below the dragged one's middle or, with none in sight below, after the space of
     * the last one above it; none where the space already is.
     */
    private fun groupTargetUnderPointer(key: String, group: String): GroupDropTarget? {
        val layout = listState.layoutInfo.visibleItemsInfo
        val dragged = layout.firstOrNull { it.key == key } ?: return null
        val middle = dragged.offset + (pointer.y - start.y) + dragged.size / 2f
        val others = knownGroups - group
        val byKey = others.associateBy(::groupKey)
        val headings = layout.filter { it.key in byKey }
        val below = headings.firstOrNull { it.offset + it.size / 2f > middle }
        val before = if (below != null) {
            byKey.getValue(below.key as String)
        } else {
            val above = headings.lastOrNull() ?: return null
            others.getOrNull(others.indexOf(byKey.getValue(above.key as String)) + 1)
        }
        return GroupDropTarget(before).takeIf { arranged(group, it) != knownGroups }
    }

    /** The spaces with [group] moved to [target]. */
    private fun arranged(group: String, target: GroupDropTarget): List<String> {
        val others = knownGroups - group
        val at = target.before?.let { others.indexOf(it) }?.takeIf { it >= 0 } ?: others.size
        return others.toMutableList().apply { add(at, group) }
    }

    private fun reset() {
        draggingId = null
        target = null
        floating = false
        startIds = emptyList()
        draggingGroup = null
        groupTarget = null
        startGroups = emptyList()
    }

    private fun toViewport(source: LayoutCoordinates?, at: Offset): Offset? {
        val list = viewport ?: return null
        if (source == null || !source.isAttached) return null
        return list.localPositionOf(source, at)
    }
}
