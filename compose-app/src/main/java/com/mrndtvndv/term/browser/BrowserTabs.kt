package com.mrndtvndv.term.browser

import com.mrndtvndv.term.server.ServerCoordinatorAccess
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

/**
 * The tabs of each server's browser ([cdpPages]), listed beside its skiff sessions: asked again every few seconds
 * while some window shows them. Null while not known: the server not connected, or no browser there.
 */
class BrowserTabs(private val servers: ServerCoordinatorAccess) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val byServer = ConcurrentHashMap<String, StateFlow<List<CdpPage>?>>()

    fun pages(serverId: String): StateFlow<List<CdpPage>?> = byServer.getOrPut(serverId) {
        flow {
            while (true) {
                val ssh = servers.getServer(serverId)?.sshSession
                emit(ssh?.let { runCatching { cdpPages(it) }.getOrNull() })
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
