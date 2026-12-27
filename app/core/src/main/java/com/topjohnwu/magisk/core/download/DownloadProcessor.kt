package com.topjohnwu.magisk.core.download

import android.net.Uri
import com.topjohnwu.magisk.core.ktx.copyAll
import com.topjohnwu.magisk.core.ktx.copyAndClose
import com.topjohnwu.magisk.core.utils.MediaStoreUtils.outputStream
import com.topjohnwu.magisk.utils.APKInstall
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.channels.Channels

class DownloadProcessor(notifier: DownloadNotifier) : DownloadNotifier by notifier {

    suspend fun handle(stream: InputStream, subject: Subject) {
        when (subject) {
            is Subject.App -> handleApp(stream, subject)
            is Subject.Module -> handleModule(stream, subject.file)
            else -> stream.copyAndClose(subject.file.outputStream())
        }
    }

    suspend fun handleApp(stream: InputStream, subject: Subject.App) {
        val external = subject.file.outputStream()
        val session = APKInstall.startSession(context)
        stream.copyAndClose(TeeOutputStream(external, session.openStream(context)))
        subject.intent = session.waitIntent()
    }

    private suspend fun InputStream.withModuleZip(block: suspend (ZipFile) -> Unit) = use { src ->
        val tmp = File.createTempFile("module-", ".zip", context.cacheDir)
        val archive = try {
            RandomAccessFile(tmp, "rw")
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
        archive.use {
            // Unlink before downloading so the ZIP cannot outlive the open channel.
            if (!tmp.delete()) throw IOException("Cannot unlink temporary module ZIP")
            val channel = archive.channel
            src.copyAll(Channels.newOutputStream(channel))
            channel.position(0)
            ZipFile.builder().setSeekableByteChannel(channel).get().use { block(it) }
        }
    }

    suspend fun handleModule(src: InputStream, file: Uri) {
        src.withModuleZip { zin ->
            ZipArchiveOutputStream(file.outputStream()).use { zout ->
                zout.putArchiveEntry(ZipArchiveEntry("META-INF/"))
                zout.closeArchiveEntry()
                zout.putArchiveEntry(ZipArchiveEntry("META-INF/com/"))
                zout.closeArchiveEntry()
                zout.putArchiveEntry(ZipArchiveEntry("META-INF/com/google/"))
                zout.closeArchiveEntry()
                zout.putArchiveEntry(ZipArchiveEntry("META-INF/com/google/android/"))
                zout.closeArchiveEntry()

                zout.putArchiveEntry(ZipArchiveEntry("META-INF/com/google/android/update-binary"))
                context.assets.open("module_installer.sh").use { it.copyAll(zout) }
                zout.closeArchiveEntry()

                zout.putArchiveEntry(ZipArchiveEntry("META-INF/com/google/android/updater-script"))
                zout.write("#MAGISK\n".toByteArray())
                zout.closeArchiveEntry()

                // Then simply copy all entries to output
                zin.copyRawEntries(zout) { entry -> !entry.name.startsWith("META-INF") }
            }
        }
    }

    private class TeeOutputStream(
        private val o1: OutputStream,
        private val o2: OutputStream
    ) : OutputStream() {
        override fun write(b: Int) {
            o1.write(b)
            o2.write(b)
        }
        override fun write(b: ByteArray?, off: Int, len: Int) {
            o1.write(b, off, len)
            o2.write(b, off, len)
        }
        override fun close() {
            o1.close()
            o2.close()
        }
    }
}
