package app.solina.player.data.worker

import androidx.work.WorkInfo
import app.solina.player.data.rust.CoreEngines
import java.util.UUID

/**
 * Sync decision tables. The decisions live in the Rust scan engine
 * (`scan.rs`, op 39); the types stay here as data holders, and
 * [playbackDeferredSyncWorkIds] stays in Kotlin because it reads
 * WorkInfo objects.
 *
 * Failure semantics: if the native core is unavailable every decision
 * falls back to the conservative default documented at its function —
 * defaults that re-read or re-run work but never delete, reset or drop
 * data. There is no Kotlin duplicate of the decision tables.
 */

internal enum class LocalScanMode {
    INCREMENTAL_CHANGES,
    LOCAL_RESCAN,
    DEEP_RESCAN,
    LOCAL_REBUILD
}

internal data class SyncExecutionPlan(
    val requestedMode: SyncMode,
    val localScanMode: LocalScanMode,
    val runMaintenance: Boolean,
    val forceMetadata: Boolean,
    val forceProcessAll: Boolean,
    val resetExistingLocalData: Boolean
)

private fun SyncMode.code(): Int = when (this) {
    SyncMode.INCREMENTAL -> 0
    SyncMode.FULL -> 1
    SyncMode.REBUILD -> 2
}

internal fun buildSyncExecutionPlan(
    requestedMode: SyncMode,
    requestedForceMetadata: Boolean,
    requestedRunMaintenance: Boolean,
    rescanRequired: Boolean,
    directoryRulesChanged: Boolean,
    isFreshInstall: Boolean,
    embeddedTagScanRequired: Boolean = false,
    albumGroupingChanged: Boolean = false
): SyncExecutionPlan {
    val result = CoreEngines.syncExecutionPlan(
        requestedModeCode = requestedMode.code(),
        requestedForceMetadata = requestedForceMetadata,
        requestedRunMaintenance = requestedRunMaintenance,
        rescanRequired = rescanRequired,
        directoryRulesChanged = directoryRulesChanged,
        isFreshInstall = isFreshInstall,
        embeddedTagScanRequired = embeddedTagScanRequired,
        albumGroupingChanged = albumGroupingChanged
    )
    val localScanMode = when (result?.localScanModeCode) {
        0 -> LocalScanMode.INCREMENTAL_CHANGES
        1 -> LocalScanMode.LOCAL_RESCAN
        2 -> LocalScanMode.DEEP_RESCAN
        3 -> LocalScanMode.LOCAL_REBUILD
        else -> null
    }
    if (result == null || localScanMode == null) {
        // Conservative default: reprocess everything without resetting
        // or deleting existing data. A requested rebuild degrades to a
        // rescan until the native core is back, rather than wiping the
        // library on a guessed plan.
        return SyncExecutionPlan(
            requestedMode = requestedMode,
            localScanMode = LocalScanMode.LOCAL_RESCAN,
            runMaintenance = requestedRunMaintenance,
            forceMetadata = requestedForceMetadata,
            forceProcessAll = true,
            resetExistingLocalData = false
        )
    }
    return SyncExecutionPlan(
        requestedMode = requestedMode,
        localScanMode = localScanMode,
        runMaintenance = result.runMaintenance,
        forceMetadata = result.forceMetadata,
        forceProcessAll = result.forceProcessAll,
        resetExistingLocalData = result.resetExistingLocalData
    )
}

internal fun incrementalFetchTimestampSeconds(
    lastSyncTimestampMs: Long,
    overlapSeconds: Long = INCREMENTAL_TIMESTAMP_OVERLAP_SECONDS
): Long =
    // Failure default 0 reads every row; it only costs a MediaStore read.
    CoreEngines.incrementalFetchTimestampSeconds(lastSyncTimestampMs, overlapSeconds) ?: 0L

internal const val INCREMENTAL_TIMESTAMP_OVERLAP_SECONDS = 1L

/**
 * MediaStore cutoff, in seconds, for the local fetch. 0 reads every row. Unchanged rows are
 * still skipped by the worker's per-row comparison unless [SyncExecutionPlan.forceProcessAll]
 * is set, so a cutoff of 0 only costs a MediaStore read, not a metadata reprocess.
 */
internal fun localFetchTimestampSeconds(
    plan: SyncExecutionPlan,
    hasUnindexedSongs: Boolean,
    metadataCharsetRepairPending: Boolean,
    lastSyncTimestampMs: Long
): Long =
    // Failure default 0 reads every row, so no change can be missed.
    CoreEngines.localFetchTimestampSeconds(
        forceProcessAll = plan.forceProcessAll,
        hasUnindexedSongs = hasUnindexedSongs,
        metadataCharsetRepairPending = metadataCharsetRepairPending,
        lastSyncTimestampMs = lastSyncTimestampMs,
        overlapSeconds = INCREMENTAL_TIMESTAMP_OVERLAP_SECONDS
    ) ?: 0L

/**
 * Battery / thermal: background INCREMENTAL syncs wait while music is playing. FULL and REBUILD
 * are user-initiated or needed for first-run population, so they always run. User-facing
 * incremental syncs (pull-to-refresh, refresh, a newly added file) set [bypass], because the
 * user is waiting for the result and they are cheap maintenance-free delta scans.
 */
internal fun shouldDeferSyncForPlayback(
    mode: SyncMode,
    bypass: Boolean,
    playbackActive: Boolean,
    runAttemptCount: Int,
    maxDeferrals: Int = SyncWorker.MAX_PLAYBACK_DEFERRALS
): Boolean =
    // Failure default: run now. Deferring without the engine's attempt
    // budget check could stall the sync forever; running during
    // playback only costs battery.
    CoreEngines.shouldDeferSyncForPlayback(
        modeCode = mode.code(),
        bypass = bypass,
        playbackActive = playbackActive,
        runAttemptCount = runAttemptCount,
        maxDeferrals = maxDeferrals
    ) ?: false

internal enum class FollowUpSyncDecision {
    /** Nothing left to pick up, or the sync did not succeed. */
    NONE,

    /** Schedule a follow-up local sync right away. */
    NOW,

    /** Too many follow-ups in a row: check again once after a backoff. */
    AFTER_BACKOFF
}

private fun WorkInfo.State.code(): Int = when (this) {
    WorkInfo.State.ENQUEUED -> 0
    WorkInfo.State.RUNNING -> 1
    WorkInfo.State.SUCCEEDED -> 2
    WorkInfo.State.FAILED -> 3
    WorkInfo.State.BLOCKED -> 4
    WorkInfo.State.CANCELLED -> 5
}

/**
 * What to do once the sync work finished, given whether MediaStore changed after it read
 * MediaStore. Only a fully SUCCEEDED run gets a follow-up: a failed scan would just fail again,
 * and cancelled work was replaced on purpose. Past [maxFollowUps] in a row the follow-up waits
 * for a backoff instead of being dropped, so a long copy still gets its last files picked up
 * while a feedback loop costs only one sync per backoff period.
 */
internal fun followUpSyncDecision(
    states: Collection<WorkInfo.State>,
    hasUnscannedChanges: Boolean,
    consecutiveFollowUps: Int,
    maxFollowUps: Int = MAX_CONSECUTIVE_FOLLOW_UP_SYNCS
): FollowUpSyncDecision =
    // Failure default NONE: no follow-up loop; the changes are picked
    // up by the next scheduled or foreground sync.
    when (
        CoreEngines.followUpSyncDecision(
            stateCodes = states.map { it.code() },
            hasUnscannedChanges = hasUnscannedChanges,
            consecutiveFollowUps = consecutiveFollowUps,
            maxFollowUps = maxFollowUps
        )
    ) {
        1 -> FollowUpSyncDecision.NOW
        2 -> FollowUpSyncDecision.AFTER_BACKOFF
        else -> FollowUpSyncDecision.NONE
    }

internal const val MAX_CONSECUTIVE_FOLLOW_UP_SYNCS = 5

/**
 * Ids of the pending sync work when all of it is only waiting out its playback deferral: back
 * in ENQUEUED after a run and tagged [SyncWorker.TAG_PLAYBACK_DEFERRABLE]. Such work can sit in
 * retry backoff for about 15 minutes, so a sync that bypasses the deferral replaces it. Returns
 * an empty list, so the pending work is kept, when anything is running or has not started yet,
 * or when other work was retried, such as an interrupted full rescan or rebuild.
 */
internal fun playbackDeferredSyncWorkIds(work: Collection<WorkInfo>): List<UUID> {
    val pending = work.filterNot { it.state.isFinished }
    val onlyPlaybackDeferred = pending.isNotEmpty() && pending.all {
        it.state == WorkInfo.State.ENQUEUED &&
            it.runAttemptCount > 0 &&
            SyncWorker.TAG_PLAYBACK_DEFERRABLE in it.tags
    }
    return if (onlyPlaybackDeferred) pending.map { it.id } else emptyList()
}

/**
 * The foreground catch-up normally waits [cooldownMs] after the previous one so quick
 * minimize/restore cycles don't pile up work, but a MediaStore change made while the app was
 * in the background always gets a catch-up.
 */
internal fun shouldRunForegroundCatchUp(
    nowMs: Long,
    lastCatchUpMs: Long,
    cooldownMs: Long,
    mediaStoreChangedWhileAway: Boolean
): Boolean =
    // Failure default: run the catch-up. An extra cheap incremental
    // sync beats missing MediaStore changes until the next trigger.
    CoreEngines.shouldRunForegroundCatchUp(
        nowMs = nowMs,
        lastCatchUpMs = lastCatchUpMs,
        cooldownMs = cooldownMs,
        mediaStoreChangedWhileAway = mediaStoreChangedWhileAway
    ) ?: true
