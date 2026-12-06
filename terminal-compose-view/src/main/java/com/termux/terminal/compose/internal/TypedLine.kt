package com.termux.terminal.compose.internal


/**
 * What the keyboard typed in the current line of the terminal, and the cursor in it, so the keyboard can read the
 * text around its cursor like in a text field (to correct a word it backspaced into, or to know the previous words).
 * The terminal is never asked for the text: this mirrors the insertions, deletions and cursor moves that the keyboard
 * sent. Enter starts a new, empty line. A cursor move by other input (an arrow, a click) keeps the text and loses
 * the cursor until it is found again on the screen ([relocate]); anything else that may change the line without the
 * keyboard (a paste, a key of the key bar, a physical keyboard) or a move outside the known text makes it unknown, and
 * then the keyboard reads nothing, as before, until the next Enter.
 *
 * Positions are in UTF-16 units, as the keyboard counts them; [start] is the keyboard's position of the start of the
 * line, set once the keyboard's cursor after the Enter is known.
 */
internal class TypedLine {
    private val text = StringBuilder()
    private var cursor = 0
    private var known = true
    private var start = NO_POSITION
    private var cursorLost = false

    /** whether the cursor was moved by other input and is not found yet */
    val isCursorLost: Boolean get() = cursorLost

    /** a new input session, or Enter: an empty line from the keyboard's cursor */
    fun newLine() {
        text.setLength(0)
        cursor = 0
        known = true
        start = NO_POSITION
        cursorLost = false
    }

    fun forget() {
        known = false
        cursorLost = false
        text.setLength(0)
        cursor = 0
    }

    /** the cursor was moved by other input: the text stays, and the cursor is unknown until [relocate] finds it */
    fun loseCursor() {
        if (known) cursorLost = true
    }

    /**
     * Finds the cursor in the known text from the screen row it is on: [left] and [right] are the row's text before
     * and from the cursor. The cursor is where the most characters match on both sides, when that place is the only
     * one; returns the keyboard's position of it, or null when it is not found (and stays lost).
     */
    fun relocate(left: String, right: String): Int? {
        if (!known || start == NO_POSITION) return null
        var best = -1
        var bestScore = -1
        var tied = false
        for (offset in 0..text.length) {
            var matchedLeft = 0
            while (matchedLeft < offset && matchedLeft < left.length &&
                text[offset - 1 - matchedLeft] == left[left.length - 1 - matchedLeft]) matchedLeft++
            var matchedRight = 0
            while (offset + matchedRight < text.length && matchedRight < right.length &&
                text[offset + matchedRight] == right[matchedRight]) matchedRight++
            val score = matchedLeft + matchedRight
            if (score > bestScore) {
                best = offset
                bestScore = score
                tied = false
            } else if (score == bestScore) {
                tied = true
            }
        }
        if (tied || bestScore < minOf(text.length, MIN_MATCH)) return null
        if (best in 1 until text.length && Character.isSurrogatePair(text[best - 1], text[best])) return null
        cursor = best
        cursorLost = false
        return start + cursor
    }

    fun insert(codePoint: Int) {
        if (!known) return
        if (cursorLost) return forget()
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
        if (cursorLost) return forget()
        if (cursor == 0) return forget()
        val from = text.offsetByCodePoints(cursor, -1)
        text.delete(from, cursor)
        cursor = from
    }

    fun deleteAfter() {
        if (!known) return
        if (cursorLost) return forget()
        if (cursor == text.length) return forget()
        text.delete(cursor, text.offsetByCodePoints(cursor, 1))
    }

    /** a cursor move of [delta] code points; out of the known text the line is unknown */
    fun move(delta: Int) {
        if (!known || delta == 0) return
        if (cursorLost) return forget()
        val codePoint = text.codePointCount(0, cursor) + delta
        if (codePoint !in 0..text.codePointCount(0, text.length)) return forget()
        cursor = text.offsetByCodePoints(0, codePoint)
    }

    /**
     * After the keyboard's commands, its cursor is at [keyboardCursor]: the start of a new line is set from it, and a
     * line whose cursor does not match it (a move the mirror got wrong) is no longer known.
     */
    fun sync(keyboardCursor: Int) {
        if (!known || cursorLost) return
        if (start == NO_POSITION) start = keyboardCursor - cursor
        else if (start + cursor != keyboardCursor) forget()
    }

    /** the text between the keyboard's positions [from] and [to], or null when it is not known */
    fun between(from: Int, to: Int): String? {
        if (!known || cursorLost || start == NO_POSITION) return null
        val localFrom = from - start
        val localTo = to - start
        if (localFrom < 0 || localTo > text.length || localFrom > localTo) return null
        return text.substring(localFrom, localTo)
    }

    /** up to [length] UTF-16 units before the cursor; empty when the line is unknown */
    fun before(length: Int): String =
        if (!known || cursorLost || length <= 0) "" else text.substring((cursor - length).coerceAtLeast(0), cursor)

    fun after(length: Int): String =
        if (!known || cursorLost || length <= 0) "" else text.substring(cursor, (cursor + length).coerceAtMost(text.length))

    private companion object {
        const val NO_POSITION = -1

        /** characters that must match around a cursor found on the screen (fewer in a shorter line) */
        const val MIN_MATCH = 4
    }
}
