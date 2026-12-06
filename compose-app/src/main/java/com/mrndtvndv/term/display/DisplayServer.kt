package com.mrndtvndv.term.display

import android.content.res.AssetManager
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * The display's web server on the phone's network: the page and what it loads (from the app's assets), and the
 * WebSocket the page talks over, only with the display's [key]. Only addresses of the local network are answered.
 */
internal class DisplayServer(
    private val assets: AssetManager,
    private val key: String,
    /** Runs the page on its connection's thread, until the page is gone. */
    private val onPage: (DisplayWebSocket) -> Unit,
) {
    @Volatile
    private var serverSocket: ServerSocket? = null

    fun start() {
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(PORT))
        serverSocket = socket
        thread(name = "DisplayServer", isDaemon = true) { accept(socket) }
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun accept(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                return
            }
            thread(name = "DisplayClient", isDaemon = true) {
                try {
                    serve(client)
                } catch (_: IOException) {
                    // the page went away
                } finally {
                    runCatching { client.close() }
                }
            }
        }
    }

    private fun serve(client: Socket) {
        val from = client.inetAddress
        if (!(from.isSiteLocalAddress || from.isLinkLocalAddress || from.isLoopbackAddress)) return
        client.soTimeout = REQUEST_TIMEOUT_MS
        val input = BufferedInputStream(client.getInputStream())
        val request = readRequest(input) ?: return
        if (request.method != "GET") return respond(client, "405 Method Not Allowed")
        if (request.path == "/ws") {
            val pageKey = request.query["key"]
            val socketKey = request.headers["sec-websocket-key"]
            if (pageKey == null || socketKey == null ||
                !MessageDigest.isEqual(pageKey.toByteArray(), key.toByteArray())
            ) {
                return respond(client, "403 Forbidden")
            }
            client.getOutputStream().apply {
                write(
                    ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: ${DisplayWebSocket.acceptKey(socketKey)}\r\n\r\n").toByteArray(),
                )
                flush()
            }
            client.soTimeout = 0
            client.tcpNoDelay = true
            onPage(DisplayWebSocket(client, input))
            return
        }
        val file = FILES[request.path] ?: return respond(client, "404 Not Found")
        val body = assets.open(file.asset).use { it.readBytes() }
        respond(client, "200 OK", file.type, body)
    }

    private fun respond(client: Socket, status: String, type: String = "text/plain", body: ByteArray = ByteArray(0)) {
        client.getOutputStream().apply {
            write(
                ("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                    "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            write(body)
            flush()
        }
    }

    private class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
    )

    /** The request line and the headers, or null when they do not come whole. */
    private fun readRequest(input: InputStream): Request? {
        val lines = mutableListOf<String>()
        val line = StringBuilder()
        var total = 0
        while (true) {
            val byte = input.read()
            if (byte < 0 || ++total > MAX_REQUEST) return null
            when (byte) {
                '\r'.code -> Unit
                '\n'.code -> {
                    if (line.isEmpty()) break
                    lines += line.toString()
                    line.clear()
                }
                else -> line.append(byte.toChar())
            }
        }
        val parts = lines.firstOrNull()?.split(' ') ?: return null
        if (parts.size < 2) return null
        val target = parts[1]
        val query = target.substringAfter('?', "").split('&').filter { '=' in it }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        val headers = lines.drop(1).filter { ':' in it }.associate {
            it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim()
        }
        return Request(parts[0], target.substringBefore('?'), query, headers)
    }

    private class ServedFile(val asset: String, val type: String)

    companion object {
        const val PORT = 7739

        private const val REQUEST_TIMEOUT_MS = 10_000
        private const val MAX_REQUEST = 16 * 1024

        private val FILES = buildMap {
            put("/", ServedFile("display/index.html", "text/html; charset=utf-8"))
            put("/display.js", ServedFile("display/display.js", "text/javascript; charset=utf-8"))
            put("/ghostty-web.js", ServedFile("display/ghostty-web.js", "text/javascript; charset=utf-8"))
            for (font in listOf(
                "JetBrainsMono-Regular.ttf",
                "JetBrainsMono-Bold.ttf",
                "NotoSansSymbols2-Regular.ttf",
                "SymbolsNerdFontMono-Regular.ttf",
            )) {
                put("/fonts/$font", ServedFile("fonts/$font", "font/ttf"))
            }
        }
    }
}
