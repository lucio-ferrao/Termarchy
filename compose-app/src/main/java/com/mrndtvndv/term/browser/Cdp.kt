package com.mrndtvndv.term.browser

import android.util.Base64
import com.mrndtvndv.term.domain.SshSession
import com.mrndtvndv.term.domain.SshStreamChannel
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/*
 * The Chromium the agents drive on the server, through its DevTools protocol on the server's own 127.0.0.1:[CDP_PORT]:
 * each connection a direct-tcpip channel of the SSH connection, so that nothing listens on the phone, where any app
 * could reach it. Several clients may drive the same tab at once: the agent's, and this one.
 */

/** Where the browser takes DevTools connections, on the server. */
const val CDP_PORT = 9222

private const val CDP_HOST = "127.0.0.1"

/** A tab of the browser. */
data class CdpPage(val id: String, val title: String, val url: String)

/** The browser's tabs, as its /json/list has them. */
suspend fun cdpPages(ssh: SshSession): List<CdpPage> {
    val body = httpGet(ssh, "/json/list")
    return Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonArray.mapNotNull { element ->
        val page = element.jsonObject
        if (page.string("type") != "page") return@mapNotNull null
        CdpPage(page.string("id") ?: return@mapNotNull null, page.string("title").orEmpty(), page.string("url").orEmpty())
    }
}

/** Closes the browser's tab [id]. */
suspend fun closeCdpPage(ssh: SshSession, id: String) {
    httpGet(ssh, "/json/close/$id")
}

/** The body of the browser's answer to GET [path], on a connection of its own. */
private suspend fun httpGet(ssh: SshSession, path: String): ByteArray {
    val channel = ssh.openTcpChannel(CDP_HOST, CDP_PORT)
    try {
        channel.write("GET $path HTTP/1.1\r\nHost: $CDP_HOST:$CDP_PORT\r\nConnection: close\r\n\r\n".toByteArray())
        val reader = ChannelReader(channel)
        val status = reader.readLine() ?: throw CdpException("The browser closed the connection")
        if (" 200 " !in "$status ") throw CdpException("The browser answered $status")
        var length = -1
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            val (name, value) = line.split(':', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            if (name.equals("Content-Length", ignoreCase = true)) length = value.trim().toIntOrNull() ?: -1
        }
        return if (length >= 0) reader.readFully(length) else reader.readToEnd()
    } finally {
        channel.close()
    }
}

class CdpException(message: String) : Exception(message)

/**
 * A DevTools session on one tab: [call] for a command and its result; [onEvent] for what the tab tells, on the
 * connection's own coroutine; [onClosed] once the connection ends.
 */
class CdpSession private constructor(
    private val socket: WebSocketClient,
    scope: CoroutineScope,
    private val onEvent: (method: String, params: JsonObject) -> Unit,
    onClosed: () -> Unit,
) {
    private val ids = AtomicInteger(1)
    private val waiting = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()

    init {
        scope.launch(Dispatchers.IO) {
            try {
                while (true) {
                    val text = socket.receive() ?: break
                    dispatch(Json.parseToJsonElement(text).jsonObject)
                }
            } catch (_: Exception) {
                // the connection ended
            } finally {
                waiting.values.forEach { it.completeExceptionally(CdpException("The browser connection closed")) }
                waiting.clear()
                socket.close()
                onClosed()
            }
        }
    }

    private fun dispatch(message: JsonObject) {
        val id = message["id"]?.jsonPrimitive?.intOrNull
        if (id != null) {
            val answer = waiting.remove(id) ?: return
            val error = message["error"]?.jsonObject
            if (error != null) {
                answer.completeExceptionally(CdpException(error.string("message") ?: "CDP error"))
            } else {
                answer.complete(message["result"]?.jsonObject ?: JsonObject(emptyMap()))
            }
            return
        }
        val method = message.string("method") ?: return
        onEvent(method, message["params"]?.jsonObject ?: JsonObject(emptyMap()))
    }

    /** Runs [method] with [params] and returns its result. */
    suspend fun call(method: String, params: JsonObject = JsonObject(emptyMap())): JsonObject {
        val id = ids.getAndIncrement()
        val answer = CompletableDeferred<JsonObject>()
        waiting[id] = answer
        val message = buildJsonObject {
            put("id", id)
            put("method", method)
            put("params", params)
        }
        try {
            socket.send(message.toString())
        } catch (error: Exception) {
            waiting.remove(id)
            throw error
        }
        return answer.await()
    }

    /** Sends [method] without waiting for its result. */
    fun post(scope: CoroutineScope, method: String, params: JsonObject = JsonObject(emptyMap())) {
        scope.launch(Dispatchers.IO) { runCatching { call(method, params) } }
    }

    fun close() = socket.close()

    companion object {
        /** A session on tab [pageId] of the browser. */
        suspend fun open(
            ssh: SshSession,
            pageId: String,
            scope: CoroutineScope,
            onEvent: (method: String, params: JsonObject) -> Unit,
            onClosed: () -> Unit,
        ): CdpSession {
            val channel = ssh.openTcpChannel(CDP_HOST, CDP_PORT)
            val socket = try {
                WebSocketClient.open(channel, "$CDP_HOST:$CDP_PORT", "/devtools/page/$pageId")
            } catch (error: Exception) {
                channel.close()
                throw error
            }
            return CdpSession(socket, scope, onEvent, onClosed)
        }
    }
}

/** A WebSocket's client end over a channel: text messages both ways, pings answered. */
private class WebSocketClient private constructor(private val channel: SshStreamChannel, private val reader: ChannelReader) {
    private val writing = Mutex()
    private val random = SecureRandom()

    @Volatile
    private var closed = false

    suspend fun send(text: String) = sendFrame(OP_TEXT, text.toByteArray())

    /** The next text message, its fragments joined; null once closed. */
    suspend fun receive(): String? {
        var message: java.io.ByteArrayOutputStream? = null
        while (!closed) {
            val first = reader.readByte() ?: return null
            val second = reader.readByte() ?: return null
            val fin = first and 0x80 != 0
            val opcode = first and 0x0f
            var length = (second and 0x7f).toLong()
            if (length == 126L) length = reader.readNumber(2) ?: return null
            if (length == 127L) length = reader.readNumber(8) ?: return null
            val mask = if (second and 0x80 != 0) reader.readFully(4) else null
            if (length > MAX_MESSAGE) throw CdpException("A message of $length bytes from the browser")
            val payload = reader.readFully(length.toInt())
            if (mask != null) payload.indices.forEach { payload[it] = (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
            when (opcode) {
                OP_CLOSE -> return null
                OP_PING -> sendFrame(OP_PONG, payload)
                OP_PONG -> Unit
                OP_TEXT, OP_BINARY, OP_CONTINUATION -> {
                    val into = message ?: java.io.ByteArrayOutputStream().also { message = it }
                    into.write(payload)
                    if (fin) return into.toString(Charsets.UTF_8.name())
                }
            }
        }
        return null
    }

    private suspend fun sendFrame(opcode: Int, payload: ByteArray) = writing.withLock {
        val header = java.io.ByteArrayOutputStream()
        header.write(0x80 or opcode)
        when {
            payload.size < 126 -> header.write(0x80 or payload.size)
            payload.size < 65536 -> {
                header.write(0x80 or 126)
                header.write(payload.size ushr 8)
                header.write(payload.size and 0xff)
            }
            else -> {
                header.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) header.write(((payload.size.toLong() ushr shift) and 0xff).toInt())
            }
        }
        val mask = ByteArray(4).also(random::nextBytes)
        header.write(mask)
        val masked = ByteArray(payload.size) { (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
        channel.write(header.toByteArray() + masked)
    }

    fun close() {
        closed = true
        channel.close()
    }

    companion object {
        private const val OP_CONTINUATION = 0x0
        private const val OP_TEXT = 0x1
        private const val OP_BINARY = 0x2
        private const val OP_CLOSE = 0x8
        private const val OP_PING = 0x9
        private const val OP_PONG = 0xA

        /** The largest message taken: a frame of the screen is a few hundred kilobytes. */
        private const val MAX_MESSAGE = 32L shl 20

        /** Upgrades [channel] to a WebSocket on [path], at [host] (the browser wants an address, not a name). */
        suspend fun open(channel: SshStreamChannel, host: String, path: String): WebSocketClient {
            val key = Base64.encodeToString(ByteArray(16).also(SecureRandom()::nextBytes), Base64.NO_WRAP)
            channel.write(
                ("GET $path HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray(),
            )
            val reader = ChannelReader(channel)
            val status = reader.readLine() ?: throw CdpException("The browser closed the connection")
            if (" 101 " !in "$status ") throw CdpException("The browser answered $status")
            while (true) {
                val line = reader.readLine() ?: throw CdpException("The browser closed the connection")
                if (line.isEmpty()) break
            }
            return WebSocketClient(channel, reader)
        }
    }
}

/** Reads a channel in bytes, lines and runs of a given length. */
private class ChannelReader(private val channel: SshStreamChannel) {
    private val buffer = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0

    private suspend fun fill(): Boolean {
        if (start < end) return true
        val count = channel.read(buffer)
        if (count <= 0) return false
        start = 0
        end = count
        return true
    }

    suspend fun readByte(): Int? = if (fill()) buffer[start++].toInt() and 0xff else null

    suspend fun readNumber(bytes: Int): Long? {
        var value = 0L
        repeat(bytes) { value = (value shl 8) or (readByte() ?: return null).toLong() }
        return value
    }

    suspend fun readFully(count: Int): ByteArray {
        val out = ByteArray(count)
        var at = 0
        while (at < count) {
            if (!fill()) throw CdpException("The browser closed the connection")
            val taken = minOf(count - at, end - start)
            System.arraycopy(buffer, start, out, at, taken)
            start += taken
            at += taken
        }
        return out
    }

    suspend fun readToEnd(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (fill()) {
            out.write(buffer, start, end - start)
            start = end
        }
        return out.toByteArray()
    }

    /** A line without its CRLF; null at the end. */
    suspend fun readLine(): String? {
        val line = java.io.ByteArrayOutputStream()
        while (true) {
            val byte = readByte() ?: return if (line.size() == 0) null else line.toString(Charsets.UTF_8.name())
            if (byte == '\n'.code) return line.toString(Charsets.UTF_8.name()).trimEnd('\r')
            line.write(byte)
        }
    }
}

internal fun JsonObject.string(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull

internal fun JsonObject.number(name: String): Double? = this[name]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
