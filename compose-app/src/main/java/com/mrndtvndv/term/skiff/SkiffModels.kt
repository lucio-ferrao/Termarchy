package com.mrndtvndv.term.skiff

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What the agent in a session is doing, as the skiff plugin for Claude Code reports it. */
@Serializable
enum class SkiffSessionState {
    @SerialName("idle") Idle,
    @SerialName("working") Working,
    /** Waiting for an answer, such as a permission. */
    @SerialName("asking") Asking,
    /** Finished, and nobody has looked at the session since. */
    @SerialName("ready") Ready,
}

/** A persistent zmx session on the server, as `skiff watch` lists it. */
@Serializable
data class SkiffSession(
    /** The zmx name: it only identifies the session, and never changes. */
    val name: String,
    val space: String? = null,
    /** The name given to it, shown instead of [name]. */
    val title: String? = null,
    val state: SkiffSessionState = SkiffSessionState.Idle,
    /** When the state last changed, in Unix milliseconds. */
    val since: Long? = null,
    val cwd: String? = null,
    /** "password" while the program in it reads a line without showing it, as a password prompt does. */
    val input: String? = null,
    /** When an agent last typed into it (`skiff run`, `skiff send`), in Unix milliseconds: it floats then. */
    val shown: Long? = null,
    /**
     * When a device last put it on screen to work in it (`skiff focus`), in Unix milliseconds: a read-only screen
     * shows the sessions focused before the latest.
     */
    val focused: Long? = null,
    /** The link to the Claude conversation in it on claude.ai, to go on with it in the Claude app. */
    @SerialName("claude_url") val claudeUrl: String? = null,
)

/** The list `skiff watch` writes: the sessions, and the spaces shown folded, their sessions hidden. */
@Serializable
internal data class SkiffSnapshot(val sessions: List<SkiffSession>, val collapsed: List<String> = emptyList())

enum class SkiffPhase { Connecting, Live, Unavailable, Closed }

data class SkiffState(
    val phase: SkiffPhase = SkiffPhase.Connecting,
    val sessions: List<SkiffSession> = emptyList(),
    /** Spaces folded, here or in `skiff ui`: their sessions are hidden. */
    val collapsed: Set<String> = emptySet(),
    /** Why the list is not live, for the user. */
    val error: String? = null,
)

val SkiffSession.shownName: String get() = title ?: name

internal object SkiffWire {
    private val json = Json { ignoreUnknownKeys = true }

    fun decode(line: String): SkiffSnapshot = json.decodeFromString<SkiffSnapshot>(line)
}
