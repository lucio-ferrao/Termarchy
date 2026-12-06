package com.mrndtvndv.term.display

import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.security.MessageDigest

/** A message from the page: [text] for a text frame, else [binary]. */
internal class PageMessage(val text: String?, val binary: ByteArray?)

/**
 * The server end of a WebSocket (RFC 6455) whose handshake was already answered, for the page of the display: text
 * and binary messages, ping answered with pong, close answered with close. One thread reads ([receive]); any thread
 * sends, one frame at a time.
 */
internal class DisplayWebSocket(private val socket: Socket, input: InputStream) : Closeable {
    private val input = BufferedInputStream(input)
    private val output = BufferedOutputStream(socket.getOutputStream())
    private val writeLock = Any()

    fun sendText(text: String) = send(OP_TEXT, text.toByteArray(Charsets.UTF_8))

    fun sendBinary(data: ByteArray) = send(OP_BINARY, data)

    private fun send(opcode: Int, payload: ByteArray) {
        synchronized(writeLock) {
            output.write(0x80 or opcode)
            when {
                payload.size < 126 -> output.write(payload.size)
                payload.size < 65_536 -> {
                    output.write(126)
                    output.write(payload.size ushr 8)
                    output.write(payload.size and 0xff)
                }
                else -> {
                    output.write(127)
                    for (shift in 56 downTo 0 step 8) output.write((payload.size.toLong() ushr shift).toInt() and 0xff)
                }
            }
            output.write(payload)
            output.flush()
        }
    }

    /** The next message, or null once the page closed the connection. */
    fun receive(): PageMessage? {
        var opcode = -1
        var message = ByteArray(0)
        while (true) {
            val first = input.read()
            if (first < 0) return null
            val second = readByte()
            val fin = first and 0x80 != 0
            val frameOpcode = first and 0x0f
            if (second and 0x80 == 0) throw IOException("Unmasked frame from the page")
            val length = when (val short = second and 0x7f) {
                126 -> (readByte() shl 8) or readByte()
                127 -> {
                    var long = 0L
                    repeat(8) { long = (long shl 8) or readByte().toLong() }
                    if (long > MAX_MESSAGE) throw IOException("Frame too long") else long.toInt()
                }
                else -> short
            }
            if (message.size + length > MAX_MESSAGE) throw IOException("Message too long")
            val mask = ByteArray(4).also(::readFully)
            val payload = ByteArray(length).also(::readFully)
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            when (frameOpcode) {
                OP_CLOSE -> {
                    runCatching { send(OP_CLOSE, ByteArray(0)) }
                    return null
                }
                OP_PING -> send(OP_PONG, payload)
                OP_PONG -> Unit
                else -> {
                    if (frameOpcode != OP_CONTINUATION) opcode = frameOpcode
                    message += payload
                    if (fin) {
                        return if (opcode == OP_TEXT) {
                            PageMessage(message.toString(Charsets.UTF_8), null)
                        } else {
                            PageMessage(null, message)
                        }
                    }
                }
            }
        }
    }

    private fun readByte(): Int = input.read().also { if (it < 0) throw EOFException() }

    private fun readFully(buffer: ByteArray) {
        var at = 0
        while (at < buffer.size) {
            val read = input.read(buffer, at, buffer.size - at)
            if (read < 0) throw EOFException()
            at += read
        }
    }

    override fun close() {
        runCatching { socket.close() }
    }

    companion object {
        private const val OP_CONTINUATION = 0
        private const val OP_TEXT = 1
        private const val OP_BINARY = 2
        private const val OP_CLOSE = 8
        private const val OP_PING = 9
        private const val OP_PONG = 10

        /** The page sends only its tiles' sizes and the terminals' answers: small. */
        private const val MAX_MESSAGE = 1 shl 20

        /** The answer to the page's Sec-WebSocket-Key. */
        fun acceptKey(key: String): String = Base64.encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
            Base64.NO_WRAP,
        )
    }
}
