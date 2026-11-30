package com.mrndtvndv.term.ui.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mrndtvndv.term.data.prefs.AppSettings
import com.mrndtvndv.term.server.TerminalEntry
import com.mrndtvndv.term.skiff.SkiffSession
import com.mrndtvndv.term.skiff.shownName
import com.mrndtvndv.term.ui.keyboard.ModifierKeys
import com.mrndtvndv.term.workspace.Tab
import com.termux.terminal.TerminalSession
import com.termux.terminal.compose.TerminalImeController

/**
 * A read-only screen (`ServerConfig.skiffReaderTiles`), for a tablet beside the phone: the skiff sessions worked in
 * before the one in use on another device (the latest `skiff focus`), side by side, shown and never typed in. When
 * another session is taken up there, the one left behind comes here in its place. Each session shown here takes the
 * size of its tile (`skiff lead`).
 */
@Suppress("LongParameterList")
@Composable
fun SkiffReaderScreen(
    count: Int,
    sessions: List<SkiffSession>,
    tabs: List<Tab.Terminal>,
    terminals: Map<String, TerminalEntry>,
    settings: AppSettings,
    appearance: TerminalAppearance,
    paneCallbacks: (TerminalSession) -> TerminalPaneCallbacks,
    onLead: (String) -> Unit,
) {
    val placement = remember { ReaderPlacement() }
    val names = placement.next(sessions, count)
    val byName = sessions.associateBy { it.name }
    val tabOf = tabs.associateBy { it.skiffSession }
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        val tile: @Composable (Modifier, String?) -> Unit = { modifier, name ->
            val entry = tabOf[name]?.let { terminals[it.id] }
            ReaderTile(
                session = name?.let(byName::get),
                entry = entry,
                settings = settings,
                appearance = appearance,
                paneCallbacks = paneCallbacks,
                onLead = onLead,
                modifier = modifier,
            )
        }
        // side by side on a wide screen, one above the other on a tall one
        if (maxWidth > maxHeight) {
            Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(READER_GAP)) {
                names.forEach { tile(Modifier.weight(1f).fillMaxHeight(), it) }
            }
        } else {
            Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(READER_GAP)) {
                names.forEach { tile(Modifier.weight(1f).fillMaxWidth(), it) }
            }
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun ReaderTile(
    session: SkiffSession?,
    entry: TerminalEntry?,
    settings: AppSettings,
    appearance: TerminalAppearance,
    paneCallbacks: (TerminalSession) -> TerminalPaneCallbacks,
    onLead: (String) -> Unit,
    modifier: Modifier,
) {
    Column(modifier = modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(FLOATING_TITLE)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = session?.shownName.orEmpty(),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            session?.let { StatusMark(it.state.asHerdr) }
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (session != null && entry != null) {
                // a new terminal (a new connection) leads again
                LaunchedEffect(session.name, entry.session) { onLead(session.name) }
                ReadOnlyTerminal(entry.session, settings, appearance, paneCallbacks(entry.session))
            }
        }
    }
}

/** A terminal that is only looked at: no keyboard, and the session never gets what is done on it. */
@Composable
private fun ReadOnlyTerminal(
    session: TerminalSession,
    settings: AppSettings,
    appearance: TerminalAppearance,
    callbacks: TerminalPaneCallbacks,
) {
    val modifierKeys = remember { ModifierKeys() }
    val imeController = remember(session) { TerminalImeController() }
    TerminalCanvas(
        session = session,
        settings = settings.copy(autoShowKeyboardOnTap = false),
        typeface = appearance.typeface,
        fontSizeRange = appearance.fontSizeRange,
        onFontSizeChange = { size -> callbacks.onUpdateSettings { it.copy(fontSize = size) } },
        modifierKeys = modifierKeys,
        onUploadMedia = {},
        onUploadFile = {},
        onOpenUrl = callbacks.onOpenUrl,
        isTerminalActive = false,
        imeController = imeController,
        wallpaperConfig = appearance.wallpaper,
        modifier = Modifier.fillMaxSize(),
    )
}

/** Which session each tile shows, kept from one list to the next so that the sessions shown stay in their places. */
internal class ReaderPlacement {
    private var tiles: List<String?> = emptyList()

    fun next(sessions: List<SkiffSession>, count: Int): List<String?> =
        readerTiles(tiles, sessions, count).also { tiles = it }
}

/**
 * The sessions of [count] tiles: those focused most recently but the latest, in use on another device, and after them
 * the others in list order. A session still among them keeps its tile from [previous]; one coming in takes a free one.
 */
internal fun readerTiles(previous: List<String?>, sessions: List<SkiffSession>, count: Int): List<String?> {
    val inUse = sessions.filter { it.focused != null }.maxByOrNull { it.focused ?: Long.MIN_VALUE }?.name
    val wanted = sessions.withIndex()
        .filter { it.value.name != inUse }
        .sortedWith(compareByDescending<IndexedValue<SkiffSession>> { it.value.focused ?: Long.MIN_VALUE }.thenBy { it.index })
        .take(count)
        .map { it.value.name }
    val kept = List(count) { previous.getOrNull(it)?.takeIf { name -> name in wanted } }
    val incoming = wanted.filter { it !in kept }.iterator()
    return kept.map { it ?: if (incoming.hasNext()) incoming.next() else null }
}

private val READER_GAP = 4.dp
