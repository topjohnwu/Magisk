package com.topjohnwu.magisk.terminal

import android.view.KeyEvent

/** Xterm key sequences. Unicode text is handled separately from special keys. */
object TerminalKeyEncoder {
    fun key(
        code: Int,
        shift: Boolean = false,
        alt: Boolean = false,
        ctrl: Boolean = false,
        applicationCursor: Boolean = false,
        applicationKeypad: Boolean = false,
    ): String? {
        val modifier = 1 + (if (shift) 1 else 0) + (if (alt) 2 else 0) + (if (ctrl) 4 else 0)
        fun cursor(final: Char) = when {
            modifier != 1 -> "\u001b[1;$modifier$final"
            applicationCursor -> "\u001bO$final"
            else -> "\u001b[$final"
        }
        fun tilde(number: Int) = if (modifier == 1) "\u001b[$number~" else "\u001b[$number;$modifier~"
        fun prefix(text: String) = if (alt) "\u001b$text" else text
        if (applicationKeypad) {
            val final = when (code) {
                in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 ->
                    'p' + (code - KeyEvent.KEYCODE_NUMPAD_0)
                KeyEvent.KEYCODE_NUMPAD_ENTER -> 'M'
                KeyEvent.KEYCODE_NUMPAD_DIVIDE -> 'o'
                KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 'j'
                KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> 'm'
                KeyEvent.KEYCODE_NUMPAD_ADD -> 'k'
                KeyEvent.KEYCODE_NUMPAD_DOT -> 'n'
                KeyEvent.KEYCODE_NUMPAD_COMMA -> 'l'
                KeyEvent.KEYCODE_NUMPAD_EQUALS -> 'X'
                else -> null
            }
            if (final != null) return "\u001bO$final"
        }
        return when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> cursor('A')
            KeyEvent.KEYCODE_DPAD_DOWN -> cursor('B')
            KeyEvent.KEYCODE_DPAD_RIGHT -> cursor('C')
            KeyEvent.KEYCODE_DPAD_LEFT -> cursor('D')
            KeyEvent.KEYCODE_MOVE_HOME -> cursor('H')
            KeyEvent.KEYCODE_MOVE_END -> cursor('F')
            KeyEvent.KEYCODE_INSERT -> tilde(2)
            KeyEvent.KEYCODE_FORWARD_DEL -> tilde(3)
            KeyEvent.KEYCODE_PAGE_UP -> tilde(5)
            KeyEvent.KEYCODE_PAGE_DOWN -> tilde(6)
            KeyEvent.KEYCODE_ESCAPE -> prefix("\u001b")
            KeyEvent.KEYCODE_TAB -> if (shift) "\u001b[Z" else prefix("\t")
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> prefix("\r")
            KeyEvent.KEYCODE_DEL -> prefix(if (ctrl) "\b" else "\u007f")
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F4 -> {
                val final = 'P' + code - KeyEvent.KEYCODE_F1
                if (modifier == 1) "\u001bO$final" else "\u001b[1;$modifier$final"
            }
            in KeyEvent.KEYCODE_F5..KeyEvent.KEYCODE_F12 ->
                tilde(intArrayOf(15, 17, 18, 19, 20, 21, 23, 24)[code - KeyEvent.KEYCODE_F5])
            else -> null
        }
    }

    fun text(codePoint: Int, ctrl: Boolean = false, alt: Boolean = false): String {
        val value = if (ctrl) when (codePoint) {
            in 'a'.code..'z'.code -> codePoint - 'a'.code + 1
            in '@'.code..'_'.code -> codePoint - '@'.code
            ' '.code, '2'.code -> 0
            '3'.code -> 27
            '4'.code -> 28
            '5'.code -> 29
            '6'.code -> 30
            '7'.code, '/'.code -> 31
            '8'.code, '?'.code -> 127
            else -> codePoint
        } else codePoint
        val text = String(Character.toChars(value))
        return if (alt) "\u001b$text" else text
    }

    fun paste(text: String, bracketed: Boolean): String {
        val clean = text.replace("\u001b", "").replace("\r\n", "\n").replace('\n', '\r')
        return if (bracketed) "\u001b[200~$clean\u001b[201~" else clean
    }
}
