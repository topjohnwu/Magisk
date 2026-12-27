package com.topjohnwu.magisk.ui.terminal

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.InputType
import android.util.TypedValue
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.topjohnwu.magisk.terminal.TerminalEmulator
import com.topjohnwu.magisk.terminal.TerminalInput
import com.topjohnwu.magisk.terminal.TerminalKeyEncoder
import com.topjohnwu.magisk.terminal.TerminalMouseEncoder
import kotlin.math.floor
import kotlin.math.max

/** Android input and IME bridge for an interactive action terminal. */
class TerminalInputView(
    context: Context,
    val emulator: TerminalEmulator,
    private val input: TerminalInput,
) : View(context) {
    private val renderer = TerminalRenderer(
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics).toInt(),
        Typeface.MONOSPACE,
    )
    private var topRow = 0
    private var lastY = 0f
    private var scrollRemainder = 0f
    private var lastColumn = -1
    private var lastRow = -1
    private var mouseButton = 0
    private var trackingGesture = false
    private var pendingAccent = 0
    private val pressedKeys = mutableSetOf<Int>()
    private var keyboardRequested = false
    var inputEnabled = true
    var onResized: () -> Unit = {}

    init {
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isFocusableInTouchMode = true
        if (Build.VERSION.SDK_INT >= 26) {
            importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
    }

    private val screenUpdated: () -> Unit = {
        topRow = topRow.coerceAtLeast(-emulator.screen.activeTranscriptRows)
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        emulator.onScreenUpdate = screenUpdated
        // Focusing a custom View does not request the IME. Only the toolbar does that.
        post { requestFocus() }
    }

    override fun onDetachedFromWindow() {
        if (emulator.onScreenUpdate === screenUpdated) emulator.onScreenUpdate = null
        setKeyboardVisible(false)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val columns = max(4, (w / renderer.fontWidth).toInt())
        val rows = max(4, (h - renderer.fontLineSpacingAndAscent) / renderer.fontLineSpacing)
        emulator.resize(columns, rows, renderer.fontWidth.toInt(), renderer.fontLineSpacing)
        input.resize(columns, rows)
        topRow = topRow.coerceAtLeast(-emulator.screen.activeTranscriptRows)
        onResized()
    }

    override fun onDraw(canvas: Canvas) {
        renderer.render(emulator, canvas, topRow, -1, -1, -1, -1)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (inputEnabled && emulator.sendFocusEvents) input.send(if (gainFocus) "\u001b[I" else "\u001b[O")
    }

    fun setKeyboardVisible(visible: Boolean) {
        val changed = keyboardRequested != visible
        keyboardRequested = visible
        val manager = context.getSystemService(InputMethodManager::class.java)
        if (visible && inputEnabled) {
            requestFocus()
            if (changed) manager.restartInput(this)
            post { if (keyboardRequested) manager.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT) }
        } else {
            manager.hideSoftInputFromWindow(windowToken, 0)
            if (changed) manager.restartInput(this)
        }
    }

    fun paste() {
        if (!inputEnabled) return
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val clip = clipboard.primaryClip ?: return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).coerceToText(context)?.toString() ?: return
        input.send(TerminalKeyEncoder.paste(text, emulator.bracketedPaste))
        scrollToBottom()
    }

    private fun scrollToBottom() {
        topRow = 0
        invalidate()
    }

    private fun sendText(text: CharSequence) {
        if (!inputEnabled || text.isEmpty()) return
        val normalized = text.toString().replace("\r\n", "\r").replace('\n', '\r')
        val encoded = StringBuilder()
        var index = 0
        while (index < normalized.length) {
            val codePoint = Character.codePointAt(normalized, index)
            encoded.append(TerminalKeyEncoder.text(codePoint, input.ctrl, input.alt))
            index += Character.charCount(codePoint)
        }
        input.send(encoded.toString())
        input.clearModifiers()
        scrollToBottom()
    }

    override fun onCheckIsTextEditor() = inputEnabled && keyboardRequested

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!onCheckIsTextEditor()) return null
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_ACTION_NONE
        outAttrs.initialSelStart = 0
        outAttrs.initialSelEnd = 0
        return object : BaseInputConnection(this, true) {
            private val text = SpannableStringBuilder()
            override fun getEditable(): Editable = text

            private fun commitPending() {
                val value = text.toString()
                text.clear()
                clearMetaKeyStates(-1)
                sendText(value)
            }

            override fun commitText(value: CharSequence?, newCursorPosition: Int): Boolean {
                super.commitText(value, newCursorPosition)
                commitPending()
                return true
            }

            override fun finishComposingText(): Boolean {
                super.finishComposingText()
                commitPending()
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (text.isNotEmpty()) return super.deleteSurroundingText(beforeLength, afterLength)
                if (inputEnabled) {
                    input.send("\u007f".repeat(beforeLength.coerceIn(0, 1024)))
                    input.send("\u001b[3~".repeat(afterLength.coerceIn(0, 1024)))
                }
                return true
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                if (text.isNotEmpty()) return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
                return deleteSurroundingText(beforeLength, afterLength)
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean = dispatchKeyEvent(event)
            override fun performEditorAction(actionCode: Int): Boolean {
                sendText("\r")
                return true
            }

            override fun performContextMenuAction(id: Int): Boolean {
                if (id != android.R.id.paste) return false
                paste()
                return true
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!handleKeyDown(keyCode, event)) return super.onKeyDown(keyCode, event)
        pressedKeys.add(keyCode)
        return true
    }

    private fun handleKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!inputEnabled || keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (keyCode == KeyEvent.KEYCODE_PASTE ||
            (keyCode == KeyEvent.KEYCODE_V && event.isCtrlPressed && event.isShiftPressed)) {
            paste()
            return true
        }
        val altGr = event.isAltPressed && event.isCtrlPressed &&
            event.metaState and KeyEvent.META_ALT_RIGHT_ON != 0
        val ctrl = (event.isCtrlPressed && !altGr) || input.ctrl
        val alt = (event.isAltPressed && !altGr) || input.alt
        val special = TerminalKeyEncoder.key(keyCode, event.isShiftPressed, alt, ctrl,
            emulator.applicationCursorKeys, emulator.isKeypadApplicationMode())
        if (special != null) {
            input.send(special)
            input.clearModifiers()
            scrollToBottom()
            return true
        }
        if (KeyEvent.isModifierKey(keyCode)) return true
        val meta = if (altGr) event.metaState else event.metaState and
            (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK or KeyEvent.META_META_MASK).inv()
        var codePoint = event.getUnicodeChar(meta)
        if (codePoint == 0) return false
        if (codePoint and KeyCharacterMap.COMBINING_ACCENT != 0) {
            pendingAccent = codePoint and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        if (pendingAccent != 0) {
            val combined = KeyCharacterMap.getDeadChar(pendingAccent, codePoint)
            if (combined != 0) codePoint = combined else input.send(String(Character.toChars(pendingAccent)))
            pendingAccent = 0
        }
        input.send(TerminalKeyEncoder.text(codePoint, ctrl, alt))
        input.clearModifiers()
        scrollToBottom()
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (pressedKeys.remove(keyCode)) return true
        return super.onKeyUp(keyCode, event)
    }

    @Suppress("DEPRECATION")
    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN && event.characters != null) {
            sendText(event.characters)
            return true
        }
        return super.onKeyMultiple(keyCode, repeatCount, event)
    }

    private fun mouse(event: MotionEvent, release: Boolean = false, motion: Boolean = false, button: Int = mouseButton) {
        val column = floor(event.x / renderer.fontWidth).toInt().coerceIn(0, emulator.mColumns - 1) + 1
        val row = floor((event.y - renderer.fontLineSpacingAndAscent) / renderer.fontLineSpacing)
            .toInt().coerceIn(0, emulator.mRows - 1) + 1
        if (motion && column == lastColumn && row == lastRow) return
        lastColumn = column
        lastRow = row
        val modifiers = (if (event.metaState and KeyEvent.META_SHIFT_ON != 0) 4 else 0) or
            (if (event.metaState and KeyEvent.META_ALT_ON != 0) 8 else 0) or
            (if (event.metaState and KeyEvent.META_CTRL_ON != 0) 16 else 0)
        input.send(TerminalMouseEncoder.encode(button, column, row, release, motion, modifiers,
            emulator.mouseProtocol))
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            requestFocus()
            parent?.requestDisallowInterceptTouchEvent(true)
            trackingGesture = inputEnabled && emulator.mouseTracking != 0 &&
                event.metaState and KeyEvent.META_SHIFT_ON == 0
            lastColumn = -1
            lastRow = -1
            mouseButton = when {
                event.buttonState and MotionEvent.BUTTON_SECONDARY != 0 -> 2
                event.buttonState and MotionEvent.BUTTON_TERTIARY != 0 -> 1
                else -> 0
            }
            lastY = event.y
            scrollRemainder = 0f
            if (trackingGesture) {
                scrollToBottom()
                mouse(event)
            }
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (trackingGesture) {
                if (emulator.mouseTracking == 1002 || emulator.mouseTracking == 1003) mouse(event, motion = true)
            } else {
                scrollRemainder += lastY - event.y
                val rows = (scrollRemainder / renderer.fontLineSpacing).toInt()
                topRow = (topRow + rows).coerceIn(-emulator.screen.activeTranscriptRows, 0)
                scrollRemainder -= rows * renderer.fontLineSpacing
                lastY = event.y
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (trackingGesture && emulator.mouseTracking != 9) mouse(event, release = true)
                trackingGesture = false
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
            if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
                val delta = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (delta == 0f) return super.onGenericMotionEvent(event)
                if (inputEnabled && emulator.mouseTracking != 0 &&
                    event.metaState and KeyEvent.META_SHIFT_ON == 0) {
                    repeat(max(1, kotlin.math.abs(delta).toInt())) { mouse(event, button = if (delta > 0) 64 else 65) }
                } else {
                    topRow = (topRow - (delta * 3).toInt()).coerceIn(-emulator.screen.activeTranscriptRows, 0)
                    invalidate()
                }
                return true
            }
            if (inputEnabled && emulator.mouseTracking == 1003 && event.actionMasked == MotionEvent.ACTION_HOVER_MOVE) {
                mouse(event, motion = true, button = 3)
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }
}
