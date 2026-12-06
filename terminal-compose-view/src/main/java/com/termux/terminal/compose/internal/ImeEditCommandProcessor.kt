package com.termux.terminal.compose.internal

import android.view.KeyEvent
import androidx.compose.ui.text.input.BackspaceCommand
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteAllCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextInCodePointsCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.FinishComposingTextCommand
import androidx.compose.ui.text.input.MoveCursorCommand
import androidx.compose.ui.text.input.SetComposingRegionCommand
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.text.input.SetSelectionCommand

/**
 * IME edit-command state machine for a terminal emulator.
 *
 * The soft keyboard drives an invisible text buffer the user never sees; this module
 * translates the IME's edit commands into semantic terminal operations. Because the
 * terminal already echoes text as it is typed, most commands must send only the *delta*
 * between the IME's buffer and what the terminal already contains:
 *
 * - Composition grows keystroke by keystroke: [SetComposingTextCommand] carries the whole
 *   word, so only the newly appended part reaches the terminal.
 * - Gboard keeps composing across punctuation: after "foo." is committed, typing "b"
 *   re-sends the entire region as "foo.b". The committed text is tracked in
 *   [lastComposedText] so the re-send collapses to just "b". The tracked word survives
 *   two commands that would otherwise break the diff and re-send the whole word:
 *   - the post-commit cursor sync, a [SetSelectionCommand] whose cursor is already at
 *     the end of the committed text (no terminal move, tracked word kept);
 *   - a standalone punctuation commit ("foo" then "."), which continues the tracked
 *     word instead of replacing it ("foo."), so the re-composition still diffs.
 * - Gesture-typed words are "recorrectable" in Gboard: the first backspace dismisses the
 *   correction with a lone empty [CommitTextCommand], which must delete the whole word
 *   (the terminal never saw a delete). The spacebar swipe instead sends
 *   [SetSelectionCommand] to move the cursor back over the word; same-text re-sends are
 *   no-ops.
 * - IME positions are UTF-16 offsets while terminal movement is in Unicode code points;
 *   cursor deltas are converted before they reach the backend.
 *
 * The module is backend-agnostic: it knows nothing about escape sequences or terminal
 * state, only that input reaches a [TerminalInput]. This keeps the state machine unit
 * testable and reusable if the terminal backend is replaced.
 */
/** What a key that is not the keyboard's does to the line: an arrow or Home/End only moves the cursor. */
internal fun otherInputOfKey(keyCode: Int): ImeEditCommandProcessor.OtherInput = when (keyCode) {
    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> ImeEditCommandProcessor.OtherInput.ENTER
    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END -> ImeEditCommandProcessor.OtherInput.CURSOR
    else -> ImeEditCommandProcessor.OtherInput.OTHER
}

@Suppress("TooManyFunctions") // one transition handler per IME command and cursor invariant
internal class ImeEditCommandProcessor(
    backend: TerminalInput
) {
    /** What the keyboard typed in the current line, which the keyboard reads back (see [TypedLine]). */
    private val line = TypedLine()

    // Every operation on the terminal goes through the mirror of the line.
    private val terminal: TerminalInput = MirroredInput(backend, line)

    // While the keyboard's commands are sent: input the terminal gets then is the keyboard's own.
    private var sending = false

    // Until when (uptime milliseconds) the screen is watched for the cursor that other input moved, or 0.
    private var watchCursorUntil = 0L

    /** Input the terminal got that is not the keyboard's. */
    enum class OtherInput { ENTER, CURSOR, OTHER }

    /** Semantic operations the IME needs from a terminal backend. */
    interface TerminalInput {
        fun inputCodePoint(codePoint: Int)

        fun inputText(text: String) {
            var index = 0
            while (index < text.length) {
                val codePoint = text.codePointAt(index)
                inputCodePoint(if (codePoint == '\n'.code) 13 else codePoint)
                index += Character.charCount(codePoint)
            }
        }

        fun delete()

        /**
         * Deletes the code point immediately after the terminal cursor.
         *
         * Backends that do not have a native forward-delete operation use the
         * cursor movement fallback. The concrete terminal adapter overrides
         * this with its native key code.
         */
        fun deleteForward() {
            moveCursor(1)
            delete()
            moveCursor(-1)
        }

        /** Negative delta moves left, positive delta moves right. */
        fun moveCursor(delta: Int)
    }

    // The IME's active composing region (word currently being corrected).
    private var composingText = ""
    private var composingStartPosition = NO_POSITION

    // The last word committed to the terminal — Gboard may re-compose across it
    // (e.g. across a period), so it must be diffed against, not re-sent.
    private var lastComposedText = ""
    private var lastComposedStartPosition = NO_POSITION

    // The most recent insertion, including direct commits that are not tracked as a word.
    private var lastInsertedText = ""
    private var lastInsertedStartPosition = NO_POSITION

    // A range the IME selected before a commit or composition replaces it. It can cover
    // text the terminal already holds, so the next text command consumes it.
    private var pendingRegion: TextRange? = null

    // IME positions are UTF-16 offsets. Terminal movement is in Unicode code
    // points, so every cursor delta is converted before reaching the backend.
    private var imeCursorPosition = 0
    /** Drops IME-only state when the platform input session is recreated. */
    internal fun reset() {
        composingText = ""
        composingStartPosition = NO_POSITION
        clearTrackedCommit()
        clearLastInsertion()
        pendingRegion = null
        imeCursorPosition = 0
        line.newLine()
    }

    /** Up to [length] UTF-16 units the keyboard typed before its cursor in the current line (see [TypedLine]). */
    fun textBeforeCursor(length: Int): String = line.before(length)

    fun textAfterCursor(length: Int): String = line.after(length)

    /**
     * Input the terminal got: unless it is the keyboard's own, an Enter starts a new line, a cursor move (an arrow, a
     * click) is looked for on the screen for a moment ([onScreen]), and anything else may have changed the line, which
     * is then unknown.
     */
    fun onTerminalInput(input: OtherInput, now: Long) {
        if (sending) return
        when (input) {
            OtherInput.ENTER -> line.newLine()
            OtherInput.CURSOR -> {
                line.loseCursor()
                watchCursorUntil = now + CURSOR_WATCH_MS
            }
            OtherInput.OTHER -> line.forget()
        }
    }

    /** Whether new screens are wanted, to find the cursor that other input moved. */
    val watchingCursor: Boolean get() = watchCursorUntil != 0L

    /**
     * A new screen while the cursor moved by other input is watched: [left] and [right] are the text of the cursor's
     * row before and from it. Returns the keyboard's new position when the cursor is found somewhere else, for the
     * keyboard to be told. Screens keep being read for a moment, as the program moves the cursor a little later; a
     * cursor not found by then leaves the line unknown.
     */
    fun onScreen(left: String, right: String, now: Long): Int? {
        if (watchCursorUntil == 0L) return null
        if (now > watchCursorUntil) {
            watchCursorUntil = 0L
            if (line.isCursorLost) line.forget()
            return null
        }
        val position = line.relocate(left, right) ?: return null
        if (position == imeCursorPosition) return null
        composingText = ""
        composingStartPosition = NO_POSITION
        clearTrackedCommit()
        clearLastInsertion()
        pendingRegion = null
        imeCursorPosition = position
        return position
    }

    fun process(commands: List<EditCommand>) {
        // the keyboard goes on from where it knows the cursor is: other input is not looked for any more
        if (!line.isCursorLost) watchCursorUntil = 0L
        sending = true
        try {
            processCommands(commands)
        } finally {
            sending = false
        }
        line.sync(imeCursorPosition)
    }

    private fun processCommands(commands: List<EditCommand>) {
        for (cmd in commands) {
            if (cmd !is SetComposingRegionCommand && cmd !is SetComposingTextCommand && cmd !is CommitTextCommand) {
                pendingRegion = null
            }
            when (cmd) {
                is CommitTextCommand -> handleCommitText(cmd.text, cmd.newCursorPosition)
                is DeleteSurroundingTextCommand -> handleDeleteBefore(
                    length = cmd.lengthBeforeCursor,
                    lengthIsCodePoints = false,
                    afterLength = cmd.lengthAfterCursor
                )
                is DeleteSurroundingTextInCodePointsCommand -> handleDeleteBefore(
                    length = cmd.lengthBeforeCursor,
                    lengthIsCodePoints = true,
                    afterLength = cmd.lengthAfterCursor
                )
                is BackspaceCommand -> {
                    val nextCursor = moveImeCursorByCodePoints(-1)
                    clearTrackedCommit()
                    clearLastInsertion()
                    composingText = ""
                    composingStartPosition = NO_POSITION
                    imeCursorPosition = nextCursor
                    terminal.delete()
                }
                is DeleteAllCommand -> {
                    clearTrackedCommit()
                    clearLastInsertion()
                    composingText = ""
                    composingStartPosition = NO_POSITION
                    imeCursorPosition = 0
                    repeat(DELETE_ALL_LIMIT) { terminal.delete() }
                }
                is MoveCursorCommand -> {
                    val nextCursor = moveImeCursorByCodePoints(cmd.amount)
                    clearTrackedCommit()
                    clearLastInsertion()
                    imeCursorPosition = nextCursor
                    terminal.moveCursor(cmd.amount)
                }
                is SetSelectionCommand -> handleSetSelection(cmd.start, cmd.end)
                is SetComposingTextCommand ->
                    handleSetComposingText(cmd.text, cmd.newCursorPosition)
                is SetComposingRegionCommand -> handleSetComposingRegion(cmd.start, cmd.end)
                is FinishComposingTextCommand -> handleFinishComposing()
            }
        }
    }

    private fun handleDeleteBefore(length: Int, lengthIsCodePoints: Boolean, afterLength: Int) {
        if (length <= 0 && afterLength <= 0) return

        val beforeCodePoints = if (lengthIsCodePoints) length else codePointCountBeforeCursor(length)
        val afterCodePoints = if (lengthIsCodePoints) afterLength else codePointCountAfterCursor(afterLength)
        val nextCursor = moveImeCursorByCodePoints(-beforeCodePoints)
        clearTrackedCommit()
        clearLastInsertion()
        composingText = ""
        composingStartPosition = NO_POSITION

        repeat(beforeCodePoints) { terminal.delete() }
        imeCursorPosition = nextCursor

        repeat(afterCodePoints) { terminal.deleteForward() }
    }

    private fun handleCommitText(text: String, newCursorPosition: Int) {
        val region = pendingRegion
        pendingRegion = null
        val activeComposition = composingText
        val trackedCommit = lastComposedText
        val regionStart = when {
            activeComposition.isNotEmpty() -> composingStartPosition
            trackedCommit.isNotEmpty() &&
                (text.startsWith(trackedCommit) || text.isPunctuationOnly()) ->
                lastComposedStartPosition
            else -> imeCursorPosition
        }.coerceAtLeast(0)

        when {
            activeComposition.isNotEmpty() -> handleActiveCompositionCommit(
                activeComposition,
                text,
                newCursorPosition,
                regionStart
            )
            trackedCommit.isNotEmpty() -> handleTrackedCommit(
                trackedCommit,
                text,
                newCursorPosition,
                regionStart,
                region
            )
            text.isNotEmpty() -> {
                sendCodePoints(text)
                placeCursorAfterInsertion(imeCursorPosition, text, newCursorPosition)
            }
            else -> {
                clearTrackedCommit()
                clearLastInsertion()
            }
        }
    }

    private fun handleActiveCompositionCommit(
        activeComposition: String,
        text: String,
        newCursorPosition: Int,
        regionStart: Int
    ) {
        when {
            text.startsWith(activeComposition) -> {
                moveTerminalCursorTo(
                    from = imeCursorPosition,
                    to = regionStart + activeComposition.length,
                    regionStart = regionStart,
                    regionText = activeComposition
                )
                sendCodePoints(text.substring(activeComposition.length))
                finishCommit(regionStart, text, newCursorPosition)
            }
            text.isNotEmpty() && text.isPunctuationOnly() -> {
                // Gboard can commit a punctuation key independently while the
                // preceding word is still composing. Keep the joined region
                // available for re-composition.
                moveTerminalCursorTo(
                    from = imeCursorPosition,
                    to = regionStart + activeComposition.length,
                    regionStart = regionStart,
                    regionText = activeComposition
                )
                sendCodePoints(text)
                composingText = activeComposition + text
                composingStartPosition = regionStart
                clearTrackedCommit()
                placeCursorAfterInsertion(regionStart, composingText, newCursorPosition)
            }
            text.isEmpty() -> {
                moveTerminalCursorTo(
                    from = imeCursorPosition,
                    to = regionStart + activeComposition.length,
                    regionStart = regionStart,
                    regionText = activeComposition
                )
                repeat(activeComposition.codePointCount()) { terminal.delete() }
                clearComposition()
                clearTrackedCommit()
                clearLastInsertion()
                imeCursorPosition = regionStart
            }
            else -> {
                replaceComposition(activeComposition, text, regionStart)
                finishCommit(regionStart, text, newCursorPosition)
            }
        }
    }

    private fun handleTrackedCommit(
        trackedCommit: String,
        text: String,
        newCursorPosition: Int,
        regionStart: Int,
        region: TextRange?
    ) {
        when {
            text.startsWith(trackedCommit) -> {
                moveTerminalCursorTo(
                    from = imeCursorPosition,
                    to = regionStart + trackedCommit.length,
                    regionStart = regionStart,
                    regionText = trackedCommit
                )
                sendCodePoints(text.substring(trackedCommit.length))
                lastComposedText = if (text.isWordLike()) text else ""
                lastComposedStartPosition =
                    if (lastComposedText.isNotEmpty()) regionStart else NO_POSITION
                placeCursorAfterInsertion(regionStart, text, newCursorPosition)
            }
            text.isNotEmpty() && text.isPunctuationOnly() -> {
                moveTerminalCursorTo(
                    from = imeCursorPosition,
                    to = regionStart + trackedCommit.length,
                    regionStart = regionStart,
                    regionText = trackedCommit
                )
                sendCodePoints(text)
                lastComposedText += text
                placeCursorAfterInsertion(regionStart, lastComposedText, newCursorPosition)
            }
            text.isNotEmpty() && region.coversTrackedWord() -> {
                val start = lastComposedStartPosition
                replaceTrackedWord(text)
                finishCommit(start, text, newCursorPosition)
            }
            text.isNotEmpty() -> {
                sendCodePoints(text)
                clearTrackedCommit()
                placeCursorAfterInsertion(imeCursorPosition, text, newCursorPosition)
            }
            else -> clearTrackedCommit()
        }
    }

    private fun finishCommit(regionStart: Int, committedText: String, newCursorPosition: Int) {
        clearComposition()
        lastComposedText = if (committedText.isWordLike()) committedText else ""
        lastComposedStartPosition =
            if (lastComposedText.isNotEmpty()) regionStart else NO_POSITION
        placeCursorAfterInsertion(regionStart, committedText, newCursorPosition)
    }

    /** Deletes the tracked word the terminal holds, then types [text] in its place. */
    private fun replaceTrackedWord(text: String) {
        val start = lastComposedStartPosition
        val word = lastComposedText
        moveTerminalCursorTo(
            from = imeCursorPosition,
            to = start + word.length,
            regionStart = start,
            regionText = word
        )
        repeat(word.codePointCount()) { terminal.delete() }
        clearTrackedCommit()
        sendCodePoints(text)
    }

    /** True when the IME's range is exactly the tracked word, which the terminal already holds. */
    private fun TextRange?.coversTrackedWord(): Boolean {
        val range = this ?: return false
        return lastComposedText.isNotEmpty() &&
            range.start == lastComposedStartPosition &&
            range.end == lastComposedStartPosition + lastComposedText.length
    }

    private fun replaceComposition(oldText: String, newText: String, regionStart: Int) {
        moveTerminalCursorTo(
            from = imeCursorPosition,
            to = regionStart + oldText.length,
            regionStart = regionStart,
            regionText = oldText
        )
        repeat(oldText.codePointCount()) { terminal.delete() }
        sendCodePoints(newText)
    }

    private fun handleSetSelection(start: Int, end: Int) {
        val target = start.coerceAtLeast(0)
        val diff = cursorDelta(imeCursorPosition, target)
        if (diff != 0) {
            // A non-zero selection move invalidates the cross-punctuation
            // prefix; the terminal cursor must follow the IME cursor.
            clearTrackedCommit()
            clearLastInsertion()
            terminal.moveCursor(diff)
        }
        // A zero-diff selection is the post-commit sync. It must preserve the
        // tracked prefix so Gboard can re-compose across punctuation.
        imeCursorPosition = target
        if (start != end) {
            // The terminal has no IME selection surface. Keep the insertion
            // point at the range start; a following commit replaces through the
            // normal composition path.
            clearTrackedCommit()
            clearLastInsertion()
        }
    }

    private fun handleSetComposingRegion(start: Int, end: Int) {
        val region = TextRange(
            start = minOf(start, end).coerceAtLeast(0),
            end = maxOf(start, end).coerceAtLeast(0)
        )
        // A word of the line the keyboard backspaced into, to correct it: its text is known from the line, so it becomes
        // the composition, which the next composing text or commit replaces.
        val known = if (region.end > region.start && composingText.isEmpty() && !region.coversTrackedWord())
            line.between(region.start, region.end) else null
        if (known != null) {
            pendingRegion = null
            clearTrackedCommit()
            composingText = known
            composingStartPosition = region.start
        } else {
            pendingRegion = region
        }
    }

    private fun handleSetComposingText(current: String, newCursorPosition: Int) {
        val region = pendingRegion
        pendingRegion = null
        val previousComposition = composingText
        val trackedCommit = lastComposedText
        val regionStart = when {
            previousComposition.isNotEmpty() -> composingStartPosition
            trackedCommit.isNotEmpty() && current.startsWith(trackedCommit) ->
                lastComposedStartPosition
            region != null -> region.start
            else -> imeCursorPosition
        }.coerceAtLeast(0)

        // Gboard uses an unchanged composing string while the spacebar gesture
        // moves the cursor. The SetSelection command already moved the
        // terminal; moving back to the text end here would cause a cursor warp.
        if (current == previousComposition) return

        if (previousComposition.isEmpty()) {
            handleFreshComposition(current, trackedCommit, regionStart, region)
        } else if (handleExistingCompositionChange(previousComposition, current, regionStart)) {
            return
        }

        clearTrackedCommit()
        composingText = current
        composingStartPosition = if (current.isNotEmpty()) regionStart else NO_POSITION
        if (current.isNotEmpty()) {
            placeCursorAfterInsertion(regionStart, current, newCursorPosition)
        } else {
            imeCursorPosition = regionStart
        }
    }

    private fun handleFreshComposition(
        current: String,
        trackedCommit: String,
        regionStart: Int,
        region: TextRange?
    ) {
        if (trackedCommit.isNotEmpty() && current.startsWith(trackedCommit)) {
            moveTerminalCursorTo(
                from = imeCursorPosition,
                to = regionStart + trackedCommit.length,
                regionStart = regionStart,
                regionText = trackedCommit
            )
            sendCodePoints(current.substring(trackedCommit.length))
        } else if (region.coversTrackedWord()) {
            replaceTrackedWord(current)
        } else {
            sendCodePoints(current)
        }
        clearTrackedCommit()
    }

    /** Returns true when the composition state was fully handled by the branch. */
    private fun handleExistingCompositionChange(
        previousComposition: String,
        current: String,
        regionStart: Int
    ): Boolean = when {
        current.length > previousComposition.length &&
            current.startsWith(previousComposition) &&
            imeCursorPosition == regionStart + previousComposition.length -> {
            sendCodePoints(current.substring(previousComposition.length))
            false
        }
        current.isEmpty() -> {
            cancelComposition(previousComposition, regionStart)
            true
        }
        current.length < previousComposition.length &&
            previousComposition.startsWith(current) ->
            handleCompositionShrink(previousComposition, current, regionStart)
        else -> {
            replaceComposition(previousComposition, current, regionStart)
            false
        }
    }

    private fun handleCompositionShrink(
        previousComposition: String,
        current: String,
        regionStart: Int
    ): Boolean {
        val removedCodePoints =
            previousComposition.codePointCount() - current.codePointCount()
        return when {
            removedCodePoints == 1 && imeCursorPosition == regionStart + previousComposition.length -> {
                terminal.delete()
                false
            }
            removedCodePoints > 1 -> {
                cancelComposition(previousComposition, regionStart)
                true
            }
            else -> false
        }
    }

    private fun cancelComposition(previousComposition: String, regionStart: Int) {
        // Composition cancellation does not mean terminal deletion: the
        // terminal already received the composing text. Keep it as a tracked
        // commit and align the cursor with its terminal end.
        lastComposedText = previousComposition
        lastComposedStartPosition = regionStart
        clearComposition()
        imeCursorPosition = regionStart + previousComposition.length
    }

    private fun handleFinishComposing() {
        if (composingText.isNotEmpty()) {
            lastComposedText = if (composingText.isWordLike()) composingText else ""
            lastComposedStartPosition =
                if (lastComposedText.isNotEmpty()) composingStartPosition else NO_POSITION
            clearComposition()
        }
    }

    private fun clearComposition() {
        composingText = ""
        composingStartPosition = NO_POSITION
    }

    private fun clearTrackedCommit() {
        lastComposedText = ""
        lastComposedStartPosition = NO_POSITION
    }
    private fun clearLastInsertion() {
        lastInsertedText = ""
        lastInsertedStartPosition = NO_POSITION
    }

    private fun placeCursorAfterInsertion(
        insertionStart: Int,
        insertedText: String,
        newCursorPosition: Int
    ) {
        val end = insertionStart + insertedText.length
        val target = if (newCursorPosition > 0) {
            end + newCursorPosition - 1
        } else {
            insertionStart + newCursorPosition
        }.coerceAtLeast(0)
        moveTerminalCursorTo(
            from = end,
            to = target,
            regionStart = insertionStart,
            regionText = insertedText
        )
        imeCursorPosition = target
        if (insertedText.isNotEmpty()) {
            lastInsertedText = insertedText
            lastInsertedStartPosition = insertionStart
        }
    }

    private fun moveTerminalCursorTo(from: Int, to: Int, regionStart: Int, regionText: String) {
        val diff = cursorDelta(from, to, regionStart, regionText)
        if (diff != 0) terminal.moveCursor(diff)
    }

    private fun cursorDelta(from: Int, to: Int): Int {
        val region = when {
            composingText.isNotEmpty() -> composingStartPosition to composingText
            lastComposedText.isNotEmpty() -> lastComposedStartPosition to lastComposedText
            lastInsertedText.isNotEmpty() -> lastInsertedStartPosition to lastInsertedText
            else -> null
        }
        return if (region == null) {
            to - from
        } else {
            cursorDelta(from, to, region.first, region.second)
        }
    }

    private fun cursorDelta(from: Int, to: Int, regionStart: Int, regionText: String): Int {
        val regionEnd = regionStart + regionText.length
        if (from !in regionStart..regionEnd || to !in regionStart..regionEnd) {
            return to - from
        }
        val fromLocal = from - regionStart
        val toLocal = to - regionStart
        return if (toLocal >= fromLocal) {
            regionText.codePointCount(fromLocal, toLocal)
        } else {
            -regionText.codePointCount(toLocal, fromLocal)
        }
    }

    private fun moveImeCursorByCodePoints(amount: Int): Int =
        if (amount == 0) imeCursorPosition else moveImeCursorWithinKnownRegion(amount)

    private fun moveImeCursorWithinKnownRegion(amount: Int): Int {
        val region = knownCursorRegion()
        if (region == null) return (imeCursorPosition + amount).coerceAtLeast(0)
        val (regionStart, regionText) = region
        val regionEnd = regionStart + regionText.length
        if (imeCursorPosition !in regionStart..regionEnd) {
            return (imeCursorPosition + amount).coerceAtLeast(0)
        }
        val localPosition = imeCursorPosition - regionStart
        val currentCodePoint = regionText.codePointCount(0, localPosition)
        val targetCodePoint = (currentCodePoint + amount)
            .coerceIn(0, regionText.codePointCount())
        return regionStart + regionText.offsetByCodePoints(0, targetCodePoint)
    }

    private fun knownCursorRegion(): Pair<Int, String>? = when {
        composingText.isNotEmpty() -> composingStartPosition to composingText
        lastComposedText.isNotEmpty() -> lastComposedStartPosition to lastComposedText
        lastInsertedText.isNotEmpty() -> lastInsertedStartPosition to lastInsertedText
        else -> null
    }

    /**
     * The code points in the [length] UTF-16 units before the cursor: counted in the known region, and one per unit
     * for any part before it, which the processor never saw (a revert of an autocorrection deletes the corrected
     * word with its space, while only the space may be known).
     */
    private fun codePointCountBeforeCursor(length: Int): Int {
        val region = knownCursorRegion() ?: return length
        val (regionStart, regionText) = region
        val end = imeCursorPosition
        if (end !in regionStart..regionStart + regionText.length) return length
        val start = end - length
        return regionText.codePointCount((start - regionStart).coerceAtLeast(0), end - regionStart) +
            (regionStart - start).coerceAtLeast(0)
    }

    /** As [codePointCountBeforeCursor], after the cursor: one per unit for any part past the known region. */
    private fun codePointCountAfterCursor(length: Int): Int {
        val region = knownCursorRegion() ?: return length
        val (regionStart, regionText) = region
        val start = imeCursorPosition
        val regionEnd = regionStart + regionText.length
        if (start !in regionStart..regionEnd) return length
        val end = start + length
        return regionText.codePointCount(start - regionStart, end.coerceAtMost(regionEnd) - regionStart) +
            (end - regionEnd).coerceAtLeast(0)
    }
    /** True when the text is a punctuation-only continuation ("." after "foo" → "foo."). */
    private fun String.isPunctuationOnly(): Boolean =
        isNotEmpty() && all { !it.isLetterOrDigit() && !it.isWhitespace() }

    /** True when the text contains a letter or digit that Gboard can re-compose across. */
    private fun String.isWordLike(): Boolean = any { it.isLetterOrDigit() }

    private fun String.codePointCount(): Int = Character.codePointCount(this, 0, length)

    private fun sendCodePoints(text: String) {
        if (text.isNotEmpty()) terminal.inputText(text)
    }

    private data class TextRange(val start: Int, val end: Int)

    /** The terminal, with every operation also applied to the mirror of the line. */
    private class MirroredInput(
        private val backend: TerminalInput,
        private val line: TypedLine
    ) : TerminalInput {
        override fun inputCodePoint(codePoint: Int) {
            line.insert(codePoint)
            backend.inputCodePoint(codePoint)
        }

        override fun inputText(text: String) {
            var index = 0
            while (index < text.length) {
                val codePoint = text.codePointAt(index)
                line.insert(codePoint)
                index += Character.charCount(codePoint)
            }
            backend.inputText(text)
        }

        override fun delete() {
            line.deleteBefore()
            backend.delete()
        }

        override fun deleteForward() {
            line.deleteAfter()
            backend.deleteForward()
        }

        override fun moveCursor(delta: Int) {
            line.move(delta)
            backend.moveCursor(delta)
        }
    }

    private companion object {
        const val NO_POSITION = -1
        const val DELETE_ALL_LIMIT = 100
        const val CURSOR_WATCH_MS = 1500L
    }
}
