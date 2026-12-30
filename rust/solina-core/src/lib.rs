//! Bounded Rust engines for Solina Player.
//!
//! Every engine is a pure function over bounded inputs. The JNI layer is a
//! thin binary protocol: Kotlin sends one op code plus a length-prefixed
//! payload and gets a length-prefixed payload back, or `null` on any error,
//! in which case the Kotlin fallback path runs. No panic crosses JNI.

pub mod audio;
pub mod backup;
pub mod backup2;
pub mod intent;
pub mod metadata;
pub mod sort_search;
pub mod text;
pub mod text2;

use std::panic::{catch_unwind, AssertUnwindSafe};

/// Maximum payload accepted over JNI (metadata/backup inputs included).
const MAX_PAYLOAD: usize = 64 * 1024 * 1024;

// ---------------------------------------------------------------------------
// Binary protocol helpers (little-endian, u32 length-prefixed strings/bytes)
// ---------------------------------------------------------------------------

struct Reader<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    fn new(buf: &'a [u8]) -> Self {
        Self { buf, pos: 0 }
    }
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.pos.checked_add(n)?;
        let slice = self.buf.get(self.pos..end)?;
        self.pos = end;
        Some(slice)
    }
    fn u8(&mut self) -> Option<u8> {
        Some(self.take(1)?[0])
    }
    fn bool(&mut self) -> Option<bool> {
        Some(self.u8()? != 0)
    }
    fn i32(&mut self) -> Option<i32> {
        Some(i32::from_le_bytes(self.take(4)?.try_into().ok()?))
    }
    fn i64(&mut self) -> Option<i64> {
        Some(i64::from_le_bytes(self.take(8)?.try_into().ok()?))
    }
    fn u32(&mut self) -> Option<u32> {
        Some(u32::from_le_bytes(self.take(4)?.try_into().ok()?))
    }
    fn f64(&mut self) -> Option<f64> {
        Some(f64::from_bits(self.i64()? as u64))
    }
    fn bytes(&mut self) -> Option<&'a [u8]> {
        let len = self.u32()? as usize;
        if len > MAX_PAYLOAD {
            return None;
        }
        self.take(len)
    }
    fn string(&mut self) -> Option<String> {
        String::from_utf8(self.bytes()?.to_vec()).ok()
    }
    fn opt_string(&mut self) -> Option<Option<String>> {
        if self.bool()? {
            Some(Some(self.string()?))
        } else {
            Some(None)
        }
    }
    fn count(&mut self, cap: u32) -> Option<usize> {
        let n = self.u32()?;
        if n > cap {
            return None;
        }
        Some(n as usize)
    }
}

#[derive(Default)]
struct Writer {
    buf: Vec<u8>,
}

impl Writer {
    fn u8(&mut self, v: u8) {
        self.buf.push(v);
    }
    fn bool(&mut self, v: bool) {
        self.u8(u8::from(v));
    }
    fn i32(&mut self, v: i32) {
        self.buf.extend_from_slice(&v.to_le_bytes());
    }
    fn i64(&mut self, v: i64) {
        self.buf.extend_from_slice(&v.to_le_bytes());
    }
    fn u32(&mut self, v: u32) {
        self.buf.extend_from_slice(&v.to_le_bytes());
    }
    fn f64(&mut self, v: f64) {
        self.i64(v.to_bits() as i64);
    }
    fn bytes(&mut self, v: &[u8]) {
        self.u32(v.len() as u32);
        self.buf.extend_from_slice(v);
    }
    fn string(&mut self, v: &str) {
        self.bytes(v.as_bytes());
    }
    fn opt_string(&mut self, v: &Option<String>) {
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
    fn dispatch_lyrics_round_trip() {
        let mut w = Writer::default();
        w.string("[00:01.00]سلام دنیا\n[00:02.50]hello");
        let out = dispatch(1, &w.buf).expect("lyrics op");
        let mut r = Reader::new(&out);
        assert_eq!(r.u8(), Some(1));
        assert_eq!(r.u32(), Some(2));
    }
}
