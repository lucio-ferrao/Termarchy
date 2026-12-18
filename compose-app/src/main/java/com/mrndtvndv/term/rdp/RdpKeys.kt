package com.mrndtvndv.term.rdp

import android.view.KeyEvent

/**
 * As teclas e os botões do RDP: os scancodes do teclado PC (conjunto 1, com [EXTENDED] nas teclas estendidas) das
 * teclas do Android, e as flags dos eventos de rato. O servidor aplica a disposição do teclado dele aos scancodes; o
 * texto do teclado do ecrã vai em Unicode e não passa por aqui.
 */
object RdpKeys {
    const val EXTENDED = 0x100

    const val SHIFT = 0x2A
    const val CTRL = 0x1D
    const val ALT = 0x38
    const val ENTER = 0x1C
    const val BACKSPACE = 0x0E
    const val DELETE = EXTENDED or 0x53

    // PTR_FLAGS_* e PTR_XFLAGS_* do MS-RDPBCGR, como em freerdp/input.h
    const val PTR_MOVE = 0x0800
    const val PTR_DOWN = 0x8000
    const val PTR_BUTTON1 = 0x1000
    const val PTR_BUTTON2 = 0x2000
    const val PTR_BUTTON3 = 0x4000
    const val PTR_WHEEL = 0x0200
    const val PTR_HWHEEL = 0x0400
    const val PTR_WHEEL_NEGATIVE = 0x0100

    /** Um passo da roda, como o de um rato (WHEEL_DELTA). */
    const val WHEEL_STEP = 120

    /** As flags de uma rotação da roda de [delta] (positivo = para cima ou para a direita), entre -255 e 255. */
    fun wheelFlags(delta: Int, horizontal: Boolean): Int {
        val clamped = delta.coerceIn(-0xFF, 0xFF)
        val axis = if (horizontal) PTR_HWHEEL else PTR_WHEEL
        // negativo em complemento para dois com 9 bits, o bit de sinal sendo PTR_FLAGS_WHEEL_NEGATIVE
        return if (clamped < 0) axis or PTR_WHEEL_NEGATIVE or ((0x100 + clamped) and 0xFF) else axis or clamped
    }

    /** O scancode da tecla [keyCode] do Android, ou null se não tem. */
    fun scancode(keyCode: Int): Int? = SCANCODES[keyCode]

    /** O scancode da letra ou do algarismo [char] num teclado PC, para atalhos como Ctrl+C. */
    fun scancodeOfChar(char: Char): Int? = when (char.lowercaseChar()) {
        in 'a'..'z' -> scancode(KeyEvent.KEYCODE_A + (char.lowercaseChar() - 'a'))
        in '0'..'9' -> scancode(KeyEvent.KEYCODE_0 + (char - '0'))
        ' ' -> scancode(KeyEvent.KEYCODE_SPACE)
        else -> null
    }

    private val SCANCODES: Map<Int, Int> = buildMap {
        val letters = intArrayOf(
            0x1E, 0x30, 0x2E, 0x20, 0x12, 0x21, 0x22, 0x23, 0x17, 0x24, 0x25, 0x26, 0x32,
            0x31, 0x18, 0x19, 0x10, 0x13, 0x1F, 0x14, 0x16, 0x2F, 0x11, 0x2D, 0x15, 0x2C,
        )
        letters.forEachIndexed { index, code -> put(KeyEvent.KEYCODE_A + index, code) }
        put(KeyEvent.KEYCODE_0, 0x0B)
        for (digit in 1..9) put(KeyEvent.KEYCODE_0 + digit, 0x01 + digit)
        val functions = intArrayOf(0x3B, 0x3C, 0x3D, 0x3E, 0x3F, 0x40, 0x41, 0x42, 0x43, 0x44, 0x57, 0x58)
        functions.forEachIndexed { index, code -> put(KeyEvent.KEYCODE_F1 + index, code) }
        put(KeyEvent.KEYCODE_ESCAPE, 0x01)
        put(KeyEvent.KEYCODE_MINUS, 0x0C)
        put(KeyEvent.KEYCODE_EQUALS, 0x0D)
        put(KeyEvent.KEYCODE_DEL, BACKSPACE)
        put(KeyEvent.KEYCODE_TAB, 0x0F)
        put(KeyEvent.KEYCODE_LEFT_BRACKET, 0x1A)
        put(KeyEvent.KEYCODE_RIGHT_BRACKET, 0x1B)
        put(KeyEvent.KEYCODE_ENTER, ENTER)
        put(KeyEvent.KEYCODE_CTRL_LEFT, CTRL)
        put(KeyEvent.KEYCODE_SEMICOLON, 0x27)
        put(KeyEvent.KEYCODE_APOSTROPHE, 0x28)
        put(KeyEvent.KEYCODE_GRAVE, 0x29)
        put(KeyEvent.KEYCODE_SHIFT_LEFT, SHIFT)
        put(KeyEvent.KEYCODE_BACKSLASH, 0x2B)
        put(KeyEvent.KEYCODE_COMMA, 0x33)
        put(KeyEvent.KEYCODE_PERIOD, 0x34)
        put(KeyEvent.KEYCODE_SLASH, 0x35)
        put(KeyEvent.KEYCODE_SHIFT_RIGHT, 0x36)
        put(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, 0x37)
        put(KeyEvent.KEYCODE_ALT_LEFT, ALT)
        put(KeyEvent.KEYCODE_SPACE, 0x39)
        put(KeyEvent.KEYCODE_CAPS_LOCK, 0x3A)
        put(KeyEvent.KEYCODE_NUM_LOCK, 0x45)
        put(KeyEvent.KEYCODE_SCROLL_LOCK, 0x46)
        put(KeyEvent.KEYCODE_NUMPAD_7, 0x47)
        put(KeyEvent.KEYCODE_NUMPAD_8, 0x48)
        put(KeyEvent.KEYCODE_NUMPAD_9, 0x49)
        put(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, 0x4A)
        put(KeyEvent.KEYCODE_NUMPAD_4, 0x4B)
        put(KeyEvent.KEYCODE_NUMPAD_5, 0x4C)
        put(KeyEvent.KEYCODE_NUMPAD_6, 0x4D)
        put(KeyEvent.KEYCODE_NUMPAD_ADD, 0x4E)
        put(KeyEvent.KEYCODE_NUMPAD_1, 0x4F)
        put(KeyEvent.KEYCODE_NUMPAD_2, 0x50)
        put(KeyEvent.KEYCODE_NUMPAD_3, 0x51)
        put(KeyEvent.KEYCODE_NUMPAD_0, 0x52)
        put(KeyEvent.KEYCODE_NUMPAD_DOT, 0x53)
        put(KeyEvent.KEYCODE_NUMPAD_ENTER, EXTENDED or ENTER)
        put(KeyEvent.KEYCODE_CTRL_RIGHT, EXTENDED or CTRL)
        put(KeyEvent.KEYCODE_NUMPAD_DIVIDE, EXTENDED or 0x35)
        put(KeyEvent.KEYCODE_SYSRQ, EXTENDED or 0x37)
        put(KeyEvent.KEYCODE_ALT_RIGHT, EXTENDED or ALT)
        put(KeyEvent.KEYCODE_MOVE_HOME, EXTENDED or 0x47)
        put(KeyEvent.KEYCODE_DPAD_UP, EXTENDED or 0x48)
        put(KeyEvent.KEYCODE_PAGE_UP, EXTENDED or 0x49)
        put(KeyEvent.KEYCODE_DPAD_LEFT, EXTENDED or 0x4B)
        put(KeyEvent.KEYCODE_DPAD_RIGHT, EXTENDED or 0x4D)
        put(KeyEvent.KEYCODE_MOVE_END, EXTENDED or 0x4F)
        put(KeyEvent.KEYCODE_DPAD_DOWN, EXTENDED or 0x50)
        put(KeyEvent.KEYCODE_PAGE_DOWN, EXTENDED or 0x51)
        put(KeyEvent.KEYCODE_INSERT, EXTENDED or 0x52)
        put(KeyEvent.KEYCODE_FORWARD_DEL, DELETE)
        put(KeyEvent.KEYCODE_META_LEFT, EXTENDED or 0x5B)
        put(KeyEvent.KEYCODE_META_RIGHT, EXTENDED or 0x5C)
        put(KeyEvent.KEYCODE_MENU, EXTENDED or 0x5D)
    }
}
