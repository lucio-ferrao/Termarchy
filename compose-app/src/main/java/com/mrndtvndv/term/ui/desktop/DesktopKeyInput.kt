package com.mrndtvndv.term.ui.desktop

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.mrndtvndv.term.herdr.KeyboardContext
import com.mrndtvndv.term.rdp.RdpConnection
import com.mrndtvndv.term.rdp.RdpKeys
import com.mrndtvndv.term.ui.keyboard.ModifierKeys

/**
 * O teclado para o ambiente de trabalho: o que se escreve vai em Unicode, as teclas especiais (Esc, Tab, setas, Ctrl,
 * Alt…) em scancodes; com Ctrl ou Alt da barra armados, uma letra ou um algarismo vai como atalho (Ctrl+C). [modifiers]
 * são os da barra de teclas.
 */
internal class DesktopKeys(private val rdp: RdpConnection, private val modifiers: ModifierKeys) {

    /** A tecla [keyCode] do Android premida e largada, com os modificadores da barra e os dados ([shift]…). */
    fun press(keyCode: Int, ctrl: Boolean = false, alt: Boolean = false, shift: Boolean = false) {
        val scancode = RdpKeys.scancode(keyCode) ?: return
        val withCtrl = modifiers.readCtrl() || ctrl
        val withAlt = modifiers.readAlt() || alt
        chord(scancode, withCtrl, withAlt, shift)
        modifiers.clearConsumed()
    }

    /** Texto escrito: atalho se Ctrl ou Alt da barra estão armados e é uma tecla só, senão Unicode. */
    fun type(text: String) {
        if (text.isEmpty()) return
        val single = text.singleOrNull()?.let(RdpKeys::scancodeOfChar)
        if (single != null && (modifiers.readCtrl() or modifiers.readAlt())) {
            chord(single, modifiers.readCtrl(), modifiers.readAlt(), shift = text.single().isUpperCase())
            modifiers.clearConsumed()
            return
        }
        // a mudança de linha e a tabulação são teclas: o texto de uma aplicação pode não as aceitar como caracteres
        var plain = StringBuilder()
        for (char in text) {
            val key = when (char) {
                '\n' -> RdpKeys.ENTER
                '\t' -> RdpKeys.scancode(KeyEvent.KEYCODE_TAB)
                else -> null
            }
            if (key == null) {
                plain.append(char)
                continue
            }
            if (plain.isNotEmpty()) rdp.text(plain.toString())
            plain = StringBuilder()
            tap(key)
        }
        if (plain.isNotEmpty()) rdp.text(plain.toString())
    }

    fun backspace(times: Int) = repeat(times) { tap(RdpKeys.BACKSPACE) }

    fun delete(times: Int) = repeat(times) { tap(RdpKeys.DELETE) }

    /** Uma tecla física, premida ou largada tal como vem; o servidor junta-lhe os modificadores premidos. */
    fun physical(event: KeyEvent): Boolean {
        val scancode = RdpKeys.scancode(event.keyCode)
        if (scancode == null) {
            val char = event.unicodeChar
            if (event.action == KeyEvent.ACTION_DOWN && char != 0) rdp.text(String(Character.toChars(char)))
            return char != 0
        }
        when (event.action) {
            KeyEvent.ACTION_DOWN -> rdp.key(true, scancode)
            KeyEvent.ACTION_UP -> rdp.key(false, scancode)
            else -> return false
        }
        return true
    }

    private fun tap(scancode: Int) {
        rdp.key(true, scancode)
        rdp.key(false, scancode)
    }

    private fun chord(scancode: Int, ctrl: Boolean, alt: Boolean, shift: Boolean) {
        val held = buildList {
            if (ctrl) add(RdpKeys.CTRL)
            if (alt) add(RdpKeys.ALT)
            if (shift) add(RdpKeys.SHIFT)
        }
        held.forEach { rdp.key(true, it) }
        tap(scancode)
        held.asReversed().forEach { rdp.key(false, it) }
    }
}

/**
 * Uma vista invisível que recebe o teclado: o do ecrã por [onCreateInputConnection], o físico por onKeyDown/onKeyUp.
 * Diz ao teclado (o Lume lê `org.ferrao.homekey.context`) que é um programa de ecrã inteiro, sem sugestões nem
 * correções; o texto ainda em composição vai sendo corrigido com retrocessos, só nas diferenças.
 */
internal class DesktopKeyInput(context: Context) : View(context) {
    var keys: DesktopKeys? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_ACTION_NONE
        outAttrs.privateImeOptions = KeyboardContext(KeyboardContext.Kind.FULLSCREEN, "rdp").imeOption
        return DesktopInputConnection(this)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        keyCode != KeyEvent.KEYCODE_BACK && keys?.physical(event) == true || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        keyCode != KeyEvent.KEYCODE_BACK && keys?.physical(event) == true || super.onKeyUp(keyCode, event)

    /** Abre o teclado do ecrã, ou fecha-o se está aberto ([open] falso). */
    fun showKeyboard(open: Boolean) {
        val manager = context.getSystemService(InputMethodManager::class.java) ?: return
        if (open) {
            requestFocus()
            manager.showSoftInput(this, 0)
        } else {
            manager.hideSoftInputFromWindow(windowToken, 0)
        }
    }

    private class DesktopInputConnection(private val view: DesktopKeyInput) : BaseInputConnection(view, false) {
        /** O texto em composição, já enviado. */
        private var composing = ""

        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            replaceComposing(text.toString())
            composing = ""
            return true
        }

        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
            replaceComposing(text.toString())
            composing = text.toString()
            return true
        }

        override fun finishComposingText(): Boolean {
            composing = ""
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            view.keys?.backspace(beforeLength)
            view.keys?.delete(afterLength)
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            val keys = view.keys ?: return false
            // as teclas do teclado do ecrã chegam assim (retrocesso, Enter, setas): premidas e largadas
            if (event.action != KeyEvent.ACTION_DOWN) return true
            if (RdpKeys.scancode(event.keyCode) == null && event.unicodeChar != 0) {
                keys.type(String(Character.toChars(event.unicodeChar)))
            } else {
                keys.press(
                    event.keyCode,
                    ctrl = event.isCtrlPressed,
                    alt = event.isAltPressed,
                    shift = event.isShiftPressed,
                )
            }
            return true
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            view.keys?.press(KeyEvent.KEYCODE_ENTER)
            return true
        }

        /** Troca o que estava em composição por [text], mandando só a diferença. */
        private fun replaceComposing(text: String) {
            val keys = view.keys ?: return
            val common = composing.commonPrefixWith(text).length
            keys.backspace(composing.length - common)
            keys.type(text.substring(common))
        }
    }
}
