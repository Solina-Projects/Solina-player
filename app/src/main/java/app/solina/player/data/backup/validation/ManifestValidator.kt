package app.solina.player.data.backup.validation

import app.solina.player.data.backup.model.BackupManifest
import app.solina.player.data.backup.model.BackupSection
import app.solina.player.data.backup.model.BackupValidationResult
import app.solina.player.data.backup.model.Severity
import app.solina.player.data.backup.model.ValidationError
import app.solina.player.data.rust.CoreEngines
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ManifestValidator @Inject constructor() {

    /**
     * Rust backup engine is the sole manifest validator. When the
     * native core is unavailable, validation fails visibly with a
     * [ValidationError] instead of falling back to Kotlin checks or
     * silently accepting the backup.
     */
    fun validate(manifest: BackupManifest): BackupValidationResult {
        val issues = CoreEngines.validateManifest(
            schemaVersion = manifest.schemaVersion.toLong(),
            createdAtMs = manifest.createdAt,
            nowMs = System.currentTimeMillis(),
            moduleKeys = manifest.modules.keys.toList(),
            knownKeys = BackupSection.entries.map { it.key },
            minVersion = BackupManifest.MIN_SUPPORTED_VERSION.toLong(),
            currentVersion = BackupManifest.CURRENT_SCHEMA_VERSION.toLong(),
        ) ?: return BackupValidationResult.Invalid(
            listOf(
                ValidationError(
                    "NATIVE_UNAVAILABLE",
                    "Backup validation engine is unavailable; the backup cannot be verified."
                )
            )
        )
        if (issues.isEmpty()) return BackupValidationResult.Valid
        return BackupValidationResult.Invalid(
            issues.map { issue ->
                ValidationError(
                    code = issue.code,
                    message = issue.message,
                    module = issue.module,
                    severity = if (issue.warning) Severity.WARNING else Severity.ERROR,
                )
            }
        )
    }

    /**
     * Verifies the checksum of a module payload against the manifest
     * using the Rust backup engine only.
     *
     * Strict by design: both [app.solina.player.data.backup.format.BackupWriter]
     * and [app.solina.player.data.backup.format.LegacyPayloadAdapter] always emit
     * `sha256:` checksums, so a missing module entry, a blank checksum, or an unknown
     * algorithm prefix can only come from a corrupted or tampered archive — treat it as a
     * verification failure rather than silently skipping the check. An
     * unavailable native core is likewise a verification failure.
     */
    fun verifyChecksum(moduleKey: String, payload: String, manifest: BackupManifest): Boolean {
        val expectedChecksum = manifest.modules[moduleKey]?.checksum ?: return false
        return CoreEngines.verifyChecksum(payload.toByteArray(Charsets.UTF_8), expectedChecksum)
            ?: false
    }
}
