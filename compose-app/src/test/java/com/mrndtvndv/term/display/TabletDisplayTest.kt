package com.mrndtvndv.term.display

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TabletDisplayTest {
    private val sessions = listOf("a", "b", "c", "d")

    @Test
    fun showsThoseWorkedInBeforeTheOneOnScreen() {
        assertEquals(listOf("c", "d"), displayTiles(emptyList(), sessions, listOf("b", "c", "d", "a"), "b", 2))
    }

    @Test
    fun withoutHistoryTheListOrderFills() {
        assertEquals(listOf("a", "c", "d"), displayTiles(emptyList(), sessions, emptyList(), "b", 3))
    }

    @Test
    fun theSessionLeftBehindTakesThePlaceOfTheOneTakenUp() {
        // b on the phone, c and d here; then c is taken up on the phone
        val before = displayTiles(emptyList(), sessions, listOf("b", "c", "d"), "b", 2)
        assertEquals(listOf("c", "d"), before)
        val after = displayTiles(before, sessions, listOf("b", "c", "d"), "c", 2)
        assertEquals(listOf("b", "d"), after)
    }

    @Test
    fun sessionsGoneFromTheListAreLeftOut() {
        assertEquals(listOf("d", "a"), displayTiles(emptyList(), sessions, listOf("x", "d"), null, 2))
    }

    @Test
    fun fewerSessionsLeaveTilesEmpty() {
        assertEquals(listOf("b", null), displayTiles(emptyList(), listOf("a", "b"), emptyList(), "a", 2))
    }

    @Test
    fun framesCarryTheTileAndItsGeneration() {
        val frame = frame(2, 70_000, byteArrayOf(9, 8, 7), 1, 2)
        assertEquals(2, frame[0].toInt())
        assertEquals(70_000, readGeneration(frame))
        assertArrayEquals(byteArrayOf(8, 7), frame.copyOfRange(FRAME_HEADER, frame.size))
    }
}
