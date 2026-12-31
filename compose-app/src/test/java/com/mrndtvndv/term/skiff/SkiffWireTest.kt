package com.mrndtvndv.term.skiff

import org.junit.Assert.assertEquals
import org.junit.Test

class SkiffWireTest {
    @Test
    fun decodesSessionsWithTheirSpaceAndState() {
        val line = """{"sessions":[""" +
            """{"name":"projeto","space":"casa","title":"Projeto","state":"ready","since":1794445637312,"cwd":"/home/user/projeto"},""" +
            """{"name":"build","space":null,"state":"idle","since":null,"cwd":null,"clients":2}]}"""
        assertEquals(
            listOf(
                SkiffSession(
                    name = "projeto",
                    space = "casa",
                    title = "Projeto",
                    state = SkiffSessionState.Ready,
                    since = 1794445637312,
                    cwd = "/home/user/projeto",
                ),
                SkiffSession(name = "build"),
            ),
            SkiffWire.decode(line),
        )
    }

    @Test
    fun decodesTheAskingState() {
        assertEquals(
            SkiffSessionState.Asking,
            SkiffWire.decode("""{"sessions":[{"name":"x","state":"asking"}]}""").single().state,
        )
    }
}
