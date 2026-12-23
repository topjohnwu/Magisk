package com.topjohnwu.magisk.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.topjohnwu.magisk.core.utils.ShellInit
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream

internal data class TerminalPty(val path: String, val pid: Int) {
    companion object {
        fun read(file: File): TerminalPty? {
            if (!file.exists()) return null
            val lines = file.readLines()
            if (lines.size != 2 || !lines[0].matches(Regex("/dev/pts/[0-9]+"))) return null
            val pid = lines[1].toIntOrNull()?.takeIf { it > 1 } ?: return null
            return TerminalPty(lines[0], pid)
        }
    }
}

/** The action owns this input channel, including when its view is recreated. */
class TerminalInput : Closeable {
    var ctrl by mutableStateOf(false)
    var alt by mutableStateOf(false)

    fun clearModifiers() {
        ctrl = false
        alt = false
    }

    private sealed interface Event {
        class Bytes(val value: ByteArray) : Event
        class Size(val columns: Int, val rows: Int) : Event
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val events = Channel<Event>(Channel.UNLIMITED)
    private var worker: Job? = null
    private var disconnect: (() -> Unit)? = null
    @Volatile private var closed = false
    @Volatile private var latestSize: Event.Size? = null

    fun send(bytes: ByteArray) {
        if (!closed && bytes.isNotEmpty()) events.trySend(Event.Bytes(bytes.copyOf()))
    }

    fun send(text: String) = send(text.toByteArray(Charsets.UTF_8))

    fun resize(columns: Int, rows: Int) {
        if (closed) return
        if (latestSize?.let { it.columns == columns && it.rows == rows } == true) return
        val size = Event.Size(columns, rows)
        latestSize = size
        events.trySend(size)
    }

    @Synchronized
    internal fun attach(stream: OutputStream, ttyFile: File, busybox: String, stop: () -> Unit) {
        if (closed) {
            stop()
            return
        }
        disconnect = stop
        worker = scope.launch {
            var resizeShell: Shell? = null
            try {
                // Do not send keys until script has handed stdin to the PTY.
                var pty: TerminalPty? = null
                repeat(500) {
                    if (pty == null) {
                        pty = TerminalPty.read(ttyFile)
                        if (pty == null) delay(10)
                    }
                }
                val tty = pty?.path ?: throw IOException("Terminal did not become ready")
                for (event in events) {
                    when (event) {
                        is Event.Bytes -> {
                            stream.write(event.value)
                            stream.flush()
                        }
                        is Event.Size -> {
                            // Keyboard animations may produce several sizes before one is applied.
                            if (event !== latestSize) continue
                            val shell = resizeShell ?: ShellInit.newBuilder().build().also { resizeShell = it }
                            // TIOCSWINSZ also sends SIGWINCH to the foreground process group.
                            shell.newJob().add(
                                "${busybox.shellQuoted()} stty -F ${tty.shellQuoted()} " +
                                    "cols ${event.columns} rows ${event.rows}"
                            ).exec()
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (!closed) Timber.w(e, "Terminal input closed")
            } finally {
                resizeShell?.close()
            }
        }
    }

    @Synchronized
    internal fun detach() {
        closed = true
        disconnect = null
        events.close()
        worker?.cancel()
        scope.cancel()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        events.close()
        // Closing a root shell can block, so keep it off the UI thread.
        val stop = disconnect
        disconnect = null
        scope.launch {
            try {
                stop?.invoke()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.w(e, "Could not stop terminal")
            } finally {
                scope.cancel()
            }
        }
    }
}
