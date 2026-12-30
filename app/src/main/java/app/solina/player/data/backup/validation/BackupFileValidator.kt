package app.solina.player.data.backup.validation

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import app.solina.player.data.backup.format.BackupFormatDetector
import app.solina.player.data.backup.format.BackupReader
import app.solina.player.data.backup.model.BackupManifest
import app.solina.player.data.backup.model.BackupValidationResult
import app.solina.player.data.backup.model.Severity
import app.solina.player.data.backup.model.ValidationError
import app.solina.player.data.rust.CoreEngines
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BackupFileValidator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val formatDetector: BackupFormatDetector
) {
    companion object {
        const val MAX_BACKUP_SIZE_BYTES = 50L * 1024 * 1024
        const val MAX_ZIP_RATIO = 100
        private const val MAX_TOTAL_DECOMPRESSED_BYTES = 256L * 1024 * 1024

        // ZIP end-of-central-directory and central-directory signatures.
        private const val EOCD_SIGNATURE = 0x06054B50
        private const val CENTRAL_DIRECTORY_SIGNATURE = 0x02014B50
        private const val ZIP64_EOCD_LOCATOR_SIGNATURE = 0x07064B50
        private const val EOCD_MIN_SIZE = 22
        private const val CENTRAL_DIRECTORY_HEADER_SIZE = 46
    }

    fun validate(uri: Uri): BackupValidationResult {
        val errors = mutableListOf<ValidationError>()
        val docFile = DocumentFile.fromSingleUri(context, uri)
        val fileName = docFile?.name
        val fileSize = docFile?.length()?.takeIf { it > 0L }

        val format = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val header = formatDetector.readHeader(input)
                if (header.isEmpty()) {
                    errors.add(ValidationError("FILE_EMPTY", "Backup file is empty or inaccessible."))
                    return BackupValidationResult.Invalid(errors)
                }
                formatDetector.detect(header)
            }
        } catch (e: Exception) {
            errors.add(ValidationError("FILE_ACCESS", "Cannot open backup file: ${e.message}"))
            return BackupValidationResult.Invalid(errors)
        }

        if (format == null) {
            errors.add(ValidationError("FILE_EMPTY", "Backup file is empty or inaccessible."))
            return BackupValidationResult.Invalid(errors)
        }

        if (fileSize != null && fileSize > MAX_BACKUP_SIZE_BYTES) {
            errors.add(ValidationError("FILE_TOO_LARGE", "Backup file exceeds the ${MAX_BACKUP_SIZE_BYTES / (1024 * 1024)}MB limit."))
            return BackupValidationResult.Invalid(errors)
        }

        if (fileName != null && !fileName.endsWith(".pxpl", ignoreCase = true) &&
            !fileName.endsWith(".gz", ignoreCase = true)) {
            errors.add(ValidationError("FILE_EXTENSION", "File extension is not .pxpl. The file may not be a valid backup.", severity = Severity.WARNING))
        }

        if (format == BackupFormatDetector.Format.UNKNOWN) {
            errors.add(ValidationError("FORMAT_UNKNOWN", "File is not a recognized SolinaPlayer backup format."))
            return BackupValidationResult.Invalid(errors)
        }

        if (format == BackupFormatDetector.Format.PXPL_V3_ZIP) {
            validateZipSafety(uri, fileSize, BackupFormatDetector.PXPL_MAGIC_SIZE, errors)
        }

        return if (errors.any { it.severity == Severity.ERROR }) {
            BackupValidationResult.Invalid(errors)
        } else if (errors.isNotEmpty()) {
            BackupValidationResult.Invalid(errors)
        } else {
            BackupValidationResult.Valid
        }
    }

    // Rust scanZip is the sole zip-safety scan for covered archives.
    // Kotlin keeps only uncovered checks: per-entry caps (applied to
    // Rust-reported sizes) and ZIP64/multi-disk streaming below, which
    // the Rust scan returns null for by design. Any other null scan
    // (native unavailable or malformed archive) rejects visibly.
    private fun validateZipSafety(
        uri: Uri,
        fileSize: Long?,
        offset: Int,
        errors: MutableList<ValidationError>
    ) {
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (e: Exception) {
            errors.add(ValidationError("ZIP_CORRUPT", "Backup ZIP archive is corrupted: ${e.message}"))
            return
        }
        if (bytes == null) {
            errors.add(ValidationError("FILE_ACCESS", "Cannot open backup file."))
            return
        }
        if (bytes.size > MAX_BACKUP_SIZE_BYTES) {
            errors.add(ValidationError("FILE_TOO_LARGE", "Backup file exceeds the ${MAX_BACKUP_SIZE_BYTES / (1024 * 1024)}MB limit."))
            return
        }
        if (bytes.size <= offset) {
            errors.add(ValidationError("ZIP_CORRUPT", "Backup ZIP archive is corrupted: file is truncated."))
            return
        }
        val zipBytes = bytes.copyOfRange(offset, bytes.size)

        val scan = CoreEngines.scanZip(zipBytes)
        if (scan == null) {
            if (isZip64OrMultiDisk(zipBytes)) {
                validateZipSafetyStreaming(zipBytes, fileSize, offset, errors)
            } else {
                errors.add(
                    ValidationError(
                        "ZIP_SCAN_FAILED",
                        "Backup ZIP archive could not be scanned; it may be corrupted " +
                            "or the validation engine is unavailable."
                    )
                )
            }
            return
        }

        scan.issues.forEach { raw ->
            val code = raw.substringBefore(':', "ZIP_CORRUPT")
            errors.add(
                ValidationError(
                    code = code,
                    message = raw.substringAfter(": ", raw),
                    severity = if (code == "ZIP_UNEXPECTED_ENTRY") {
                        Severity.WARNING
                    } else {
                        Severity.ERROR
                    },
                )
            )
        }

        // Per-entry caps are not part of the Rust safety issues; apply
        // them to the Rust-reported uncompressed entry sizes. Actual
        // decompression stays capped by BackupReader when restoring.
        scan.entries.forEach { (name, _, uncompressedSize) ->
            val perEntryLimit = if (name == BackupManifest.MANIFEST_FILENAME) {
                BackupReader.MAX_MANIFEST_BYTES.toLong()
            } else {
                BackupReader.MAX_MODULE_PAYLOAD_BYTES.toLong()
            }
            if (uncompressedSize > perEntryLimit) {
                errors.add(
                    ValidationError(
                        "ZIP_ENTRY_TOO_LARGE",
                        "Backup entry '$name' exceeds the ${perEntryLimit / (1024 * 1024)}MB in-memory safety limit."
                    )
                )
            }
        }
    }

    // Streaming checks, only for ZIP64/multi-disk archives the Rust
    // scan does not cover. Covered archives never reach this path.
    private fun validateZipSafetyStreaming(
        zipBytes: ByteArray,
        fileSize: Long?,
        offset: Int,
        errors: MutableList<ValidationError>
    ) {
        try {
            val compressedZipBytes = fileSize?.minus(offset)?.coerceAtLeast(0L)
                ?: zipBytes.size.toLong()

            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
                var entry = zip.nextEntry
                var totalDecompressed = 0L
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (entry != null) {
                    val name = entry.name

                    if (name.contains("..") || name.startsWith("/") || name.startsWith("\\")) {
                        errors.add(ValidationError("ZIP_PATH_TRAVERSAL", "Suspicious zip entry path: $name"))
                        return
                    }

                    if (!name.endsWith(".json")) {
                        errors.add(ValidationError("ZIP_UNEXPECTED_ENTRY", "Unexpected file in backup: $name", severity = Severity.WARNING))
                    }

                    val perEntryLimit = if (name == BackupManifest.MANIFEST_FILENAME) {
                        BackupReader.MAX_MANIFEST_BYTES.toLong()
                    } else {
                        BackupReader.MAX_MODULE_PAYLOAD_BYTES.toLong()
                    }

                    var entryBytes = 0L
                    while (true) {
                        val read = zip.read(buffer)
                        if (read == -1) break

                        entryBytes += read
                        totalDecompressed += read

                        if (entryBytes > perEntryLimit) {
                            errors.add(
                                ValidationError(
                                    "ZIP_ENTRY_TOO_LARGE",
                                    "Backup entry '$name' exceeds the ${perEntryLimit / (1024 * 1024)}MB in-memory safety limit."
                                )
                            )
                            return
                        }

                        if (totalDecompressed > MAX_TOTAL_DECOMPRESSED_BYTES) {
                            errors.add(
                                ValidationError(
                                    "ZIP_TOO_LARGE",
                                    "Backup file expands beyond the ${MAX_TOTAL_DECOMPRESSED_BYTES / (1024 * 1024)}MB safety limit."
                                )
                            )
                            return
                        }

                        if (compressedZipBytes > 0 &&
                            totalDecompressed > compressedZipBytes * MAX_ZIP_RATIO
                        ) {
                            errors.add(ValidationError("ZIP_BOMB", "Backup file has suspicious compression ratio."))
                            return
                        }
                    }

                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        } catch (e: Exception) {
            errors.add(ValidationError("ZIP_CORRUPT", "Backup ZIP archive is corrupted: ${e.message}"))
        }
    }

    // Routing only: true for ZIP64/multi-disk layouts the Rust scan
    // returns null for by design. No safety validation here; anything
    // malformed returns false so the caller rejects instead of streaming.
    private fun isZip64OrMultiDisk(zipBytes: ByteArray): Boolean {
        if (zipBytes.size < EOCD_MIN_SIZE) return false
        val searchStart = maxOf(0, zipBytes.size - EOCD_MIN_SIZE - 0xFFFF)
        var eocd = -1
        var pos = zipBytes.size - EOCD_MIN_SIZE
        while (pos >= searchStart) {
            if (readU32Le(zipBytes, pos) == EOCD_SIGNATURE &&
                pos + EOCD_MIN_SIZE + readU16Le(zipBytes, pos + 20) == zipBytes.size
            ) {
                eocd = pos
                break
            }
            pos--
        }
        if (eocd == -1) return false

        // ZIP64 end-of-central-directory locator sits right before the
        // plain EOCD record.
        if (eocd >= 20 && readU32Le(zipBytes, eocd - 20) == ZIP64_EOCD_LOCATOR_SIGNATURE) {
            return true
        }

        val diskNumber = readU16Le(zipBytes, eocd + 4)
        val centralDirectoryDisk = readU16Le(zipBytes, eocd + 6)
        val entriesThisDisk = readU16Le(zipBytes, eocd + 8)
        val entriesTotal = readU16Le(zipBytes, eocd + 10)
        if (diskNumber != 0 || centralDirectoryDisk != 0 || entriesThisDisk != entriesTotal) {
            return true // multi-disk
        }

        val centralDirectorySize = readU32Le(zipBytes, eocd + 12)
        val centralDirectoryOffset = readU32Le(zipBytes, eocd + 16)
        if (entriesTotal == 0xFFFF ||
            centralDirectorySize == -1 || // 0xFFFFFFFF ZIP64 sentinel
            centralDirectoryOffset == -1
        ) {
            return true
        }

        // Entry-level ZIP64 sentinels in the central directory.
        val centralDirectoryEnd = centralDirectoryOffset.toLong() + centralDirectorySize
        if (centralDirectoryOffset < 0 || centralDirectoryEnd > eocd) return false
        var cursor = centralDirectoryOffset
        repeat(entriesTotal) {
            if (cursor + CENTRAL_DIRECTORY_HEADER_SIZE > centralDirectoryEnd ||
                readU32Le(zipBytes, cursor) != CENTRAL_DIRECTORY_SIGNATURE
            ) {
                return false
            }
            if (readU32Le(zipBytes, cursor + 20) == -1 ||
                readU32Le(zipBytes, cursor + 24) == -1
            ) {
                return true
            }
            val nameLength = readU16Le(zipBytes, cursor + 28)
            val extraLength = readU16Le(zipBytes, cursor + 30)
            val commentLength = readU16Le(zipBytes, cursor + 32)
            cursor += CENTRAL_DIRECTORY_HEADER_SIZE + nameLength + extraLength + commentLength
            if (cursor > centralDirectoryEnd) return false
        }
        return false
    }

    private fun readU16Le(bytes: ByteArray, pos: Int): Int {
        return (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8)
    }

    private fun readU32Le(bytes: ByteArray, pos: Int): Int {
        return (bytes[pos].toInt() and 0xFF) or
            ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
            ((bytes[pos + 2].toInt() and 0xFF) shl 16) or
            ((bytes[pos + 3].toInt() and 0xFF) shl 24)
    }
}
