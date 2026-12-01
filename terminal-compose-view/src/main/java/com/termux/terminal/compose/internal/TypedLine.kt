package com.termux.terminal.compose.internal

/**
 * What the keyboard typed in the current line of the terminal, and the cursor in it, so the keyboard can read the
 * text around its cursor like in a text field (to correct a word it backspaced into, or to know the previous words).
 * The terminal is never asked: this mirrors the insertions, deletions and cursor moves that the keyboard sent. Enter
 * starts a new, empty line; anything else that may change the line without the keyboard (a key of the key bar, a
 * paste, a physical keyboard, the mouse) or a move outside the known text makes it unknown, and then the keyboard
 * reads nothing, as before, until the next Enter.
 *
 * Positions are in UTF-16 units, as the keyboard counts them; [start] is the keyboard's position of the start of the
 * line, set once the keyboard's cursor after the Enter is known.
 */
internal class TypedLine {
    private val text = StringBuilder()
    private var cursor = 0
    private var known = true
    private var start = NO_POSITION

    /** a new input session, or Enter: an empty line from the keyboard's cursor */
    fun newLine() {
        text.setLength(0)
        cursor = 0
        known = true
        start = NO_POSITION
    }

    fun forget() {
        known = false
        text.setLength(0)
        cursor = 0
    }

    fun insert(codePoint: Int) {
        if (!known) return
        when {
            codePoint == '\r'.code || codePoint == '\n'.code -> newLine()
            Character.isISOControl(codePoint) -> forget()
            else -> {
                val chars = Character.toChars(codePoint)
                text.insert(cursor, chars)
                cursor += chars.size
            }
        }
    }

    /** a backspace: before the start of what is known the terminal deletes text not seen here */
    fun deleteBefore() {
        if (!known) return
        if (cursor == 0) return forget()
        val from = text.offsetByCodePoints(cursor, -1)
        text.delete(from, cursor)
        cursor = from
    }

    fun deleteAfter() {
        if (!known) return
        if (cursor == text.length) return forget()
        text.delete(cursor, text.offsetByCodePoints(cursor, 1))
    }

    /** a cursor move of [delta] code points; out of the known text the line is unknown */
    fun move(delta: Int) {
        if (!known || delta == 0) return
        val codePoint = text.codePointCount(0, cursor) + delta
        if (codePoint !in 0..text.codePointCount(0, text.length)) return forget()
        cursor = text.offsetByCodePoints(0, codePoint)
    }

    /**
     * After the keyboard's commands, its cursor is at [keyboardCursor]: the start of a new line is set from it, and a
     * line whose cursor does not match it (a move the mirror got wrong) is no longer known.
     */
    fun sync(keyboardCursor: Int) {
        if (!known) return
        if (start == NO_POSITION) start = keyboardCursor - cursor
        else if (start + cursor != keyboardCursor) forget()
    }

    /** the text between the keyboard's positions [from] and [to], or null when it is not known */
    fun between(from: Int, to: Int): String? {
        if (!known || start == NO_POSITION) return null
        val localFrom = from - start
        val localTo = to - start
        if (localFrom < 0 || localTo > text.length || localFrom > localTo) return null
        return text.substring(localFrom, localTo)
    }

    /** up to [length] UTF-16 units before the cursor; empty when the line is unknown */
    fun before(length: Int): String =
        if (!known || length <= 0) "" else text.substring((cursor - length).coerceAtLeast(0), cursor)

    fun after(length: Int): String =
        if (!known || length <= 0) "" else text.substring(cursor, (cursor + length).coerceAtMost(text.length))

    private companion object {
        const val NO_POSITION = -1
    }
}
