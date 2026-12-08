package com.mrndtvndv.term

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The skiff session [name] (its zmx name) of the server [serverId], in a window of its own. */
data class SessionWindow(val serverId: String, val name: String)

/**
 * The skiff sessions' own windows ([SessionActivity]): each one a task of its own, in the recents with the session's
 * name and screen, switched to as the apps are.
 */
class SessionWindows {
    private val _visible = MutableStateFlow<Set<SessionWindow>>(emptySet())

    /** Those on screen now. */
    val visible: StateFlow<Set<SessionWindow>> = _visible.asStateFlow()

    fun shown(window: SessionWindow) = _visible.update { it + window }

    fun hidden(window: SessionWindow) = _visible.update { it - window }

    /** Opens [window], or brings it to the front: one task per session, found by its address. */
    fun open(context: Context, window: SessionWindow) {
        context.startActivity(Intent(context, SessionActivity::class.java).setData(window.uri))
    }
}

private const val SCHEME = "termarchy-session"

/** Tells the windows apart: the system finds a session's task by it (documentLaunchMode intoExisting). */
val SessionWindow.uri: Uri
    get() = Uri.Builder().scheme(SCHEME).authority("skiff").appendPath(serverId).appendPath(name).build()

/** The window that [uri] opens, if it is one. */
fun sessionWindowOf(uri: Uri?): SessionWindow? {
    if (uri?.scheme != SCHEME) return null
    val path = uri.pathSegments
    return if (path.size == 2) SessionWindow(path[0], path[1]) else null
}
