package com.mrndtvndv.term.ui.workspace

import com.mrndtvndv.term.skiff.SkiffSession
import org.junit.Assert.assertEquals
import org.junit.Test

class SkiffReaderTest {
    private fun session(name: String, focused: Long? = null) = SkiffSession(name = name, focused = focused)

    @Test
    fun showsThoseFocusedBeforeTheLatest() {
        val sessions = listOf(session("a", 10), session("b", 40), session("c", 30), session("d", 20))
        assertEquals(listOf("c", "d"), readerTiles(emptyList(), sessions, 2))
    }

    @Test
    fun withoutFocusTheListOrderFills() {
        val sessions = listOf(session("a"), session("b", 5), session("c"), session("d"))
        assertEquals(listOf("a", "c", "d"), readerTiles(emptyList(), sessions, 3))
    }

    @Test
    fun theSessionLeftBehindTakesThePlaceOfTheOneTakenUp() {
        // b in use elsewhere, c and d here; then c is taken up there
        val before = readerTiles(emptyList(), listOf(session("b", 40), session("c", 30), session("d", 20)), 2)
        assertEquals(listOf("c", "d"), before)
        val after = readerTiles(before, listOf(session("b", 40), session("c", 50), session("d", 20)), 2)
        assertEquals(listOf("b", "d"), after)
    }

    @Test
    fun aSessionTakenUpFromOutsideReplacesTheOldest() {
        val sessions = listOf(session("a", 10), session("b", 40), session("c", 30), session("d", 20))
        val before = readerTiles(emptyList(), sessions, 2)
        assertEquals(listOf("c", "d"), before)
        // a, not shown here, taken up: b comes in where d, now the oldest, was
        val after = readerTiles(before, sessions.map { if (it.name == "a") session("a", 50) else it }, 2)
        assertEquals(listOf("c", "b"), after)
    }

    @Test
    fun fewerSessionsLeaveTilesEmpty() {
        assertEquals(listOf("b", null), readerTiles(emptyList(), listOf(session("a", 2), session("b", 1)), 2))
    }
}
