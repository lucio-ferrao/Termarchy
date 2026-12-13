package com.mrndtvndv.term.browser

import com.mrndtvndv.term.server.ServerCoordinatorAccess
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

/** Tab [pageId] went to another address (an agent driving it, say), or was opened, at [at] (wall-clock millis). */
data class BrowserNavigation(val pageId: String, val at: Long)

/**
 * The tabs of each server's browser ([cdpPages]), listed beside its skiff sessions: asked again every few seconds
 * while some window shows them. Null while not known: the server not connected, or no browser there. Between two
 * readings, the tab whose address changed, or that came, is the last navigated ([navigated]).
 */
class BrowserTabs(private val servers: ServerCoordinatorAccess) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val byServer = ConcurrentHashMap<String, StateFlow<List<CdpPage>?>>()
    private val navigations = ConcurrentHashMap<String, MutableStateFlow<BrowserNavigation?>>()

    /** The tab of [serverId]'s browser navigated last, while its tabs are read. */
    fun navigated(serverId: String): StateFlow<BrowserNavigation?> = navigationsOf(serverId)

    private fun navigationsOf(serverId: String) = navigations.getOrPut(serverId) { MutableStateFlow(null) }

    fun pages(serverId: String): StateFlow<List<CdpPage>?> = byServer.getOrPut(serverId) {
        flow {
            // each tab's address at the last reading; none before the first, which only sets them
            var addresses: Map<String, String>? = null
            while (true) {
                val ssh = servers.getServer(serverId)?.sshSession
                val listed = ssh?.let { runCatching { cdpPages(it) }.getOrNull() }
                if (listed != null) {
                    val before = addresses
                    val moved = before?.let { listed.firstOrNull { page -> before[page.id] != page.url } }
                    if (moved != null) navigationsOf(serverId).value = BrowserNavigation(moved.id, System.currentTimeMillis())
                    addresses = listed.associate { it.id to it.url }
                }
                emit(listed)
                delay(POLL_MS)
            }
        }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)
    }

    private companion object {
        const val POLL_MS = 3_000L
        const val STOP_AFTER_MS = 5_000L
    }
}
