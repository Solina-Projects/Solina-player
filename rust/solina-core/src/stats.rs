//! Playback statistics and listening-recap aggregation.
//!
//! Sole implementation of the aggregation that used to live in
//! `PlaybackStatsRepository` / `ListeningRecapMath`. Kotlin keeps everything
//! timezone- and locale-shaped: it resolves the range bounds, builds the
//! timeline buckets (labels included) and hands this engine an
//! offset-transition table `(epoch_ms, offset_seconds_after)` plus the
//! initial offset, from which civil dates, local hours and years are derived
//! here. Kotlin also pre-resolves per-song fields (title/artist/album
//! fallbacks, separated artist names with their normalized keys, split genres
//! with their keys) and marshals only songs that have at least one event,
//! plus one placeholder entry per played song id no longer in the library.
//!
//! Parity rules, matching the Kotlin originals:
//! - Encounter order is preserved everywhere (`Vec` groups + index maps for
//!   lookup only, never `HashMap` iteration); sorts are stable, so exact
//!   duration/play-count ties keep first-encounter order.
//! - `f32`/`f64` widths match Kotlin: decade thresholds are `Float`
//!   arithmetic (`Long` converts to `f32`), session/timeline averages are
//!   `Double`, the decade share is `(f64 division) as f32` clamped to 0..=1.
//! - Arithmetic saturates instead of wrapping. Kotlin `Long` overflow wraps,
//!   so this differs only for inputs whose intermediate values leave the
//!   `i64` range (e.g. a duration near `Long.MAX_VALUE`); realistic history
//!   is unaffected, and saturating cannot produce a negative duration.
//!
//! Caps (above any realistic history; the 730-day retention at even a
//! thousand plays a day stays far below them): at most [`MAX_EVENTS`]
//! events, [`MAX_SONGS`] song entries and [`MAX_TRANSITIONS`] offset
//! transitions per call, and bounded day/hour/year slicing loops. Exceeding
//! a cap returns `None`; the Kotlin wrappers log that and surface empty
//! stats instead of silently truncating. Sanitizing (backup import/export,
//! history file) is chunked by the Kotlin wrapper, so unbounded imports
//! still sanitize fully.

use std::collections::{HashMap, HashSet};

pub const MAX_EVENTS: usize = 2_000_000;
pub const MAX_SONGS: usize = 500_000;
pub const MAX_TRANSITIONS: usize = 200_000;
pub const MAX_BUCKETS: usize = 10_000;
/// Upper bound on day/hour/year slices one call may walk. A recap year needs
/// at most ~8.8k hourly slices; a century of day slices is ~36.5k.
const MAX_SLICES: usize = 2_000_000;

const DAY_MS: i64 = 86_400_000;
const HOUR_MS: i64 = 3_600_000;

// ---------------------------------------------------------------------------
// Inputs
// ---------------------------------------------------------------------------

/// One playback event. `end_or_timestamp` is `endTimestamp ?: timestamp`;
/// both derivations (aggregation and sanitizing) only ever read that value.
#[derive(Clone, Debug)]
pub struct EventIn {
    pub song_index: i32,
    pub duration_ms: i64,
    pub end_or_timestamp: i64,
    pub start_timestamp: Option<i64>,
}

/// Per-song fields pre-resolved by Kotlin. `summary_title` is `None` when the
/// song must not appear in the song list (not in the library, or no title and
/// no file name); such songs still count towards totals, genres, artists and
/// albums through the placeholder values Kotlin supplies.
#[derive(Clone, Debug)]
pub struct SongIn {
    pub present: bool,
    pub summary_title: Option<String>,
    pub summary_artist: String,
    pub recap_title: String,
    pub recap_artist: String,
    pub album_key: String,
    pub album_id: i64,
    pub album_non_blank: bool,
    pub year: i32,
    /// `(name, normalized key)`, never empty (unknown-artist fallback included).
    pub artist_names: Vec<(String, String)>,
    /// `(name, genre key)`, never empty (unknown-genre fallback included).
    pub genres: Vec<(String, String)>,
}

/// Offset transitions of one zone over the relevant range, built by Kotlin
/// from `ZoneId.rules`: `initial_offset_seconds` holds before the first
/// transition; each transition applies from its instant on.
#[derive(Clone, Debug)]
pub struct OffsetTable {
    pub initial_offset_seconds: i32,
    pub transitions: Vec<(i64, i32)>,
}

impl OffsetTable {
    fn offset_seconds_at(&self, epoch_ms: i64) -> i32 {
        // Last transition at or before the instant.
        let idx = self.transitions.partition_point(|(at, _)| *at <= epoch_ms);
        if idx == 0 {
            self.initial_offset_seconds
        } else {
            self.transitions[idx - 1].1
        }
    }

    fn next_transition_after(&self, epoch_ms: i64) -> Option<i64> {
        let idx = self.transitions.partition_point(|(at, _)| *at <= epoch_ms);
        self.transitions.get(idx).map(|(at, _)| *at)
    }

    /// Local wall-clock milliseconds for an epoch instant.
    fn local_ms(&self, epoch_ms: i64) -> i64 {
        epoch_ms.saturating_add(i64::from(self.offset_seconds_at(epoch_ms)) * 1000)
    }

    fn epoch_day_at(&self, epoch_ms: i64) -> i64 {
        self.local_ms(epoch_ms).div_euclid(DAY_MS)
    }

    /// Epoch instant of a local wall-clock time, mirroring
    /// `LocalDateTime.atZone` / `LocalDate.atStartOfDay`: an ambiguous local
    /// time (fall-back overlap) resolves to the earlier offset, a skipped
    /// local time (spring-forward gap, including a whole skipped day)
    /// resolves to the first instant after the gap.
    fn epoch_ms_of_local(&self, local_ms: i64) -> i64 {
        // Candidate offsets: the initial one and every transition's. Tables
        // are small (a few per year), and this runs once per day slice, so a
        // linear scan with deduplication is fine.
        let mut offsets: Vec<i32> = vec![self.initial_offset_seconds];
        for (_, offset) in &self.transitions {
            if !offsets.contains(offset) {
                offsets.push(*offset);
            }
        }
        let mut best: Option<i64> = None;
        for offset in offsets {
            let candidate = local_ms.saturating_sub(i64::from(offset) * 1000);
            if self.offset_seconds_at(candidate) == offset {
                best = Some(match best {
                    Some(current) => current.min(candidate),
                    None => candidate,
                });
            }
        }
        if let Some(epoch) = best {
            return epoch;
        }
        // In a gap: the transition whose skipped local range contains it.
        let mut before = self.initial_offset_seconds;
        for (at, after) in &self.transitions {
            if after > &before {
                let gap_start = at.saturating_add(i64::from(before) * 1000);
                let gap_end = at.saturating_add(i64::from(*after) * 1000);
                if local_ms >= gap_start && local_ms < gap_end {
                    return *at;
                }
            }
            before = *after;
        }
        // Outside the table's range the initial/last offset is the only
        // information available; Kotlin widens the table past every instant
        // this is asked about, so this is a defensive fallback only.
        local_ms.saturating_sub(i64::from(self.initial_offset_seconds) * 1000)
    }

    fn day_start_ms(&self, epoch_day: i64) -> i64 {
        self.epoch_ms_of_local(epoch_day.saturating_mul(DAY_MS))
    }
}

/// Gregorian year of an epoch day (Howard Hinnant's civil-from-days).
fn year_of_epoch_day(epoch_day: i64) -> i64 {
    let z = epoch_day.saturating_add(719_468);
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097); // [0, 146096]
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365; // [0, 399]
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100); // [0, 365]
    let mp = (5 * doy + 2) / 153; // [0, 11]
    let month = if mp < 10 { mp + 3 } else { mp - 9 }; // [1, 12]
    if month <= 2 {
        y + 1
    } else {
        y
    }
}

/// Epoch day of January 1 of `year` (days-from-civil).
fn epoch_day_of_year_start(year: i64) -> i64 {
    let y = year - 1; // January counts as month 13 of the previous year.
    let era = y.div_euclid(400);
    let yoe = y.rem_euclid(400); // [0, 399]
    let mp = 10; // March-based month index of January.
    let doy = (153 * mp + 2) / 5; // day 1
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

/// Java `DayOfWeek` value (Monday 1 .. Sunday 7) of an epoch day.
/// Epoch day 0 (1970-01-01) was a Thursday.
fn day_of_week(epoch_day: i64) -> i32 {
    ((epoch_day + 3).rem_euclid(7) + 1) as i32
}

// ---------------------------------------------------------------------------
// Event derivation, clipping, merging (shared by summary / recap / totals)
// ---------------------------------------------------------------------------

impl EventIn {
    /// `PlaybackEvent.startMillis()`.
    fn start_millis(&self) -> i64 {
        let end = self.end_or_timestamp.max(0);
        let inferred = match self.start_timestamp {
            Some(start) => start,
            None => end.saturating_sub(self.duration_ms),
        }
        .max(0);
        inferred.min(end)
    }

    /// `PlaybackEvent.endMillis()`.
    fn end_millis(&self) -> i64 {
        let end = self.end_or_timestamp.max(0);
        end.max(self.start_millis())
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Span {
    start: i64,
    end: i64,
}

impl Span {
    fn duration(&self) -> i64 {
        self.end.saturating_sub(self.start).max(0)
    }
}

#[derive(Clone, Copy, Debug)]
struct ClippedEvent {
    song_index: i32,
    start: i64,
    end: i64,
}

/// `clipEvents`: events clipped to `[lower, upper]`; nothing left, dropped.
fn clip_events(events: &[EventIn], lower: Option<i64>, upper: i64) -> Vec<ClippedEvent> {
    let lower = lower.unwrap_or(i64::MIN);
    let mut out = Vec::new();
    for event in events {
        let start = event.start_millis();
        let end = event.end_millis();
        if end < lower || start > upper {
            continue;
        }
        let clipped_start = start.max(lower);
        let clipped_end = end.min(upper);
        if clipped_end.saturating_sub(clipped_start).max(0) <= 0 {
            continue;
        }
        out.push(ClippedEvent {
            song_index: event.song_index,
            start: clipped_start,
            end: clipped_end,
        });
    }
    out
}

/// `mergeSongEvents` / `mergeSpans` (join tolerance is 0): stable sort by
/// start, join spans that touch or overlap.
fn merge_spans(mut spans: Vec<Span>) -> Vec<Span> {
    if spans.is_empty() {
        return spans;
    }
    spans.sort_by_key(|span| span.start);
    let mut merged: Vec<Span> = Vec::with_capacity(spans.len());
    let mut current = spans[0];
    for span in &spans[1..] {
        if span.start <= current.end {
            current.end = current.end.max(span.end);
        } else {
            merged.push(current);
            current = *span;
        }
    }
    merged.push(current);
    merged
}

/// Segments per song, in first-encounter order of the clipped events
/// (Kotlin `groupBy` order), each song's segments merged and start-sorted.
struct SegmentsBySong {
    /// `(song_index, segments)` in encounter order.
    entries: Vec<(i32, Vec<Span>)>,
}

fn segments_by_song(clipped: &[ClippedEvent]) -> SegmentsBySong {
    let mut entries: Vec<(i32, Vec<Span>)> = Vec::new();
    let mut position: HashMap<i32, usize> = HashMap::new();
    for event in clipped {
        let span = Span {
            start: event.start,
            end: event.end,
        };
        match position.get(&event.song_index) {
            Some(&idx) => entries[idx].1.push(span),
            None => {
                position.insert(event.song_index, entries.len());
                entries.push((event.song_index, vec![span]));
            }
        }
    }
    for (_, segments) in &mut entries {
        *segments = merge_spans(std::mem::take(segments));
    }
    SegmentsBySong { entries }
}

fn overall_spans(segments: &SegmentsBySong) -> Vec<Span> {
    merge_spans(
        segments
            .entries
            .iter()
            .flat_map(|(_, spans)| spans.iter().copied())
            .collect(),
    )
}

// ---------------------------------------------------------------------------
// Day slicing / hourly / distribution
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, Debug)]
struct DaySlice {
    epoch_day: i64,
    duration_ms: i64,
}

/// `sliceSpanByDay` over all spans, in span order.
fn day_slices(spans: &[Span], table: &OffsetTable) -> Option<Vec<DaySlice>> {
    let mut slices = Vec::new();
    for span in spans {
        if span.duration() <= 0 {
            continue;
        }
        let mut cursor = span.start;
        while cursor < span.end {
            if slices.len() >= MAX_SLICES {
                return None;
            }
            let epoch_day = table.epoch_day_at(cursor);
            let next_day_start = table.day_start_ms(epoch_day + 1);
            let slice_end = span.end.min(next_day_start);
            // A next-day start at or before the cursor can only come from a
            // table that does not cover the span; fail instead of looping.
            if slice_end <= cursor {
                return None;
            }
            let duration = slice_end.saturating_sub(cursor).max(0);
            if duration > 0 {
                slices.push(DaySlice {
                    epoch_day,
                    duration_ms: duration,
                });
            }
            cursor = slice_end;
        }
    }
    Some(slices)
}

/// `hourlyDurations`: listened time per local hour, splitting at hour edges
/// and at offset transitions (repeated/skipped hours included).
pub fn hourly_durations(spans: &[(i64, i64)], table: &OffsetTable) -> Option<[i64; 24]> {
    let mut totals = [0i64; 24];
    let mut steps = 0usize;
    for &(start, end) in spans {
        let mut cursor = start;
        while cursor < end {
            steps += 1;
            if steps > MAX_SLICES {
                return None;
            }
            let offset_ms = i64::from(table.offset_seconds_at(cursor)) * 1000;
            let local = cursor.saturating_add(offset_ms);
            let hour = local.div_euclid(HOUR_MS).rem_euclid(24) as usize;
            let next_hour = local
                .div_euclid(HOUR_MS)
                .saturating_add(1)
                .saturating_mul(HOUR_MS)
                .saturating_sub(offset_ms);
            let next_change = table.next_transition_after(cursor).unwrap_or(i64::MAX);
            let slice_end = end.min(next_hour).min(next_change);
            if slice_end <= cursor {
                return None;
            }
            totals[hour] = totals[hour].saturating_add(slice_end - cursor);
            cursor = slice_end;
        }
    }
    Some(totals)
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DistributionBucket {
    pub start_minute: i32,
    pub end_minute_exclusive: i32,
    pub total_duration_ms: i64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DistributionDay {
    pub epoch_day: i64,
    pub total_duration_ms: i64,
    pub buckets: Vec<DistributionBucket>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DayDistribution {
    pub max_bucket_duration_ms: i64,
    pub buckets: Vec<DistributionBucket>,
    pub days: Vec<DistributionDay>,
}

/// `computeDayListeningDistribution`. `day_sequence` is the epoch-day list
/// Kotlin builds for the DAY/WEEK ranges (anchor date, resp. its 7 days).
/// Bucketing is by elapsed time since local day start, exactly as the
/// Kotlin original: on a 25-hour fall-back day the tail past the last
/// bucket is dropped by its cursor rule, and that is preserved here.
fn day_distribution(
    spans: &[Span],
    table: &OffsetTable,
    bucket_size_minutes: i32,
    day_sequence: &[i64],
) -> Option<Option<DayDistribution>> {
    if spans.is_empty() {
        return Some(None);
    }
    if bucket_size_minutes <= 0 {
        return None;
    }
    let bucket_duration_ms = i64::from(bucket_size_minutes) * 60_000;
    let bucket_count = (1440 / bucket_size_minutes).max(1) as usize;
    let mut totals = vec![0i64; bucket_count];
    // Per-day totals in encounter order.
    let mut totals_by_day: Vec<(i64, Vec<i64>)> = Vec::new();
    let mut day_position: HashMap<i64, usize> = HashMap::new();
    let mut steps = 0usize;
    for span in spans {
        let mut cursor = span.start;
        while cursor < span.end {
            steps += 1;
            if steps > MAX_SLICES {
                return None;
            }
            let epoch_day = table.epoch_day_at(cursor);
            let day_start = table.day_start_ms(epoch_day);
            let mut bucket_index = (cursor.saturating_sub(day_start) / bucket_duration_ms) as i64;
            if bucket_index >= bucket_count as i64 {
                bucket_index = bucket_count as i64 - 1;
            } else if bucket_index < 0 {
                bucket_index = 0;
            }
            let bucket_start =
                day_start.saturating_add(bucket_index.saturating_mul(bucket_duration_ms));
            let bucket_end = span
                .end
                .min(bucket_start.saturating_add(bucket_duration_ms));
            let contribution = bucket_end.saturating_sub(cursor).max(0);
            if contribution > 0 {
                totals[bucket_index as usize] =
                    totals[bucket_index as usize].saturating_add(contribution);
                let idx = match day_position.get(&epoch_day) {
                    Some(&idx) => idx,
                    None => {
                        day_position.insert(epoch_day, totals_by_day.len());
                        totals_by_day.push((epoch_day, vec![0i64; bucket_count]));
                        totals_by_day.len() - 1
                    }
                };
                totals_by_day[idx].1[bucket_index as usize] =
                    totals_by_day[idx].1[bucket_index as usize].saturating_add(contribution);
            }
            cursor = if bucket_end > cursor {
                bucket_end
            } else {
                span.end
            };
        }
    }
    let make_buckets = |values: &[i64]| -> Vec<DistributionBucket> {
        values
            .iter()
            .enumerate()
            .filter(|(_, duration)| **duration > 0)
            .map(|(index, duration)| DistributionBucket {
                start_minute: index as i32 * bucket_size_minutes,
                end_minute_exclusive: (index as i32 + 1) * bucket_size_minutes,
                total_duration_ms: *duration,
            })
            .collect()
    };
    let buckets = make_buckets(&totals);
    if buckets.is_empty() {
        return Some(None);
    }
    let max_bucket = buckets
        .iter()
        .map(|bucket| bucket.total_duration_ms)
        .max()
        .unwrap_or(0)
        .max(0);
    let days = day_sequence
        .iter()
        .map(|epoch_day| {
            let day_totals = day_position
                .get(epoch_day)
                .map(|&idx| &totals_by_day[idx].1);
            DistributionDay {
                epoch_day: *epoch_day,
                total_duration_ms: day_totals
                    .map(|values| values.iter().fold(0i64, |acc, v| acc.saturating_add(*v)))
                    .unwrap_or(0),
                buckets: day_totals
                    .map(|values| make_buckets(values))
                    .unwrap_or_default(),
            }
        })
        .collect();
    Some(Some(DayDistribution {
        max_bucket_duration_ms: max_bucket,
        buckets,
        days,
    }))
}

// ---------------------------------------------------------------------------
// Sessions
// ---------------------------------------------------------------------------

struct Session {
    end: i64,
    total_duration: i64,
}

/// `computeListeningSessions`: spans joined while the gap stays within the
/// threshold. Only end/total are needed for the summary numbers.
fn listening_sessions(spans: &[Span], gap_threshold_ms: i64) -> Vec<Session> {
    if spans.is_empty() {
        return Vec::new();
    }
    let mut sorted: Vec<Span> = spans.to_vec();
    sorted.sort_by_key(|span| span.start);
    let mut sessions: Vec<Session> = Vec::new();
    let mut current = Session {
        end: sorted[0].end,
        total_duration: sorted[0].duration(),
    };
    for span in &sorted[1..] {
        let gap = span.start.saturating_sub(current.end);
        if gap <= gap_threshold_ms {
            current.end = current.end.max(span.end);
            current.total_duration = current.total_duration.saturating_add(span.duration());
        } else {
            sessions.push(current);
            current = Session {
                end: span.end,
                total_duration: span.duration(),
            };
        }
    }
    sessions.push(current);
    sessions
}

// ---------------------------------------------------------------------------
// Summary
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, Debug)]
pub struct TimelineBucketIn {
    pub start_ms: i64,
    pub end_ms: i64,
    pub inclusive_end: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SongEntryOut {
    pub song_index: i32,
    pub total_duration_ms: i64,
    pub play_count: i32,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GenreEntryOut {
    pub genre: String,
    pub total_duration_ms: i64,
    pub play_count: i32,
    pub unique_artists: i32,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ArtistEntryOut {
    pub artist: String,
    pub total_duration_ms: i64,
    pub play_count: i32,
    pub unique_songs: i32,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AlbumEntryOut {
    pub album: String,
    /// First song of the group still in the library (for its artwork), or -1.
    pub first_known_song_index: i32,
    pub total_duration_ms: i64,
    pub play_count: i32,
    pub unique_songs: i32,
}

#[derive(Clone, Debug)]
pub struct SummaryOut {
    pub total_duration_ms: i64,
    pub total_play_count: i32,
    pub unique_songs: i32,
    pub average_daily_duration_ms: i64,
    pub songs: Vec<SongEntryOut>,
    pub top_genres: Vec<GenreEntryOut>,
    /// Per timeline bucket index: `(total_duration_ms, play_count)`.
    pub timeline: Vec<(i64, i32)>,
    pub top_artists: Vec<ArtistEntryOut>,
    pub top_albums: Vec<AlbumEntryOut>,
    pub active_days: i32,
    pub longest_streak_days: i32,
    pub total_sessions: i32,
    pub average_session_duration_ms: i64,
    pub longest_session_duration_ms: i64,
    pub average_sessions_per_day: f64,
    pub day_distribution: Option<DayDistribution>,
    /// Index into the timeline buckets, or -1.
    pub peak_timeline_index: i32,
    /// Java `DayOfWeek` value, or 0 when there is no listening.
    pub peak_day_of_week: i32,
    pub peak_day_duration_ms: i64,
}

pub struct SummaryIn<'a> {
    pub start_bound: Option<i64>,
    pub end_bound: i64,
    pub ranking_limit: i32,
    pub max_song_stats: i32,
    pub session_gap_ms: i64,
    pub buckets: &'a [TimelineBucketIn],
    /// Empty unless the range shows a day distribution (DAY/WEEK).
    pub distribution_days: &'a [i64],
    pub bucket_size_minutes: i32,
    pub table: &'a OffsetTable,
    pub songs: &'a [SongIn],
    pub events: &'a [EventIn],
}

/// Span bounds for the ALL-time timeline buckets, which Kotlin can only
/// build once the merged spans are known: `(has_spans, min_start, max_end,
/// effective_start)`.
pub fn prepare_all_time(
    start_bound: Option<i64>,
    end_bound: i64,
    events: &[EventIn],
) -> (bool, i64, i64, Option<i64>) {
    let clipped = clip_events(events, start_bound, end_bound);
    let segments = segments_by_song(&clipped);
    let spans = overall_spans(&segments);
    let effective_start = effective_start(start_bound, &spans, &clipped, events);
    match (
        spans.iter().map(|s| s.start).min(),
        spans.iter().map(|s| s.end).max(),
    ) {
        (Some(min), Some(max)) => (true, min, max, effective_start),
        _ => (false, 0, 0, effective_start),
    }
}

fn effective_start(
    start_bound: Option<i64>,
    spans: &[Span],
    clipped: &[ClippedEvent],
    events: &[EventIn],
) -> Option<i64> {
    start_bound
        .or_else(|| spans.iter().map(|s| s.start).min())
        .or_else(|| clipped.iter().map(|e| e.start).min())
        .or_else(|| events.iter().map(|e| e.start_millis()).min())
}

fn song_at<'a>(songs: &'a [SongIn], song_index: i32) -> Option<&'a SongIn> {
    usize::try_from(song_index)
        .ok()
        .and_then(|idx| songs.get(idx))
}

/// Sort by duration descending, then play count descending, stably.
fn sort_ranked<T>(entries: &mut [T], key: impl Fn(&T) -> (i64, i32)) {
    entries.sort_by(|a, b| {
        let (a_duration, a_plays) = key(a);
        let (b_duration, b_plays) = key(b);
        b_duration
            .cmp(&a_duration)
            .then_with(|| b_plays.cmp(&a_plays))
    });
}

fn take_ranked<T>(mut entries: Vec<T>, limit: i32) -> Vec<T> {
    entries.truncate(limit.max(0) as usize);
    entries
}

/// The shared aggregation behind the summary and the recap. Returns the
/// summary numbers plus the intermediate segments/spans the recap extras
/// are derived from.
struct Aggregated {
    summary: SummaryOut,
    segments: SegmentsBySong,
    spans: Vec<Span>,
}

fn aggregate(input: &SummaryIn) -> Option<Aggregated> {
    let clipped = clip_events(input.events, input.start_bound, input.end_bound);
    let segments = segments_by_song(&clipped);
    let spans = overall_spans(&segments);

    let effective_start = effective_start(input.start_bound, &spans, &clipped, input.events);
    let effective_end = spans.iter().map(|s| s.end).max().unwrap_or(input.end_bound);
    let total_duration = spans
        .iter()
        .fold(0i64, |acc, span| acc.saturating_add(span.duration()));
    let total_plays: usize = segments.entries.iter().map(|(_, segs)| segs.len()).sum();
    let unique_songs = segments.entries.len();

    // Song list: library songs with a title, ranked, capped.
    let mut song_entries: Vec<SongEntryOut> = Vec::new();
    for (song_index, segs) in &segments.entries {
        let Some(song) = song_at(input.songs, *song_index) else {
            continue;
        };
        if song.summary_title.is_none() {
            continue;
        }
        song_entries.push(SongEntryOut {
            song_index: *song_index,
            total_duration_ms: segs
                .iter()
                .fold(0i64, |acc, seg| acc.saturating_add(seg.duration())),
            play_count: segs.len() as i32,
        });
    }
    sort_ranked(&mut song_entries, |entry| {
        (entry.total_duration_ms, entry.play_count)
    });
    let song_entries = take_ranked(song_entries, input.max_song_stats);

    // Genres: a multi-genre song counts towards each of its genres; groups
    // keyed by genre key in encounter order, named after the first spelling.
    struct GenreGroup {
        name: String,
        duration: i64,
        plays: i32,
        artist_keys: HashSet<String>,
    }
    let mut genre_groups: Vec<GenreGroup> = Vec::new();
    let mut genre_position: HashMap<String, usize> = HashMap::new();
    for (song_index, segs) in &segments.entries {
        let Some(song) = song_at(input.songs, *song_index) else {
            continue;
        };
        let duration = segs
            .iter()
            .fold(0i64, |acc, seg| acc.saturating_add(seg.duration()));
        for (genre_name, genre_key) in &song.genres {
            let idx = match genre_position.get(genre_key) {
                Some(&idx) => idx,
                None => {
                    genre_position.insert(genre_key.clone(), genre_groups.len());
                    genre_groups.push(GenreGroup {
                        name: genre_name.clone(),
                        duration: 0,
                        plays: 0,
                        artist_keys: HashSet::new(),
                    });
                    genre_groups.len() - 1
                }
            };
            let group = &mut genre_groups[idx];
            group.duration = group.duration.saturating_add(duration);
            group.plays += segs.len() as i32;
            for (_, artist_key) in &song.artist_names {
                group.artist_keys.insert(artist_key.clone());
            }
        }
    }
    let mut top_genres: Vec<GenreEntryOut> = genre_groups
        .into_iter()
        .map(|group| GenreEntryOut {
            genre: group.name,
            total_duration_ms: group.duration,
            play_count: group.plays,
            unique_artists: group.artist_keys.len() as i32,
        })
        .collect();
    sort_ranked(&mut top_genres, |entry| {
        (entry.total_duration_ms, entry.play_count)
    });
    let top_genres = take_ranked(top_genres, input.ranking_limit);

    // Average daily duration over the local-day span.
    let mut day_span: i64 = 1;
    let average_daily = match effective_start {
        Some(start) => {
            let start_day = input.table.epoch_day_at(start);
            let end_day = input.table.epoch_day_at(effective_end);
            day_span = (end_day.saturating_sub(start_day).saturating_add(1)).max(1);
            if day_span > 0 {
                total_duration / day_span
            } else {
                total_duration
            }
        }
        None => total_duration,
    };

    // Active days, streak, peak weekday.
    let slices = day_slices(&spans, input.table)?;
    let mut days: Vec<i64> = Vec::new();
    let mut seen_days: HashSet<i64> = HashSet::new();
    for slice in &slices {
        if seen_days.insert(slice.epoch_day) {
            days.push(slice.epoch_day);
        }
    }
    let active_days = days.len();
    let mut sorted_days = days.clone();
    sorted_days.sort_unstable();
    let (mut longest_streak, mut current_streak) = (0i32, 0i32);
    let mut last_day: Option<i64> = None;
    for day in sorted_days {
        if last_day.is_none() || last_day == Some(day - 1) {
            current_streak += 1;
        } else {
            current_streak = 1;
        }
        longest_streak = longest_streak.max(current_streak);
        last_day = Some(day);
    }

    // Sessions.
    let sessions = listening_sessions(&spans, input.session_gap_ms);
    let total_sessions = sessions.len();
    let total_session_duration = sessions
        .iter()
        .fold(0i64, |acc, s| acc.saturating_add(s.total_duration));
    let average_session = if total_sessions > 0 {
        total_session_duration / total_sessions as i64
    } else {
        0
    };
    let longest_session = sessions.iter().map(|s| s.total_duration).max().unwrap_or(0);
    let average_sessions_per_day = if day_span > 0 {
        total_sessions as f64 / day_span as f64
    } else {
        0.0
    };

    // Timeline accumulation. Play counts are fractional per span, summed in
    // span order per bucket, then rounded half towards positive infinity
    // (Kotlin `Double.roundToInt`).
    let mut timeline_duration = vec![0i64; input.buckets.len()];
    let mut timeline_plays = vec![0f64; input.buckets.len()];
    for span in &spans {
        let span_duration = span.duration();
        if span_duration <= 0 {
            continue;
        }
        for (index, bucket) in input.buckets.iter().enumerate() {
            let bucket_end = if bucket.inclusive_end {
                bucket.end_ms.saturating_add(1)
            } else {
                bucket.end_ms
            };
            let overlap = span
                .end
                .min(bucket_end)
                .saturating_sub(span.start.max(bucket.start_ms))
                .max(0);
            if overlap > 0 {
                timeline_duration[index] = timeline_duration[index].saturating_add(overlap);
                timeline_plays[index] += overlap as f64 / span_duration as f64;
            }
        }
    }
    let timeline: Vec<(i64, i32)> = timeline_duration
        .into_iter()
        .zip(timeline_plays)
        .map(|(duration, plays)| (duration, round_half_up_i32(plays)))
        .collect();
    let mut peak_timeline_index = -1i32;
    let mut peak_timeline_duration = 0i64;
    for (index, (duration, _)) in timeline.iter().enumerate() {
        if *duration > peak_timeline_duration {
            peak_timeline_duration = *duration;
            peak_timeline_index = index as i32;
        }
    }

    // Artists: each separated artist of a song is credited in full; groups
    // keyed by exact name in encounter order.
    struct ArtistGroup {
        name: String,
        duration: i64,
        plays: i32,
        song_indices: Vec<i32>,
    }
    let mut artist_groups: Vec<ArtistGroup> = Vec::new();
    let mut artist_position: HashMap<String, usize> = HashMap::new();
    for (song_index, segs) in &segments.entries {
        let Some(song) = song_at(input.songs, *song_index) else {
            continue;
        };
        let duration = segs
            .iter()
            .fold(0i64, |acc, seg| acc.saturating_add(seg.duration()));
        for (artist_name, _) in &song.artist_names {
            let idx = match artist_position.get(artist_name) {
                Some(&idx) => idx,
                None => {
                    artist_position.insert(artist_name.clone(), artist_groups.len());
                    artist_groups.push(ArtistGroup {
                        name: artist_name.clone(),
                        duration: 0,
                        plays: 0,
                        song_indices: Vec::new(),
                    });
                    artist_groups.len() - 1
                }
            };
            let group = &mut artist_groups[idx];
            group.duration = group.duration.saturating_add(duration);
            group.plays += segs.len() as i32;
            if !group.song_indices.contains(song_index) {
                group.song_indices.push(*song_index);
            }
        }
    }
    let mut top_artists: Vec<ArtistEntryOut> = artist_groups
        .into_iter()
        .map(|group| ArtistEntryOut {
            artist: group.name,
            total_duration_ms: group.duration,
            play_count: group.plays,
            unique_songs: group.song_indices.len() as i32,
        })
        .collect();
    sort_ranked(&mut top_artists, |entry| {
        (entry.total_duration_ms, entry.play_count)
    });
    let top_artists = take_ranked(top_artists, input.ranking_limit);

    // Albums: groups keyed by album name (unknown fallback included).
    struct AlbumGroup {
        name: String,
        first_known_song_index: i32,
        duration: i64,
        plays: i32,
        unique_songs: i32,
    }
    let mut album_groups: Vec<AlbumGroup> = Vec::new();
    let mut album_position: HashMap<String, usize> = HashMap::new();
    for (song_index, segs) in &segments.entries {
        let Some(song) = song_at(input.songs, *song_index) else {
            continue;
        };
        let idx = match album_position.get(&song.album_key) {
            Some(&idx) => idx,
            None => {
                album_position.insert(song.album_key.clone(), album_groups.len());
                album_groups.push(AlbumGroup {
                    name: song.album_key.clone(),
                    first_known_song_index: -1,
                    duration: 0,
                    plays: 0,
                    unique_songs: 0,
                });
                album_groups.len() - 1
            }
        };
        let group = &mut album_groups[idx];
        if group.first_known_song_index < 0 && song.present {
            group.first_known_song_index = *song_index;
        }
        group.duration = group.duration.saturating_add(
            segs.iter()
                .fold(0i64, |acc, seg| acc.saturating_add(seg.duration())),
        );
        group.plays += segs.len() as i32;
        group.unique_songs += 1;
    }
    let mut top_albums: Vec<AlbumEntryOut> = album_groups
        .into_iter()
        .map(|group| AlbumEntryOut {
            album: group.name,
            first_known_song_index: group.first_known_song_index,
            total_duration_ms: group.duration,
            play_count: group.plays,
            unique_songs: group.unique_songs,
        })
        .collect();
    sort_ranked(&mut top_albums, |entry| {
        (entry.total_duration_ms, entry.play_count)
    });
    let top_albums = take_ranked(top_albums, input.ranking_limit);

    // Peak weekday: groups in slice-encounter order, first maximum wins.
    let mut weekday_totals: Vec<(i32, i64)> = Vec::new();
    for slice in &slices {
        let dow = day_of_week(slice.epoch_day);
        match weekday_totals.iter_mut().find(|(day, _)| *day == dow) {
            Some((_, total)) => *total = total.saturating_add(slice.duration_ms),
            None => weekday_totals.push((dow, slice.duration_ms)),
        }
    }
    let (mut peak_day_of_week, mut peak_day_duration) = (0i32, 0i64);
    for (dow, total) in &weekday_totals {
        if peak_day_of_week == 0 || *total > peak_day_duration {
            peak_day_of_week = *dow;
            peak_day_duration = *total;
        }
    }

    let distribution = if input.distribution_days.is_empty() {
        None
    } else {
        day_distribution(
            &spans,
            input.table,
            input.bucket_size_minutes,
            input.distribution_days,
        )?
    };

    Some(Aggregated {
        summary: SummaryOut {
            total_duration_ms: total_duration,
            total_play_count: total_plays as i32,
            unique_songs: unique_songs as i32,
            average_daily_duration_ms: average_daily,
            songs: song_entries,
            top_genres,
            timeline,
            top_artists,
            top_albums,
            active_days: active_days as i32,
            longest_streak_days: longest_streak,
            total_sessions: total_sessions as i32,
            average_session_duration_ms: average_session,
            longest_session_duration_ms: longest_session,
            average_sessions_per_day,
            day_distribution: distribution,
            peak_timeline_index,
            peak_day_of_week,
            peak_day_duration_ms: peak_day_duration,
        },
        segments,
        spans,
    })
}

/// Kotlin `Double.roundToInt`: nearest, ties towards positive infinity,
/// clamped to the `Int` range.
fn round_half_up_i32(value: f64) -> i32 {
    if value.is_nan() {
        return 0;
    }
    let rounded = (value + 0.5).floor();
    if rounded >= i32::MAX as f64 {
        i32::MAX
    } else if rounded <= i32::MIN as f64 {
        i32::MIN
    } else {
        rounded as i32
    }
}

pub fn build_summary(input: &SummaryIn) -> Option<SummaryOut> {
    aggregate(input).map(|aggregated| aggregated.summary)
}

// ---------------------------------------------------------------------------
// Recap
// ---------------------------------------------------------------------------

#[derive(Clone, Debug)]
pub struct RecapOut {
    pub summary: SummaryOut,
    pub unique_artists: i32,
    pub unique_albums: i32,
    pub hourly_durations_ms: [i64; 24],
    /// `ListeningPersonality` ordinal: early bird, daytime, evening, night owl.
    pub personality: u8,
    /// Java `DayOfWeek` value, or 0 without listening.
    pub favorite_day_of_week: i32,
    pub biggest_day_epoch_day: Option<i64>,
    pub biggest_day_duration_ms: i64,
    /// Index into the marshaled songs, or -1.
    pub first_song_index: i32,
    pub top_decade: Option<i32>,
    pub top_decade_share: f32,
}

/// `buildRecapFromEvents` aggregation. `unknown_artist` is the grouping key
/// Kotlin uses for missing artists; it is excluded from the unique count.
pub fn build_recap(input: &SummaryIn, unknown_artist: &str) -> Option<RecapOut> {
    let aggregated = aggregate(input)?;
    let segments = &aggregated.segments;
    let spans = &aggregated.spans;

    let mut artist_keys: HashSet<&str> = HashSet::new();
    for (song_index, _) in &segments.entries {
        if let Some(song) = song_at(input.songs, *song_index) {
            for (name, key) in &song.artist_names {
                if name != unknown_artist {
                    artist_keys.insert(key.as_str());
                }
            }
        }
    }
    let mut album_ids: HashSet<i64> = HashSet::new();
    for (song_index, _) in &segments.entries {
        if let Some(song) = song_at(input.songs, *song_index) {
            if song.present && song.album_non_blank {
                album_ids.insert(song.album_id);
            }
        }
    }

    let slices = day_slices(spans, input.table)?;
    // Biggest day: most listening, ties to the earliest date.
    let mut day_totals: Vec<(i64, i64)> = Vec::new();
    for slice in &slices {
        match day_totals
            .iter_mut()
            .find(|(day, _)| *day == slice.epoch_day)
        {
            Some((_, total)) => *total = total.saturating_add(slice.duration_ms),
            None => day_totals.push((slice.epoch_day, slice.duration_ms)),
        }
    }
    let mut biggest_day: Option<(i64, i64)> = None;
    for (day, total) in &day_totals {
        let better = match biggest_day {
            None => true,
            Some((best_day, best_total)) => {
                *total > best_total || (*total == best_total && *day < best_day)
            }
        };
        if better {
            biggest_day = Some((*day, *total));
        }
    }
    // Favorite weekday: encounter order, first maximum wins.
    let mut weekday_totals: Vec<(i32, i64)> = Vec::new();
    for slice in &slices {
        let dow = day_of_week(slice.epoch_day);
        match weekday_totals.iter_mut().find(|(day, _)| *day == dow) {
            Some((_, total)) => *total = total.saturating_add(slice.duration_ms),
            None => weekday_totals.push((dow, slice.duration_ms)),
        }
    }
    let mut favorite_day_of_week = 0i32;
    let mut favorite_total = 0i64;
    for (dow, total) in &weekday_totals {
        if favorite_day_of_week == 0 || *total > favorite_total {
            favorite_day_of_week = *dow;
            favorite_total = *total;
        }
    }

    let span_pairs: Vec<(i64, i64)> = spans.iter().map(|s| (s.start, s.end)).collect();
    let hourly = hourly_durations(&span_pairs, input.table)?;

    // Earliest play whose song is still in the library; ties keep the
    // first-encountered song.
    let mut first_song_index = -1i32;
    let mut first_start = i64::MAX;
    for (song_index, segs) in &segments.entries {
        let Some(song) = song_at(input.songs, *song_index) else {
            continue;
        };
        if !song.present {
            continue;
        }
        if let Some(first) = segs.first() {
            if first.start < first_start {
                first_start = first.start;
                first_song_index = *song_index;
            }
        }
    }

    // Release-decade share from per-song listened time.
    let mut by_release_year: Vec<(i32, i64)> = Vec::new();
    let mut total_song_ms = 0i64;
    for (song_index, segs) in &segments.entries {
        let duration = segs
            .iter()
            .fold(0i64, |acc, seg| acc.saturating_add(seg.duration()));
        total_song_ms = total_song_ms.saturating_add(duration);
        let year = song_at(input.songs, *song_index)
            .map(|s| s.year)
            .unwrap_or(0);
        match by_release_year.iter_mut().find(|(y, _)| *y == year) {
            Some((_, total)) => *total = total.saturating_add(duration),
            None => by_release_year.push((year, duration)),
        }
    }
    let decade = dominant_decade(&by_release_year, total_song_ms);

    Some(RecapOut {
        summary: aggregated.summary,
        unique_artists: artist_keys.len() as i32,
        unique_albums: album_ids.len() as i32,
        hourly_durations_ms: hourly,
        personality: classify_personality(&hourly),
        favorite_day_of_week,
        biggest_day_epoch_day: biggest_day.map(|(day, _)| day),
        biggest_day_duration_ms: biggest_day.map(|(_, total)| total).unwrap_or(0),
        first_song_index,
        top_decade: decade.map(|(decade, _)| decade),
        top_decade_share: decade.map(|(_, share)| share).unwrap_or(0.0),
    })
}

/// `recapYearTotals`: listened time per local calendar year, oldest first,
/// overlapping events counted once, New-Year spans split between years.
pub fn recap_year_totals(events: &[EventIn], table: &OffsetTable) -> Option<Vec<(i32, i64)>> {
    let spans = merge_spans(
        events
            .iter()
            .map(|event| Span {
                start: event.start_millis(),
                end: event.end_millis(),
            })
            .filter(|span| span.duration() > 0)
            .collect(),
    );
    let mut totals: Vec<(i64, i64)> = Vec::new();
    let mut steps = 0usize;
    for span in &spans {
        let mut cursor = span.start;
        while cursor < span.end {
            steps += 1;
            if steps > MAX_SLICES {
                return None;
            }
            let year = year_of_epoch_day(table.epoch_day_at(cursor));
            let next_year_start = table.day_start_ms(epoch_day_of_year_start(year + 1));
            let slice_end = span.end.min(next_year_start);
            if slice_end <= cursor {
                return None;
            }
            match totals.iter_mut().find(|(y, _)| *y == year) {
                Some((_, total)) => {
                    *total = total.saturating_add(slice_end - cursor);
                }
                None => totals.push((year, slice_end - cursor)),
            }
            cursor = slice_end;
        }
    }
    totals.sort_by_key(|(year, _)| *year);
    let mut out = Vec::with_capacity(totals.len());
    for (year, listened) in totals {
        out.push((i32::try_from(year).ok()?, listened));
    }
    Some(out)
}

// ---------------------------------------------------------------------------
// Sanitizing and recap math
// ---------------------------------------------------------------------------

/// `sanitizeEvent` numeric part: `(safe_end, final_duration, final_start)`.
/// Saturating where Kotlin `Long` arithmetic would wrap (see module docs).
pub fn sanitize_event(event: &EventIn) -> (i64, i64, i64) {
    let safe_duration = event.duration_ms.max(0);
    let safe_end = event.end_or_timestamp.max(0);
    let safe_start = match event.start_timestamp {
        Some(start) => start.clamp(0, safe_end),
        None if safe_duration > 0 => safe_end.saturating_sub(safe_duration).max(0),
        None => safe_end,
    };
    let normalized_duration = safe_end.saturating_sub(safe_start).max(0);
    let final_duration = if event.start_timestamp.is_none()
        && safe_duration > 0
        && safe_duration < normalized_duration
    {
        safe_duration
    } else {
        normalized_duration
    };
    let final_start = safe_end.saturating_sub(final_duration).max(0);
    (safe_end, final_duration, final_start)
}

/// `classifyPersonality`: window with the highest hourly average; ties go to
/// the earlier window. Returns the `ListeningPersonality` ordinal.
pub fn classify_personality(hourly: &[i64; 24]) -> u8 {
    let windows: [(u8, &[usize]); 4] = [
        (0, &[5, 6, 7, 8, 9, 10]),
        (1, &[11, 12, 13, 14, 15, 16]),
        (2, &[17, 18, 19, 20, 21]),
        (3, &[22, 23, 0, 1, 2, 3, 4]),
    ];
    let average = |hours: &[usize]| -> f64 {
        hours
            .iter()
            .fold(0i64, |acc, hour| acc.saturating_add(hourly[*hour])) as f64
            / hours.len() as f64
    };
    let mut best = windows[0].0;
    let mut best_average = average(windows[0].1);
    for (personality, hours) in &windows[1..] {
        let window_average = average(hours);
        if window_average > best_average {
            best = *personality;
            best_average = window_average;
        }
    }
    best
}

const MIN_TAGGED_SHARE: f32 = 0.3;
const MIN_DECADE_SHARE_OF_TAGGED: f32 = 0.25;

/// `dominantDecade`: `(decade start year, share of all listening)`.
/// Threshold comparisons are Kotlin `Long < Long * Float`, i.e. both sides
/// convert to `f32`.
pub fn dominant_decade(
    listened_ms_by_release_year: &[(i32, i64)],
    total_ms: i64,
) -> Option<(i32, f32)> {
    if total_ms <= 0 {
        return None;
    }
    let mut by_decade: Vec<(i32, i64)> = Vec::new();
    for (year, duration) in listened_ms_by_release_year {
        if !(1900..=2100).contains(year) {
            continue;
        }
        let decade = (year / 10) * 10;
        match by_decade.iter_mut().find(|(d, _)| *d == decade) {
            Some((_, total)) => *total = total.saturating_add(*duration),
            None => by_decade.push((decade, *duration)),
        }
    }
    let tagged_ms = by_decade
        .iter()
        .fold(0i64, |acc, (_, duration)| acc.saturating_add(*duration));
    if tagged_ms <= 0 || (tagged_ms as f32) < (total_ms as f32) * MIN_TAGGED_SHARE {
        return None;
    }
    // Most listening first; ties go to the more recent decade.
    let mut best: Option<(i32, i64)> = None;
    for (decade, duration) in &by_decade {
        let better = match best {
            None => true,
            Some((best_decade, best_duration)) => {
                *duration > best_duration || (*duration == best_duration && *decade > best_decade)
            }
        };
        if better {
            best = Some((*decade, *duration));
        }
    }
    let (decade, decade_ms) = best?;
    if (decade_ms as f32) < (tagged_ms as f32) * MIN_DECADE_SHARE_OF_TAGGED {
        return None;
    }
    let share = ((decade_ms as f64 / total_ms as f64) as f32).clamp(0.0, 1.0);
    Some((decade, share))
}

/// `peakIndex`: first largest value, or `None` when nothing is above zero.
pub fn peak_index(values: &[i64]) -> Option<i32> {
    let peak = values.iter().copied().max().filter(|peak| *peak > 0)?;
    values
        .iter()
        .position(|value| *value == peak)
        .map(|index| index as i32)
}

#[cfg(test)]
mod tests {
    use super::*;

    const MIN: i64 = 60_000;
    const HOUR: i64 = 3_600_000;

    fn fixed(offset_seconds: i32) -> OffsetTable {
        OffsetTable {
            initial_offset_seconds: offset_seconds,
            transitions: Vec::new(),
        }
    }

    /// Epoch ms of a UTC date-time given as days since epoch + time of day.
    fn utc_ms(year: i64, month: u32, day: u32, hour: i64, minute: i64) -> i64 {
        // Days-from-civil for an arbitrary month.
        let y = if month <= 2 { year - 1 } else { year };
        let era = y.div_euclid(400);
        let yoe = y.rem_euclid(400);
        let mp = if month > 2 { month - 3 } else { month + 9 } as i64;
        let doy = (153 * mp + 2) / 5 + i64::from(day) - 1;
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        let epoch_day = era * 146_097 + doe - 719_468;
        epoch_day * DAY_MS + hour * HOUR + minute * MIN
    }

    fn song(present: bool, title: Option<&str>) -> SongIn {
        SongIn {
            present,
            summary_title: title.map(str::to_string),
            summary_artist: "Artist".to_string(),
            recap_title: title.unwrap_or_default().to_string(),
            recap_artist: "Artist".to_string(),
            album_key: "Album".to_string(),
            album_id: 1,
            album_non_blank: true,
            year: 0,
            artist_names: vec![("Artist".to_string(), "artist".to_string())],
            genres: vec![("Unknown Genre".to_string(), "unknown_genre".to_string())],
        }
    }

    fn event(song_index: i32, start: i64, duration: i64) -> EventIn {
        EventIn {
            song_index,
            duration_ms: duration,
            end_or_timestamp: start + duration,
            start_timestamp: Some(start),
        }
    }

    fn summary_in<'a>(
        songs: &'a [SongIn],
        events: &'a [EventIn],
        table: &'a OffsetTable,
        buckets: &'a [TimelineBucketIn],
    ) -> SummaryIn<'a> {
        SummaryIn {
            start_bound: Some(0),
            end_bound: i64::MAX / 2,
            ranking_limit: 5,
            max_song_stats: 100,
            session_gap_ms: 30 * MIN,
            buckets,
            distribution_days: &[],
            bucket_size_minutes: 5,
            table,
            songs,
            events,
        }
    }

    #[test]
    fn civil_math_round_trips() {
        assert_eq!(year_of_epoch_day(0), 1970);
        assert_eq!(day_of_week(0), 4); // Thursday
        assert_eq!(epoch_day_of_year_start(1970), 0);
        for year in [1900, 1970, 2000, 2024, 2025, 2100, 9999] {
            let start = epoch_day_of_year_start(year);
            assert_eq!(year_of_epoch_day(start), year);
            assert_eq!(year_of_epoch_day(start - 1), year - 1);
            let leap = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0;
            assert_eq!(
                epoch_day_of_year_start(year + 1) - start,
                if leap { 366 } else { 365 }
            );
        }
        // 2024-02-29 exists, 2025-02-29 does not.
        assert_eq!(utc_ms(2024, 2, 29, 0, 0) + DAY_MS, utc_ms(2024, 3, 1, 0, 0));
        assert_eq!(utc_ms(2025, 2, 28, 0, 0) + DAY_MS, utc_ms(2025, 3, 1, 0, 0));
    }

    #[test]
    fn hourly_splits_across_hours_tehran_offset() {
        // Asia/Tehran is UTC+03:30 year-round since 2022.
        let table = fixed(3 * 3600 + 1800);
        let start = utc_ms(2025, 6, 1, 19, 10); // 22:40 Tehran
        let hourly = hourly_durations(&[(start, start + 90 * MIN)], &table).unwrap();
        assert_eq!(hourly[22], 20 * MIN);
        assert_eq!(hourly[23], 60 * MIN);
        assert_eq!(hourly[0], 10 * MIN);
        assert_eq!(hourly.iter().sum::<i64>(), 90 * MIN);
    }

    #[test]
    fn hourly_dst_fall_back_new_york() {
        // 2025-11-02 02:00 EDT (-4) falls back to 01:00 EST (-5):
        // transition at 06:00 UTC.
        let transition = utc_ms(2025, 11, 2, 6, 0);
        let table = OffsetTable {
            initial_offset_seconds: -4 * 3600,
            transitions: vec![(transition, -5 * 3600)],
        };
        let start = utc_ms(2025, 11, 2, 4, 30); // 00:30 EDT
        let end = utc_ms(2025, 11, 2, 7, 30); // 02:30 EST
        let hourly = hourly_durations(&[(start, end)], &table).unwrap();
        assert_eq!(hourly[0], 30 * MIN);
        assert_eq!(hourly[1], 120 * MIN);
        assert_eq!(hourly[2], 30 * MIN);
    }

    #[test]
    fn hourly_dst_spring_forward_new_york() {
        // 2025-03-09 02:00 EST (-5) jumps to 03:00 EDT (-4): 07:00 UTC.
        let transition = utc_ms(2025, 3, 9, 7, 0);
        let table = OffsetTable {
            initial_offset_seconds: -5 * 3600,
            transitions: vec![(transition, -4 * 3600)],
        };
        let start = utc_ms(2025, 3, 9, 6, 30); // 01:30 EST
        let end = utc_ms(2025, 3, 9, 8, 30); // 04:30 EDT
        let hourly = hourly_durations(&[(start, end)], &table).unwrap();
        assert_eq!(hourly[1], 30 * MIN);
        assert_eq!(hourly[2], 0);
        assert_eq!(hourly[3], 60 * MIN);
        assert_eq!(hourly[4], 30 * MIN);
    }

    #[test]
    fn hourly_lord_howe_half_hour_shifts() {
        // Fall back 2025-04-06 02:00 +11:00 -> 01:30 +10:30 (15:00 UTC Apr 5).
        let table = OffsetTable {
            initial_offset_seconds: 11 * 3600,
            transitions: vec![(utc_ms(2025, 4, 5, 15, 0), 10 * 3600 + 1800)],
        };
        let start = utc_ms(2025, 4, 5, 14, 20); // 01:20 +11
        let end = utc_ms(2025, 4, 5, 15, 50); // 02:20 +10:30
        let hourly = hourly_durations(&[(start, end)], &table).unwrap();
        assert_eq!(hourly[1], 70 * MIN);
        assert_eq!(hourly[2], 20 * MIN);

        // Spring forward 2025-10-05 02:00 +10:30 -> 02:30 +11:00 (15:30 UTC Oct 4).
        let table = OffsetTable {
            initial_offset_seconds: 10 * 3600 + 1800,
            transitions: vec![(utc_ms(2025, 10, 4, 15, 30), 11 * 3600)],
        };
        let start = utc_ms(2025, 10, 4, 15, 10); // 01:40 +10:30
        let end = utc_ms(2025, 10, 4, 16, 10); // 03:10 +11
        let hourly = hourly_durations(&[(start, end)], &table).unwrap();
        assert_eq!(hourly[1], 20 * MIN);
        assert_eq!(hourly[2], 30 * MIN);
        assert_eq!(hourly[3], 10 * MIN);
    }

    #[test]
    fn day_slices_split_at_local_midnight_tehran() {
        let table = fixed(3 * 3600 + 1800);
        // 23:50 Tehran Dec 31 2025 = 20:20 UTC; 20 minutes crosses the year.
        let start = utc_ms(2025, 12, 31, 20, 20);
        let slices = day_slices(
            &[Span {
                start,
                end: start + 20 * MIN,
            }],
            &table,
        )
        .unwrap();
        assert_eq!(slices.len(), 2);
        assert_eq!(slices[0].duration_ms, 10 * MIN);
        assert_eq!(slices[1].duration_ms, 10 * MIN);
        assert_eq!(year_of_epoch_day(slices[0].epoch_day), 2025);
        assert_eq!(year_of_epoch_day(slices[1].epoch_day), 2026);
        assert_eq!(slices[1].epoch_day, slices[0].epoch_day + 1);
    }

    #[test]
    fn day_start_in_gap_and_overlap() {
        // America/Santiago 2022-09-11: midnight jumps to 01:00 (-4 -> -3),
        // transition 04:00 UTC. Day start is the transition instant.
        let transition = utc_ms(2022, 9, 11, 4, 0);
        let table = OffsetTable {
            initial_offset_seconds: -4 * 3600,
            transitions: vec![(transition, -3 * 3600)],
        };
        let epoch_day = utc_ms(2022, 9, 11, 0, 0) / DAY_MS;
        assert_eq!(table.day_start_ms(epoch_day), transition);
        // Fall-back overlap: New York 2025-11-02 local 01:30 happens twice;
        // the earlier (EDT) instant wins.
        let table = OffsetTable {
            initial_offset_seconds: -4 * 3600,
            transitions: vec![(utc_ms(2025, 11, 2, 6, 0), -5 * 3600)],
        };
        let local = utc_ms(2025, 11, 2, 1, 30);
        assert_eq!(table.epoch_ms_of_local(local), utc_ms(2025, 11, 2, 5, 30));
    }

    #[test]
    fn summary_overlapping_plays_and_ties() {
        let table = fixed(0);
        let songs = vec![
            song(true, Some("A")),
            song(true, Some("B")),
            song(true, Some("C")),
        ];
        let base = utc_ms(2026, 4, 10, 9, 0);
        let events = vec![
            event(0, base, 60 * MIN),
            event(1, base + 30 * MIN, 60 * MIN), // overlaps song 0
            event(2, base + 180 * MIN, 60 * MIN),
        ];
        let buckets: Vec<TimelineBucketIn> = Vec::new();
        let out = build_summary(&summary_in(&songs, &events, &table, &buckets)).unwrap();
        // Overall time merges the overlap once; per-song time does not.
        assert_eq!(out.total_duration_ms, 150 * MIN);
        assert_eq!(out.total_play_count, 3);
        assert_eq!(out.unique_songs, 3);
        // Exact ties keep encounter order.
        let order: Vec<i32> = out.songs.iter().map(|entry| entry.song_index).collect();
        assert_eq!(order, vec![0, 1, 2]);
        // One session for the overlapping pair (gap 0), one for the third.
        assert_eq!(out.total_sessions, 2);
        assert_eq!(out.longest_session_duration_ms, 90 * MIN);
        assert_eq!(out.active_days, 1);
        assert_eq!(out.longest_streak_days, 1);
        // 2026-04-10 is a Friday.
        assert_eq!(out.peak_day_of_week, 5);
        assert_eq!(out.peak_day_duration_ms, 150 * MIN);
    }

    #[test]
    fn summary_unknown_song_and_genre_buckets() {
        let table = fixed(0);
        let mut known = song(true, Some("Known"));
        known.genres = vec![
            ("House".to_string(), "house".to_string()),
            ("Electronic".to_string(), "electronic".to_string()),
        ];
        let mut house = song(true, Some("House song"));
        house.genres = vec![("house".to_string(), "house".to_string())];
        let mut unknown = song(false, None);
        unknown.album_key = "Unknown Album".to_string();
        unknown.artist_names = vec![("Unknown Artist".to_string(), "unknown artist".to_string())];
        let songs = vec![known, house, unknown];
        let base = utc_ms(2026, 4, 10, 15, 0);
        let events = vec![
            event(0, base, 60_000),
            event(1, base + 120_000, 30_000),
            event(2, base + 240_000, 10_000),
        ];
        let out = build_summary(&summary_in(&songs, &events, &table, &[])).unwrap();
        // Deleted song counts in totals but not in the song list.
        assert_eq!(out.unique_songs, 3);
        assert_eq!(out.songs.len(), 2);
        let genres: Vec<(&str, i64, i32)> = out
            .top_genres
            .iter()
            .map(|g| (g.genre.as_str(), g.total_duration_ms, g.play_count))
            .collect();
        assert_eq!(
            genres,
            vec![
                ("House", 90_000, 2),
                ("Electronic", 60_000, 1),
                ("Unknown Genre", 10_000, 1)
            ]
        );
        // Unknown album group has no known song for artwork.
        let unknown_album = out
            .top_albums
            .iter()
            .find(|album| album.album == "Unknown Album")
            .unwrap();
        assert_eq!(unknown_album.first_known_song_index, -1);
    }

    #[test]
    fn summary_multi_artist_credit_and_genre_uniqueness() {
        let table = fixed(0);
        let mut duet = song(true, Some("Duet"));
        duet.artist_names = vec![
            ("Artist A".to_string(), "artist a".to_string()),
            ("Artist B".to_string(), "artist b".to_string()),
        ];
        duet.genres = vec![("Pop".to_string(), "pop".to_string())];
        let songs = vec![duet];
        let events = vec![event(0, utc_ms(2026, 4, 10, 14, 0), 60_000)];
        let out = build_summary(&summary_in(&songs, &events, &table, &[])).unwrap();
        let artists: Vec<&str> = out.top_artists.iter().map(|a| a.artist.as_str()).collect();
        assert_eq!(artists, vec!["Artist A", "Artist B"]);
        assert!(out
            .top_artists
            .iter()
            .all(|a| a.total_duration_ms == 60_000 && a.play_count == 1 && a.unique_songs == 1));
        assert_eq!(out.top_genres[0].unique_artists, 2);
    }

    #[test]
    fn summary_clip_boundary_and_timeline_fraction() {
        let table = fixed(0);
        let songs = vec![song(true, Some("A"))];
        let base = utc_ms(2026, 4, 10, 0, 0);
        // Event ending exactly at the lower bound contributes nothing.
        let events = vec![event(0, base - 10_000, 10_000)];
        let mut input = summary_in(&songs, &events, &table, &[]);
        input.start_bound = Some(base);
        input.end_bound = base + DAY_MS;
        let out = build_summary(&input).unwrap();
        assert_eq!(out.total_duration_ms, 0);
        assert_eq!(out.total_play_count, 0);

        // A span split evenly between two buckets rounds each half up.
        let events = vec![event(0, base, 2 * HOUR)];
        let buckets = vec![
            TimelineBucketIn {
                start_ms: base,
                end_ms: base + HOUR,
                inclusive_end: false,
            },
            TimelineBucketIn {
                start_ms: base + HOUR,
                end_ms: base + 2 * HOUR,
                inclusive_end: false,
            },
        ];
        let mut input = summary_in(&songs, &events, &table, &buckets);
        input.start_bound = Some(base);
        input.end_bound = base + DAY_MS;
        let out = build_summary(&input).unwrap();
        assert_eq!(out.timeline, vec![(HOUR, 1), (HOUR, 1)]);
        assert_eq!(out.peak_timeline_index, 0);
    }

    #[test]
    fn distribution_fall_back_day_drops_tail_like_kotlin() {
        // New York 2025-11-02 is a 25-hour day. Buckets are elapsed 5-minute
        // slots from day start; past slot 287 the Kotlin cursor rule ends
        // the span, so listening in the final hour is not distributed.
        let transition = utc_ms(2025, 11, 2, 6, 0);
        let table = OffsetTable {
            initial_offset_seconds: -4 * 3600,
            transitions: vec![(transition, -5 * 3600)],
        };
        let day_start = utc_ms(2025, 11, 2, 4, 0); // 00:00 EDT
        let epoch_day = utc_ms(2025, 11, 2, 0, 0) / DAY_MS;
        let spans = vec![Span {
            start: day_start + 24 * HOUR,
            end: day_start + 25 * HOUR,
        }];
        // The slice up to the end of bucket 287 (23:55-24:00 elapsed) is
        // unreachable from 24:00 elapsed: contribution is zero and the
        // cursor jumps to the span end, so nothing is distributed and the
        // distribution is null, exactly as in Kotlin.
        let distribution = day_distribution(&spans, &table, 5, &[epoch_day]).unwrap();
        assert_eq!(distribution, None);
    }

    #[test]
    fn recap_new_year_span_and_extras() {
        let table = fixed(-5 * 3600); // EST, no transitions in range
        let mut nineties = song(true, Some("Old"));
        nineties.year = 1996;
        nineties.album_id = 10;
        let mut recent = song(true, Some("New"));
        recent.year = 2021;
        recent.album_id = 11;
        let songs = vec![nineties, recent];
        // 2025-12-31 23:50 EST for 20 minutes, plus daytime plays in 2025.
        let new_year_start = utc_ms(2026, 1, 1, 4, 50);
        let events = vec![
            event(0, utc_ms(2025, 4, 2, 3, 0), 120 * MIN), // 22:00 EST Apr 1
            event(1, utc_ms(2025, 4, 2, 20, 0), 30 * MIN), // 15:00 EST
            event(1, new_year_start, 20 * MIN),
        ];
        let buckets: Vec<TimelineBucketIn> = (0..12)
            .map(|month| TimelineBucketIn {
                start_ms: utc_ms(2025, month + 1, 1, 5, 0),
                end_ms: if month == 11 {
                    utc_ms(2026, 1, 1, 5, 0)
                } else {
                    utc_ms(2025, month + 2, 1, 5, 0)
                },
                inclusive_end: false,
            })
            .collect();
        let mut input = summary_in(&songs, &events, &table, &buckets);
        input.start_bound = Some(utc_ms(2025, 1, 1, 5, 0));
        input.end_bound = utc_ms(2026, 1, 1, 5, 0) - 1;
        let recap = build_recap(&input, "Unknown Artist").unwrap();
        // New-year play clipped to the last millisecond of 2025: 10 min - 1 ms.
        assert_eq!(
            recap.summary.total_duration_ms,
            120 * MIN + 30 * MIN + 10 * MIN - 1
        );
        assert_eq!(
            recap.hourly_durations_ms.iter().sum::<i64>(),
            recap.summary.total_duration_ms
        );
        assert_eq!(recap.personality, 3); // night owl
        assert_eq!(recap.top_decade, Some(1990));
        assert!((recap.top_decade_share - 0.75).abs() < 0.01);
        assert_eq!(recap.first_song_index, 0);
        assert_eq!(recap.unique_artists, 1);
        assert_eq!(recap.unique_albums, 2);
        // Biggest day is 2025-04-01 (120 min at 23:00 EST).
        assert_eq!(
            recap.biggest_day_epoch_day,
            Some(utc_ms(2025, 4, 1, 0, 0) / DAY_MS)
        );
        assert_eq!(recap.biggest_day_duration_ms, 120 * MIN);
    }

    #[test]
    fn recap_year_totals_split_and_merge() {
        let table = fixed(-5 * 3600);
        let events = vec![
            event(0, utc_ms(2024, 6, 1, 15, 0), 30 * MIN),
            event(0, utc_ms(2025, 6, 1, 15, 0), 30 * MIN),
            event(1, utc_ms(2025, 6, 1, 15, 20), 30 * MIN), // overlap counts once
            event(2, utc_ms(2026, 1, 1, 4, 45), 30 * MIN),  // 23:45 EST Dec 31
        ];
        let totals = recap_year_totals(&events, &table).unwrap();
        assert_eq!(
            totals,
            vec![
                (2024, 30 * MIN),
                (2025, 50 * MIN + 15 * MIN),
                (2026, 15 * MIN)
            ]
        );
    }

    #[test]
    fn recap_year_totals_leap_year_tehran() {
        let table = fixed(3 * 3600 + 1800);
        // All of leap year 2024 in Tehran, one span: 366 days.
        let start = utc_ms(2023, 12, 31, 20, 30); // 2024-01-01 00:00 Tehran
        let events = vec![event(0, start, 366 * DAY_MS)];
        let totals = recap_year_totals(&events, &table).unwrap();
        assert_eq!(totals, vec![(2024, 366 * DAY_MS)]);
    }

    #[test]
    fn sanitize_coercions() {
        // Explicit start after end clamps into [0, end].
        let (end, duration, start) = sanitize_event(&EventIn {
            song_index: 0,
            duration_ms: 5000,
            end_or_timestamp: 10_000,
            start_timestamp: Some(20_000),
        });
        assert_eq!((end, duration, start), (10_000, 0, 10_000));
        // No start: a shorter stored duration wins over the inferred span
        // when the end was coerced up from a negative timestamp... here the
        // inferred span equals the duration, so it is kept either way.
        let (end, duration, start) = sanitize_event(&EventIn {
            song_index: 0,
            duration_ms: 4000,
            end_or_timestamp: 10_000,
            start_timestamp: None,
        });
        assert_eq!((end, duration, start), (10_000, 4000, 6000));
        // Duration longer than the time since epoch: start clamps to 0 and
        // the normalized duration is the whole span.
        let (end, duration, start) = sanitize_event(&EventIn {
            song_index: 0,
            duration_ms: 40_000,
            end_or_timestamp: 10_000,
            start_timestamp: None,
        });
        assert_eq!((end, duration, start), (10_000, 10_000, 0));
        // Negative everything.
        let (end, duration, start) = sanitize_event(&EventIn {
            song_index: 0,
            duration_ms: -5,
            end_or_timestamp: -100,
            start_timestamp: Some(-50),
        });
        assert_eq!((end, duration, start), (0, 0, 0));
        // Saturating: huge duration without a start cannot wrap negative.
        let (end, duration, start) = sanitize_event(&EventIn {
            song_index: 0,
            duration_ms: i64::MAX,
            end_or_timestamp: 10_000,
            start_timestamp: None,
        });
        assert_eq!((end, duration, start), (10_000, 10_000, 0));
    }

    #[test]
    fn personality_windows_and_ties() {
        let mut hourly = [0i64; 24];
        hourly[23] = 50 * MIN;
        hourly[1] = 50 * MIN;
        hourly[2] = 50 * MIN;
        hourly[14] = 60 * MIN;
        assert_eq!(classify_personality(&hourly), 3);
        // Exact tie between early bird and daytime goes to the earlier window.
        let mut tie = [0i64; 24];
        tie[8] = 30 * MIN;
        tie[13] = 30 * MIN;
        assert_eq!(classify_personality(&tie), 0);
        assert_eq!(classify_personality(&[0; 24]), 0);
    }

    #[test]
    fn decade_thresholds_and_ties() {
        let hour = HOUR;
        let decade = dominant_decade(
            &[
                (1994, 3 * hour),
                (1998, 2 * hour),
                (2012, hour),
                (0, 4 * hour),
            ],
            10 * hour,
        )
        .unwrap();
        assert_eq!(decade.0, 1990);
        assert!((decade.1 - 0.5).abs() < 0.001);
        // Too little tagged listening.
        assert_eq!(
            dominant_decade(&[(1994, 2 * hour), (0, 8 * hour)], 10 * hour),
            None
        );
        // Implausible years are untagged.
        assert_eq!(
            dominant_decade(&[(3021, 9 * hour), (1994, hour)], 10 * hour),
            None
        );
        // Even spread: no decade stands out.
        let spread: Vec<(i32, i64)> = (1950..=2020).step_by(10).map(|y| (y, hour)).collect();
        assert_eq!(dominant_decade(&spread, 8 * hour), None);
        // Tie between decades goes to the more recent one.
        let tied = dominant_decade(&[(1990, 4 * hour), (2010, 4 * hour)], 8 * hour).unwrap();
        assert_eq!(tied.0, 2010);
    }

    #[test]
    fn peak_index_first_max() {
        assert_eq!(peak_index(&[0, 5, 9, 9, 1]), Some(2));
        assert_eq!(peak_index(&[0, 0, 0]), None);
        assert_eq!(peak_index(&[]), None);
    }

    #[test]
    fn prepare_all_time_bounds() {
        let base = utc_ms(2026, 4, 10, 9, 0);
        let events = vec![event(0, base, HOUR), event(1, base + 2 * HOUR, HOUR)];
        let (has, min, max, effective) = prepare_all_time(Some(base), base + DAY_MS, &events);
        assert!(has);
        assert_eq!(min, base);
        assert_eq!(max, base + 3 * HOUR);
        assert_eq!(effective, Some(base));
        let (has, _, _, effective) = prepare_all_time(None, base, &[]);
        assert!(!has);
        assert_eq!(effective, None);
    }
}
