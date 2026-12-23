package com.topjohnwu.magisk.terminal

import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.utils.ShellInit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File

private val terminalScope = CoroutineScope(Dispatchers.Main.immediate)

fun TerminalEmulator.appendOnMain(bytes: ByteArray, len: Int) {
    terminalScope.launch {
        append(bytes, len)
        onScreenUpdate?.invoke()
    }
}

fun TerminalEmulator.appendLineOnMain(line: String) {
    terminalScope.launch {
        val clear = if (inPlaceNewlines > 0) {
            "\r\u001b[${inPlaceNewlines}A\u001b[J"
        } else {
            "\r\u001b[2K"
        }
        val text = if (line.startsWith('\r')) {
            val content = line.substring(1)
            inPlaceNewlines = content.count { it == '\n' }
            "$clear${content.replace("\n", "\r\n")}"
        } else {
            inPlaceNewlines = 0
            "$clear$line\r\n"
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        append(bytes, bytes.size)
        onScreenUpdate?.invoke()
    }
}

/** Quote a string as a single shell word, so it is never interpreted by the shell. */
fun String.shellQuoted() = "'" + replace("'", "'\\''") + "'"

/**
 * Run a command as root inside a PTY (via busybox script).
 * Reads raw bytes from the process and feeds them to the terminal emulator.
 * Must be called from a background thread. [columns] and [rows] should be read from the
 * emulator on the main thread, after the terminal has been sized to its viewport.
 * Returns true if the command exits with code 0.
 */
fun runSuCommand(
    emulator: TerminalEmulator,
    columns: Int,
    rows: Int,
    command: String,
    input: TerminalInput? = null,
): Boolean {
    // busybox script always exits with 0, so have the command write its exit code to a file
    val exitFile = File.createTempFile("exit", null, AppContext.cacheDir)
    val ttyFile = if (input != null) File.createTempFile("tty", null, AppContext.cacheDir) else null
    return try {
        ShellInit.newBuilder().build().use { shell ->
            if (!shell.isRoot) {
                emulator.appendLineOnMain("! Root access denied")
                return false
            }
            val bb = ShellInit.busyboxPath ?: return false
            shell.execTask { stdin, stdout, _ ->
                // busybox script starts $SHELL (/system/bin/sh), so re-exec into BusyBox ash.
                // ASH_STANDALONE, MAGISKTMP, BOOTMODE, PATH, and --mount-master are already
                // inherited from ShellInit.
                val ttyCommand = ttyFile?.let { "{ tty; echo \$\$; } > ${it.path.shellQuoted()}; " }.orEmpty()
                val shellCmd = ttyCommand + "stty cols $columns rows $rows 2>/dev/null; " +
                    "($command); echo \$? > ${exitFile.path.shellQuoted()}"
                val wrappedCmd = "exec ${bb.shellQuoted()} sh -c ${shellCmd.shellQuoted()}"
                val cmd = "exec 2>&1; export TERM=xterm-256color; " +
                    "exec ${bb.shellQuoted()} script -q -c ${wrappedCmd.shellQuoted()} /dev/null" +
                    (if (input == null) " </dev/null" else "") + "\n"

                stdin.write(cmd.toByteArray(Charsets.UTF_8))
                stdin.flush()
                if (input != null && ttyFile != null) {
                    input.attach(stdin, ttyFile, bb) {
                        try {
                            // script creates a new session. Closing libsu's streams alone can
                            // block on the reader and leave the action running in that session.
                            var pty: TerminalPty? = null
                            repeat(500) {
                                if (pty == null && ttyFile.exists()) {
                                    pty = TerminalPty.read(ttyFile)
                                    if (pty == null) Thread.sleep(10)
                                }
                            }
                            pty?.let { session ->
                                ShellInit.newBuilder().build().use { control ->
                                    control.newJob().add("kill -HUP -${session.pid}").exec()
                                }
                            }
                        } finally {
                            shell.close()
                        }
                    }
                }

                val buffer = ByteArray(4096)
                while (true) {
                    val n = stdout.read(buffer)
                    if (n == -1) break
                    emulator.appendOnMain(buffer.copyOf(n), n)
                }
            }
        }
        exitFile.readText().trim() == "0"
    } catch (e: Exception) {
        Timber.e(e, "runSuCommand failed")
        emulator.appendLineOnMain("! Error: ${e.message}")
        false
    } finally {
        input?.detach()
        ttyFile?.delete()
        exitFile.delete()
    }
}
