package com.mrndtvndv.term.ui.workspace

import android.content.Context
import com.mrndtvndv.term.BrowserTab
import com.mrndtvndv.term.RemoteDesktopActivity
import com.mrndtvndv.term.TermApplication
import com.mrndtvndv.term.browser.CdpPage
import com.mrndtvndv.term.browser.closeCdpPage
import com.mrndtvndv.term.domain.ServerConfig
import com.mrndtvndv.term.domain.SshSession
import com.mrndtvndv.term.openBrowserTab
import com.mrndtvndv.term.openRemoteDesktop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** The heading the server's browser tabs are listed under, after the sessions. */
internal const val BROWSER_GROUP = "Browser"

private const val BROWSER_CARD = "browser:"

private const val DESKTOP_CARD = "desktop"

/**
 * O "Ecrã do PC" de um servidor remoto, primeira linha da lista das sessões, sem cabeçalho: um toque abre a sua janela
 * e liga (ou trá-la para a frente, se já está aberta), um toque longo oferece fechá-lo.
 */
internal fun desktopCards(config: ServerConfig?): List<TabCard> =
    if (config == null || config.isLocal) {
        emptyList()
    } else {
        listOf(
            TabCard(
                id = DESKTOP_CARD,
                kind = TabKind.Desktop,
                title = RemoteDesktopActivity.TITLE,
                subtitle = null,
                running = true,
                exitStatus = 0,
                current = false,
                remote = true,
            ),
        )
    }

/**
 * The tabs of the server's browser as lines of the sessions list, under [BROWSER_GROUP]: a tap opens a tab's window, a
 * long press offers to close it. Never dragged among the sessions.
 */
internal fun browserCards(pages: List<CdpPage>?): List<TabCard> = pages.orEmpty().map { page ->
    TabCard(
        id = BROWSER_CARD + page.id,
        kind = TabKind.Browser,
        title = page.title.ifBlank { page.url },
        subtitle = page.url,
        running = true,
        exitStatus = 0,
        current = false,
        remote = true,
        group = BROWSER_GROUP,
    )
}

/**
 * Opens the window of the browser tab that line [cardId] stands for; false for any other line.
 * Também a do "Ecrã do PC".
 */
internal fun openBrowserCard(context: Context, serverId: String, cardId: String): Boolean {
    if (cardId == DESKTOP_CARD) {
        openRemoteDesktop(context, serverId)
        return true
    }
    if (!cardId.startsWith(BROWSER_CARD)) return false
    openBrowserTab(context, BrowserTab(serverId, cardId.removePrefix(BROWSER_CARD)))
    return true
}

/**
 * [actions] for a list with the browser's lines: one tapped opens its window, one floated floats ([onFloat], with the
 * tab's id) and one closed closes the browser's tab.
 */
internal fun withBrowserCards(
    actions: TabsGridActions,
    context: Context,
    serverId: String,
    ssh: SshSession?,
    scope: CoroutineScope,
    onFloat: (pageId: String) -> Unit,
): TabsGridActions = object : TabsGridActions by actions {
    override fun onSelectTab(id: String) {
        if (!openBrowserCard(context, serverId, id)) actions.onSelectTab(id)
    }

    override fun onFloatTab(id: String) {
        if (id.startsWith(BROWSER_CARD)) onFloat(id.removePrefix(BROWSER_CARD)) else actions.onFloatTab(id)
    }

    override fun onCloseTab(id: String) {
        if (id == DESKTOP_CARD) {
            // fecha a ligação; a janela, se aberta, fecha-se com ela
            (context.applicationContext as TermApplication).container.remoteDesktops.close(serverId)
            return
        }
        if (!id.startsWith(BROWSER_CARD)) return actions.onCloseTab(id)
        val connection = ssh ?: return
        scope.launch(Dispatchers.IO) { runCatching { closeCdpPage(connection, id.removePrefix(BROWSER_CARD)) } }
    }

    // the browser's heading is not a space of skiff
    override fun onArrangeGroups(order: List<String>) = actions.onArrangeGroups(order - BROWSER_GROUP)
}
