package com.termux.terminal.compose.internal

import androidx.compose.ui.text.input.BackspaceCommand
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteAllCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextCommand
import androidx.compose.ui.text.input.FinishComposingTextCommand
import androidx.compose.ui.text.input.MoveCursorCommand
import androidx.compose.ui.text.input.SetComposingRegionCommand
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.text.input.SetSelectionCommand
import org.junit.Assert.assertEquals
import org.junit.Ignore
import org.junit.Test

/**
 * Pins the IME edit-command state machine: composition growth must send only
 * deltas, commits must not re-send already-echoed text, auto-correct replaces
 * the composing region, and backspace/selection syncs must not corrupt the
 * tracked word used for cross-punctuation re-composition.
 */
class ImeEditCommandProcessorTest {

    private val terminal = RecordingTerminal()
    private val processor = ImeEditCommandProcessor(terminal)

    @Test
    fun directCommitSendsEveryCodePoint() {
        processor.process(listOf(CommitTextCommand("hi", 1)))

        assertEquals(listOf("cp:104", "cp:105"), terminal.events)
    }

    @Test
    fun composingGrowthSendsOnlyNewCharacters() {
        processor.process(listOf(SetComposingTextCommand("h", 1)))
        processor.process(listOf(SetComposingTextCommand("he", 1)))
        processor.process(listOf(SetComposingTextCommand("hel", 1)))

        assertEquals(listOf("cp:104", "cp:101", "cp:108"), terminal.events)
    }

    @Test
    fun commitAfterCompositionSendsOnlyTheSuffix() {
        processor.process(listOf(SetComposingTextCommand("hel", 1)))
        processor.process(listOf(CommitTextCommand("hello ", 1)))

        assertEquals(listOf("cp:104", "cp:101", "cp:108", "cp:108", "cp:111", "cp:32"), terminal.events)
    }

    @Test
    fun autocorrectReplacesTheComposingRegion() {
        processor.process(listOf(SetComposingTextCommand("teh", 1)))
        processor.process(listOf(CommitTextCommand("the", 1)))

        val expected = listOf(
            "cp:116", "cp:101", "cp:104",
            "del", "del", "del",
            "cp:116", "cp:104", "cp:101"
        )
        assertEquals(expected, terminal.events)
    }

    @Test
    fun standalonePunctuationContinuesTheTrackedWord() {
        commit("foo")
        processor.process(listOf(CommitTextCommand("foo.", 1)))

        assertEquals(listOf("cp:46"), terminal.events)
    }

    @Test
    fun recompositionAcrossPunctuationSendsOnlyTheNewCharacter() {
        commit("foo")
        processor.process(listOf(CommitTextCommand("foo.", 1)))
        processor.process(listOf(SetComposingTextCommand("foo.b", 1)))

        assertEquals(listOf("cp:46", "cp:98"), terminal.events)
    }

    @Test
    fun postCommitSelectionSyncAtWordEndDoesNotMoveTheCursor() {
        commit("foo")
        processor.process(listOf(SetSelectionCommand(3, 3)))

        assertEquals(emptyList<String>(), terminal.events)
    }

    @Test
    fun selectionSyncAwayFromTheWordEndMovesTheCursorAndDropsTheTrackedWord() {
        commit("foo")
        processor.process(listOf(SetSelectionCommand(0, 0)))

        assertEquals(listOf("move:-3"), terminal.events)
    }

    @Test
    fun backspaceAfterCommitDeletesOneCharacter() {
        commit("abc")
        processor.process(listOf(BackspaceCommand()))

        assertEquals(listOf("del"), terminal.events)
    }
    @Test
    fun directCommittedSurrogatePairSelectionMovesByOneCodePoint() {
        processor.process(listOf(CommitTextCommand("😀", 1)))
        terminal.events.clear()

        processor.process(listOf(SetSelectionCommand(0, 0)))

        assertEquals(listOf("move:-1"), terminal.events)
    }

    @Test
    fun backspaceAfterDirectCommittedSurrogatePairKeepsCursorAligned() {
        processor.process(listOf(CommitTextCommand("😀", 1)))
        processor.process(listOf(BackspaceCommand()))
        terminal.events.clear()

        processor.process(listOf(SetSelectionCommand(0, 0)))

        assertEquals(emptyList<String>(), terminal.events)
    }


    @Test
    fun deleteSurroundingTextBeforeCursorDeletesPerCharacter() {
        commit("abc")
        processor.process(listOf(DeleteSurroundingTextCommand(2, 0)))

        assertEquals(listOf("del", "del"), terminal.events)
    }

    @Test
    fun emptyCommitDismissesTheGestureTypedWord() {
        processor.process(listOf(SetComposingTextCommand("hello", 1)))
        processor.process(listOf(CommitTextCommand("", 0)))

        val expected = listOf("cp:104", "cp:101", "cp:108", "cp:108", "cp:111") +
            List(5) { "del" }
        assertEquals(expected, terminal.events)
    }

    @Test
    fun compositionCancellationSendsNothing() {
        processor.process(listOf(SetComposingTextCommand("hello", 1)))
        processor.process(listOf(SetComposingTextCommand("", 0)))

        assertEquals(listOf("cp:104", "cp:101", "cp:108", "cp:108", "cp:111"), terminal.events)
    }

    @Test
    fun moveCursorCommandMovesByDelta() {
        commit("abc")
        processor.process(listOf(MoveCursorCommand(-2)))

        assertEquals(listOf("move:-2"), terminal.events)
    }

    @Test
    fun newWordAfterCommittedWordIsSentWholeAndStopsTracking() {
        commit("foo")
        processor.process(listOf(SetComposingTextCommand("bar", 1)))

        assertEquals(listOf("cp:98", "cp:97", "cp:114"), terminal.events)
    }

    @Test
    fun newlineCommitsAsCarriageReturn() {
        processor.process(listOf(CommitTextCommand("a\nb", 1)))

        assertEquals(listOf("cp:97", "cp:13", "cp:98"), terminal.events)
    }

    @Test
    fun deleteAllSendsTheBoundedDeleteBurst() {
        commit("abc")
        processor.process(listOf(DeleteAllCommand()))

        assertEquals(List(100) { "del" }, terminal.events)
    }

    @Test
    fun composingRegionCommandDoesNotEmitTerminalInput() {
        processor.process(listOf(SetComposingRegionCommand(0, 2)))

        assertEquals(emptyList<String>(), terminal.events)
    }

    // Gboard re-sends the whole region ("foo.b") as a commit after the period commit;
    // only the suffix must reach the terminal.
    @Test
    fun commitAfterFinishComposingAcrossPunctuationRecomposesOnlyTheSuffix() {
        processor.process(listOf(SetComposingTextCommand("foo", 1)))
        processor.process(listOf(FinishComposingTextCommand()))
        processor.process(listOf(CommitTextCommand("foo.", 1)))
        processor.process(listOf(CommitTextCommand("foo.b", 1)))

        assertEquals(listOf("cp:102", "cp:111", "cp:111", "cp:46", "cp:98"), terminal.events)
    }

    // The IME commits the word and the period as separate commits; the period continues
    // the tracked word so the cross-punctuation re-composition still diffs to "b".
    @Test
    fun separatePeriodCommitStillRecomposesOnlyTheSuffix() {
        processor.process(listOf(SetComposingTextCommand("foo", 1)))
        processor.process(listOf(CommitTextCommand("foo", 1)))
        processor.process(listOf(CommitTextCommand(".", 1)))
        processor.process(listOf(SetComposingTextCommand("foo.b", 1)))

        assertEquals(listOf("cp:102", "cp:111", "cp:111", "cp:46", "cp:98"), terminal.events)
    }

    // After the period commit the IME syncs the selection to the end of the committed
    // text; the sync must not move the terminal cursor nor clear the tracked word.
    @Test
    fun selectionSyncAfterPeriodCommitDoesNotBreakRecomposition() {
        processor.process(listOf(SetComposingTextCommand("foo", 1)))
        processor.process(listOf(CommitTextCommand("foo.", 1)))
        processor.process(listOf(SetSelectionCommand(4, 4)))
        processor.process(listOf(SetComposingTextCommand("foo.b", 1)))

        assertEquals(listOf("cp:102", "cp:111", "cp:111", "cp:46", "cp:98"), terminal.events)
    }

    // Full Gboard reproduction: word commit, selection sync, separate period commit,
    // selection sync, then the next character re-composes the region.
    @Test
    fun separatePeriodCommitWithSelectionSyncsRecomposesOnlyTheSuffix() {
        processor.process(listOf(SetComposingTextCommand("foo", 1)))
        processor.process(listOf(CommitTextCommand("foo", 1)))
        processor.process(listOf(SetSelectionCommand(3, 3)))
        processor.process(listOf(CommitTextCommand(".", 1)))
        processor.process(listOf(SetSelectionCommand(4, 4)))
        processor.process(listOf(SetComposingTextCommand("foo.b", 1)))

        assertEquals(listOf("cp:102", "cp:111", "cp:111", "cp:46", "cp:98"), terminal.events)
    }

    // Spacebar swipe during composition re-sends the same text; nothing reaches the
    // terminal twice.
    @Test
    fun spacebarSwipeDuringCompositionIsNoopForSameText() {
        processor.process(listOf(SetComposingTextCommand("foo", 1)))
        processor.process(listOf(SetSelectionCommand(0, 0)))
        processor.process(listOf(SetComposingTextCommand("foo", 1)))

        assertEquals(listOf("cp:102", "cp:111", "cp:111", "move:-3"), terminal.events)
    }

    // Spacebar swipe after commit: the sync to the word end is a no-op, then the swipe
    // moves the cursor back over the word.
    @Test
    fun spacebarSwipeAfterCommitMovesCursorBackOverWord() {
        processor.process(listOf(SetComposingTextCommand("foo", 1)))
        processor.process(listOf(CommitTextCommand("foo", 1)))
        processor.process(listOf(SetSelectionCommand(3, 3)))
        processor.process(listOf(SetSelectionCommand(0, 0)))

        assertEquals(listOf("cp:102", "cp:111", "cp:111", "move:-3"), terminal.events)
    }

    // A real backspace during composition removes exactly one code point.
    @Test
    fun backspaceDuringCompositionDeletesSingleCodePoint() {
        processor.process(listOf(SetComposingTextCommand("foo", 1)))
        processor.process(listOf(SetComposingTextCommand("fo", 1)))

        assertEquals(listOf("cp:102", "cp:111", "cp:111", "del"), terminal.events)
    }

    // The first Enter after a committed word must not become the tracked word, or the
    // second Enter would be swallowed as a re-commit of "\n" with an empty delta.
    @Test
    fun enterAfterCommittedWordWorksEveryTime() {
        processor.process(listOf(SetComposingTextCommand("foo", 1)))
        processor.process(listOf(CommitTextCommand("foo.", 1)))
        processor.process(listOf(CommitTextCommand("\n", 1)))
        processor.process(listOf(CommitTextCommand("\n", 1)))

        assertEquals(listOf("cp:102", "cp:111", "cp:111", "cp:46", "cp:13", "cp:13"), terminal.events)
    }

    // Consecutive Enters with nothing else typed are all delivered.
    @Test
    fun consecutiveEntersAllReachTerminal() {
        processor.process(listOf(CommitTextCommand("\n", 1)))
        processor.process(listOf(CommitTextCommand("\n", 1)))
        processor.process(listOf(CommitTextCommand("\n", 1)))

        assertEquals(listOf("cp:13", "cp:13", "cp:13"), terminal.events)
    }

    @Test
    fun punctuationCommitWhileComposingKeepsTheWordForRecomposition() {
        processor.process(listOf(SetComposingTextCommand("foo", 1)))
        processor.process(listOf(CommitTextCommand(".", 1)))
        processor.process(listOf(SetComposingTextCommand("foo.b", 1)))

        assertEquals(
            listOf(
                "cp:102", "cp:111", "cp:111",
                "cp:46", "cp:98"
            ),
            terminal.events
        )
    }

    @Test
    fun selectionMovementUsesTerminalCodePointsForSurrogatePairs() {
        processor.process(listOf(SetComposingTextCommand("a😀", 1)))
        processor.process(listOf(SetSelectionCommand(1, 1)))

        assertEquals(listOf("cp:97", "cp:128512", "move:-1"), terminal.events)
    }

    @Test
    fun composingTextHonorsCursorPositionBeforeInsertedText() {
        processor.process(listOf(SetComposingTextCommand("foo", 0)))

        assertEquals(
            listOf("cp:102", "cp:111", "cp:111", "move:-3"),
            terminal.events
        )
    }

    @Test
    fun backspaceAtStartOfKnownCompositionDoesNotCrash() {
        processor.process(listOf(SetComposingTextCommand("a", 0)))
        terminal.events.clear()

        processor.process(listOf(BackspaceCommand()))

        assertEquals(listOf("del"), terminal.events)
    }

    @Test
    fun backspaceAfterSurrogatePairKeepsTheImeCursorAtTheTerminalCursor() {
        processor.process(listOf(SetComposingTextCommand("😀", 1)))
        processor.process(listOf(BackspaceCommand()))
        processor.process(listOf(SetSelectionCommand(0, 0)))

        assertEquals(listOf("cp:128512", "del"), terminal.events)
    }

    @Test
    fun deleteSurroundingTextAfterCursorUsesForwardDelete() {
        processor.process(listOf(SetComposingTextCommand("abc", 1)))
        processor.process(listOf(SetSelectionCommand(1, 1)))
        terminal.events.clear()
        processor.process(listOf(DeleteSurroundingTextCommand(0, 1)))

        assertEquals(listOf("move:1", "del", "move:-1"), terminal.events)
    }

    @Test
    fun resetDropsCrossPunctuationState() {
        commit("foo")
        processor.reset()
        processor.process(listOf(CommitTextCommand("foo.", 1)))

        assertEquals(listOf("cp:102", "cp:111", "cp:111", "cp:46"), terminal.events)
    }

    // Tapping a suggestion for an already-committed word: the IME selects the old word's
    // range and commits the replacement. The old word must be replaced, not appended to.
    @Test
    fun suggestionReplacesAlreadyCommittedWord() {
        val field = TextBufferTerminal()
        val ime = ImeEditCommandProcessor(field)
        ime.process(listOf(SetComposingTextCommand("teh", 1)))
        ime.process(listOf(CommitTextCommand("teh", 1)))
        ime.process(listOf(SetComposingRegionCommand(0, 3)))
        ime.process(listOf(CommitTextCommand("the", 1)))

        assertEquals("the", field.text.toString())
    }

    // Gboard re-corrects the word before a period: the region covers the committed word and
    // the commit carries the corrected word plus the period. Re-composition must still diff.
    @Test
    fun periodRecorrectionReplacesCommittedWordAndKeepsPunctuation() {
        val field = TextBufferTerminal()
        val ime = ImeEditCommandProcessor(field)
        ime.process(listOf(SetComposingTextCommand("teh", 1)))
        ime.process(listOf(CommitTextCommand("teh", 1)))
        ime.process(listOf(SetComposingRegionCommand(0, 3)))
        ime.process(listOf(CommitTextCommand("the.", 1)))
        assertEquals("the.", field.text.toString())

        ime.process(listOf(SetComposingTextCommand("the.b", 1)))
        assertEquals("the.b", field.text.toString())
    }

    // Backspace right after an autocorrection on space reverts it (HeliBoard's revertCommit): it deletes the
    // corrected word with its space, more than the space alone the processor last inserted, then commits the
    // typed word. The whole correction must go, not only the space.
    @Test
    fun revertingAnAutocorrectionDeletesTheCorrectedWordAndItsSpace() {
        val field = TextBufferTerminal()
        val ime = ImeEditCommandProcessor(field)
        ime.process(listOf(SetComposingTextCommand("teh", 1)))
        ime.process(listOf(CommitTextCommand("the", 1)))
        ime.process(listOf(CommitTextCommand(" ", 1)))
        assertEquals("the ", field.text.toString())

        ime.process(listOf(DeleteSurroundingTextCommand(4, 0)))
        ime.process(listOf(CommitTextCommand("teh", 1)))

        assertEquals("teh", field.text.toString())
    }

    // Known gap: DeleteSurroundingText drops the processor's knowledge of the text it removed,
    // so a region that replaces it has no tracked word to match and is still appended.
    @Ignore("Known gap: a region over text dropped by DeleteSurroundingText is still appended")
    @Test
    fun composingRegionReplacementAfterDeleteReplacesTheRange() {
        val field = TextBufferTerminal()
        val ime = ImeEditCommandProcessor(field)
        ime.process(listOf(SetComposingTextCommand("foo", 1)))
        ime.process(listOf(FinishComposingTextCommand()))
        ime.process(listOf(CommitTextCommand("foo.", 1)))
        ime.process(listOf(DeleteSurroundingTextCommand(1, 0)))
        ime.process(listOf(SetComposingRegionCommand(0, 3)))
        ime.process(listOf(SetComposingTextCommand("food", 1)))

        assertEquals("food", field.text.toString())
    }

    private fun commit(text: String) {
        processor.process(listOf(SetComposingTextCommand(text, 1)))
        processor.process(listOf(CommitTextCommand(text, 1)))
        terminal.events.clear()
    }

    @Test
    fun theKeyboardReadsBackWhatItTypedInTheLine() {
        processor.process(listOf(CommitTextCommand("olá mundo ", 1)))
        processor.process(listOf(BackspaceCommand()))

        assertEquals("olá mundo", processor.textBeforeCursor(64))
        assertEquals("mundo", processor.textBeforeCursor(5))
        assertEquals("", processor.textAfterCursor(64))
    }

    @Test
    fun aWordBackspacedIntoIsCorrectedInTheTerminal() {
        val buffer = TextBufferTerminal()
        val processor = ImeEditCommandProcessor(buffer)
        processor.process(listOf(CommitTextCommand("isto e ", 1)))
        processor.process(listOf(BackspaceCommand()))
        // the keyboard finds the word before its cursor and replaces it, as after a backspace into it
        processor.process(listOf(SetComposingRegionCommand(5, 6), CommitTextCommand("é", 1)))

        assertEquals("isto é", buffer.text.toString())
        assertEquals("isto é", processor.textBeforeCursor(64))
    }

    @Test
    fun enterStartsANewLine() {
        processor.process(listOf(CommitTextCommand("primeira", 1)))
        processor.process(listOf(CommitTextCommand("\n", 1)))
        processor.process(listOf(CommitTextCommand("segunda", 1)))

        assertEquals("segunda", processor.textBeforeCursor(64))
    }

    @Test
    fun inputFromElsewhereMakesTheLineUnknownUntilEnter() {
        processor.process(listOf(CommitTextCommand("texto", 1)))
        processor.onTerminalInput(ImeEditCommandProcessor.OtherInput.OTHER, 0L)

        assertEquals("", processor.textBeforeCursor(64))
        processor.process(listOf(CommitTextCommand("mais", 1)))
        assertEquals("", processor.textBeforeCursor(64))

        processor.onTerminalInput(ImeEditCommandProcessor.OtherInput.ENTER, 0L)
        processor.process(listOf(CommitTextCommand("nova", 1)))
        assertEquals("nova", processor.textBeforeCursor(64))
    }

    @Test
    fun aCursorMovedElsewhereIsFoundOnTheScreen() {
        processor.process(listOf(CommitTextCommand("uma mensagem longa com várias linhas", 1)))
        processor.onTerminalInput(ImeEditCommandProcessor.OtherInput.CURSOR, 0L)
        assertEquals("", processor.textBeforeCursor(64))

        // the cursor's row on the screen: the prompt, then the first words, the cursor before "longa"
        assertEquals(13, processor.onScreen("❯ uma mensagem ", "longa com várias", 10L))
        assertEquals("uma mensagem ", processor.textBeforeCursor(64))
        assertEquals("longa com várias linhas", processor.textAfterCursor(64))
    }

    @Test
    fun aCursorNotFoundOnTheScreenMakesTheLineUnknown() {
        processor.process(listOf(CommitTextCommand("texto conhecido", 1)))
        processor.onTerminalInput(ImeEditCommandProcessor.OtherInput.CURSOR, 0L)

        assertEquals(null, processor.onScreen("outra coisa", " qualquer", 10L))
        assertEquals(null, processor.onScreen("outra coisa", " qualquer", 2_000L))
        assertEquals(false, processor.watchingCursor)
        assertEquals("", processor.textBeforeCursor(64))
    }

    @Test
    fun backspacingPastWhatIsKnownMakesTheLineUnknown() {
        processor.process(listOf(CommitTextCommand("ab", 1)))
        processor.process(listOf(BackspaceCommand(), BackspaceCommand(), BackspaceCommand()))

        assertEquals("", processor.textBeforeCursor(64))
        processor.process(listOf(CommitTextCommand("c", 1)))
        assertEquals("", processor.textBeforeCursor(64))
    }
}

/** Applies terminal operations to a text buffer with a cursor, so tests can assert the final field text. */
private class TextBufferTerminal : ImeEditCommandProcessor.TerminalInput {
    val text = StringBuilder()
    private var cursor = 0

    override fun inputCodePoint(codePoint: Int) {
        val chars = String(Character.toChars(codePoint))
        text.insert(cursor, chars)
        cursor += chars.length
    }

    override fun delete() {
        if (cursor == 0) return
        text.deleteCharAt(cursor - 1)
        cursor--
    }

    override fun moveCursor(delta: Int) {
        cursor = (cursor + delta).coerceIn(0, text.length)
    }
}

private class RecordingTerminal : ImeEditCommandProcessor.TerminalInput {
    val events = mutableListOf<String>()

    override fun inputCodePoint(codePoint: Int) {
        events += "cp:$codePoint"
    }

    override fun delete() {
        events += "del"
    }

    override fun moveCursor(delta: Int) {
        events += "move:$delta"
    }
}
