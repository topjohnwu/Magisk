package com.topjohnwu.magisk.core.tasks

import chromeos_update_engine.DeltaArchiveManifest
import chromeos_update_engine.InstallOperation
import chromeos_update_engine.PartitionUpdate
import com.topjohnwu.magisk.core.utils.DataChannel
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

class OtaPayloadExtractor(
    private val outFile: File,
    private val console: MutableList<String>,
    private val logs: MutableList<String>,
) : ImageExtractor {
    @Throws(IOException::class)
    override suspend fun extract(channel: DataChannel) {
        channel.use {
            val manifest = readPayloadHeader(it)
            val dataBase = channel.position()

            val partition = findPartition(manifest)
            console.add("- Found partition ${partition.partition_name}")

            val actualHash = extractPartition(it, manifest, dataBase, partition)

            val newPartitionInfo = partition.new_partition_info
            if (newPartitionInfo?.hash == null) {
                logs.add("Hash verification skipped")
                return
            }

            fun toHex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

            val expectedHash = newPartitionInfo.hash.toByteArray()
            if (!expectedHash.contentEquals(actualHash)) {
                throw IOException(
                    "Hash mismatch, expected ${toHex(expectedHash)}, but got ${toHex(actualHash)}"
                )
            }
            logs.add("Hash verification passed")
        }
    }

    @Throws(IOException::class)
    private fun readPayloadHeader(channel: DataChannel): DeltaArchiveManifest {
        // Read magic
        val magicBuffer = ByteBuffer.allocate(4)
        channel.read(magicBuffer)
        magicBuffer.flip()
        val magic = String(magicBuffer.array())
        if (magic != "CrAU") {
            throw IOException("Invalid payload: invalid magic")
        }

        // Read version
        val versionBuffer = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        channel.read(versionBuffer)
        versionBuffer.flip()
        val version = versionBuffer.long
        if (version != 2L) {
            throw IOException("Invalid payload: unsupported version: $version")
        }

        // Read manifest length
        val manifestLenBuffer = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        channel.read(manifestLenBuffer)
        manifestLenBuffer.flip()
        val manifestLen = manifestLenBuffer.long.toInt()
        if (manifestLen == 0) {
            throw IOException("Invalid payload: manifest length is zero")
        }

        // Read manifest signature length
        val manifestSigLenBuffer = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
        channel.read(manifestSigLenBuffer)
        manifestSigLenBuffer.flip()
        val manifestSigLen = manifestSigLenBuffer.int
        if (manifestSigLen == 0) {
            throw IOException("Invalid payload: manifest signature length is zero")
        }

        // Read manifest
        val manifestBuffer = ByteBuffer.allocate(manifestLen)
        channel.read(manifestBuffer)
        manifestBuffer.flip()
        val manifest = DeltaArchiveManifest.ADAPTER.decode(manifestBuffer.array())

        // Skip manifest signature
        channel.position(channel.position() + manifestSigLen)

        return manifest
    }

    @Throws(IOException::class)
    private fun findPartition(manifest: DeltaArchiveManifest): PartitionUpdate {
        return manifest.partitions.find { it.partition_name == "init_boot" }
            ?: manifest.partitions.find { it.partition_name == "boot" }
            ?: throw IOException("boot partition not found in payload")
    }

    @Throws(IOException::class)
    private fun extractPartition(
        channel: DataChannel,
        manifest: DeltaArchiveManifest,
        dataBase: Long,
        partition: PartitionUpdate,
    ): ByteArray {
        FileChannel.open(
            outFile.toPath(),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.READ,
            StandardOpenOption.TRUNCATE_EXISTING
        ).use { outChannel ->
            val size = partition.new_partition_info?.size ?: 0L
            outChannel.write(ByteBuffer.allocate(1), size - 1)

            val count = partition.operations.size
            partition.operations.forEachIndexed { index, operation ->
                console.add("\r- Downloading ${index + 1}/$count")
                processOperation(outChannel, operation, channel, dataBase, manifest.block_size ?: 4096)
            }

            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = outChannel.map(FileChannel.MapMode.READ_WRITE, 0, size)
            digest.update(buffer)
            return digest.digest()
        }
    }

    @Throws(IOException::class)
    private fun processOperation(
        outChannel: FileChannel,
        operation: InstallOperation,
        channel: DataChannel,
        dataBase: Long,
        blockSize: Int,
    ) {
        val writer = ExtentWriter(outChannel, operation.dst_extents, blockSize)
        val dataType = operation.type
        if (dataType == InstallOperation.Type.ZERO) {
            writer.finish()
            return
        }

        val dataBuffer = ByteBuffer.allocate(operation.data_length?.toInt() ?: 0)
        channel.read(dataBuffer, dataBase + (operation.data_offset ?: 0L))
        dataBuffer.flip()

        when (dataType) {
            InstallOperation.Type.REPLACE -> {
                writer.write(dataBuffer.array(), 0, dataBuffer.remaining())
            }

            InstallOperation.Type.REPLACE_BZ, InstallOperation.Type.REPLACE_XZ -> {
                val inputStream = dataBuffer.array().inputStream()
                if (dataType == InstallOperation.Type.REPLACE_BZ) {
                    BZip2CompressorInputStream(inputStream)
                } else {
                    XZCompressorInputStream(inputStream)
                }.use { decompressor ->
                    val bytes = ByteArray(8192)
                    var bytesRead: Int
                    while (decompressor.read(bytes).also { bytesRead = it } != -1) {
                        writer.write(bytes, 0, bytesRead)
                    }
                }
            }

            else -> throw IOException("Unsupported operation type: $dataType")
        }
        writer.finish()
    }

    /**
     * Writes a byte stream sequentially across all destination extents.
     * An operation's data is the concatenation of its dst_extents in order;
     * extents are not necessarily contiguous. A start_block of -1
     * (uint64 max) denotes a sparse hole that is skipped.
     * [finish] zero-pads the remainder of the extents, per spec.
     */
    private class ExtentWriter(
        private val outChannel: FileChannel,
        private val extents: List<chromeos_update_engine.Extent>,
        private val blockSize: Int,
    ) {
        private var index = 0
        private var offset = 0L

        init {
            if (extents.isEmpty()) {
                throw IOException("Invalid payload: operation has no dst_extents")
            }
        }

        private fun capacity(extent: chromeos_update_engine.Extent) =
            (extent.num_blocks ?: 0L) * blockSize

        @Throws(IOException::class)
        fun write(bytes: ByteArray, off: Int, len: Int) {
            var pos = off
            var remaining = len
            while (remaining > 0) {
                if (index >= extents.size) {
                    throw IOException("Invalid payload: data exceeds dst_extents")
                }
                val extent = extents[index]
                val cap = capacity(extent)
                if (offset >= cap) {
                    index++
                    offset = 0
                    continue
                }
                val chunk = minOf(remaining.toLong(), cap - offset).toInt()
                val startBlock = extent.start_block ?: 0L
                if (startBlock != -1L) {
                    var written = 0
                    while (written < chunk) {
                        written += outChannel.write(
                            ByteBuffer.wrap(bytes, pos + written, chunk - written),
                            startBlock * blockSize + offset + written
                        )
                    }
                }
                pos += chunk
                remaining -= chunk
                offset += chunk
            }
        }

        @Throws(IOException::class)
        fun finish() {
            val zeros = ByteArray(8192)
            while (index < extents.size) {
                val extent = extents[index]
                val cap = capacity(extent)
                if (offset >= cap) {
                    index++
                    offset = 0
                    continue
                }
                val chunk = minOf(zeros.size.toLong(), cap - offset).toInt()
                val startBlock = extent.start_block ?: 0L
                if (startBlock != -1L) {
                    var written = 0
                    while (written < chunk) {
                        written += outChannel.write(
                            ByteBuffer.wrap(zeros, 0, chunk - written),
                            startBlock * blockSize + offset + written
                        )
                    }
                }
                offset += chunk
            }
        }
    }
}
