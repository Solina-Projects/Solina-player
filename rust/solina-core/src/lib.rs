//! Bounded Rust engines for Solina Player.
//!
//! Every engine is a pure function over bounded inputs. The JNI layer is a
//! thin binary protocol: Kotlin sends one op code plus a length-prefixed
//! payload and gets a length-prefixed payload back, or `null` on any error,
//! in which case callers surface an empty/error result (the Rust engines are
//! the sole implementation; there are no Kotlin fallback duplicates).
//! No panic crosses JNI.

pub mod audio;
pub mod backup;
pub mod backup2;
pub mod cloud;
pub mod intent;
pub mod json;
pub mod metadata;
pub mod metadata_write;
pub mod mix;
pub mod mix_tables;
pub mod mix_unicode;
pub mod queue;
pub mod scan;
pub mod sort_search;
pub mod stats;
pub mod text;
pub mod text2;

use std::panic::{catch_unwind, AssertUnwindSafe};

/// Maximum payload accepted over JNI (metadata/backup inputs included).
const MAX_PAYLOAD: usize = 64 * 1024 * 1024;

// ---------------------------------------------------------------------------
// Binary protocol helpers (little-endian, u32 length-prefixed strings/bytes)
// ---------------------------------------------------------------------------

pub(crate) struct Reader<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    pub(crate) fn new(buf: &'a [u8]) -> Self {
        Self { buf, pos: 0 }
    }
    pub(crate) fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.pos.checked_add(n)?;
        let slice = self.buf.get(self.pos..end)?;
        self.pos = end;
        Some(slice)
    }
    pub(crate) fn u8(&mut self) -> Option<u8> {
        Some(self.take(1)?[0])
    }
    pub(crate) fn bool(&mut self) -> Option<bool> {
        Some(self.u8()? != 0)
    }
    pub(crate) fn i32(&mut self) -> Option<i32> {
        Some(i32::from_le_bytes(self.take(4)?.try_into().ok()?))
    }
    pub(crate) fn i64(&mut self) -> Option<i64> {
        Some(i64::from_le_bytes(self.take(8)?.try_into().ok()?))
    }
    pub(crate) fn u32(&mut self) -> Option<u32> {
        Some(u32::from_le_bytes(self.take(4)?.try_into().ok()?))
    }
    pub(crate) fn f64(&mut self) -> Option<f64> {
        Some(f64::from_bits(self.i64()? as u64))
    }
    pub(crate) fn bytes(&mut self) -> Option<&'a [u8]> {
        let len = self.u32()? as usize;
        if len > MAX_PAYLOAD {
            return None;
        }
        self.take(len)
    }
    pub(crate) fn string(&mut self) -> Option<String> {
        String::from_utf8(self.bytes()?.to_vec()).ok()
    }
    pub(crate) fn opt_string(&mut self) -> Option<Option<String>> {
        if self.bool()? {
            Some(Some(self.string()?))
        } else {
            Some(None)
        }
    }
    pub(crate) fn count(&mut self, cap: u32) -> Option<usize> {
        let n = self.u32()?;
        if n > cap {
            return None;
        }
        Some(n as usize)
    }
}

#[derive(Default)]
pub(crate) struct Writer {
    pub(crate) buf: Vec<u8>,
}

impl Writer {
    pub(crate) fn u8(&mut self, v: u8) {
        self.buf.push(v);
    }
    pub(crate) fn bool(&mut self, v: bool) {
        self.u8(u8::from(v));
    }
    pub(crate) fn i32(&mut self, v: i32) {
        self.buf.extend_from_slice(&v.to_le_bytes());
    }
    pub(crate) fn i64(&mut self, v: i64) {
        self.buf.extend_from_slice(&v.to_le_bytes());
    }
    pub(crate) fn u32(&mut self, v: u32) {
        self.buf.extend_from_slice(&v.to_le_bytes());
    }
    pub(crate) fn f64(&mut self, v: f64) {
        self.i64(v.to_bits() as i64);
    }
    pub(crate) fn bytes(&mut self, v: &[u8]) {
        self.u32(v.len() as u32);
        self.buf.extend_from_slice(v);
    }
    pub(crate) fn string(&mut self, v: &str) {
        self.bytes(v.as_bytes());
    }
    pub(crate) fn opt_string(&mut self, v: &Option<String>) {
        match v {
            Some(s) => {
                self.bool(true);
                self.string(s);
            }
            None => self.bool(false),
        }
    }
}

fn write_words(w: &mut Writer, words: &Option<Vec<text::SyncedWord>>) {
    match words {
        None => w.i32(-1),
        Some(list) => {
            w.i32(list.len() as i32);
            for word in list {
                w.i32(word.time_ms);
                w.string(&word.word);
                w.bool(word.starts_new_word);
                w.i32(word.end_time_ms.unwrap_or(-1));
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Mix engine protocol helpers (ops 24-30). One batched call per operation;
// the library is capped at mix::MAX_LIBRARY_SONGS songs by the Kotlin
// wrapper, and every count here is bounded so a malformed payload fails
// closed (null) instead of allocating without limit.
// ---------------------------------------------------------------------------

use std::collections::{HashMap, HashSet};

fn read_strings(r: &mut Reader, cap: u32) -> Option<Vec<String>> {
    let n = r.count(cap)?;
    let mut out = Vec::with_capacity(n);
    for _ in 0..n {
        out.push(r.string()?);
    }
    Some(out)
}

fn write_strings(w: &mut Writer, values: &[String]) {
    w.u32(values.len() as u32);
    for value in values {
        w.string(value);
    }
}

fn write_string_set(w: &mut Writer, values: &HashSet<String>) {
    // Sorted for a deterministic payload; callers rebuild a set.
    let mut sorted: Vec<&String> = values.iter().collect();
    sorted.sort_by(|a, b| mix::cmp_utf16(a, b));
    w.u32(sorted.len() as u32);
    for value in sorted {
        w.string(value);
    }
}

fn read_songs(r: &mut Reader) -> Option<Vec<mix::SongIn>> {
    let n = r.count(mix::MAX_LIBRARY_SONGS as u32)?;
    let mut songs = Vec::with_capacity(n);
    for _ in 0..n {
        songs.push(mix::SongIn {
            id: r.string()?,
            title: r.string()?,
            artist: r.string()?,
            display_artist: r.string()?,
            primary_artist: r.string()?,
            first_primary_name: r.opt_string()?,
            artist_names: read_strings(r, 64)?,
            album: r.string()?,
            genre: r.opt_string()?,
            year: r.i32()?,
            duration: r.i64()?,
            date_added: r.i64()?,
            is_favorite: r.bool()?,
            artist_id: r.i64()?,
        });
    }
    Some(songs)
}

fn read_engagements(r: &mut Reader) -> Option<Vec<(String, mix::Engagement)>> {
    let n = r.count(500_000)?;
    let mut out = Vec::with_capacity(n);
    for _ in 0..n {
        out.push((
            r.string()?,
            mix::Engagement {
                play_count: r.i32()?,
                total_ms: r.i64()?,
                last_played: r.i64()?,
            },
        ));
    }
    Some(out)
}

fn engagement_map(engagements: &[(String, mix::Engagement)]) -> HashMap<String, mix::Engagement> {
    engagements
        .iter()
        .map(|(id, stats)| (id.clone(), stats.clone()))
        .collect()
}

fn read_string_map(r: &mut Reader, cap: u32) -> Option<HashMap<String, String>> {
    let n = r.count(cap)?;
    let mut out = HashMap::with_capacity(n);
    for _ in 0..n {
        out.insert(r.string()?, r.string()?);
    }
    Some(out)
}

fn read_concepts(r: &mut Reader) -> Option<mix::ConceptTable> {
    let n = r.count(100_000)?;
    let mut by_stem = HashMap::with_capacity(n);
    for _ in 0..n {
        let stem = r.string()?;
        let read_weights = |r: &mut Reader| -> Option<Vec<(u8, f64)>> {
            let count = r.count(32)?;
            let mut weights = Vec::with_capacity(count);
            for _ in 0..count {
                weights.push((r.u8()?, r.f64()?));
            }
            Some(weights)
        };
        let families = read_weights(r)?;
        let moods = read_weights(r)?;
        by_stem.insert(stem, mix::ConceptWeights { families, moods });
    }
    Some(mix::ConceptTable { by_stem })
}

fn read_context(r: &mut Reader) -> Option<mix::MixContext> {
    let seed_ids = read_strings(r, 200_000)?;
    let playlist_count = r.count(10_000)?;
    let mut playlists = Vec::with_capacity(playlist_count);
    for _ in 0..playlist_count {
        playlists.push(read_strings(r, 200_000)?);
    }
    let recent_mix_ids = read_strings(r, 200_000)?;
    let now_ms = r.i64()?;
    Some(mix::MixContext {
        seed_ids,
        playlists,
        recent_mix_ids,
        now_ms,
    })
}

fn read_weights(r: &mut Reader) -> Option<mix::MixWeights> {
    let weights = mix::MixWeights {
        favorite: r.f64()?,
        familiarity: r.f64()?,
        listening_quality: r.f64()?,
        artist_taste: r.f64()?,
        genre_taste: r.f64()?,
        discovery: r.f64()?,
        playlist_affinity: r.f64()?,
        seed_similarity: r.f64()?,
        recently_played: r.f64()?,
        recently_generated: r.f64()?,
        jitter: r.f64()?,
        artist_repeat: r.f64()?,
        album_repeat: r.f64()?,
        genre_repeat: r.f64()?,
        transition: r.f64()?,
        pool_size: r.i32()?,
        max_tracks: r.i32()?,
        recency_half_life_hours: r.f64()?,
        max_seeds: r.i32()?,
        minimum_seed_similarity: r.f64()?,
        familiarity_saturation_plays: r.f64()?,
        quality_prior_sessions: r.f64()?,
        similarity: mix::ContentSimilarityWeights {
            artist: r.f64()?,
            album: r.f64()?,
            genre: r.f64()?,
            genre_family: r.f64()?,
            year: r.f64()?,
            tempo: r.f64()?,
            vibe: r.f64()?,
            year_scale: r.f64()?,
            bpm_scale: r.f64()?,
        },
    };
    if weights.is_valid() {
        Some(weights)
    } else {
        None
    }
}

fn read_bpm(r: &mut Reader) -> Option<mix::BpmMap> {
    let n = r.count(500_000)?;
    let mut out = HashMap::with_capacity(n);
    for _ in 0..n {
        out.insert(r.string()?, r.f64()? as f32);
    }
    Some(out)
}

fn read_vibes(r: &mut Reader) -> Option<mix::VibeMap> {
    let n = r.count(500_000)?;
    let mut out = HashMap::with_capacity(n);
    for _ in 0..n {
        let id = r.string()?;
        out.insert(
            id,
            [
                r.f64()? as f32,
                r.f64()? as f32,
                r.f64()? as f32,
                r.f64()? as f32,
            ],
        );
    }
    Some(out)
}

fn write_genre_entry(w: &mut Writer, entry: &mix::GenreEntry) {
    w.u8(entry.family);
    w.f64(entry.energy);
    write_strings(w, &entry.song_aliases);
    write_strings(w, &entry.query_aliases);
}

fn read_genre_entry(r: &mut Reader) -> Option<mix::GenreEntry> {
    Some(mix::GenreEntry {
        family: r.u8()?,
        energy: r.f64()?,
        song_aliases: read_strings(r, 64)?,
        query_aliases: read_strings(r, 64)?,
    })
}

fn write_suggestion(w: &mut Writer, suggestion: &mix::Suggestion) {
    match suggestion {
        mix::Suggestion::Recent(text) => {
            w.u8(0);
            w.string(text);
        }
        mix::Suggestion::Artist(name, rediscover) => {
            w.u8(1);
            w.string(name);
            w.bool(*rediscover);
        }
        mix::Suggestion::Genre(name) => {
            w.u8(2);
            w.string(name);
        }
        mix::Suggestion::DecadeGenre(decade, genre) => {
            w.u8(3);
            w.i32(*decade);
            w.string(genre);
        }
        mix::Suggestion::Moment(moment) => {
            w.u8(4);
            w.u8(*moment);
        }
    }
}

// ---------------------------------------------------------------------------
// Stats engine protocol helpers (ops 31-35). Kotlin marshals bounds, timeline
// bucket ranges (labels stay Kotlin), an offset-transition table and
// pre-resolved per-song fields for played songs only; see stats.rs for the
// parity rules and caps. Counts are bounded so a malformed or oversized
// payload fails closed (null) instead of allocating without limit.
// ---------------------------------------------------------------------------

fn read_offset_table(r: &mut Reader) -> Option<stats::OffsetTable> {
    let initial_offset_seconds = r.i32()?;
    let n = r.count(stats::MAX_TRANSITIONS as u32)?;
    let mut transitions = Vec::with_capacity(n);
    for _ in 0..n {
        transitions.push((r.i64()?, r.i32()?));
    }
    Some(stats::OffsetTable {
        initial_offset_seconds,
        transitions,
    })
}

fn read_stats_events(r: &mut Reader) -> Option<Vec<stats::EventIn>> {
    let n = r.count(stats::MAX_EVENTS as u32)?;
    let mut events = Vec::with_capacity(n);
    for _ in 0..n {
        let has_start = r.bool()?;
        let song_index = r.i32()?;
        let duration_ms = r.i64()?;
        let end_or_timestamp = r.i64()?;
        let start_timestamp = if has_start { Some(r.i64()?) } else { None };
        events.push(stats::EventIn {
            song_index,
            duration_ms,
            end_or_timestamp,
            start_timestamp,
        });
    }
    Some(events)
}

fn read_string_pairs(r: &mut Reader, cap: u32) -> Option<Vec<(String, String)>> {
    let n = r.count(cap)?;
    let mut out = Vec::with_capacity(n);
    for _ in 0..n {
        out.push((r.string()?, r.string()?));
    }
    Some(out)
}

fn read_stats_songs(r: &mut Reader) -> Option<Vec<stats::SongIn>> {
    let n = r.count(stats::MAX_SONGS as u32)?;
    let mut songs = Vec::with_capacity(n);
    for _ in 0..n {
        songs.push(stats::SongIn {
            present: r.bool()?,
            summary_title: r.opt_string()?,
            summary_artist: r.string()?,
            recap_title: r.string()?,
            recap_artist: r.string()?,
            album_key: r.string()?,
            album_id: r.i64()?,
            album_non_blank: r.bool()?,
            year: r.i32()?,
            artist_names: read_string_pairs(r, 1024)?,
            genres: read_string_pairs(r, 1024)?,
        });
    }
    Some(songs)
}

fn read_stats_buckets(r: &mut Reader) -> Option<Vec<stats::TimelineBucketIn>> {
    let n = r.count(stats::MAX_BUCKETS as u32)?;
    let mut buckets = Vec::with_capacity(n);
    for _ in 0..n {
        buckets.push(stats::TimelineBucketIn {
            start_ms: r.i64()?,
            end_ms: r.i64()?,
            inclusive_end: r.bool()?,
        });
    }
    Some(buckets)
}

fn write_distribution_buckets(w: &mut Writer, buckets: &[stats::DistributionBucket]) {
    w.u32(buckets.len() as u32);
    for bucket in buckets {
        w.i32(bucket.start_minute);
        w.i32(bucket.end_minute_exclusive);
        w.i64(bucket.total_duration_ms);
    }
}

fn write_summary(w: &mut Writer, summary: &stats::SummaryOut) {
    w.i64(summary.total_duration_ms);
    w.i32(summary.total_play_count);
    w.i32(summary.unique_songs);
    w.i64(summary.average_daily_duration_ms);
    w.u32(summary.songs.len() as u32);
    for entry in &summary.songs {
        w.i32(entry.song_index);
        w.i64(entry.total_duration_ms);
        w.i32(entry.play_count);
    }
    w.u32(summary.top_genres.len() as u32);
    for entry in &summary.top_genres {
        w.string(&entry.genre);
        w.i64(entry.total_duration_ms);
        w.i32(entry.play_count);
        w.i32(entry.unique_artists);
    }
    w.u32(summary.timeline.len() as u32);
    for (duration, plays) in &summary.timeline {
        w.i64(*duration);
        w.i32(*plays);
    }
    w.u32(summary.top_artists.len() as u32);
    for entry in &summary.top_artists {
        w.string(&entry.artist);
        w.i64(entry.total_duration_ms);
        w.i32(entry.play_count);
        w.i32(entry.unique_songs);
    }
    w.u32(summary.top_albums.len() as u32);
    for entry in &summary.top_albums {
        w.string(&entry.album);
        w.i32(entry.first_known_song_index);
        w.i64(entry.total_duration_ms);
        w.i32(entry.play_count);
        w.i32(entry.unique_songs);
    }
    w.i32(summary.active_days);
    w.i32(summary.longest_streak_days);
    w.i32(summary.total_sessions);
    w.i64(summary.average_session_duration_ms);
    w.i64(summary.longest_session_duration_ms);
    w.f64(summary.average_sessions_per_day);
    match &summary.day_distribution {
        None => w.bool(false),
        Some(distribution) => {
            w.bool(true);
            w.i64(distribution.max_bucket_duration_ms);
            write_distribution_buckets(w, &distribution.buckets);
            w.u32(distribution.days.len() as u32);
            for day in &distribution.days {
                w.i64(day.epoch_day);
                w.i64(day.total_duration_ms);
                write_distribution_buckets(w, &day.buckets);
            }
        }
    }
    w.i32(summary.peak_timeline_index);
    w.i32(summary.peak_day_of_week);
    w.i64(summary.peak_day_duration_ms);
}

/// Dispatch one engine op. Returns `None` for unknown ops / malformed input.
pub fn dispatch(op: i32, input: &[u8]) -> Option<Vec<u8>> {
    if input.len() > MAX_PAYLOAD {
        return None;
    }
    let mut r = Reader::new(input);
    let mut w = Writer::default();
    match op {
        // 1: lyrics parse
        1 => {
            let raw = r.string()?;
            match text::parse_lyrics(&raw) {
                text::Lyrics::Plain(lines) => {
                    w.u8(0);
                    w.u32(lines.len() as u32);
                    for line in &lines {
                        w.string(line);
                    }
                }
                text::Lyrics::Synced(lines) => {
                    w.u8(1);
                    w.u32(lines.len() as u32);
                    for line in &lines {
                        w.i32(line.time_ms);
                        w.string(&line.line);
                        w.opt_string(&line.translation);
                        w.i32(line.voice.unwrap_or(-1));
                        write_words(&mut w, &line.words);
                        match &line.background {
                            None => w.bool(false),
                            Some(bg) => {
                                w.bool(true);
                                w.string(&bg.text);
                                write_words(&mut w, &bg.words);
                            }
                        }
                    }
                }
            }
        }
        // 2: subtitle decode (+ optional shift)
        2 => {
            let raw = r.bytes()?.to_vec();
            let persian = r.bool()?;
            let mime = r.string()?;
            let delay = r.i64()?;
            let decoded = text::decode_subtitle(&raw, persian);
            let out = if delay != 0 {
                text::shift_subtitle(&decoded.text, &mime, delay)
            } else {
                decoded.text
            };
            w.bool(decoded.was_utf8);
            w.string(&out);
        }
        // 3: M3U parse/resolve
        3 => {
            let content = r.string()?;
            let n = r.count(200_000)?;
            let mut keys = Vec::with_capacity(n);
            for _ in 0..n {
                keys.push((r.string()?, r.string()?));
            }
            let res = text::parse_m3u(&content, &keys);
            w.opt_string(&res.playlist_id);
            w.u32(res.resolved_indices.len() as u32);
            for i in &res.resolved_indices {
                w.u32(*i as u32);
            }
            w.u32(res.unresolved.len() as u32);
            for s in &res.unresolved {
                w.string(s);
            }
            w.u32(res.ambiguous.len() as u32);
            for s in &res.ambiguous {
                w.string(s);
            }
        }
        // 4: M3U generate
        4 => {
            let id = r.string()?;
            let n = r.count(200_000)?;
            let mut entries = Vec::with_capacity(n);
            for _ in 0..n {
                entries.push((r.i64()?, r.string()?, r.string()?, r.string()?));
            }
            w.string(&text::generate_m3u(&id, &entries));
        }
        // 5: metadata container + tags
        5 => {
            let raw = r.bytes()?;
            let container = metadata::detect_container(raw);
            w.u8(match container {
                metadata::Container::Unknown => 0,
                metadata::Container::Mp3 => 1,
                metadata::Container::Flac => 2,
                metadata::Container::OggVorbis => 3,
                metadata::Container::OggOpus => 4,
                metadata::Container::Mp4 => 5,
                metadata::Container::Wav => 6,
            });
            match metadata::parse_tags(raw) {
                None => w.bool(false),
                Some(tags) => {
                    w.bool(true);
                    for field in [
                        &tags.title,
                        &tags.artist,
                        &tags.album,
                        &tags.album_artist,
                        &tags.genre,
                        &tags.year,
                        &tags.track,
                        &tags.disc,
                        &tags.composer,
                        &tags.lyrics,
                    ] {
                        w.opt_string(field);
                    }
                }
            }
        }
        // 6: sort/search text batch. kind: 0 sort key, 1 search text,
        //    2 folder key, 3 file-name key
        6 => {
            let kind = r.u8()?;
            let n = r.count(200_000)?;
            let mut out = Vec::with_capacity(n);
            for _ in 0..n {
                let value = r.opt_string()?;
                out.push(match kind {
                    0 => sort_search::sort_key(value.as_deref()),
                    1 => sort_search::search_text(value.as_deref()),
                    2 => sort_search::folder_key(value.as_deref()),
                    3 => sort_search::file_name_key(value.as_deref()),
                    _ => return None,
                });
            }
            w.u32(out.len() as u32);
            for s in &out {
                w.string(s);
            }
        }
        // 7: search ranking
        7 => {
            let query = r.string()?;
            let n = r.count(20_000)?;
            let mut candidates = Vec::with_capacity(n);
            for _ in 0..n {
                candidates.push(r.string()?);
            }
            let ranked = sort_search::search_rank(&query, &candidates);
            w.u32(ranked.len() as u32);
            for (index, score) in ranked {
                w.u32(index as u32);
                w.i32(score);
            }
        }
        // 8: backup format detect
        8 => {
            let raw = r.bytes()?;
            w.u8(backup::detect_format(raw));
        }
        // 9: sha256 hex / verify (mode byte: 0 hex, 1 verify)
        9 => {
            let mode = r.u8()?;
            let raw = r.bytes()?.to_vec();
            if mode == 0 {
                w.string(&backup::sha256_hex(&raw));
            } else {
                let expected = r.string()?;
                w.bool(backup::verify_checksum(&raw, &expected));
            }
        }
        // 10: backup manifest validation
        10 => {
            let schema = r.i64()?;
            let created = r.i64()?;
            let now = r.i64()?;
            let min = r.i64()?;
            let current = r.i64()?;
            let n = r.count(10_000)?;
            let mut modules = Vec::with_capacity(n);
            for _ in 0..n {
                modules.push(r.string()?);
            }
            let k = r.count(10_000)?;
            let mut known = Vec::with_capacity(k);
            for _ in 0..k {
                known.push(r.string()?);
            }
            let issues =
                backup::validate_manifest(schema, created, now, &modules, &known, min, current);
            w.u32(issues.len() as u32);
            for issue in &issues {
                w.string(&issue.code);
                w.string(&issue.message);
                w.opt_string(&issue.module);
                w.bool(issue.warning);
            }
        }
        // 11: zip central-directory scan + safety issues
        11 => {
            let raw = r.bytes()?;
            match backup::scan_zip_entries(raw) {
                None => w.bool(false),
                Some(entries) => {
                    w.bool(true);
                    w.u32(entries.len() as u32);
                    for entry in &entries {
                        w.string(&entry.name);
                        w.i64(entry.compressed_size as i64);
                        w.i64(entry.uncompressed_size as i64);
                    }
                    let issues = backup::zip_safety_issues(&entries);
                    w.u32(issues.len() as u32);
                    for issue in &issues {
                        w.string(issue);
                    }
                }
            }
        }
        // 12: backup module payload structural validation
        12 => {
            let key = r.string()?;
            let payload = r.string()?;
            let errors = backup::validate_module_payload(&key, &payload);
            w.u32(errors.len() as u32);
            for error in &errors {
                w.string(error);
            }
        }
        // 13: crossfade gains
        13 => {
            let progress = r.f64()?;
            let curve = r.u8()?;
            let (out_gain, in_gain) = audio::crossfade_gains(progress, curve);
            w.f64(out_gain);
            w.f64(in_gain);
        }
        // 14: waveform peaks (f32 samples as i32 bits)
        14 => {
            let buckets = r.count(4096)?;
            let n = r.count(4_000_000)?;
            let mut samples = Vec::with_capacity(n);
            for _ in 0..n {
                samples.push(f32::from_bits(r.i32()? as u32));
            }
            let peaks = audio::waveform_peaks(&samples, buckets);
            w.u32(peaks.len() as u32);
            for peak in peaks {
                w.i32(peak.to_bits() as i32);
            }
        }
        // 15: romanize line (Cyrillic/Korean/Hindi/Punjabi)
        15 => {
            let raw = r.string()?;
            w.u8(text2::detect_script(&raw));
            w.opt_string(&text2::romanize_line(&raw));
        }
        // 16: TTML -> enhanced LRC
        16 => {
            let raw = r.string()?;
            w.opt_string(&text2::ttml_to_lrc(&raw));
        }
        // 17: lyrics search match score
        17 => {
            let qt = r.string()?;
            let qa = r.string()?;
            let ct = r.string()?;
            let ca = r.string()?;
            w.i32(text2::lyrics_match_score(&qt, &qa, &ct, &ca));
        }
        // 18: playlist intent parse
        18 => {
            let query = r.string()?;
            let intent = intent::parse_intent(&query);
            for list in [&intent.genres, &intent.moods, &intent.keywords] {
                w.u32(list.len() as u32);
                for item in list {
                    w.string(item);
                }
            }
            w.u32(intent.decades.len() as u32);
            for decade in &intent.decades {
                w.i32(*decade);
            }
            for value in [intent.min_year, intent.max_year, intent.energy] {
                w.bool(value.is_some());
                w.i32(value.unwrap_or(0));
            }
            w.opt_string(&intent.language);
        }
        // 19: genre normalize / aliases / family / energy (mode byte)
        19 => {
            let mode = r.u8()?;
            let value = r.string()?;
            match mode {
                0 => w.opt_string(&intent::normalize_genre(&value)),
                1 => {
                    let aliases = intent::genre_aliases(&value);
                    w.u32(aliases.len() as u32);
                    for alias in &aliases {
                        w.string(alias);
                    }
                }
                2 => w.opt_string(&intent::genre_family(&value)),
                3 => {
                    let energy = intent::genre_energy(&value);
                    w.bool(energy.is_some());
                    w.i32(energy.unwrap_or(0));
                }
                _ => return None,
            }
        }
        // 20: backup detailed module validation
        20 => {
            let key = r.string()?;
            let payload = r.string()?;
            let errors = backup2::validate_module_detailed(&key, &payload);
            w.u32(errors.len() as u32);
            for error in &errors {
                w.string(error);
            }
        }
        // 21: backup content sanitize (mode 0 content, 1 url)
        21 => {
            let mode = r.u8()?;
            let value = r.string()?;
            w.string(&if mode == 1 {
                backup2::sanitize_url(&value)
            } else {
                backup2::sanitize_content(&value)
            });
        }
        // 22: backup restore plan
        22 => {
            let n = r.count(10_000)?;
            let mut modules = Vec::with_capacity(n);
            for _ in 0..n {
                modules.push(r.string()?);
            }
            let k = r.count(10_000)?;
            let mut selected = Vec::with_capacity(k);
            for _ in 0..k {
                selected.push(r.string()?);
            }
            let plan = backup2::restore_plan(&modules, &selected);
            w.u32(plan.len() as u32);
            for item in &plan {
                w.string(item);
            }
        }
        // 23: legacy backup module extraction
        23 => {
            let payload = r.string()?;
            let modules = backup2::legacy_modules(&payload);
            w.u32(modules.len() as u32);
            for (key, value) in &modules {
                w.string(key);
                w.string(value);
            }
        }
        // 24: mix generate (mode 0) / shortlist (mode 1)
        24 => {
            let mode = r.u8()?;
            let query = r.string()?;
            let min_length = r.i32()?;
            let max_length = r.i32()?;
            let seed = r.i64()?;
            let songs = read_songs(&mut r)?;
            let artist_genres = read_string_map(&mut r, 100_000)?;
            let concepts = read_concepts(&mut r)?;
            let engagements = engagement_map(&read_engagements(&mut r)?);
            let bpm = read_bpm(&mut r)?;
            let vibes = read_vibes(&mut r)?;
            let context = read_context(&mut r)?;
            let weights = read_weights(&mut r)?;
            let index = mix::LibraryIndex::build_owned(songs, &artist_genres);
            let mut rng = mix::XorWow::new(seed);
            if mode == 1 {
                match mix::shortlist(
                    &query,
                    min_length,
                    max_length,
                    &index,
                    &engagements,
                    &mut rng,
                    &bpm,
                    &vibes,
                    &context,
                    &weights,
                    &concepts,
                ) {
                    None => w.bool(false),
                    Some(shortlist) => {
                        w.bool(true);
                        w.u32(shortlist.candidates.len() as u32);
                        for (song_idx, relevance) in &shortlist.candidates {
                            w.string(&index.songs[*song_idx].song.id);
                            w.f64(*relevance);
                        }
                        write_strings(&mut w, &shortlist.context.seed_ids);
                        w.i32(shortlist.target_size);
                        for value in rng.state() {
                            w.i32(value);
                        }
                    }
                }
            } else {
                let ids = mix::generate(
                    &query,
                    min_length,
                    max_length,
                    &index,
                    &engagements,
                    &mut rng,
                    &bpm,
                    &vibes,
                    &context,
                    &weights,
                    &concepts,
                );
                write_strings(&mut w, &ids);
            }
        }
        // 25: mix query parse
        25 => {
            let query = r.string()?;
            let songs = read_songs(&mut r)?;
            let artist_genres = read_string_map(&mut r, 100_000)?;
            let concepts = read_concepts(&mut r)?;
            let index = mix::LibraryIndex::build_owned(songs, &artist_genres);
            let parsed = mix::parse_query(&query, &index, &concepts);
            w.string(&parsed.normalized_query);
            write_string_set(&mut w, &parsed.content_stems);
            let mut term_weights: Vec<(&String, &f64)> = parsed.term_weights.iter().collect();
            term_weights.sort_by(|a, b| mix::cmp_utf16(a.0, b.0));
            w.u32(term_weights.len() as u32);
            for (stem, weight) in term_weights {
                w.string(stem);
                w.f64(*weight);
            }
            w.bool(parsed.year_range.is_some());
            if let Some((first, last)) = parsed.year_range {
                w.i32(first);
                w.i32(last);
            }
            write_string_set(&mut w, &parsed.matched_genre_stems);
            w.u32(parsed.moods.len() as u32);
            for mood in &parsed.moods {
                w.u8(*mood as u8);
            }
            w.bool(parsed.target_bpm.is_some());
            if let Some(bpm) = parsed.target_bpm {
                w.f64(bpm as f64);
            }
            w.u32(parsed.mood_strengths.len() as u32);
            for (mood, strength) in &parsed.mood_strengths {
                w.u8(*mood as u8);
                w.f64(*strength);
            }
            write_string_set(&mut w, &parsed.negated_stems);
            write_string_set(&mut w, &parsed.lexical_negated_stems);
            w.opt_string(&parsed.similar_to_artist);
            write_string_set(&mut w, &parsed.similar_seed_genre_stems);
            w.u32(parsed.query_genre_families.len() as u32);
            for family in &parsed.query_genre_families {
                w.u8(*family);
            }
            write_strings(&mut w, &parsed.required_artists);
            write_strings(&mut w, &parsed.excluded_artists);
            w.u32(parsed.required_genres.len() as u32);
            for entry in &parsed.required_genres {
                write_genre_entry(&mut w, entry);
            }
            w.u32(parsed.excluded_genres.len() as u32);
            for entry in &parsed.excluded_genres {
                write_genre_entry(&mut w, entry);
            }
            write_strings(&mut w, &parsed.required_genre_tags);
            w.u32(parsed.excluded_year_ranges.len() as u32);
            for (first, last) in &parsed.excluded_year_ranges {
                w.i32(*first);
                w.i32(*last);
            }
            w.bool(parsed.strict_selection);
            write_string_set(&mut w, &parsed.required_text_stems);
            w.u32(parsed.required_moods.len() as u32);
            for mood in &parsed.required_moods {
                w.u8(*mood as u8);
            }
            w.bool(parsed.requires_measured_bpm);
        }
        // 26: offline mix rank
        26 => {
            let songs = read_songs(&mut r)?;
            let artist_genres = read_string_map(&mut r, 100_000)?;
            let candidate_count = r.count(500_000)?;
            let mut candidate_inputs: Vec<(String, f64)> = Vec::with_capacity(candidate_count);
            for _ in 0..candidate_count {
                candidate_inputs.push((r.string()?, r.f64()?));
            }
            let engagements = engagement_map(&read_engagements(&mut r)?);
            let count = r.i32()?;
            let seed = r.i64()?;
            let rng_state = if r.bool()? {
                let mut state = [0i32; 6];
                for value in state.iter_mut() {
                    *value = r.i32()?;
                }
                Some(state)
            } else {
                None
            };
            let bpm = read_bpm(&mut r)?;
            let vibes = read_vibes(&mut r)?;
            let context = read_context(&mut r)?;
            let weights = read_weights(&mut r)?;
            let explain = r.bool()?;
            let index = mix::LibraryIndex::build_owned(songs, &artist_genres);
            let mut by_id: HashMap<&str, usize> = HashMap::new();
            for (idx, song) in index.songs.iter().enumerate() {
                by_id.entry(song.song.id.as_str()).or_insert(idx);
            }
            let candidates: Vec<(usize, f64)> = candidate_inputs
                .iter()
                .filter_map(|(id, relevance)| by_id.get(id.as_str()).map(|&idx| (idx, *relevance)))
                .collect();
            let mut rng = match rng_state {
                Some(state) => mix::XorWow::from_state(state),
                None => mix::XorWow::new(seed),
            };
            let mut factors: Vec<(String, mix::Factors)> = Vec::new();
            let ids = mix::rank(
                &candidates,
                &index,
                &engagements,
                count,
                &mut rng,
                &bpm,
                &vibes,
                &context,
                &weights,
                if explain { Some(&mut factors) } else { None },
            );
            write_strings(&mut w, &ids);
            w.u32(factors.len() as u32);
            for (id, factor) in &factors {
                w.string(id);
                w.f64(factor.relevance);
                w.f64(factor.taste);
                w.f64(factor.discovery);
                w.f64(factor.playlist);
                w.f64(factor.seed);
                w.f64(factor.recency);
                w.f64(factor.freshness);
            }
        }
        // 27: library index build (indexed fields for the Kotlin holder)
        27 => {
            let songs = read_songs(&mut r)?;
            let artist_genres = read_string_map(&mut r, 100_000)?;
            let document_count = songs.len();
            let index = mix::LibraryIndex::build_owned(songs, &artist_genres);
            w.u32(document_count as u32);
            write_strings(&mut w, &index.known_genres);
            write_string_set(&mut w, &index.known_genre_stems);
            w.u32(index.songs.len() as u32);
            for song in &index.songs {
                w.string(&song.song.id);
                write_string_set(&mut w, &song.title_stems);
                write_string_set(&mut w, &song.artist_stems);
                write_string_set(&mut w, &song.album_stems);
                write_string_set(&mut w, &song.genre_stems);
                w.string(&song.normalized_artist);
                w.string(&song.normalized_genre);
                w.string(&song.inferred_genre);
                w.bool(song.has_recognized_genre);
                w.string(&song.evidence_genre);
                w.bool(song.genre_family.is_some());
                if let Some(family) = song.genre_family {
                    w.u8(family);
                }
                w.bool(song.genre_energy.is_some());
                if let Some(energy) = song.genre_energy {
                    w.f64(energy);
                }
                w.u32(song.genre_moods.iter().filter(|m| **m).count() as u32);
                for (mood, matched) in song.genre_moods.iter().enumerate() {
                    if *matched {
                        w.u8(mood as u8);
                    }
                }
                w.string(&song.normalized_title);
                w.string(&song.normalized_album);
                w.string(&song.artist_key);
                write_strings(&mut w, &song.artist_names);
                w.string(&song.album_key);
                w.string(&song.recording_key);
            }
            let mut frequencies: Vec<(&String, &i32)> = index.document_frequency.iter().collect();
            frequencies.sort_by(|a, b| mix::cmp_utf16(a.0, b.0));
            w.u32(frequencies.len() as u32);
            for (stem, df) in frequencies {
                w.string(stem);
                w.i32(*df);
            }
        }
        // 28: mix suggestions (mode 0 candidates, mode 1 with internal probes)
        28 => {
            let mode = r.u8()?;
            let songs = read_songs(&mut r)?;
            let plays_count = r.count(500_000)?;
            let mut plays: HashMap<String, (i32, i64)> = HashMap::with_capacity(plays_count);
            for _ in 0..plays_count {
                plays.insert(r.string()?, (r.i32()?, r.i64()?));
            }
            let recents = read_strings(&mut r, 1000)?;
            let now_ms = r.i64()?;
            let year = r.i32()?;
            let day_of_year = r.i32()?;
            let hour = r.i32()?;
            let day_of_week = r.i32()?;
            if mode == 1 {
                let engagements = engagement_map(&read_engagements(&mut r)?);
                let artist_genres = read_string_map(&mut r, 100_000)?;
                let concepts = read_concepts(&mut r)?;
                let moment_texts = read_strings(&mut r, 16)?;
                let decade_labels = read_strings(&mut r, 32)?;
                let decade_template = r.string()?;
                let rows = mix::suggest_with_probes(
                    songs,
                    &plays,
                    &recents,
                    now_ms,
                    year,
                    day_of_year,
                    hour,
                    day_of_week,
                    &engagements,
                    &artist_genres,
                    &concepts,
                    &moment_texts,
                    &decade_labels,
                    &decade_template,
                );
                w.u32(rows.len() as u32);
                for row in &rows {
                    w.u32(row.len() as u32);
                    for suggestion in row {
                        write_suggestion(&mut w, suggestion);
                    }
                }
            } else {
                let (primary, spare) = mix::suggest_candidates(
                    &songs,
                    &plays,
                    &recents,
                    now_ms,
                    year,
                    day_of_year,
                    hour,
                    day_of_week,
                );
                w.u32(primary.len() as u32);
                for suggestion in &primary {
                    write_suggestion(&mut w, suggestion);
                }
                w.u32(spare.len() as u32);
                for suggestion in &spare {
                    write_suggestion(&mut w, suggestion);
                }
            }
        }
        // 29: DailyMix (0) / YourMix (1) / smart playlist (2)
        29 => {
            let mode = r.u8()?;
            let songs = read_songs(&mut r)?;
            let engagements = read_engagements(&mut r)?;
            let favorite_ids = read_strings(&mut r, 500_000)?;
            let limit = r.i32()?;
            let seed = r.i64()?;
            let now = r.i64()?;
            let rule = r.u8()?;
            if mode == 2 {
                let ids =
                    mix::smart_playlist(rule, &songs, &engagements, &favorite_ids, now, limit);
                write_strings(&mut w, &ids);
            } else {
                let indices = if mode == 1 {
                    mix::your_mix(&songs, &engagements, &favorite_ids, limit, seed, now)
                } else {
                    mix::daily_mix(&songs, &engagements, &favorite_ids, limit, seed, now)
                };
                w.u32(indices.len() as u32);
                for idx in indices {
                    w.u32(idx as u32);
                }
            }
        }
        // 30: NLP utilities (mode byte; see CoreEngines for the table)
        30 => {
            let mode = r.u8()?;
            match mode {
                0 => {
                    let values = read_strings(&mut r, 100_000)?;
                    let normalized: Vec<String> =
                        values.iter().map(|v| mix::normalize(v)).collect();
                    write_strings(&mut w, &normalized);
                }
                1 => {
                    let value = r.string()?;
                    write_strings(&mut w, &mix::tokenize(&value));
                }
                2 => {
                    let values = read_strings(&mut r, 100_000)?;
                    let stemmed: Vec<String> = values.iter().map(|v| mix::stem(v)).collect();
                    write_strings(&mut w, &stemmed);
                }
                3 => {
                    let value = r.string()?;
                    write_strings(&mut w, &mix::stem_tokens(&value));
                }
                4 => {
                    let value = r.string()?;
                    match mix::genre_resolve(&value) {
                        None => w.bool(false),
                        Some(def) => {
                            w.bool(true);
                            write_genre_entry(&mut w, &mix::GenreEntry::from(def));
                        }
                    }
                }
                5 => {
                    let stems: HashSet<String> =
                        read_strings(&mut r, 100_000)?.into_iter().collect();
                    let query = r.string()?;
                    let entries = mix::query_genres(&stems, &query);
                    w.u32(entries.len() as u32);
                    for entry in &entries {
                        write_genre_entry(&mut w, entry);
                    }
                }
                6 => {
                    let genre = r.string()?;
                    let entry = read_genre_entry(&mut r)?;
                    w.bool(mix::matches_genre(&genre, &entry));
                }
                7 => {
                    let text = r.string()?;
                    let phrase = r.string()?;
                    w.bool(mix::contains_phrase(&text, &phrase));
                }
                8 => {
                    let text = r.string()?;
                    let phrase = r.string()?;
                    w.string(&mix::mask_phrase(&text, &phrase));
                }
                9 => {
                    let stems: HashSet<String> =
                        read_strings(&mut r, 100_000)?.into_iter().collect();
                    let query = r.string()?;
                    let families = mix::query_families(&stems, &query);
                    w.u32(families.len() as u32);
                    for family in families {
                        w.u8(family);
                    }
                }
                10 => {
                    let mood = r.u8()? as usize;
                    if mood >= mix_tables::MOODS.len() {
                        return None;
                    }
                    let stems: HashSet<String> =
                        read_strings(&mut r, 100_000)?.into_iter().collect();
                    let query = r.string()?;
                    w.f64(mix::mood_match_strength(mood, &stems, &query));
                }
                11 => {
                    let mood = r.u8()? as usize;
                    if mood >= mix_tables::MOODS.len() {
                        return None;
                    }
                    let genre = r.string()?;
                    w.bool(mix::mood_matches_genre(mood, &genre));
                }
                12 => {
                    let which = r.u8()?;
                    match which {
                        0 => {
                            let values: Vec<String> = mix_tables::STOP_WORDS
                                .iter()
                                .map(|s| mix::normalize(s))
                                .collect();
                            write_strings(&mut w, &values);
                        }
                        1 => {
                            let values: Vec<String> = mix_tables::NEGATION_CUES
                                .iter()
                                .map(|s| mix::normalize(s))
                                .collect();
                            write_strings(&mut w, &values);
                        }
                        2 => {
                            let values: Vec<String> = mix_tables::SIMILARITY_PHRASES
                                .iter()
                                .map(|s| mix::normalize(s))
                                .collect();
                            write_strings(&mut w, &values);
                        }
                        _ => {
                            w.u32(mix_tables::SPELLED_DECADES.len() as u32);
                            for (name, start) in mix_tables::SPELLED_DECADES {
                                w.string(&mix::normalize(name));
                                w.i32(*start);
                            }
                        }
                    }
                }
                13 => {
                    let lines = read_strings(&mut r, 200_000)?;
                    let table = mix::parse_concepts(lines.iter().map(|s| s.as_str()));
                    let mut entries: Vec<(&String, &mix::ConceptWeights)> =
                        table.by_stem.iter().collect();
                    entries.sort_by(|a, b| mix::cmp_utf16(a.0, b.0));
                    w.u32(entries.len() as u32);
                    for (stem, weights) in entries {
                        w.string(stem);
                        w.u32(weights.families.len() as u32);
                        for (family, weight) in &weights.families {
                            w.u8(*family);
                            w.f64(*weight);
                        }
                        w.u32(weights.moods.len() as u32);
                        for (mood, weight) in &weights.moods {
                            w.u8(*mood);
                            w.f64(*weight);
                        }
                    }
                }
                14 => {
                    let lines = read_strings(&mut r, 200_000)?;
                    let wanted = if r.bool()? {
                        Some(read_strings(&mut r, 200_000)?.into_iter().collect())
                    } else {
                        None
                    };
                    let pairs =
                        mix::parse_artist_genres(lines.iter().map(|s| s.as_str()), wanted.as_ref());
                    w.u32(pairs.len() as u32);
                    for (artist, genre) in &pairs {
                        w.string(artist);
                        w.string(genre);
                    }
                }
                15 => {
                    let genres = read_strings(&mut r, 1000)?;
                    w.opt_string(&mix::artist_genre_representative(&genres));
                }
                16 => {
                    let hour = r.i32()?;
                    let day_of_week = r.i32()?;
                    let moments = mix::moments_for(hour, day_of_week);
                    w.u32(moments.len() as u32);
                    for moment in moments {
                        w.u8(moment);
                    }
                }
                17 => {
                    let total = r.count(100_000)?;
                    let sizes = mix::distribute_sizes(total);
                    w.u32(sizes.len() as u32);
                    for size in sizes {
                        w.u32(size as u32);
                    }
                }
                18 => {
                    let which = r.u8()?;
                    let df = if r.bool()? { Some(r.i32()?) } else { None };
                    let document_count = r.count(10_000_000)?;
                    w.f64(if which == 0 {
                        mix::idf_value(df, document_count)
                    } else {
                        mix::term_weight_value(df, document_count)
                    });
                }
                19 => {
                    let names = read_strings(&mut r, 200_000)?;
                    let mut keys: Vec<String> = Vec::new();
                    for name in &names {
                        let key = mix::metadata_key(name);
                        if !key.is_empty() && !keys.contains(&key) {
                            keys.push(key);
                        }
                    }
                    write_strings(&mut w, &keys);
                }
                20 => {
                    let read_fields = |r: &mut Reader| -> Option<mix::SimilarityFields> {
                        Some(mix::SimilarityFields {
                            id: r.string()?,
                            artist_key: r.string()?,
                            album_key: r.string()?,
                            genre_stems: read_strings(r, 1000)?.into_iter().collect(),
                            genre_family: if r.bool()? { Some(r.u8()?) } else { None },
                            year: r.i32()?,
                        })
                    };
                    let a = read_fields(&mut r)?;
                    let b = read_fields(&mut r)?;
                    let bpm = read_bpm(&mut r)?;
                    let vibes = read_vibes(&mut r)?;
                    let weights = mix::ContentSimilarityWeights {
                        artist: r.f64()?,
                        album: r.f64()?,
                        genre: r.f64()?,
                        genre_family: r.f64()?,
                        year: r.f64()?,
                        tempo: r.f64()?,
                        vibe: r.f64()?,
                        year_scale: r.f64()?,
                        bpm_scale: r.f64()?,
                    };
                    if !weights.is_valid() {
                        return None;
                    }
                    w.f64(mix::similarity(&a, &b, &bpm, &vibes, &weights));
                }
                21 => {
                    let value = r.string()?;
                    w.string(&mix::stem(&mix::normalize(&value)));
                }
                _ => return None,
            }
        }
        // 31: playback stats summary. Mode 0 prepares the ALL-time timeline
        // buckets (merged-span bounds + effective start); mode 1 aggregates.
        31 => {
            let mode = r.u8()?;
            let start_bound = if r.bool()? { Some(r.i64()?) } else { None };
            let end_bound = r.i64()?;
            if mode == 0 {
                let events = read_stats_events(&mut r)?;
                let (has_spans, min_start, max_end, effective_start) =
                    stats::prepare_all_time(start_bound, end_bound, &events);
                w.bool(has_spans);
                w.i64(min_start);
                w.i64(max_end);
                match effective_start {
                    Some(start) => {
                        w.bool(true);
                        w.i64(start);
                    }
                    None => w.bool(false),
                }
            } else if mode == 1 {
                let ranking_limit = r.i32()?;
                let max_song_stats = r.i32()?;
                let session_gap_ms = r.i64()?;
                let buckets = read_stats_buckets(&mut r)?;
                let distribution_count = r.count(366)?;
                let mut distribution_days = Vec::with_capacity(distribution_count);
                for _ in 0..distribution_count {
                    distribution_days.push(r.i64()?);
                }
                let bucket_size_minutes = r.i32()?;
                let table = read_offset_table(&mut r)?;
                let songs = read_stats_songs(&mut r)?;
                let events = read_stats_events(&mut r)?;
                let summary = stats::build_summary(&stats::SummaryIn {
                    start_bound,
                    end_bound,
                    ranking_limit,
                    max_song_stats,
                    session_gap_ms,
                    buckets: &buckets,
                    distribution_days: &distribution_days,
                    bucket_size_minutes,
                    table: &table,
                    songs: &songs,
                    events: &events,
                })?;
                write_summary(&mut w, &summary);
            } else {
                return None;
            }
        }
        // 32: listening recap for one calendar year (summary + extras).
        32 => {
            let start_bound = r.i64()?;
            let end_bound = r.i64()?;
            let ranking_limit = r.i32()?;
            let max_song_stats = r.i32()?;
            let session_gap_ms = r.i64()?;
            let buckets = read_stats_buckets(&mut r)?;
            let table = read_offset_table(&mut r)?;
            let songs = read_stats_songs(&mut r)?;
            let events = read_stats_events(&mut r)?;
            let unknown_artist = r.string()?;
            let recap = stats::build_recap(
                &stats::SummaryIn {
                    start_bound: Some(start_bound),
                    end_bound,
                    ranking_limit,
                    max_song_stats,
                    session_gap_ms,
                    buckets: &buckets,
                    distribution_days: &[],
                    bucket_size_minutes: 5,
                    table: &table,
                    songs: &songs,
                    events: &events,
                },
                &unknown_artist,
            )?;
            write_summary(&mut w, &recap.summary);
            w.i32(recap.unique_artists);
            w.i32(recap.unique_albums);
            for hourly in recap.hourly_durations_ms {
                w.i64(hourly);
            }
            w.u8(recap.personality);
            w.i32(recap.favorite_day_of_week);
            match recap.biggest_day_epoch_day {
                Some(day) => {
                    w.bool(true);
                    w.i64(day);
                }
                None => w.bool(false),
            }
            w.i64(recap.biggest_day_duration_ms);
            w.i32(recap.first_song_index);
            match recap.top_decade {
                Some(decade) => {
                    w.bool(true);
                    w.i32(decade);
                }
                None => w.bool(false),
            }
            // f32 share sent as f64; the conversion back is exact.
            w.f64(f64::from(recap.top_decade_share));
        }
        // 33: listened time per local calendar year.
        33 => {
            let table = read_offset_table(&mut r)?;
            let events = read_stats_events(&mut r)?;
            let totals = stats::recap_year_totals(&events, &table)?;
            w.u32(totals.len() as u32);
            for (year, listened_ms) in totals {
                w.i32(year);
                w.i64(listened_ms);
            }
        }
        // 34: sanitize a batch of events (Kotlin chunks unbounded imports).
        34 => {
            let events = read_stats_events(&mut r)?;
            w.u32(events.len() as u32);
            for event in &events {
                let (safe_end, final_duration, final_start) = stats::sanitize_event(event);
                w.i64(safe_end);
                w.i64(final_duration);
                w.i64(final_start);
            }
        }
        // 35: recap math utilities (mode byte).
        35 => {
            let mode = r.u8()?;
            match mode {
                // classifyPersonality
                0 => {
                    let mut hourly = [0i64; 24];
                    for value in &mut hourly {
                        *value = r.i64()?;
                    }
                    w.u8(stats::classify_personality(&hourly));
                }
                // dominantDecade
                1 => {
                    let n = r.count(100_000)?;
                    let mut entries = Vec::with_capacity(n);
                    for _ in 0..n {
                        entries.push((r.i32()?, r.i64()?));
                    }
                    let total_ms = r.i64()?;
                    match stats::dominant_decade(&entries, total_ms) {
                        Some((decade, share)) => {
                            w.bool(true);
                            w.i32(decade);
                            w.f64(f64::from(share));
                        }
                        None => w.bool(false),
                    }
                }
                // peakIndex
                2 => {
                    let n = r.count(1_000_000)?;
                    let mut values = Vec::with_capacity(n);
                    for _ in 0..n {
                        values.push(r.i64()?);
                    }
                    w.i32(stats::peak_index(&values).unwrap_or(-1));
                }
                // hourlyDurations over spans
                3 => {
                    let table = read_offset_table(&mut r)?;
                    let n = r.count(stats::MAX_EVENTS as u32)?;
                    let mut spans = Vec::with_capacity(n);
                    for _ in 0..n {
                        spans.push((r.i64()?, r.i64()?));
                    }
                    let hourly = stats::hourly_durations(&spans, &table)?;
                    for value in hourly {
                        w.i64(value);
                    }
                }
                _ => return None,
            }
        }
        // 36: Navidrome/Subsonic response parse (kind byte + zone table +
        // raw body). None = invalid body; Kotlin fails the call, never an
        // empty-list success.
        36 => return cloud::navidrome(&mut r),
        // 37: Jellyfin response parse, same input shape and failure rule.
        37 => return cloud::jellyfin(&mut r),
        // 38: queue/shuffle bundle (sub-kind byte; see queue.rs).
        38 => return queue::dispatch_queue(&mut r),
        // 39: duplicate/scan classification bundle (sub-kind byte; see scan.rs).
        39 => return scan::dispatch_scan(&mut r),
        // 40: metadata tag-segment rewrite (see metadata_write.rs).
        // Input: kind u8 (1 ID3, 2 FLAC, 3 MP4 moov), segment bytes,
        // segment file offset i64, then the edit: title/artist/album
        // strings, albumArtist opt-string, composer/genre/lyrics
        // strings, track i32, disc i32 (-1 = none), ReplayGain track /
        // album updates (tag u8: 0 keep, 1 clear, 2 set + string),
        // rating update (tag u8, set carries a u8), custom fields
        // (count, key string, opt-string value), cover (tag u8: 0 keep,
        // 1 delete, 2 set + bytes + mime string).
        // Output: bool rewritten; when true the new segment bytes, when
        // false a refusal reason string for the log. Kotlin routes a
        // refusal to the library writers; it is not an error.
        40 => {
            fn read_update(r: &mut Reader) -> Option<metadata_write::Update<String>> {
                match r.u8()? {
                    0 => Some(metadata_write::Update::Keep),
                    1 => Some(metadata_write::Update::Clear),
                    2 => Some(metadata_write::Update::Set(r.string()?)),
                    _ => None,
                }
            }
            let kind = r.u8()?;
            let segment = r.bytes()?.to_vec();
            let segment_offset = r.i64()?;
            if segment_offset < 0 {
                return None;
            }
            let edit = metadata_write::TagEdit {
                title: r.string()?,
                artist: r.string()?,
                album: r.string()?,
                album_artist: r.opt_string()?,
                composer: r.string()?,
                genre: r.string()?,
                lyrics: r.string()?,
                track: r.i32()?,
                disc: match r.i32()? {
                    -1 => None,
                    value => Some(value),
                },
                replaygain_track: read_update(&mut r)?,
                replaygain_album: read_update(&mut r)?,
                rating: match r.u8()? {
                    0 => metadata_write::Update::Keep,
                    1 => metadata_write::Update::Clear,
                    2 => metadata_write::Update::Set(r.u8()?),
                    _ => return None,
                },
                custom: {
                    let n = r.count(metadata_write::MAX_CUSTOM_FIELDS as u32)?;
                    let mut fields = Vec::with_capacity(n);
                    for _ in 0..n {
                        fields.push((r.string()?, r.opt_string()?));
                    }
                    fields
                },
                cover: match r.u8()? {
                    0 => metadata_write::CoverUpdate::Keep,
                    1 => metadata_write::CoverUpdate::Delete,
                    2 => metadata_write::CoverUpdate::Set {
                        bytes: r.bytes()?.to_vec(),
                        mime: r.string()?,
                    },
                    _ => return None,
                },
            };
            let result = match kind {
                1 => metadata_write::rewrite_id3(&segment, &edit),
                2 => metadata_write::rewrite_flac(&segment, &edit),
                3 => metadata_write::rewrite_mp4_moov(&segment, segment_offset as u64, &edit),
                _ => return None,
            };
            match result {
                Ok(new_segment) => {
                    w.bool(true);
                    w.bytes(&new_segment);
                }
                Err(refusal) => {
                    w.bool(false);
                    w.string(refusal.0);
                }
            }
        }
        _ => return None,
    }
    Some(w.buf)
}

// ---------------------------------------------------------------------------
// JNI boundary
// ---------------------------------------------------------------------------

use jni::objects::{JByteArray, JClass, JDoubleArray};
use jni::sys::{jboolean, jbyteArray, jint};
use jni::JNIEnv;

fn jni_call(env: &mut JNIEnv, op: jint, input: &JByteArray) -> Option<Vec<u8>> {
    let bytes = env.convert_byte_array(input).ok()?;
    catch_unwind(AssertUnwindSafe(|| dispatch(op, &bytes))).ok()?
}

/// `SolinaCore.nativeCall(op, input): ByteArray?`
#[no_mangle]
pub extern "system" fn Java_app_solina_player_data_rust_SolinaCore_nativeCall(
    mut env: JNIEnv,
    _class: JClass,
    op: jint,
    input: JByteArray,
) -> jbyteArray {
    let result = jni_call(&mut env, op, &input);
    match result {
        Some(bytes) => match env.byte_array_from_slice(&bytes) {
            Ok(array) => array.into_raw(),
            Err(_) => std::ptr::null_mut(),
        },
        None => std::ptr::null_mut(),
    }
}

/// `SolinaCore.nativeAudio(op, samples, state, params): Boolean`
///
/// params layout: [sampleRate, channels, frameCount, eqEnabled, band0..band9,
/// bassEnabled, bassStrength, virtualizerEnabled, virtualizerStrength,
/// loudnessEnabled, loudnessGainMb]
/// op: 0 configure+reset, 1 update settings, 2 process, 3 reset, 4 bypass?
#[no_mangle]
pub extern "system" fn Java_app_solina_player_data_rust_SolinaCore_nativeAudio(
    env: JNIEnv,
    _class: JClass,
    op: jint,
    samples: JDoubleArray,
    state: JDoubleArray,
    params: JDoubleArray,
) -> jboolean {
    let run = AssertUnwindSafe(|| -> Option<bool> {
        let mut p = [0.0f64; 21];
        env.get_double_array_region(&params, 0, &mut p).ok()?;
        let sample_rate = p[0] as i32;
        let channels = p[1] as i32;
        let frame_count = p[2] as usize;
        let mut bands = [0i32; 10];
        for (i, band) in bands.iter_mut().enumerate() {
            *band = p[4 + i] as i32;
        }
        let settings = audio::AudioSettings {
            equalizer_enabled: p[3] != 0.0,
            band_levels_db: bands,
            bass_boost_enabled: p[14] != 0.0,
            bass_boost_strength: p[15] as i32,
            virtualizer_enabled: p[16] != 0.0,
            virtualizer_strength: p[17] as i32,
            loudness_enabled: p[18] != 0.0,
            loudness_gain_mb: p[19] as i32,
        };
        let mut state_buf = vec![0.0f64; audio::STATE_LEN];
        env.get_double_array_region(&state, 0, &mut state_buf)
            .ok()?;
        let mut eq = audio::Equalizer::new();
        let had_state = eq.read_state(&state_buf);
        let mut result = true;
        match op {
            0 => {
                eq.configure(sample_rate, channels);
                eq.update(&settings);
                eq.reset();
            }
            1 => {
                if !had_state {
                    eq.configure(sample_rate, channels);
                }
                eq.update(&settings);
            }
            2 => {
                if !had_state {
                    return Some(false);
                }
                let needed = frame_count.checked_mul(channels.max(0) as usize)?;
                if needed > 1_000_000 {
                    return Some(false);
                }
                let mut buf = vec![0.0f64; needed];
                env.get_double_array_region(&samples, 0, &mut buf).ok()?;
                eq.process(&mut buf, frame_count);
                env.set_double_array_region(&samples, 0, &buf).ok()?;
            }
            3 => {
                if !had_state {
                    eq.configure(sample_rate, channels);
                    eq.update(&settings);
                }
                eq.reset();
            }
            4 => {
                result = had_state && eq.is_bypassed();
            }
            _ => return Some(false),
        }
        eq.write_state(&mut state_buf);
        env.set_double_array_region(&state, 0, &state_buf).ok()?;
        Some(result)
    });
    match catch_unwind(run) {
        Ok(Some(value)) => jboolean::from(value),
        _ => jboolean::from(false),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dispatch_unknown_op_is_none() {
        assert!(dispatch(999, &[]).is_none());
    }

    #[test]
    fn dispatch_stats_math_and_sanitize_round_trip() {
        // Op 35 mode 0: classifyPersonality with an exact early/daytime tie.
        let mut w = Writer::default();
        w.u8(0);
        let mut hourly = [0i64; 24];
        hourly[8] = 30 * 60_000;
        hourly[13] = 30 * 60_000;
        for value in hourly {
            w.i64(value);
        }
        let out = dispatch(35, &w.buf).expect("stats math op");
        let mut r = Reader::new(&out);
        assert_eq!(r.u8(), Some(0));

        // Op 34: sanitize one event without an explicit start.
        let mut w = Writer::default();
        w.u32(1);
        w.bool(false);
        w.i32(0);
        w.i64(4_000);
        w.i64(10_000);
        let out = dispatch(34, &w.buf).expect("stats sanitize op");
        let mut r = Reader::new(&out);
        assert_eq!(r.u32(), Some(1));
        assert_eq!(r.i64(), Some(10_000));
        assert_eq!(r.i64(), Some(4_000));
        assert_eq!(r.i64(), Some(6_000));
    }

    #[test]
    fn dispatch_lyrics_round_trip() {
        let mut w = Writer::default();
        w.string("[00:01.00]سلام دنیا\n[00:02.50]hello");
        let out = dispatch(1, &w.buf).expect("lyrics op");
        let mut r = Reader::new(&out);
        assert_eq!(r.u8(), Some(1));
        assert_eq!(r.u32(), Some(2));
    }
}
