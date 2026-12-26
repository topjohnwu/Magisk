package com.topjohnwu.magisk.terminal

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test

class TerminalInputTest {
    @Test fun cursorAndModifierKeys() {
        assertEquals("\u001b[A", TerminalKeyEncoder.key(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals("\u001bOA", TerminalKeyEncoder.key(KeyEvent.KEYCODE_DPAD_UP, applicationCursor = true))
        assertEquals("\u001b[1;7D", TerminalKeyEncoder.key(KeyEvent.KEYCODE_DPAD_LEFT, alt = true, ctrl = true))
        assertEquals("\u001b[Z", TerminalKeyEncoder.key(KeyEvent.KEYCODE_TAB, shift = true))
        assertEquals("\u001b[3~", TerminalKeyEncoder.key(KeyEvent.KEYCODE_FORWARD_DEL))
        assertEquals("\u001b[24;2~", TerminalKeyEncoder.key(KeyEvent.KEYCODE_F12, shift = true))
        assertEquals("\u001bOq", TerminalKeyEncoder.key(KeyEvent.KEYCODE_NUMPAD_1, applicationKeypad = true))
        assertEquals("\r", TerminalKeyEncoder.key(KeyEvent.KEYCODE_ENTER))
    }

    @Test fun unicodeAndControlText() {
        assertEquals("\u0003", TerminalKeyEncoder.text('c'.code, ctrl = true))
        assertEquals("\u0003", TerminalKeyEncoder.text('C'.code, ctrl = true))
        assertEquals("\u0000", TerminalKeyEncoder.text(' '.code, ctrl = true))
        assertEquals("\u001bx", TerminalKeyEncoder.text('x'.code, alt = true))
        assertEquals("中", TerminalKeyEncoder.text('中'.code))
        assertEquals("😀", TerminalKeyEncoder.text(0x1f600))
    }

    @Test fun bracketedPasteCannotCloseItsOwnEnvelope() {
        assertEquals("hello\rworld", TerminalKeyEncoder.paste("hello\r\nworld", false))
        assertEquals("\u001b[200~a[201~b\u001b[201~", TerminalKeyEncoder.paste("a\u001b[201~b", true))
    }

    @Test fun mouseReportsUseCorrectCoordinatesAndReleaseEncoding() {
        assertArrayEquals(byteArrayOf(27, 91, 77, 32, 33, 34), TerminalMouseEncoder.encode(0, 1, 2))
        assertArrayEquals(byteArrayOf(27, 91, 77, 35, 33, 34), TerminalMouseEncoder.encode(0, 1, 2, release = true))
        assertEquals("\u001b[<0;300;500M", TerminalMouseEncoder.encode(0, 300, 500, protocol = 1006).decodeToString())
        assertEquals("\u001b[<0;3;4m", TerminalMouseEncoder.encode(0, 3, 4, release = true, protocol = 1006).decodeToString())
        assertEquals("\u001b[<52;3;4M", TerminalMouseEncoder.encode(0, 3, 4, motion = true, modifiers = 20, protocol = 1006).decodeToString())
        assertEquals("\u001b[64;3;4M", TerminalMouseEncoder.encode(0, 3, 4, motion = true, protocol = 1015).decodeToString())
        assertArrayEquals(byteArrayOf(), TerminalMouseEncoder.encode(0, 224, 1))
        assertArrayEquals(byteArrayOf(), TerminalMouseEncoder.encode(0, 0, 1, protocol = 1006))
        assertArrayEquals(byteArrayOf(27, 91, 77, 32, 0xc4.toByte(), 0x80.toByte(), 33),
            TerminalMouseEncoder.encode(0, 224, 1, protocol = 1005))
    }

    private fun emulator() = TerminalEmulator(80, 24, 8, 16, null)
    private fun TerminalEmulator.feed(text: String) = text.toByteArray().let { append(it, it.size) }

    @Test fun applicationModesAndMouseModesFollowProgramRequests() {
        val terminal = emulator()
        terminal.feed("\u001b[?1;1002;1006;2004h")
        assertTrue(terminal.applicationCursorKeys)
        assertTrue(terminal.bracketedPaste)
        assertEquals(1002, terminal.mouseTracking)
        assertEquals(1006, terminal.mouseProtocol)
        terminal.feed("\u001b[?1003h")
        assertEquals(1003, terminal.mouseTracking)
        terminal.feed("\u001b[?1003l")
        assertEquals(0, terminal.mouseTracking)
        terminal.feed("\u001b[?1;1006;2004l")
        assertFalse(terminal.applicationCursorKeys)
        assertFalse(terminal.bracketedPaste)
        assertEquals(0, terminal.mouseProtocol)
    }

    @Test fun programsCanQueryCursorPositionAndTerminalStatus() {
        val terminal = emulator()
        val responses = mutableListOf<String>()
        terminal.onWrite = { responses += it.decodeToString() }
        terminal.feed("\u001b[3;7H\u001b[6n\u001b[5n\u001b[?6n\u001b[c\u001b[>c")
        assertEquals(listOf("\u001b[3;7R", "\u001b[0n", "\u001b[?3;7R", "\u001b[?1;2c", "\u001b[>0;1;0c"), responses)
    }
}
