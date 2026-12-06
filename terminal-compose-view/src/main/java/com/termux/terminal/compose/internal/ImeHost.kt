package com.termux.terminal.compose.internal

import android.content.ClipData
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.requireView
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputModifierNode
import androidx.compose.ui.platform.establishTextInputSession
import androidx.compose.ui.text.input.BackspaceCommand
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextInCodePointsCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.FinishComposingTextCommand
import androidx.compose.ui.text.input.SetComposingRegionCommand
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.text.input.SetSelectionCommand
import com.termux.terminal.compose.TerminalCommand
import com.termux.terminal.compose.TerminalCommandResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

@Composable
internal fun rememberImeHost(
    onEditCommands: (List<EditCommand>) -> Unit,
    onCommitContent: ((ClipData) -> Boolean)? = null,
    onSessionStarted: () -> Unit = {},
    onSessionClosed: () -> Unit = {},
    textBeforeCursor: (Int) -> String = { "" },
    textAfterCursor: (Int) -> String = { "" }
): ImeHost {
    val currentTextBeforeCursor = rememberUpdatedState(textBeforeCursor)
    val currentTextAfterCursor = rememberUpdatedState(textAfterCursor)
    val currentOnEditCommands = rememberUpdatedState(onEditCommands)
    val currentOnCommitContent = rememberUpdatedState(onCommitContent)
    val currentOnSessionStarted = rememberUpdatedState(onSessionStarted)
    val currentOnSessionClosed = rememberUpdatedState(onSessionClosed)
    return remember {
        ImeHost(
            onEditCommands = { currentOnEditCommands.value(it) },
            onCommitContent = { currentOnCommitContent.value?.invoke(it) == true },
            acceptsCommitContent = { currentOnCommitContent.value != null },
            onSessionStarted = { currentOnSessionStarted.value() },
            onSessionClosed = { currentOnSessionClosed.value() },
            textBeforeCursor = { currentTextBeforeCursor.value(it) },
            textAfterCursor = { currentTextAfterCursor.value(it) }
        )
    }
}

/** Owns the terminal's platform text-input session. */
internal class ImeHost(
    internal val onEditCommands: (List<EditCommand>) -> Unit,
    internal val onCommitContent: (ClipData) -> Boolean,
    internal val acceptsCommitContent: () -> Boolean,
    internal val onSessionStarted: () -> Unit,
    internal val onSessionClosed: () -> Unit,
    /** The text the keyboard typed around its cursor in the current line, for the keyboard to read it. */
    internal val textBeforeCursor: (Int) -> String = { "" },
    internal val textAfterCursor: (Int) -> String = { "" }
) {
    private var node: ImeHostNode? = null

    /** See [com.termux.terminal.compose.TerminalImeController.privateInput]. */
    internal var privateInput = false
        private set

    fun open() {
        node?.open()
    }

    /** Switches between normal and private input, restarting a live input session so the keyboard notices. */
    fun setPrivateInput(private: Boolean) {
        if (privateInput == private) return
        privateInput = private
        node?.restart()
    }

    /** Tells the keyboard its cursor is at [position] now, moved by other input (it reads the text there again). */
    fun updateSelection(position: Int) {
        node?.updateSelection(position)
    }

    /** See [com.termux.terminal.compose.TerminalImeController.privateImeOptions]. */
    internal var privateImeOptions: String? = null
        private set

    /** Changes the options for the keyboard, restarting a live input session so the keyboard notices. */
    fun setPrivateImeOptions(options: String?) {
        if (privateImeOptions == options) return
        privateImeOptions = options
        node?.restart()
    }

    /** See [com.termux.terminal.compose.TerminalImeController.imeExtras]. */
    internal var imeExtras: Map<String, List<String>> = emptyMap()
        private set

    /** Changes the lists for the keyboard, restarting a live input session so the keyboard notices. */
    fun setImeExtras(extras: Map<String, List<String>>) {
        if (imeExtras == extras) return
        imeExtras = extras
        node?.restart()
    }

    fun close() {
        node?.close()
    }

    internal fun attach(node: ImeHostNode) {
        this.node = node
    }

    internal fun detach(node: ImeHostNode) {
        if (this.node === node) this.node = null
    }
}

internal fun Modifier.terminalImeHost(imeHost: ImeHost): Modifier = then(ImeHostElement(imeHost))

private data class ImeHostElement(
    val imeHost: ImeHost
) : ModifierNodeElement<ImeHostNode>() {
    override fun create(): ImeHostNode = ImeHostNode(imeHost)

    override fun update(node: ImeHostNode) {
        node.updateHost(imeHost)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "terminalImeHost"
    }
}

internal class ImeHostNode(
    private var imeHost: ImeHost
) : Modifier.Node(), PlatformTextInputModifierNode {
    private var sessionJob: Job? = null

    override fun onAttach() {
        imeHost.attach(this)
    }

    override fun onDetach() {
        close()
        imeHost.detach(this)
    }

    fun updateHost(nextImeHost: ImeHost) {
        if (imeHost === nextImeHost) return
        close()
        if (isAttached) imeHost.detach(this)
        imeHost = nextImeHost
        if (isAttached) imeHost.attach(this)
    }

    fun open() {
        if (sessionJob?.isActive == true) {
            // Restarting a live session tears the IME down and brings it back,
            // so a tap with the keyboard already up would flicker it. Re-request
            // visibility instead; this also reopens a keyboard dismissed by Back.
            showSoftInput()
            return
        }
        sessionJob?.cancel()
        imeHost.onSessionStarted()
        sessionJob = coroutineScope.launch {
            establishTextInputSession {
                val hostView = view
                startInputMethod(
                    PlatformTextInputMethodRequest { editorInfo ->
                        editorInfo.configureForTerminal(
                            imeHost.acceptsCommitContent(),
                            imeHost.privateInput,
                            imeHost.privateImeOptions,
                            imeHost.imeExtras,
                        )
                        val inputConnection = TerminalInputConnection(
                            hostView, imeHost.onEditCommands, imeHost.textBeforeCursor, imeHost.textAfterCursor
                        )
                        @Suppress("DEPRECATION")
                        InputConnectionCompat.createWrapper(
                            inputConnection,
                            editorInfo,
                            InputConnectionCompat.OnCommitContentListener { content, flags, _ ->
                                dispatchCommittedContent(
                                    contentInfo = content,
                                    flags = flags,
                                    onCommitContent = imeHost.onCommitContent,
                                )
                            },
                        )
                    }
                )
            }
        }
    }

    /** Starts the live input session again, with the current settings. Nothing when no session is open. */
    fun restart() {
        if (sessionJob?.isActive != true) return
        sessionJob?.cancel()
        sessionJob = null
        open()
    }

    fun updateSelection(position: Int) {
        if (sessionJob?.isActive != true) return
        val hostView = requireView()
        hostView.context.getSystemService(InputMethodManager::class.java)
            ?.updateSelection(hostView, position, position, -1, -1)
    }

    private fun showSoftInput() {
        val hostView = requireView()
        hostView.context.getSystemService(InputMethodManager::class.java)
            ?.showSoftInput(hostView, 0)
    }

    fun close() {
        val wasOpen = sessionJob != null
        sessionJob?.cancel()
        sessionJob = null
        if (wasOpen) imeHost.onSessionClosed()
    }
}

/**
 * Input connection with an invisible buffer: the keyboard's edits become terminal input, and reading the text around
 * the cursor gives what the keyboard typed in the current line ([TypedLine]), or nothing.
 */
internal class TerminalInputConnection(
    view: View,
    private val onEditCommands: (List<EditCommand>) -> Unit,
    private val textBeforeCursor: (Int) -> String = { "" },
    private val textAfterCursor: (Int) -> String = { "" }
) : BaseInputConnection(view, true) {
    private var pendingCommands = arrayListOf<EditCommand>()
    private var dispatchCommands = arrayListOf<EditCommand>()
    private var batchDepth = 0
    private var active = true

    override fun beginBatchEdit(): Boolean {
        if (!active) return false
        batchDepth++
        return true
    }

    override fun endBatchEdit(): Boolean {
        if (!active) return false
        if (batchDepth > 0) batchDepth--
        flushCommands()
        return batchDepth > 0
    }

    // The keyboard reads the text right after its own edits, inside the same batch: they are applied first, as a text
    // field would have them already, or it reads the text from before them and edits the wrong place.
    override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence {
        dispatchPending()
        return textBeforeCursor(length)
    }

    override fun getTextAfterCursor(length: Int, flags: Int): CharSequence {
        dispatchPending()
        return textAfterCursor(length)
    }

    override fun getSelectedText(flags: Int): CharSequence? = null

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
        enqueue(CommitTextCommand(text.toString(), newCursorPosition))

    override fun setComposingRegion(start: Int, end: Int): Boolean =
        enqueue(SetComposingRegionCommand(start, end))

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
        enqueue(SetComposingTextCommand(text.toString(), newCursorPosition))

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
        enqueue(DeleteSurroundingTextCommand(beforeLength, afterLength))

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
        enqueue(DeleteSurroundingTextInCodePointsCommand(beforeLength, afterLength))

    override fun setSelection(start: Int, end: Int): Boolean = enqueue(SetSelectionCommand(start, end))

    override fun finishComposingText(): Boolean = enqueue(FinishComposingTextCommand())

    override fun sendKeyEvent(event: KeyEvent): Boolean {
        if (!active) return false
        if (event.action != KeyEvent.ACTION_DOWN) return true
        return enqueueKeyEvent(event)
    }

    override fun closeConnection() {
        active = false
        pendingCommands.clear()
        dispatchCommands.clear()
        batchDepth = 0
        super.closeConnection()
    }

    private fun enqueueKeyEvent(event: KeyEvent): Boolean {
        val command = event.toEditCommand() ?: return super.sendKeyEvent(event)
        return enqueue(command)
    }

    private fun enqueue(command: EditCommand): Boolean {
        if (!active) return false
        pendingCommands += command
        flushCommands()
        return true
    }

    private fun flushCommands() {
        if (batchDepth > 0) return
        dispatchPending()
    }

    /** Sends the commands waiting for the end of a batch, also within it. */
    private fun dispatchPending() {
        if (pendingCommands.isEmpty()) return
        val commands = pendingCommands
        pendingCommands = dispatchCommands
        dispatchCommands = commands
        try {
            onEditCommands(commands)
        } finally {
            commands.clear()
        }
    }
}

internal fun EditorInfo.configureForTerminal(
    acceptsCommitContent: Boolean,
    privateInput: Boolean = false,
    privateImeOptions: String? = null,
    imeExtras: Map<String, List<String>> = emptyMap(),
) {
    // Private input (a password prompt) is a password field: no suggestions, corrections or learning.
    inputType = InputType.TYPE_CLASS_TEXT or if (privateInput) {
        InputType.TYPE_TEXT_VARIATION_PASSWORD
    } else {
        InputType.TYPE_TEXT_FLAG_MULTI_LINE
    }
    imeOptions = EditorInfo.IME_ACTION_NONE or
        EditorInfo.IME_FLAG_FORCE_ASCII or
        EditorInfo.IME_FLAG_NO_FULLSCREEN or
        if (privateInput) EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING else 0
    this.privateImeOptions = privateImeOptions
    if (imeExtras.isNotEmpty()) {
        val bundle = extras ?: Bundle().also { extras = it }
        imeExtras.forEach { (key, words) -> bundle.putStringArray(key, words.toTypedArray()) }
    }
    initialSelStart = 0
    initialSelEnd = 0
    if (acceptsCommitContent) {
        EditorInfoCompat.setContentMimeTypes(this, arrayOf(ImageMimeType))
    }
}

internal fun dispatchCommittedContent(
    contentInfo: InputContentInfoCompat,
    flags: Int,
    onCommitContent: (ClipData) -> Boolean,
): Boolean {
    if (!contentInfo.description.hasMimeType(ImageMimeType)) return false

    val requestsReadPermission =
        flags and InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0
    if (requestsReadPermission && runCatching { contentInfo.requestPermission() }.isFailure) {
        return false
    }

    val content = ClipData(contentInfo.description, ClipData.Item(contentInfo.contentUri))
    val accepted = onCommitContent(content)
    if (!accepted && requestsReadPermission) {
        contentInfo.releasePermission()
    }
    return accepted
}

private const val ImageMimeType = "image/*"

private fun KeyEvent.toEditCommand(): EditCommand? = when (keyCode) {
    KeyEvent.KEYCODE_DEL -> BackspaceCommand()
    KeyEvent.KEYCODE_ENTER -> CommitTextCommand("\n", 1)
    else -> unicodeChar.takeIf { it != 0 }?.let {
        CommitTextCommand(String(Character.toChars(it)), 1)
    }
}

/**
 * Adapter from the IME state machine's semantic terminal ops to the backend
 * contract. Ctrl/alt sticky modifiers are honored through
 * [TerminalInputTranslator].
 */
internal class CommandTerminalInput(
    private val translator: TerminalInputTranslator
) : ImeEditCommandProcessor.TerminalInput {

    override fun inputCodePoint(codePoint: Int) {
        translator.sendCodePoint(if (codePoint == '\n'.code) 13 else codePoint, alt = false)
    }

    override fun inputText(text: String) {
        // Keep Enter as CR before the translator's single-code-point fast path; LF is
        // accepted by line-oriented shells but is not the terminal Enter byte in raw-mode TUIs.
        translator.sendText(text.replace('\n', '\r'))
    }

    override fun delete() {
        val result = translator.submit(
            TerminalCommand.Key(keyCode = KeyEvent.KEYCODE_DEL, metaState = 0, down = true)
        )
        if (result !is TerminalCommandResult.Success) {
            translator.sendCodePoint(127, alt = false)
        }
    }

    override fun moveCursor(delta: Int) {
        if (delta == 0) return
        val result = translator.submit(TerminalCommand.CursorMove(delta))
        if (result is TerminalCommandResult.Success) return

        val keyCode = if (delta < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        repeat(abs(delta)) {
            translator.submit(TerminalCommand.Key(keyCode = keyCode, metaState = 0, down = true))
        }
    }
}
