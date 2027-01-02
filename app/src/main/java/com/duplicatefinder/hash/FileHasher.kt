package com.duplicatefinder.hash

import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

class ScanCancelledException : RuntimeException("Scan cancelled")

interface HashControl {
    /** Suspends/blocks while paused and throws [ScanCancelledException] if cancelled. */
    fun checkpoint()
}

object NoOpHashControl : HashControl {
    override fun checkpoint() = Unit
}

class FileHasher {

    companion object {
        const val EDGE_BYTES = 64 * 1024 // 64 KB
        const val FULL_THRESHOLD = EDGE_BYTES * 2L // 128 KB
        private const val STREAM_BUFFER_SIZE = 256 * 1024 // 256 KB streaming buffer for UFS flash
    }

    /**
     * Computes SHA-256 of the first 64 KB and last 64 KB of [file].
     * For files <= 128 KB, hashes the entire file so no bytes are duplicated or skipped.
     */
    fun partialHash(file: File, control: HashControl = NoOpHashControl): String {
        val length = file.length()
        if (length <= FULL_THRESHOLD) {
            return fullHash(file, control)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(EDGE_BYTES)
        RandomAccessFile(file, "r").use { raf ->
            control.checkpoint()
            readFully(raf, buffer, 0, EDGE_BYTES)
            digest.update(buffer, 0, EDGE_BYTES)

            control.checkpoint()
            raf.seek(length - EDGE_BYTES)
            readFully(raf, buffer, 0, EDGE_BYTES)
            digest.update(buffer, 0, EDGE_BYTES)
        }
        return digest.digest().toHex()
    }

    /** Computes full-file SHA-256 using streaming 64 KB reads, optionally reporting bytes read. */
    fun fullHash(
        file: File,
        control: HashControl = NoOpHashControl,
        onBytesRead: ((Long) -> Unit)? = null
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                control.checkpoint()
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
                onBytesRead?.invoke(read.toLong())
            }
        }
        return digest.digest().toHex()
    }

    private fun readFully(raf: RandomAccessFile, buffer: ByteArray, offset: Int, length: Int) {
        var total = 0
        while (total < length) {
            val read = raf.read(buffer, offset + total, length - total)
            if (read <= 0) break
            total += read
        }
    }

    private fun ByteArray.toHex(): String {
        val chars = CharArray(size * 2)
        val hex = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}
