package app.solina.player.data.backup.validation

import app.solina.player.data.backup.model.BackupSection
import app.solina.player.data.backup.model.BackupValidationResult
import app.solina.player.data.backup.model.Severity
import app.solina.player.data.backup.model.ValidationError
import app.solina.player.data.rust.CoreEngines
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Rust backup engine is the sole module schema validator: structural
 * checks via [CoreEngines.validateModulePayload], detailed per-module
 * checks via [CoreEngines.validateModuleDetailed]. There is no Kotlin
 * duplicate schema validation; when the native core is unavailable,
 * validation fails visibly with a [ValidationError] instead of
 * silently accepting the module.
 *
 * The [contentSanitizer] constructor parameter is retained for
 * dependency-injection and call-site compatibility only; it was not
 * used by the previous Kotlin checks either, and content sanitizing
 * is not part of schema validation.
 */
@Singleton
class ModuleSchemaValidator @Inject constructor(
    @Suppress("unused") private val contentSanitizer: ContentSanitizer
) {

    fun validate(section: BackupSection, payload: String): BackupValidationResult {
        val structuralErrors = CoreEngines.validateModulePayload(section.key, payload)
            ?: return nativeUnavailable(section)
        if (structuralErrors.isNotEmpty()) {
            return BackupValidationResult.Invalid(
                structuralErrors.map { raw ->
                    raw.toValidationError(section, Severity.ERROR, "INVALID_JSON")
                }
            )
        }

        val detailedErrors = CoreEngines.validateModuleDetailed(section.key, payload)
            ?: return nativeUnavailable(section)
        if (detailedErrors.isEmpty()) return BackupValidationResult.Valid
        return BackupValidationResult.Invalid(
            detailedErrors.map { raw ->
                val code = raw.substringBefore(':', "INVALID_MODULE")
                // Rust error strings do not encode severity; restore the
                // historical severity per code so warning-only findings
                // on old backups stay warnings (still restorable) and
                // structural findings stay fatal.
                val severity = if (code in WARNING_CODES) Severity.WARNING else Severity.ERROR
                raw.toValidationError(section, severity)
            }
        )
    }

    private fun nativeUnavailable(section: BackupSection): BackupValidationResult {
        return BackupValidationResult.Invalid(
            listOf(
                ValidationError(
                    code = "NATIVE_UNAVAILABLE",
                    message = "Backup validation engine is unavailable; " +
                        "module '${section.key}' cannot be verified.",
                    module = section.key,
                )
            )
        )
    }

    private fun String.toValidationError(
        section: BackupSection,
        severity: Severity,
        defaultCode: String = "INVALID_MODULE"
    ): ValidationError {
        return ValidationError(
            code = substringBefore(':', defaultCode),
            message = substringAfter(": ", this),
            module = section.key,
            severity = severity,
        )
    }

    private companion object {
        /**
         * Codes the historical Kotlin checks reported as
         * [Severity.WARNING]; every other detailed code (including
         * `INVALID_JSON`, `NOT_ARRAY`, `TOO_MANY_ENTRIES`,
         * `INVALID_PLAYLISTS_PAYLOAD`, `PAYLOAD_TOO_LARGE` and
         * `INVALID_FIELD_TYPE`) is fatal.
         */
        val WARNING_CODES = setOf(
            "INVALID_PLAYLIST_ENTRY",
            "MISSING_PLAYLIST_ID",
            "MISSING_PLAYLIST_NAME",
            "INVALID_SORT_OPTION",
            "INVALID_SONG_ID",
            "LYRICS_TOO_LONG",
            "QUERY_TOO_LONG",
            "INVALID_ENGAGEMENT_ENTRY",
            "MISSING_SONG_ID",
            "DUPLICATE_SONG_ID",
            "INVALID_PLAY_COUNT",
            "NEGATIVE_PLAY_COUNT",
            "INVALID_TOTAL_DURATION",
            "NEGATIVE_TOTAL_DURATION",
            "INVALID_LAST_PLAYED_TIMESTAMP",
            "NEGATIVE_LAST_PLAYED_TIMESTAMP",
            "NEGATIVE_DURATION",
            "INSECURE_URL",
            "URL_TOO_LONG",
            "INVALID_TRANSITION_DURATION",
            "INVALID_TIMESTAMP",
            "MISSING_PREF_KEY",
            "INVALID_PREF_TYPE",
        )
    }
}
