package app.solina.player.data.backup.format

import app.solina.player.data.rust.CoreEngines
import java.io.InputStream

class BackupFormatDetector {

    enum class Format {
        PXPL_V4_ENCRYPTED,
        PXPL_V3_ZIP,
        PXPL_V2_GZIP,
        LEGACY_GZIP,
        LEGACY_RAW,
        UNKNOWN
    }

    /**
     * Rust backup engine is the sole format detector. When the native
     * core is unavailable or rejects the header, the format is
     * [Format.UNKNOWN] and the backup is rejected by the caller;
     * there is no Kotlin magic-byte fallback.
     */
    fun detect(header: ByteArray): Format {
        return when (CoreEngines.backupFormat(header)) {
            1 -> Format.PXPL_V4_ENCRYPTED
            2 -> Format.PXPL_V3_ZIP
            3 -> Format.PXPL_V2_GZIP
            4 -> Format.LEGACY_GZIP
            5 -> Format.LEGACY_RAW
            else -> Format.UNKNOWN
        }
    }

    fun readHeader(inputStream: InputStream, size: Int = 8): ByteArray {
        val buffer = ByteArray(size)
        var totalRead = 0
        while (totalRead < size) {
            val bytesRead = inputStream.read(buffer, totalRead, size - totalRead)
            if (bytesRead <= 0) break
            totalRead += bytesRead
        }
        return if (totalRead < size) buffer.copyOf(totalRead) else buffer
    }

    companion object {
        val PXPL_MAGIC = byteArrayOf(
            'P'.code.toByte(),
            'X'.code.toByte(),
            'P'.code.toByte(),
            'L'.code.toByte()
        )
        const val PXPL_MAGIC_SIZE = 4
    }
}
