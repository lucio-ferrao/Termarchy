package com.mrndtvndv.term.server

import com.mrndtvndv.term.domain.ServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerMatchTest {
    private val oliveira = ServerConfig(id = "o", label = "Oliveira", host = "oliveira.example.org")
    private val servidor = ServerConfig(id = "s", label = "Servidor", host = "10.0.0.4")
    private val ola = ServerConfig(id = "a", label = "Olá", host = "ola.example")
    private val local = ServerConfig(id = "l", label = "oliveira local", isLocal = true)
    private val saved = listOf(oliveira, servidor, ola, local)

    @Test
    fun byNameOrHostIgnoringCase() {
        assertEquals(oliveira, matchServer("OLIVEIRA", saved))
        assertEquals(servidor, matchServer("10.0.0.4", saved))
    }

    @Test
    fun accentsDoNotMatter() {
        assertEquals(ola, matchServer("ola", saved))
    }

    @Test
    fun aPrefixWhenOnlyOneServerHasIt() {
        assertEquals(servidor, matchServer("ser", saved))
        assertNull("oliveira and ola", matchServer("ol", saved))
    }

    @Test
    fun anExactNameWinsOverPrefixes() {
        val oliveiraNorte = ServerConfig(id = "n", label = "Oliveira norte", host = "norte")
        assertEquals(oliveira, matchServer("oliveira", saved + oliveiraNorte))
    }

    @Test
    fun theLocalTerminalAndNothingAreNoMatch() {
        assertNull(matchServer("local", saved))
        assertNull(matchServer("  ", saved))
    }
}
