package com.topjohnwu.magisk.ui.terminal

import android.view.KeyEvent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.topjohnwu.magisk.terminal.TerminalEmulator
import com.topjohnwu.magisk.terminal.TerminalInput
import com.topjohnwu.magisk.terminal.TerminalKeyEncoder

/** Keys commonly missing from phone keyboards. Modifiers apply to the next key. */
@Composable
fun TerminalKeyBar(emulator: TerminalEmulator, input: TerminalInput) {
    Row(Modifier.fillMaxWidth().navigationBarsPadding().horizontalScroll(rememberScrollState())) {
        FilterChip(selected = input.ctrl, onClick = { input.ctrl = !input.ctrl }, label = { Text("Ctrl") })
        FilterChip(selected = input.alt, onClick = { input.alt = !input.alt }, label = { Text("Alt") })
        val keys = listOf(
            "Esc" to KeyEvent.KEYCODE_ESCAPE, "Tab" to KeyEvent.KEYCODE_TAB,
            "←" to KeyEvent.KEYCODE_DPAD_LEFT, "↑" to KeyEvent.KEYCODE_DPAD_UP,
            "↓" to KeyEvent.KEYCODE_DPAD_DOWN, "→" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "Enter" to KeyEvent.KEYCODE_ENTER,
        )
        for ((name, code) in keys) {
            TextButton(onClick = {
                TerminalKeyEncoder.key(code, alt = input.alt, ctrl = input.ctrl,
                    applicationCursor = emulator.applicationCursorKeys)?.let(input::send)
                input.clearModifiers()
            }) { Text(name) }
        }
    }
}
