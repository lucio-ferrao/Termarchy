package com.mrndtvndv.term.ui.browser

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrndtvndv.term.AppContainer
import com.mrndtvndv.term.ui.workspace.FLOATING_TITLE
import com.mrndtvndv.term.ui.workspace.FloatingTerminal

/**
 * A tab of [serverId]'s browser floating over the terminal, as a session does: the page live ([BrowserPageView]), its
 * title above with a keyboard that types straight into the page ([PageTyping]), and a close button. No address nor
 * field: those are in the tab's own window. It closes when the tab does.
 */
@Composable
fun FloatingBrowser(serverId: String, pageId: String, container: AppContainer, onClose: () -> Unit) {
    val pages by container.browserTabs.pages(serverId).collectAsStateWithLifecycle()
    val listed = pages?.firstOrNull { it.id == pageId }
    if (pages != null && listed == null) LaunchedEffect(Unit) { onClose() }
    val page = rememberFollowedPage(serverId, pageId, container)
    val typing = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    FloatingTerminal(
        title = listed?.title?.ifBlank { listed.url } ?: "Browser",
        asking = false,
        onClose = onClose,
        actions = {
            Icon(
                Icons.Default.Keyboard,
                contentDescription = "Type",
                modifier = Modifier
                    .size(FLOATING_TITLE)
                    .clickable {
                        typing.requestFocus()
                        keyboard?.show()
                    }
                    .padding(4.dp),
            )
        },
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            BrowserPageView(page, Modifier.fillMaxSize())
            PageTyping(page, typing)
        }
    }
}

/**
 * The browser tab to float over a window of [serverId]: the one navigated last ([com.mrndtvndv.term.browser.BrowserTabs.navigated]),
 * as an agent drives it, when that was a moment ago; or one set from the sessions list. Closed (set to null), it floats
 * again at the next navigation.
 */
@Composable
fun rememberFloatedBrowserTab(serverId: String, container: AppContainer): MutableState<String?> {
    val floated = remember(serverId) { mutableStateOf<String?>(null) }
    val navigation by container.browserTabs.navigated(serverId).collectAsStateWithLifecycle()
    LaunchedEffect(navigation) {
        val last = navigation ?: return@LaunchedEffect
        if (System.currentTimeMillis() - last.at < NAVIGATION_RECENT_MS) floated.value = last.pageId
    }
    return floated
}

/** A navigation older than this, found as a window opens, does not make its tab float. */
private const val NAVIGATION_RECENT_MS = 60_000L
