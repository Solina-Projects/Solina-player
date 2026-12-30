//! Duplicate / scan classification (expansion package d, safe subset),
//! ported from `DuplicateFinder.kt`, `DirectoryRuleResolver.kt`,
//! `SyncExecutionPlan.kt` and the `shouldReadEmbeddedMetadata` /
//! `isDefaultMetadata` helpers at the top of `SyncWorker.kt`.
//!
//! One bundled op (39) with a sub-kind byte; see `dispatch_scan`. Kotlin
//! keeps `SyncWorker` bulk, `ContentResolver`, WorkManager and Room.
//! Deferred, untouched: album/artist identity (`AlbumGroupingUtils`,
//! `ArtistParsingUtils`, artist splitting), `isSongUnchanged` and
//! MediaStore SQL selection. `playbackDeferredSyncWorkIds` stays in
//! Kotlin because it reads WorkInfo objects.
//!
//! Failure semantics (Kotlin side, documented at each wrapper): a `None`
//! from this engine means no duplicate groups; directory rules treated
//! as absent (the scan proceeds — blocking everything would empty the
//! library, and the wrapper logs it); and conservative sync defaults
//! that never delete or reset data. There is no Kotlin duplicate of any
//! of this logic.
//!
//! Parity edges, decided explicitly:
//! - Kotlin `String.lowercase()` with no locale argument is the
//!   invariant (ROOT) Unicode mapping, not the device default locale, so
//!   Turkish-i does not arise: `"I"` lowercases to `"i"` here exactly as
//!   in Kotlin, and `"İ"` (U+0130) to `"i̇"` (i + combining dot) under
//!   both Unicode default case conversion (Rust `str::to_lowercase`,
//!   which is also context-sensitive for final sigma like the JVM) and
//!   the JVM. Only Unicode-version skew for newly assigned code points
//!   can differ.
//! - Java regex `\s` is ASCII-only (`[ \t\n\x0B\f\r]`); the duplicate
//!   normalizer collapses exactly that set by hand, so a non-breaking
//!   space inside a title survives, as it did in Kotlin.
//! - Kotlin `trim()` / `isBlank()` use `Char.isWhitespace`, the union of
//!   Java `Character.isWhitespace` and `isSpaceChar`: every Unicode
//!   space/line/paragraph separator plus `\t\n\x0B\f\r` and the
//!   U+001C..U+001F separators. Rust `char::is_whitespace` (the Unicode
//!   White_Space property) covers all of that except U+001C..U+001F,
//!   which `is_kotlin_whitespace` adds back.
//! - Directory `startsWith(root, ignoreCase = true)` is Java
//!   `regionMatches` ignore-case: per UTF-16 unit, simple (single-char)
//!   upper/lower mappings only, so astral letters do not fold and `ß`
//!   does not match `SS`. `eq_ignore_case_kotlin` reproduces that; root
//!   depth is measured in UTF-16 code units, as Kotlin `String.length`.

use std::collections::HashMap;

use crate::mix::cmp_utf16;
use crate::{Reader, Writer};

/// Caps on batched inputs; over them the op fails closed (`None`)
/// instead of allocating without limit.
const MAX_SONGS: u32 = 500_000;
const MAX_RULES: u32 = 100_000;
const MAX_PATHS: u32 = 1_000_000;
const MAX_STATES: u32 = 100_000;

// Sub-kinds of op 39.
const KIND_DUPLICATES: u8 = 0;
const KIND_DIRECTORY_CLASSIFY: u8 = 1;
const KIND_SYNC_PLAN: u8 = 2;
const KIND_LOCAL_FETCH_TIMESTAMP: u8 = 3;
const KIND_INCREMENTAL_FETCH_TIMESTAMP: u8 = 4;
const KIND_SHOULD_DEFER: u8 = 5;
const KIND_FOLLOW_UP: u8 = 6;
const KIND_FOREGROUND_CATCH_UP: u8 = 7;
const KIND_SHOULD_READ_EMBEDDED: u8 = 8;

// SyncMode codes (Kotlin wrapper maps the enum explicitly).
pub const SYNC_INCREMENTAL: u8 = 0;
pub const SYNC_FULL: u8 = 1;
pub const SYNC_REBUILD: u8 = 2;

// LocalScanMode codes returned by KIND_SYNC_PLAN.
pub const LOCAL_INCREMENTAL_CHANGES: u8 = 0;
pub const LOCAL_RESCAN: u8 = 1;
pub const LOCAL_DEEP_RESCAN: u8 = 2;
pub const LOCAL_REBUILD: u8 = 3;

// WorkInfo.State codes (Kotlin wrapper maps the enum explicitly).
pub const STATE_SUCCEEDED: u8 = 2;

// FollowUpSyncDecision codes returned by KIND_FOLLOW_UP.
pub const FOLLOW_UP_NONE: u8 = 0;
pub const FOLLOW_UP_NOW: u8 = 1;
pub const FOLLOW_UP_AFTER_BACKOFF: u8 = 2;

/// Kotlin `Char.isWhitespace` (see module docs).
pub fn is_kotlin_whitespace(c: char) -> bool {
    c.is_whitespace() || ('\u{1c}'..='\u{1f}').contains(&c)
}

/// Kotlin `String.isBlank()`.
pub fn is_kotlin_blank(value: &str) -> bool {
    value.chars().all(is_kotlin_whitespace)
}

/// Kotlin `String.trim()`.
fn trim_kotlin(value: &str) -> &str {
    value.trim_matches(is_kotlin_whitespace)
}

// ---------------------------------------------------------------------------
// DuplicateFinder
// ---------------------------------------------------------------------------

/// `normalize`: trim, invariant-lowercase, collapse ASCII `\s+` to one
/// space (Java regex `\s` is ASCII-only; see module docs).
fn normalize_duplicate_key(value: &str) -> String {
    let lowered = trim_kotlin(value).to_lowercase();
    let mut out = String::with_capacity(lowered.len());
    let mut in_whitespace = false;
    for c in lowered.chars() {
        if matches!(c, ' ' | '\t' | '\n' | '\u{b}' | '\u{c}' | '\r') {
            if !in_whitespace {
                out.push(' ');
                in_whitespace = true;
            }
        } else {
            out.push(c);
            in_whitespace = false;
        }
    }
    out
}

/// One song as the duplicate finder sees it: `(title, artist, duration)`.
pub struct DuplicateSongIn {
    pub title: String,
    pub artist: String,
    pub duration: i64,
}

/// Duplicate groups as lists of input indices, in the exact order the
/// Kotlin finder returned its groups: songs grouped by normalized
/// (title, artist) in first-encounter order, each group sorted stably
/// by duration and clustered against the cluster's first (anchor)
/// duration within `duration_tolerance_ms`, then the clusters ordered
/// by size descending, then by the head song's lowercased title in
/// UTF-16 order, stable for ties. Within a group the indices are in
/// duration order, head first — Kotlin built the group title/artist
/// from that head song.
pub fn find_duplicate_groups(
    songs: &[DuplicateSongIn],
    duration_tolerance_ms: i64,
) -> Vec<Vec<usize>> {
    // groupBy: LinkedHashMap encounter order.
    let mut group_order: Vec<Vec<usize>> = Vec::new();
    let mut group_index: HashMap<(String, String), usize> = HashMap::new();
    for (index, song) in songs.iter().enumerate() {
        let key = (
            normalize_duplicate_key(&song.title),
            normalize_duplicate_key(&song.artist),
        );
        match group_index.get(&key) {
            Some(&slot) => group_order[slot].push(index),
            None => {
                group_index.insert(key, group_order.len());
                group_order.push(vec![index]);
            }
        }
    }

    let mut clusters: Vec<Vec<usize>> = Vec::new();
    for same_named in group_order {
        if same_named.len() < 2 {
            continue;
        }
        // sortedBy duration: stable.
        let mut sorted = same_named;
        sorted.sort_by_key(|&index| songs[index].duration);
        let mut cluster: Vec<usize> = vec![sorted[0]];
        for &index in &sorted[1..] {
            // Wrapping subtraction reproduces Kotlin Long overflow.
            let delta = songs[index]
                .duration
                .wrapping_sub(songs[cluster[0]].duration);
            if delta <= duration_tolerance_ms {
                cluster.push(index);
            } else {
                if cluster.len() > 1 {
                    clusters.push(std::mem::take(&mut cluster));
                } else {
                    cluster.clear();
                }
                cluster.push(index);
            }
        }
        if cluster.len() > 1 {
            clusters.push(cluster);
        }
    }

    // sortedWith(compareByDescending size, thenBy title.lowercase()):
    // stable, UTF-16 string order.
    let head_titles: Vec<String> = clusters
        .iter()
        .map(|cluster| songs[cluster[0]].title.to_lowercase())
        .collect();
    let mut order: Vec<usize> = (0..clusters.len()).collect();
    order.sort_by(|&a, &b| {
        clusters[b]
            .len()
            .cmp(&clusters[a].len())
            .then_with(|| cmp_utf16(&head_titles[a], &head_titles[b]))
    });
    order
        .into_iter()
        .map(|slot| clusters[slot].clone())
        .collect()
}

// ---------------------------------------------------------------------------
// DirectoryRuleResolver
// ---------------------------------------------------------------------------

/// Simple (single-char) case mapping, Java `Character.toUpperCase` /
/// `toLowerCase` style: a mapping that expands to several chars (ß, İ,
/// ligatures) leaves the char unchanged.
fn simple_upper(c: char) -> char {
    let mut mapped = c.to_uppercase();
    match (mapped.next(), mapped.next()) {
        (Some(only), None) => only,
        _ => c,
    }
}

fn simple_lower(c: char) -> char {
    let mut mapped = c.to_lowercase();
    match (mapped.next(), mapped.next()) {
        (Some(only), None) => only,
        _ => c,
    }
}

/// Java `regionMatches(ignoreCase = true)` char equality. Astral chars
/// compare by UTF-16 surrogate units in Java, whose simple mappings are
/// identity, so they only match exactly.
fn eq_ignore_case_kotlin(a: char, b: char) -> bool {
    if a == b {
        return true;
    }
    if a as u32 > 0xFFFF || b as u32 > 0xFFFF {
        return false;
    }
    simple_upper(a) == simple_upper(b) || simple_lower(a) == simple_lower(b)
}

struct DirectoryRoot {
    chars: Vec<char>,
    /// Kotlin `String.length`: UTF-16 code units, the depth measure.
    utf16_len: i64,
}

/// `normalize`: blank roots drop out; one trailing `/` is removed (so
/// `"/"` becomes the empty root, which then parents every absolute path,
/// exactly as in Kotlin).
fn normalize_root(path: &str) -> Option<DirectoryRoot> {
    if is_kotlin_blank(path) {
        return None;
    }
    let root = path.strip_suffix('/').unwrap_or(path);
    Some(DirectoryRoot {
        chars: root.chars().collect(),
        utf16_len: root.encode_utf16().count() as i64,
    })
}

fn is_parent_or_same(root: &DirectoryRoot, path_chars: &[char]) -> bool {
    if path_chars.len() < root.chars.len() {
        return false;
    }
    if !root
        .chars
        .iter()
        .zip(path_chars)
        .all(|(&root_char, &path_char)| eq_ignore_case_kotlin(root_char, path_char))
    {
        return false;
    }
    if path_chars.len() == root.chars.len() {
        return true;
    }
    path_chars[root.chars.len()] == '/'
}

/// Batch `DirectoryRuleResolver.isBlocked`: nearest-ancestor rules, the
/// deeper root wins, allowed wins a tie at the same depth. With no
/// rules, or no blocked ancestor, nothing is blocked.
pub fn classify_blocked(allowed: &[String], blocked: &[String], paths: &[String]) -> Vec<bool> {
    let allowed_roots: Vec<DirectoryRoot> = allowed
        .iter()
        .filter_map(|path| normalize_root(path))
        .collect();
    let blocked_roots: Vec<DirectoryRoot> = blocked
        .iter()
        .filter_map(|path| normalize_root(path))
        .collect();
    if allowed_roots.is_empty() && blocked_roots.is_empty() {
        return vec![false; paths.len()];
    }
    paths
        .iter()
        .map(|path| {
            let path_chars: Vec<char> = path.chars().collect();
            let deepest_block = blocked_roots
                .iter()
                .filter(|root| is_parent_or_same(root, &path_chars))
                .map(|root| root.utf16_len)
                .max()
                .unwrap_or(-1);
            if deepest_block == -1 {
                return false;
            }
            let deepest_allow = allowed_roots
                .iter()
                .filter(|root| is_parent_or_same(root, &path_chars))
                .map(|root| root.utf16_len)
                .max()
                .unwrap_or(-1);
            deepest_block > deepest_allow
        })
        .collect()
}

// ---------------------------------------------------------------------------
// SyncExecutionPlan decision tables
// ---------------------------------------------------------------------------

pub struct SyncPlanIn {
    pub requested_mode: u8,
    pub requested_force_metadata: bool,
    pub requested_run_maintenance: bool,
    pub rescan_required: bool,
    pub directory_rules_changed: bool,
    pub is_fresh_install: bool,
    pub embedded_tag_scan_required: bool,
    pub album_grouping_changed: bool,
}

pub struct SyncPlanOut {
    pub local_scan_mode: u8,
    pub run_maintenance: bool,
    pub force_metadata: bool,
    pub force_process_all: bool,
    pub reset_existing_local_data: bool,
}

/// `buildSyncExecutionPlan`.
pub fn build_sync_execution_plan(input: &SyncPlanIn) -> SyncPlanOut {
    let force_process_all = input.requested_mode != SYNC_INCREMENTAL
        || input.rescan_required
        || input.directory_rules_changed
        || input.album_grouping_changed
        || input.is_fresh_install
        || input.embedded_tag_scan_required;
    let reset_existing_local_data = input.requested_mode == SYNC_REBUILD;
    // Artist delimiter changes must re-read the physical tags as well as
    // rebuild relationships. MediaStore often exposes only the first
    // ARTIST value, especially for Vorbis comments.
    let effective_force_metadata = input.requested_force_metadata
        || input.requested_mode == SYNC_REBUILD
        || input.rescan_required;
    let local_scan_mode = if reset_existing_local_data {
        LOCAL_REBUILD
    } else if effective_force_metadata {
        LOCAL_DEEP_RESCAN
    } else if force_process_all {
        LOCAL_RESCAN
    } else {
        LOCAL_INCREMENTAL_CHANGES
    };
    SyncPlanOut {
        local_scan_mode,
        run_maintenance: input.requested_run_maintenance,
        force_metadata: effective_force_metadata,
        force_process_all,
        reset_existing_local_data,
    }
}

/// `incrementalFetchTimestampSeconds`: `TimeUnit.MILLISECONDS.toSeconds`
/// truncates toward zero, as Rust integer division does.
pub fn incremental_fetch_timestamp_seconds(
    last_sync_timestamp_ms: i64,
    overlap_seconds: i64,
) -> i64 {
    let last_sync_seconds = last_sync_timestamp_ms / 1000;
    last_sync_seconds.wrapping_sub(overlap_seconds).max(0)
}

/// `localFetchTimestampSeconds`: 0 reads every row.
pub fn local_fetch_timestamp_seconds(
    force_process_all: bool,
    has_unindexed_songs: bool,
    metadata_charset_repair_pending: bool,
    last_sync_timestamp_ms: i64,
    overlap_seconds: i64,
) -> i64 {
    if !force_process_all && !has_unindexed_songs && !metadata_charset_repair_pending {
        incremental_fetch_timestamp_seconds(last_sync_timestamp_ms, overlap_seconds)
    } else {
        0
    }
}

/// `shouldDeferSyncForPlayback`.
pub fn should_defer_sync_for_playback(
    mode: u8,
    bypass: bool,
    playback_active: bool,
    run_attempt_count: i32,
    max_deferrals: i32,
) -> bool {
    mode == SYNC_INCREMENTAL && !bypass && playback_active && run_attempt_count < max_deferrals
}

/// `followUpSyncDecision` over WorkInfo.State codes.
pub fn follow_up_sync_decision(
    states: &[u8],
    has_unscanned_changes: bool,
    consecutive_follow_ups: i32,
    max_follow_ups: i32,
) -> u8 {
    if !has_unscanned_changes
        || states.is_empty()
        || states.iter().any(|&state| state != STATE_SUCCEEDED)
    {
        FOLLOW_UP_NONE
    } else if consecutive_follow_ups < max_follow_ups {
        FOLLOW_UP_NOW
    } else {
        FOLLOW_UP_AFTER_BACKOFF
    }
}

/// `shouldRunForegroundCatchUp` (wrapping subtraction, as Kotlin Long).
pub fn should_run_foreground_catch_up(
    now_ms: i64,
    last_catch_up_ms: i64,
    cooldown_ms: i64,
    media_store_changed_while_away: bool,
) -> bool {
    media_store_changed_while_away || now_ms.wrapping_sub(last_catch_up_ms) >= cooldown_ms
}

// ---------------------------------------------------------------------------
// SyncWorker top helpers
// ---------------------------------------------------------------------------

/// File formats whose tag models commonly retain metadata that
/// MediaStore flattens or drops (`EMBEDDED_METADATA_FIRST_EXTENSIONS`).
const EMBEDDED_METADATA_FIRST_EXTENSIONS: [&str; 7] =
    ["mp3", "flac", "wav", "opus", "ogg", "oga", "aiff"];

/// `isDefaultMetadata`.
fn is_default_metadata(value: &str) -> bool {
    matches!(
        trim_kotlin(value).to_lowercase().as_str(),
        "" | "<unknown>" | "unknown" | "unknown artist" | "unknown album"
    )
}

/// Kotlin `File(filePath).extension`: the file name (trailing slashes
/// dropped, then everything after the last `/`) past its last `.`, or
/// empty when the name has no dot. Lowercased invariantly, as
/// `lowercase(Locale.ROOT)` did.
fn file_extension_lowercase(file_path: &str) -> String {
    let without_trailing_slashes = file_path.trim_end_matches('/');
    let name = without_trailing_slashes
        .rsplit('/')
        .next()
        .unwrap_or(without_trailing_slashes);
    match name.rfind('.') {
        Some(dot) => name[dot + 1..].to_lowercase(),
        None => String::new(),
    }
}

/// `shouldReadEmbeddedMetadata`.
pub fn should_read_embedded_metadata(
    file_path: &str,
    deep_scan: bool,
    raw_artist: &str,
    raw_album: &str,
) -> bool {
    deep_scan
        || EMBEDDED_METADATA_FIRST_EXTENSIONS
            .contains(&file_extension_lowercase(file_path).as_str())
        || is_default_metadata(raw_artist)
        || is_default_metadata(raw_album)
}

fn read_strings(r: &mut Reader, cap: u32) -> Option<Vec<String>> {
    let n = r.count(cap)?;
    let mut out = Vec::with_capacity(n);
    for _ in 0..n {
        out.push(r.string()?);
    }
    Some(out)
}

/// Op 39: duplicate/scan bundle. First byte is the sub-kind.
pub(crate) fn dispatch_scan(r: &mut Reader) -> Option<Vec<u8>> {
    let mut w = Writer::default();
    match r.u8()? {
        KIND_DUPLICATES => {
            let tolerance = r.i64()?;
            let n = r.count(MAX_SONGS)?;
            let mut songs = Vec::with_capacity(n);
            for _ in 0..n {
                songs.push(DuplicateSongIn {
                    title: r.string()?,
                    artist: r.string()?,
                    duration: r.i64()?,
                });
            }
            let groups = find_duplicate_groups(&songs, tolerance);
            w.u32(groups.len() as u32);
            for group in &groups {
                w.u32(group.len() as u32);
                for &index in group {
                    w.i32(index as i32);
                }
            }
        }
        KIND_DIRECTORY_CLASSIFY => {
            let allowed = read_strings(r, MAX_RULES)?;
            let blocked = read_strings(r, MAX_RULES)?;
            let paths = read_strings(r, MAX_PATHS)?;
            let verdicts = classify_blocked(&allowed, &blocked, &paths);
            w.u32(verdicts.len() as u32);
            for verdict in verdicts {
                w.bool(verdict);
            }
        }
        KIND_SYNC_PLAN => {
            let plan = build_sync_execution_plan(&SyncPlanIn {
                requested_mode: r.u8()?,
                requested_force_metadata: r.bool()?,
                requested_run_maintenance: r.bool()?,
                rescan_required: r.bool()?,
                directory_rules_changed: r.bool()?,
                is_fresh_install: r.bool()?,
                embedded_tag_scan_required: r.bool()?,
                album_grouping_changed: r.bool()?,
            });
            w.u8(plan.local_scan_mode);
            w.bool(plan.run_maintenance);
            w.bool(plan.force_metadata);
            w.bool(plan.force_process_all);
            w.bool(plan.reset_existing_local_data);
        }
        KIND_LOCAL_FETCH_TIMESTAMP => {
            let force_process_all = r.bool()?;
            let has_unindexed_songs = r.bool()?;
            let metadata_charset_repair_pending = r.bool()?;
            let last_sync_timestamp_ms = r.i64()?;
            let overlap_seconds = r.i64()?;
            w.i64(local_fetch_timestamp_seconds(
                force_process_all,
                has_unindexed_songs,
                metadata_charset_repair_pending,
                last_sync_timestamp_ms,
                overlap_seconds,
            ));
        }
        KIND_INCREMENTAL_FETCH_TIMESTAMP => {
            let last_sync_timestamp_ms = r.i64()?;
            let overlap_seconds = r.i64()?;
            w.i64(incremental_fetch_timestamp_seconds(
                last_sync_timestamp_ms,
                overlap_seconds,
            ));
        }
        KIND_SHOULD_DEFER => {
            let mode = r.u8()?;
            let bypass = r.bool()?;
            let playback_active = r.bool()?;
            let run_attempt_count = r.i32()?;
            let max_deferrals = r.i32()?;
            w.bool(should_defer_sync_for_playback(
                mode,
                bypass,
                playback_active,
                run_attempt_count,
                max_deferrals,
            ));
        }
        KIND_FOLLOW_UP => {
            let n = r.count(MAX_STATES)?;
            let mut states = Vec::with_capacity(n);
            for _ in 0..n {
                states.push(r.u8()?);
            }
            let has_unscanned_changes = r.bool()?;
            let consecutive_follow_ups = r.i32()?;
            let max_follow_ups = r.i32()?;
            w.u8(follow_up_sync_decision(
                &states,
                has_unscanned_changes,
                consecutive_follow_ups,
                max_follow_ups,
            ));
        }
        KIND_FOREGROUND_CATCH_UP => {
            let now_ms = r.i64()?;
            let last_catch_up_ms = r.i64()?;
            let cooldown_ms = r.i64()?;
            let media_store_changed_while_away = r.bool()?;
            w.bool(should_run_foreground_catch_up(
                now_ms,
                last_catch_up_ms,
                cooldown_ms,
                media_store_changed_while_away,
            ));
        }
        KIND_SHOULD_READ_EMBEDDED => {
            let file_path = r.string()?;
            let deep_scan = r.bool()?;
            let raw_artist = r.string()?;
            let raw_album = r.string()?;
            w.bool(should_read_embedded_metadata(
                &file_path,
                deep_scan,
                &raw_artist,
                &raw_album,
            ));
        }
        _ => return None,
    }
    Some(w.buf)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn song(title: &str, artist: &str, duration: i64) -> DuplicateSongIn {
        DuplicateSongIn {
            title: title.to_string(),
            artist: artist.to_string(),
            duration,
        }
    }

    // Port of DuplicateFinderTest.
    #[test]
    fn duplicates_match_duplicate_finder_test() {
        assert!(find_duplicate_groups(
            &[song("Alpha", "A", 100_000), song("Beta", "B", 100_000)],
            3_000
        )
        .is_empty());

        let groups = find_duplicate_groups(
            &[
                song("Bohemian Rhapsody", "Queen", 354_000),
                song("bohemian  rhapsody", "queen", 355_000),
                song("Something Else", "Queen", 200_000),
            ],
            3_000,
        );
        assert_eq!(groups, vec![vec![0, 1]]);

        assert!(find_duplicate_groups(
            &[
                song("Live Wire", "AC/DC", 300_000),
                song("Live Wire", "AC/DC", 360_000)
            ],
            3_000
        )
        .is_empty());

        // Groups ordered by size descending.
        let groups = find_duplicate_groups(
            &[
                song("Pair", "X", 100_000),
                song("Pair", "X", 100_000),
                song("Trio", "Y", 200_000),
                song("Trio", "Y", 200_000),
                song("Trio", "Y", 201_000),
            ],
            3_000,
        );
        assert_eq!(groups, vec![vec![2, 3, 4], vec![0, 1]]);
    }

    #[test]
    fn duplicates_anchor_cluster_and_encounter_order() {
        // Anchor is the cluster's first duration, not the previous song:
        // 0, 2500, 5000 with tolerance 3000 clusters [0, 2500] only,
        // even though 5000 is within 3000 of 2500.
        let groups = find_duplicate_groups(
            &[
                song("T", "A", 5_000),
                song("T", "A", 0),
                song("T", "A", 2_500),
                song("T", "A", 5_500),
            ],
            3_000,
        );
        // Sorted by duration: 1(0), 2(2500), 0(5000), 3(5500).
        assert_eq!(groups, vec![vec![1, 2], vec![0, 3]]);

        // Exactly at tolerance joins; one past it splits.
        let groups = find_duplicate_groups(
            &[
                song("T", "A", 0),
                song("T", "A", 3_000),
                song("T", "A", 3_001),
            ],
            3_000,
        );
        assert_eq!(groups, vec![vec![0, 1]]);

        // Equal size: head title lowercase decides, encounter order for
        // a full tie (same title, different artist).
        let groups = find_duplicate_groups(
            &[
                song("beta", "X", 0),
                song("Beta", "X", 0),
                song("Alpha", "Y", 0),
                song("alpha", "Y", 0),
                song("Same", "First", 0),
                song("same", "First", 0),
                song("SAME", "Second", 0),
                song("same", "Second", 0),
            ],
            3_000,
        );
        assert_eq!(groups, vec![vec![2, 3], vec![0, 1], vec![4, 5], vec![6, 7]]);

        // Stable duration sort: equal durations keep encounter order.
        let groups = find_duplicate_groups(
            &[song("T", "A", 100), song("T", "A", 100), song("T", "A", 50)],
            3_000,
        );
        assert_eq!(groups, vec![vec![2, 0, 1]]);
    }

    #[test]
    fn duplicates_normalize_edges() {
        // Trim + ASCII whitespace collapse (tab/newline/VT/FF/CR), case.
        let groups = find_duplicate_groups(
            &[
                song("  A\t\n B\u{b}C\u{c}D\rE  ", " Queen ", 0),
                song("a b c d e", "queen", 0),
            ],
            3_000,
        );
        assert_eq!(groups.len(), 1);

        // Non-breaking space is not Java \s: it survives normalization,
        // so these do not match. But Kotlin trim removes it at the ends.
        assert!(
            find_duplicate_groups(&[song("A\u{a0}B", "Q", 0), song("A B", "Q", 0)], 3_000)
                .is_empty()
        );
        assert_eq!(
            find_duplicate_groups(
                &[song("\u{a0}Song\u{a0}", "Q", 0), song("song", "q", 0)],
                3_000
            )
            .len(),
            1
        );

        // Invariant lowercase: I -> i (not Turkish ı), İ -> i + dot.
        assert_eq!(
            find_duplicate_groups(&[song("I", "Q", 0), song("i", "q", 0)], 3_000).len(),
            1
        );
        assert_eq!(
            find_duplicate_groups(&[song("İ", "Q", 0), song("i\u{307}", "q", 0)], 3_000).len(),
            1
        );
        assert!(find_duplicate_groups(&[song("I", "Q", 0), song("ı", "q", 0)], 3_000).is_empty());

        // U+001C is Kotlin whitespace (trimmed) though not Unicode
        // White_Space.
        assert_eq!(
            find_duplicate_groups(
                &[song("\u{1c}Song\u{1f}", "Q", 0), song("song", "q", 0)],
                3_000
            )
            .len(),
            1
        );
    }

    fn strings(values: &[&str]) -> Vec<String> {
        values.iter().map(|v| v.to_string()).collect()
    }

    // Port of DirectoryRuleResolverTest.
    #[test]
    fn directory_rules_match_resolver_test() {
        let target = "/storage/emulated/0/Music";
        assert_eq!(
            classify_blocked(&[], &strings(&[target]), &strings(&[target])),
            vec![true]
        );
        assert_eq!(classify_blocked(&[], &[], &strings(&[target])), vec![false]);

        let allowed = strings(&["/storage/emulated/0/Music/Favorites"]);
        let blocked = strings(&["/storage/emulated/0/Music"]);
        assert_eq!(
            classify_blocked(
                &allowed,
                &blocked,
                &strings(&[
                    "/storage/emulated/0/Music",
                    "/storage/emulated/0/Music/Albums",
                    "/storage/emulated/0/Music/Favorites",
                    "/storage/emulated/0/Music/Favorites/Chill",
                    "/storage/emulated/0/Podcasts",
                ]),
            ),
            vec![true, true, false, false, false]
        );
    }

    #[test]
    fn directory_rules_edges() {
        // Sibling prefix without a slash boundary is not inside the root.
        assert_eq!(
            classify_blocked(
                &[],
                &strings(&["/Music"]),
                &strings(&["/Music2", "/Music/x"])
            ),
            vec![false, true]
        );
        // Trailing slash on the root is dropped once; blank roots drop.
        assert_eq!(
            classify_blocked(
                &[],
                &strings(&["/Music/", "  ", ""]),
                &strings(&["/Music", "/Music/x", "/Other"]),
            ),
            vec![true, true, false]
        );
        // Root "/" normalizes to the empty root parenting absolute paths.
        assert_eq!(
            classify_blocked(&[], &strings(&["/"]), &strings(&["/anything", "relative"])),
            vec![true, false]
        );
        // Case-insensitive, including the sigma family via simple maps.
        assert_eq!(
            classify_blocked(
                &[],
                &strings(&["/MUSIC", "/Σongs"]),
                &strings(&["/music/x", "/ςongs/x", "/σongs"]),
            ),
            vec![true, true, true]
        );
        // ß does not match SS (simple mappings only), as in Java.
        assert_eq!(
            classify_blocked(&[], &strings(&["/straße"]), &strings(&["/STRASSE/x"])),
            vec![false]
        );
        // Allowed wins a tie at the same depth; deeper blocked wins
        // over a shallower allow.
        assert_eq!(
            classify_blocked(
                &strings(&["/Music"]),
                &strings(&["/Music"]),
                &strings(&["/Music/x"]),
            ),
            vec![false]
        );
        assert_eq!(
            classify_blocked(
                &strings(&["/Music"]),
                &strings(&["/Music/Albums"]),
                &strings(&["/Music/Albums/x", "/Music/Other"]),
            ),
            vec![true, false]
        );
        // No blocked ancestor: allowed rules alone block nothing.
        assert_eq!(
            classify_blocked(&strings(&["/Music"]), &[], &strings(&["/Music/x"])),
            vec![false]
        );
        // Batch order is preserved.
        assert_eq!(
            classify_blocked(
                &[],
                &strings(&["/a"]),
                &strings(&["/b", "/a", "/c", "/a/b"]),
            ),
            vec![false, true, false, true]
        );
    }

    fn plan(mode: u8) -> SyncPlanIn {
        SyncPlanIn {
            requested_mode: mode,
            requested_force_metadata: false,
            requested_run_maintenance: true,
            rescan_required: false,
            directory_rules_changed: false,
            is_fresh_install: false,
            embedded_tag_scan_required: false,
            album_grouping_changed: false,
        }
    }

    #[test]
    fn sync_plan_decision_table() {
        // Plain incremental: nothing forced.
        let out = build_sync_execution_plan(&plan(SYNC_INCREMENTAL));
        assert_eq!(out.local_scan_mode, LOCAL_INCREMENTAL_CHANGES);
        assert!(!out.force_process_all && !out.force_metadata && !out.reset_existing_local_data);
        assert!(out.run_maintenance);

        // Each forceProcessAll trigger alone (incremental, no metadata).
        for flip in [
            |p: &mut SyncPlanIn| p.directory_rules_changed = true,
            |p: &mut SyncPlanIn| p.is_fresh_install = true,
            |p: &mut SyncPlanIn| p.embedded_tag_scan_required = true,
            |p: &mut SyncPlanIn| p.album_grouping_changed = true,
        ] {
            let mut input = plan(SYNC_INCREMENTAL);
            flip(&mut input);
            let out = build_sync_execution_plan(&input);
            assert_eq!(out.local_scan_mode, LOCAL_RESCAN);
            assert!(out.force_process_all && !out.force_metadata);
        }

        // Rescan required forces metadata too: deep rescan.
        let mut input = plan(SYNC_INCREMENTAL);
        input.rescan_required = true;
        let out = build_sync_execution_plan(&input);
        assert_eq!(out.local_scan_mode, LOCAL_DEEP_RESCAN);
        assert!(out.force_process_all && out.force_metadata);

        // Requested force-metadata alone: deep rescan, but
        // forceProcessAll stays as the mode/triggers left it.
        let mut input = plan(SYNC_INCREMENTAL);
        input.requested_force_metadata = true;
        let out = build_sync_execution_plan(&input);
        assert_eq!(out.local_scan_mode, LOCAL_DEEP_RESCAN);
        assert!(!out.force_process_all && out.force_metadata);

        // Full: process all, metadata only if requested.
        let out = build_sync_execution_plan(&plan(SYNC_FULL));
        assert_eq!(out.local_scan_mode, LOCAL_RESCAN);
        assert!(out.force_process_all && !out.force_metadata);

        // Rebuild: reset + force metadata + local rebuild wins over deep.
        let out = build_sync_execution_plan(&plan(SYNC_REBUILD));
        assert_eq!(out.local_scan_mode, LOCAL_REBUILD);
        assert!(out.force_process_all && out.force_metadata && out.reset_existing_local_data);

        // Maintenance passes through.
        let mut input = plan(SYNC_INCREMENTAL);
        input.requested_run_maintenance = false;
        assert!(!build_sync_execution_plan(&input).run_maintenance);
    }

    #[test]
    fn sync_timestamps() {
        assert_eq!(incremental_fetch_timestamp_seconds(120_000, 1), 119);
        assert_eq!(incremental_fetch_timestamp_seconds(120_999, 1), 119);
        assert_eq!(incremental_fetch_timestamp_seconds(500, 1), 0);
        assert_eq!(incremental_fetch_timestamp_seconds(0, 1), 0);
        assert_eq!(incremental_fetch_timestamp_seconds(-5_000, 1), 0);

        // Incremental plan: cutoff applies.
        assert_eq!(
            local_fetch_timestamp_seconds(false, false, false, 120_000, 1),
            119
        );
        // Any trigger reads every row.
        assert_eq!(
            local_fetch_timestamp_seconds(true, false, false, 120_000, 1),
            0
        );
        assert_eq!(
            local_fetch_timestamp_seconds(false, true, false, 120_000, 1),
            0
        );
        assert_eq!(
            local_fetch_timestamp_seconds(false, false, true, 120_000, 1),
            0
        );
    }

    // Port of the SyncSchedulingPolicyTest decision cases.
    #[test]
    fn sync_scheduling_decisions() {
        // Deferral: background incremental during playback, budget 5.
        for attempt in 0..5 {
            assert!(should_defer_sync_for_playback(
                SYNC_INCREMENTAL,
                false,
                true,
                attempt,
                5
            ));
        }
        assert!(!should_defer_sync_for_playback(
            SYNC_INCREMENTAL,
            false,
            true,
            5,
            5
        ));
        assert!(!should_defer_sync_for_playback(
            SYNC_INCREMENTAL,
            true,
            true,
            0,
            5
        ));
        assert!(!should_defer_sync_for_playback(
            SYNC_FULL, false, true, 0, 5
        ));
        assert!(!should_defer_sync_for_playback(
            SYNC_REBUILD,
            false,
            true,
            0,
            5
        ));
        assert!(!should_defer_sync_for_playback(
            SYNC_INCREMENTAL,
            false,
            false,
            0,
            5
        ));

        // Follow-up: only all-succeeded with unscanned changes.
        assert_eq!(follow_up_sync_decision(&[2], true, 0, 5), FOLLOW_UP_NOW);
        assert_eq!(follow_up_sync_decision(&[2], true, 4, 5), FOLLOW_UP_NOW);
        assert_eq!(
            follow_up_sync_decision(&[2], true, 5, 5),
            FOLLOW_UP_AFTER_BACKOFF
        );
        assert_eq!(
            follow_up_sync_decision(&[2], true, 8, 5),
            FOLLOW_UP_AFTER_BACKOFF
        );
        for pending in [0u8, 1, 4] {
            assert_eq!(
                follow_up_sync_decision(&[2, pending], true, 0, 5),
                FOLLOW_UP_NONE
            );
        }
        for finished_bad in [3u8, 5] {
            assert_eq!(
                follow_up_sync_decision(&[finished_bad], true, 0, 5),
                FOLLOW_UP_NONE
            );
            assert_eq!(
                follow_up_sync_decision(&[finished_bad], true, 5, 5),
                FOLLOW_UP_NONE
            );
        }
        assert_eq!(follow_up_sync_decision(&[2], false, 0, 5), FOLLOW_UP_NONE);
        assert_eq!(follow_up_sync_decision(&[], true, 0, 5), FOLLOW_UP_NONE);

        // Foreground catch-up cooldown.
        assert!(!should_run_foreground_catch_up(
            100_000, 70_000, 60_000, false
        ));
        assert!(should_run_foreground_catch_up(
            100_000, 70_000, 60_000, true
        ));
        assert!(should_run_foreground_catch_up(
            130_000, 70_000, 60_000, false
        ));
        assert!(should_run_foreground_catch_up(100_000, 0, 60_000, false));
    }

    #[test]
    fn embedded_metadata_decision() {
        // Extension set, case-insensitive, from the file name only.
        for path in [
            "/music/a.mp3",
            "/music/a.FLAC",
            "/music/a.wav",
            "/music/a.opus",
            "/music/a.ogg",
            "/music/a.oga",
            "/music/a.aiff",
            "/music/.mp3",
        ] {
            assert!(
                should_read_embedded_metadata(path, false, "Queen", "Album"),
                "{path}"
            );
        }
        for path in [
            "/music/a.m4a",
            "/music/a.aac",
            "/music/noext",
            "/music/a.",
            "/mp3.dir/a",
        ] {
            assert!(
                !should_read_embedded_metadata(path, false, "Queen", "Album"),
                "{path}"
            );
        }
        // Deep scan always reads.
        assert!(should_read_embedded_metadata(
            "/music/a.m4a",
            true,
            "Queen",
            "Album"
        ));
        // Default artist/album values read, trimmed and case-folded.
        for value in [
            "",
            "  ",
            "<unknown>",
            "Unknown",
            " unknown artist ",
            "UNKNOWN ALBUM",
        ] {
            assert!(
                should_read_embedded_metadata("/music/a.m4a", false, value, "Album"),
                "{value:?}"
            );
            assert!(
                should_read_embedded_metadata("/music/a.m4a", false, "Queen", value),
                "{value:?}"
            );
        }
        assert!(!should_read_embedded_metadata(
            "/music/a.m4a",
            false,
            "Unknown Artist 2",
            "Album"
        ));
    }
}
