package com.topjohnwu.magisk.ui.module

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.topjohnwu.magisk.arch.BaseViewModel
import com.topjohnwu.magisk.core.ktx.timeFormatStandard
import com.topjohnwu.magisk.core.ktx.toTime
import com.topjohnwu.magisk.terminal.TerminalEmulator
import com.topjohnwu.magisk.terminal.TerminalInput
import com.topjohnwu.magisk.terminal.runSuCommand
import com.topjohnwu.magisk.terminal.shellQuoted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ActionViewModel(private val savedState: SavedStateHandle) : BaseViewModel() {

    enum class State {
        RUNNING, SUCCESS, FAILED
    }

    /**
     * Whether the action was started before the process died. The action and its output only
     * lived in memory and are gone, so it must never run again: repeating it may not be safe.
     */
    val isInterrupted = savedState.get<Boolean>(KEY_STARTED) == true

    private val _actionState = MutableStateFlow(State.RUNNING)
    val actionState: StateFlow<State> = _actionState.asStateFlow()

    var actionDir: String = ""
    var actionName: String = ""

    val input = TerminalInput()

    val emulator = TerminalEmulator(
        columns = 256,
        rows = 40,
        cellWidthPixels = 0,
        cellHeightPixels = 0,
        transcriptRows = null,
    ).apply {
        onWrite = input::send
    }

    private val terminalReady = CompletableDeferred<Unit>()

    /** Called by the UI once the terminal has been sized to its viewport. */
    fun onTerminalResized() {
        terminalReady.complete(Unit)
    }

    fun startRunAction() {
        savedState[KEY_STARTED] = true
        viewModelScope.launch {
            // Start the command with the real terminal size
            terminalReady.await()
            val columns = emulator.mColumns
            val rows = emulator.mRows
            val success = withContext(Dispatchers.IO) {
                runSuCommand(
                    emulator, columns, rows,
                    "export MAGISK_ACTION_VERSION=1 " +
                        "MAGISK_ACTION_CAPABILITIES='keyboard mouse paste resize'; " +
                        "cd ${"/data/adb/modules/$actionDir".shellQuoted()} && sh ./action.sh",
                    input,
                )
            }

            _actionState.value = if (success) State.SUCCESS else State.FAILED
        }
    }

    fun saveLog() {
        val name = "%s_action_log_%s.log".format(
            actionName,
            System.currentTimeMillis().toTime(timeFormatStandard)
        )
        saveLogFile(name) { it.write(emulator.screen.transcriptText) }
    }

    override fun onCleared() {
        input.close()
    }

    companion object {
        private const val KEY_STARTED = "started"
    }
}
