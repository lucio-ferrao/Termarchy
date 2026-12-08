package com.mrndtvndv.term.display

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream

/**
 * The frames between the display of Viewarchy and a window open for one of its tiles, both ways over the socket
 * [WindowsProvider] opens: the type (one byte), the payload's length (four, big-endian) and the payload. [BYTES]
 * carries the terminal's screen one way and what is typed the other; [JSON] the rest: the session's size and a reset
 * one way, the tile's new size ({"type":"resize","cols":…,"rows":…}) the other.
 */
internal object WindowFrames {
    const val BYTES = 0
    const val JSON = 1
    private const val HEADER = 5
    private const val MAX = 16 shl 20

    fun write(output: OutputStream, type: Int, data: ByteArray, offset: Int = 0, length: Int = data.size) {
        val frame = ByteArray(HEADER + length)
        frame[0] = type.toByte()
        for (i in 0 until 4) frame[1 + i] = (length ushr (24 - 8 * i)).toByte()
        System.arraycopy(data, offset, frame, HEADER, length)
        synchronized(output) {
            output.write(frame)
            output.flush()
        }
    }

    /** The next frame, or null once the other end closed. */
    fun read(input: DataInputStream): Pair<Int, ByteArray>? {
        val type = input.read()
        if (type < 0) return null
        val length = input.readInt()
        if (length !in 0..MAX) throw IOException("Frame too long")
        return type to ByteArray(length).also(input::readFully)
    }
}
