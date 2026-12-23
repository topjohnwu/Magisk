package com.topjohnwu.magisk.ui.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.topjohnwu.magisk.terminal.TerminalEmulator
import com.topjohnwu.magisk.terminal.TerminalInput
import com.topjohnwu.magisk.ui.MainActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
class TerminalInputViewTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var terminal: TerminalInputView
    private lateinit var connection: InputConnection
    private lateinit var emulator: TerminalEmulator
    private lateinit var input: TerminalInput
    private lateinit var tty: File
    private val bytes = ByteArrayOutputStream()

    @Before fun setUp() {
        input = TerminalInput()
        tty = File.createTempFile("input-test", null, instrumentation.targetContext.cacheDir)
        tty.writeText("/dev/pts/1\n1234\n")
        input.attach(bytes, tty, "/unused") {}
        instrumentation.runOnMainSync {
            emulator = TerminalEmulator(80, 24, 8, 16, null)
            terminal = TerminalInputView(instrumentation.targetContext, emulator, input)
            terminal.setKeyboardVisible(true)
            connection = terminal.onCreateInputConnection(EditorInfo())!!
        }
    }

    @After fun tearDown() {
        input.detach()
        tty.delete()
    }

    private fun expect(text: String) {
        val deadline = SystemClock.uptimeMillis() + 3000
        while (bytes.size() < text.toByteArray().size && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(10)
        }
        assertEquals(text, bytes.toString("UTF-8"))
    }

    @Test fun composingTextIsSentOnlyWhenCommitted() {
        instrumentation.runOnMainSync {
            connection.setComposingText("ni", 1)
            connection.setComposingText("你", 1)
            assertEquals(0, bytes.size())
            connection.commitText("你好😀", 1)
            connection.finishComposingText()
        }
        expect("你好😀")
    }

    @Test fun inputMethodIsDisabledUntilRequested() {
        instrumentation.runOnMainSync {
            val view = TerminalInputView(instrumentation.targetContext, emulator, input)
            assertFalse(view.onCheckIsTextEditor())
            assertNull(view.onCreateInputConnection(EditorInfo()))
            view.setKeyboardVisible(true)
            assertTrue(view.onCheckIsTextEditor())
            assertNotNull(view.onCreateInputConnection(EditorInfo()))
            view.setKeyboardVisible(false)
            assertNull(view.onCreateInputConnection(EditorInfo()))
        }
    }

    @Test fun finishingCompositionCommitsOnce() {
        instrumentation.runOnMainSync {
            connection.setComposingText("é", 1)
            connection.finishComposingText()
            connection.finishComposingText()
        }
        expect("é")
    }

    @Test fun deletionEditingAndEnter() {
        instrumentation.runOnMainSync {
            connection.setComposingText("abc", 1)
            // Android deletes around the composing region, leaving the candidate unchanged.
            connection.deleteSurroundingText(1, 0)
            connection.setComposingText("ab", 1)
            connection.finishComposingText()
            connection.deleteSurroundingText(1, 1)
            connection.performEditorAction(EditorInfo.IME_ACTION_DONE)
        }
        expect("ab\u007f\u001b[3~\r")
    }

    @Test fun softControlModifierAndHardwareArrowKeys() {
        instrumentation.runOnMainSync {
            input.ctrl = true
            connection.commitText("c", 1)
            assertFalse(input.ctrl)
            emulator.doDecSetOrReset(true, 1)
            terminal.onKeyDown(KeyEvent.KEYCODE_DPAD_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
            terminal.onKeyDown(KeyEvent.KEYCODE_TAB, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB))
        }
        expect("\u0003\u001bOA\t")
    }

    @Test fun hardwareUnicodeAndModifiers() {
        instrumentation.runOnMainSync {
            terminal.onKeyDown(KeyEvent.KEYCODE_C, KeyEvent(0, 0, KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON))
            terminal.onKeyDown(KeyEvent.KEYCODE_X, KeyEvent(0, 0, KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_X, 0, KeyEvent.META_ALT_ON))
        }
        expect("\u0003\u001bx")
    }

    @Test fun touchReportsPressAndReleaseWhenRequested() {
        instrumentation.runOnMainSync {
            emulator.doDecSetOrReset(true, 1000)
            emulator.doDecSetOrReset(true, 1006)
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(0, 0, action, 0f, 0f, 0)
                terminal.onTouchEvent(event)
                event.recycle()
            }
        }
        expect("\u001b[<0;1;1M\u001b[<0;1;1m")
    }

    @Test fun touchDoesNotSendKeysWithoutMouseTracking() {
        instrumentation.runOnMainSync {
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(0, 0, action, 0f, 0f, 0)
                terminal.onTouchEvent(event)
                event.recycle()
            }
            connection.commitText("x", 1)
        }
        expect("x")
    }

    @Test fun pasteUsesBracketedPasteAndDoesNotApplyKeyModifiers() {
        // Android only allows clipboard reads while the app has focus.
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            instrumentation.waitForIdleSync()
            activity.onActivity {
                val clipboard = it.getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(ClipData.newPlainText("test", "你好\nworld"))
                emulator.doDecSetOrReset(true, 2004)
                input.ctrl = true
                terminal.paste()
            }
            expect("\u001b[200~你好\rworld\u001b[201~")
        }
    }
}
