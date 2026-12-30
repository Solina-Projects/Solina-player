//! Navidrome/Subsonic and Jellyfin response parsing/mapping.
//!
//! Port of `NavidromeResponseParser.kt`, `JellyfinResponseParser.kt` and the
//! envelope extraction that used to live in the two ApiServices. Kotlin keeps
//! all HTTP, auth and retry orchestration and sends only the raw response
//! body of a data endpoint plus a kind byte and the system zone's offset
//! table; this engine returns typed records over the binary protocol.
//!
//! Secrets boundary: passwords, tokens, user ids, auth parameters, request
//! URLs/headers and the Jellyfin `authenticateByName` response (which carries
//! the access token) never reach this engine; that response stays parsed in
//! Kotlin. Raw bodies are never logged here or on the Kotlin side.
//!
//! Failure semantics are load-bearing: an unparseable body, a missing
//! Subsonic envelope or a record count over the cap returns `None`, which
//! Kotlin maps to `Result.failure` — never to an empty-list success, because
//! sync deletes unified-library songs that are absent from a successful
//! fetch. A well-formed envelope whose container is missing or holds a
//! single object instead of an array still yields an empty list, exactly as
//! the org.json `optJSONArray` code did.
//!
//! org.json coercion parity (Android `org.json`, the production parser):
//! `optString` coerces numbers/booleans to text, JSON null to `"null"`, and
//! objects/arrays to their serialized JSON; a missing key yields the
//! fallback. `optInt`/`optLong` accept numeric strings (Long first, then
//! Double) and truncate doubles toward zero with saturation; booleans,
//! null, objects and arrays yield the fallback. Duplicate keys are
//! last-wins. Non-object array items are skipped (the ApiServices filtered
//! with `optJSONObject`), so one bad item never fails the page.

use crate::json::{parse_json, Json};
use crate::{Reader, Writer};

/// Cap on records returned for one response; over it the parse fails closed
/// instead of returning a partial page that sync would treat as complete.
const MAX_RECORDS: usize = 1_000_000;
/// Cap on zone offset transitions accepted from Kotlin (1800..2200 tables
/// for real zones hold a few hundred).
const MAX_ZONE_TRANSITIONS: u32 = 4096;

// Navidrome kinds (op 36).
pub const NAVI_STATUS: u8 = 0;
pub const NAVI_FOLDERS: u8 = 1;
pub const NAVI_ARTISTS: u8 = 2;
pub const NAVI_ALBUMS: u8 = 3;
pub const NAVI_ALBUM_SONGS: u8 = 4;
pub const NAVI_PLAYLISTS: u8 = 5;
pub const NAVI_PLAYLIST_DETAIL: u8 = 6;
pub const NAVI_SEARCH: u8 = 7;
pub const NAVI_LYRICS: u8 = 8;
pub const NAVI_STRUCTURED_LYRICS: u8 = 9;
pub const NAVI_ARTIST_DETAIL: u8 = 10;
pub const NAVI_SONG: u8 = 11;

// Jellyfin kinds (op 37).
pub const JELLY_LIBRARIES: u8 = 0;
pub const JELLY_SONGS: u8 = 1;
pub const JELLY_ALBUMS: u8 = 2;
pub const JELLY_ARTISTS: u8 = 3;
pub const JELLY_PLAYLISTS: u8 = 4;
pub const JELLY_PLAYLIST_SONGS: u8 = 5;
pub const JELLY_LYRICS: u8 = 6;

/// System-zone offset table supplied by Kotlin per call, so the
/// `LocalDateTime.atZone(ZoneId.systemDefault())` fallback in the old
/// timestamp parser keeps its DST gap/overlap behaviour.
struct ZoneTable {
    initial_offset_seconds: i32,
    /// `(transition instant epoch ms, offset seconds after)`, chronological.
    transitions: Vec<(i64, i32)>,
}

impl ZoneTable {
    fn read(r: &mut Reader) -> Option<ZoneTable> {
        let initial_offset_seconds = r.i32()?;
        let n = r.count(MAX_ZONE_TRANSITIONS)?;
        let mut transitions = Vec::with_capacity(n);
        let mut previous_ms = i64::MIN;
        for _ in 0..n {
            let ms = r.i64()?;
            let offset = r.i32()?;
            if ms <= previous_ms || offset.abs() > 18 * 3600 {
                return None;
            }
            previous_ms = ms;
            transitions.push((ms, offset));
        }
        if initial_offset_seconds.abs() > 18 * 3600 {
            return None;
        }
        Some(ZoneTable {
            initial_offset_seconds,
            transitions,
        })
    }

    fn offset_at(&self, instant_ms: i64) -> i32 {
        let idx = self
            .transitions
            .partition_point(|(ms, _)| *ms <= instant_ms);
        if idx == 0 {
            self.initial_offset_seconds
        } else {
            self.transitions[idx - 1].1
        }
    }

    /// `LocalDateTime.atZone(zone).toInstant().toEpochMilli()` for a naive
    /// local time expressed as epoch ms as if it were UTC. In a DST gap
    /// Java shifts forward by the gap; in an overlap it keeps the earlier
    /// offset; both resolve to `naive - offset_before`.
    fn local_to_epoch_ms(&self, naive_ms: i64) -> i64 {
        let window = 48 * 3600 * 1000i64;
        let start = self
            .transitions
            .partition_point(|(ms, _)| *ms < naive_ms.saturating_sub(window));
        for i in start..self.transitions.len() {
            let (transition_ms, after) = self.transitions[i];
            if transition_ms > naive_ms.saturating_add(window) {
                break;
            }
            let before = if i == 0 {
                self.initial_offset_seconds
            } else {
                self.transitions[i - 1].1
            };
            let before_ms = i64::from(before) * 1000;
            let after_ms = i64::from(after) * 1000;
            let (lo, hi) = if after > before {
                // Gap: local times [T+before, T+after) do not exist.
                (transition_ms + before_ms, transition_ms + after_ms)
            } else {
                // Overlap: local times [T+after, T+before) occur twice.
                (transition_ms + after_ms, transition_ms + before_ms)
            };
            if naive_ms >= lo && naive_ms < hi {
                return naive_ms - before_ms;
            }
        }
        let offset = self.offset_at(naive_ms);
        let instant = naive_ms - i64::from(offset) * 1000;
        let offset2 = self.offset_at(instant);
        if offset2 != offset {
            naive_ms - i64::from(offset2) * 1000
        } else {
            instant
        }
    }
}

// ---------------------------------------------------------------------------
// org.json coercion
// ---------------------------------------------------------------------------

/// A JSON number as Android org.json stores it: Integer/Long when the
/// lexeme is an integer in range, Double otherwise. A lexeme whose Double
/// value is infinite is stored by Android's lenient literal reader as a
/// plain string, represented here as `None`.
enum JavaNumber {
    Long(i64),
    Double(f64),
}

fn java_number(raw: &str) -> Option<JavaNumber> {
    let bytes = raw.as_bytes();
    let digits_start = usize::from(matches!(bytes.first(), Some(b'-' | b'+')));
    let integer_lexeme =
        digits_start < bytes.len() && bytes[digits_start..].iter().all(u8::is_ascii_digit);
    if integer_lexeme {
        if let Ok(v) = raw.parse::<i64>() {
            return Some(JavaNumber::Long(v));
        }
    }
    match raw.parse::<f64>() {
        Ok(v) if v.is_finite() => Some(JavaNumber::Double(v)),
        _ => None,
    }
}

/// `Double.toString`: plain notation for `10^-3 <= |x| < 10^7`, scientific
/// `d.dddEexp` otherwise, always with a fraction digit. Digits are the
/// shortest round-trip form (Rust's `{:e}`), reformatted to Java's rules.
fn java_double_to_string(x: f64) -> String {
    if x.is_nan() {
        return "NaN".to_string();
    }
    if x.is_infinite() {
        return if x > 0.0 { "Infinity" } else { "-Infinity" }.to_string();
    }
    if x == 0.0 {
        return if x.is_sign_negative() { "-0.0" } else { "0.0" }.to_string();
    }
    let sci = format!("{:e}", x); // e.g. "-1.2345e7", "1e7", "5e-4"
    let (mantissa, exp) = sci.split_once('e').unwrap_or((&sci, "0"));
    let exp: i32 = exp.parse().unwrap_or(0);
    let (sign, mantissa) = match mantissa.strip_prefix('-') {
        Some(rest) => ("-", rest),
        None => ("", mantissa),
    };
    let digits: String = mantissa.chars().filter(|c| *c != '.').collect();
    let digits = digits.trim_end_matches('0');
    let digits = if digits.is_empty() { "0" } else { digits };
    if (-3..7).contains(&exp) {
        // Decimal point sits after exp+1 digits.
        let point = exp + 1;
        let mut out = String::from(sign);
        if point <= 0 {
            out.push_str("0.");
            for _ in 0..-point {
                out.push('0');
            }
            out.push_str(digits);
        } else if (point as usize) >= digits.len() {
            out.push_str(digits);
            for _ in 0..(point as usize - digits.len()) {
                out.push('0');
            }
            out.push_str(".0");
        } else {
            out.push_str(&digits[..point as usize]);
            out.push('.');
            out.push_str(&digits[point as usize..]);
        }
        out
    } else {
        let mut out = String::from(sign);
        out.push_str(&digits[..1]);
        out.push('.');
        if digits.len() > 1 {
            out.push_str(&digits[1..]);
        } else {
            out.push('0');
        }
        out.push('E');
        out.push_str(&exp.to_string());
        out
    }
}

/// `JSON.numberToString`, used when an object/array value is serialized:
/// like `Double.toString` but trailing fraction zeros are trimmed, so an
/// integral double writes as an integer.
fn java_number_to_json(raw: &str) -> String {
    match java_number(raw) {
        Some(JavaNumber::Long(v)) => v.to_string(),
        Some(JavaNumber::Double(v)) => {
            let text = java_double_to_string(v);
            if text.contains('.') && !text.contains('E') {
                let trimmed = text.trim_end_matches('0').trim_end_matches('.');
                if trimmed.is_empty() || trimmed == "-" {
                    "0".to_string()
                } else {
                    trimmed.to_string()
                }
            } else {
                text
            }
        }
        // Stored as a string by Android's literal reader: quoted.
        None => org_quote(raw),
    }
}

/// `JSONObject.quote`.
fn org_quote(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    let mut previous = '\0';
    for c in s.chars() {
        match c {
            '"' | '\\' => {
                out.push('\\');
                out.push(c);
            }
            '/' => {
                if previous == '<' {
                    out.push('\\');
                }
                out.push(c);
            }
            '\u{08}' => out.push_str("\\b"),
            '\u{0c}' => out.push_str("\\f"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\u{2028}' => out.push_str("\\u2028"),
            '\u{2029}' => out.push_str("\\u2029"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
        previous = c;
    }
    out.push('"');
    out
}

/// Serializing a value the way `JSONObject.toString()` / `JSONArray
/// .toString()` does. Object key order in org.json comes from a hash map
/// and is unspecified; insertion order is kept here, duplicate keys
/// collapse last-wins as they do in the map.
fn org_serialize(value: &Json) -> String {
    match value {
        Json::Null => "null".to_string(),
        Json::Bool(b) => b.to_string(),
        Json::Num(raw) => java_number_to_json(raw),
        Json::Str(s) => org_quote(s),
        Json::Arr(items) => {
            let parts: Vec<String> = items.iter().map(org_serialize).collect();
            format!("[{}]", parts.join(","))
        }
        Json::Obj(entries) => {
            let mut deduped: Vec<(&String, &Json)> = Vec::new();
            for (key, val) in entries {
                if let Some(slot) = deduped.iter_mut().find(|(k, _)| *k == key) {
                    slot.1 = val;
                } else {
                    deduped.push((key, val));
                }
            }
            let parts: Vec<String> = deduped
                .iter()
                .map(|(k, v)| format!("{}:{}", org_quote(k), org_serialize(v)))
                .collect();
            format!("{{{}}}", parts.join(","))
        }
    }
}

/// `String.valueOf(value)` for a present value, as `optString` returns it.
fn value_to_string(value: &Json) -> String {
    match value {
        Json::Str(s) => s.clone(),
        Json::Bool(b) => b.to_string(),
        Json::Null => "null".to_string(),
        Json::Num(raw) => match java_number(raw) {
            Some(JavaNumber::Long(v)) => v.to_string(),
            Some(JavaNumber::Double(v)) => java_double_to_string(v),
            None => raw.clone(),
        },
        Json::Arr(_) | Json::Obj(_) => org_serialize(value),
    }
}

/// `Double.parseDouble` for a string field: trims characters <= ' ',
/// accepts decimal and hex-float forms plus `NaN`/`Infinity` and an
/// optional `f`/`F`/`d`/`D` suffix.
fn java_parse_double(raw: &str) -> Option<f64> {
    let trimmed = raw.trim_matches(|c: char| c <= ' ');
    let (sign, rest) = match trimmed.strip_prefix('-') {
        Some(r) => (-1.0, r),
        None => (1.0, trimmed.strip_prefix('+').unwrap_or(trimmed)),
    };
    match rest {
        "NaN" => return Some(f64::NAN),
        "Infinity" => return Some(sign * f64::INFINITY),
        _ => {}
    }
    let body = rest.strip_suffix(['f', 'F', 'd', 'D']).unwrap_or(rest);
    if let Some(hex) = body.strip_prefix("0x").or_else(|| body.strip_prefix("0X")) {
        return parse_hex_float(hex).map(|v| sign * v);
    }
    if !is_java_decimal(body) {
        return None;
    }
    body.parse::<f64>().ok().map(|v| sign * v)
}

fn is_java_decimal(body: &str) -> bool {
    let bytes = body.as_bytes();
    let mut i = 0;
    let mut digits = 0;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
        digits += 1;
    }
    if i < bytes.len() && bytes[i] == b'.' {
        i += 1;
        while i < bytes.len() && bytes[i].is_ascii_digit() {
            i += 1;
            digits += 1;
        }
    }
    if digits == 0 {
        return false;
    }
    if i < bytes.len() && (bytes[i] == b'e' || bytes[i] == b'E') {
        i += 1;
        if i < bytes.len() && (bytes[i] == b'-' || bytes[i] == b'+') {
            i += 1;
        }
        let mut exp_digits = 0;
        while i < bytes.len() && bytes[i].is_ascii_digit() {
            i += 1;
            exp_digits += 1;
        }
        if exp_digits == 0 {
            return false;
        }
    }
    i == bytes.len()
}

fn parse_hex_float(hex: &str) -> Option<f64> {
    let (mantissa, exp) = hex.split_once(['p', 'P'])?;
    let exp: i32 = exp.parse().ok()?;
    let (int_part, frac_part) = match mantissa.split_once('.') {
        Some((a, b)) => (a, b),
        None => (mantissa, ""),
    };
    if int_part.is_empty() && frac_part.is_empty() {
        return None;
    }
    let mut value = 0.0f64;
    for c in int_part.chars() {
        value = value * 16.0 + f64::from(c.to_digit(16)?);
    }
    let mut place = 1.0 / 16.0;
    for c in frac_part.chars() {
        value += f64::from(c.to_digit(16)?) * place;
        place /= 16.0;
    }
    Some(value * 2f64.powi(exp))
}

/// Numeric coercion behind `optInt`/`optLong`: a JSON number, or a string
/// parsed Long-first then Double. Anything else is `None` (the fallback).
fn numeric_value(value: &Json) -> Option<JavaNumber> {
    match value {
        Json::Num(raw) => match java_number(raw) {
            Some(number) => Some(number),
            // Infinite-double lexeme: stored as a string by Android, so it
            // takes the string path (and saturates).
            None => java_parse_double(raw).map(JavaNumber::Double),
        },
        Json::Str(s) => {
            if let Ok(v) = s.parse::<i64>() {
                Some(JavaNumber::Long(v))
            } else {
                java_parse_double(s).map(JavaNumber::Double)
            }
        }
        _ => None,
    }
}

fn double_to_i32(v: f64) -> i32 {
    if v.is_nan() {
        0
    } else if v >= f64::from(i32::MAX) {
        i32::MAX
    } else if v <= f64::from(i32::MIN) {
        i32::MIN
    } else {
        v as i32
    }
}

fn double_to_i64(v: f64) -> i64 {
    if v.is_nan() {
        0
    } else if v >= 9.223_372_036_854_776e18 {
        i64::MAX
    } else if v <= -9.223_372_036_854_776e18 {
        i64::MIN
    } else {
        v as i64
    }
}

// Field accessors on a JSON object, mirroring JSONObject.opt*.

fn opt_string(obj: &Json, key: &str, fallback: &str) -> String {
    match obj.get(key) {
        Some(value) => value_to_string(value),
        None => fallback.to_string(),
    }
}

fn opt_int(obj: &Json, key: &str, fallback: i32) -> i32 {
    match obj.get(key).and_then(numeric_value) {
        Some(JavaNumber::Long(v)) => v as i32,
        Some(JavaNumber::Double(v)) => double_to_i32(v),
        None => fallback,
    }
}

fn opt_long(obj: &Json, key: &str, fallback: i64) -> i64 {
    match obj.get(key).and_then(numeric_value) {
        Some(JavaNumber::Long(v)) => v,
        Some(JavaNumber::Double(v)) => double_to_i64(v),
        None => fallback,
    }
}

fn opt_bool(obj: &Json, key: &str, fallback: bool) -> bool {
    match obj.get(key) {
        Some(Json::Bool(b)) => *b,
        Some(Json::Str(s)) if s.eq_ignore_ascii_case("true") => true,
        Some(Json::Str(s)) if s.eq_ignore_ascii_case("false") => false,
        _ => fallback,
    }
}

fn opt_array<'a>(obj: &'a Json, key: &str) -> Option<&'a [Json]> {
    match obj.get(key) {
        Some(Json::Arr(items)) => Some(items),
        _ => None,
    }
}

fn opt_object<'a>(obj: &'a Json, key: &str) -> Option<&'a Json> {
    match obj.get(key) {
        Some(value @ Json::Obj(_)) => Some(value),
        _ => None,
    }
}

/// The object items of an array, as the ApiServices' `mapNotNull {
/// optJSONObject(it) }` extraction produced: non-objects are skipped.
fn object_items(array: Option<&[Json]>) -> Vec<&Json> {
    array
        .map(|items| {
            items
                .iter()
                .filter(|item| matches!(item, Json::Obj(_)))
                .collect()
        })
        .unwrap_or_default()
}

/// `JSONArray.optString(index)` with the empty-string fallback.
fn array_opt_string(array: &[Json], index: usize) -> String {
    array.get(index).map(value_to_string).unwrap_or_default()
}

fn is_blank(s: &str) -> bool {
    // Kotlin Char.isWhitespace: Character.isWhitespace or isSpaceChar.
    s.chars()
        .all(|c| c.is_whitespace() || ('\u{1c}'..='\u{1f}').contains(&c))
}

fn non_empty(s: String) -> Option<String> {
    if s.is_empty() {
        None
    } else {
        Some(s)
    }
}

fn non_blank(s: String) -> Option<String> {
    if is_blank(&s) {
        None
    } else {
        Some(s)
    }
}

/// `GenreParser.joinValues`: trim, drop empties, dedupe case-insensitively
/// (Locale.ROOT lowercase) keeping the first spelling, join with `"; "`.
fn join_genre_values<'a>(values: impl Iterator<Item = &'a str>) -> Option<String> {
    let mut seen: Vec<String> = Vec::new();
    let mut distinct: Vec<&str> = Vec::new();
    for value in values {
        let trimmed =
            value.trim_matches(|c: char| c.is_whitespace() || ('\u{1c}'..='\u{1f}').contains(&c));
        if trimmed.is_empty() {
            continue;
        }
        let key = trimmed.to_lowercase();
        if !seen.contains(&key) {
            seen.push(key);
            distinct.push(trimmed);
        }
    }
    if distinct.is_empty() {
        None
    } else {
        Some(distinct.join("; "))
    }
}

// ---------------------------------------------------------------------------
// Timestamps: OffsetDateTime.parse, then LocalDateTime.parse in the system
// zone. Jellyfin's fallback first cuts the string at the first '.', which
// drops fractional seconds (and anything after them).
// ---------------------------------------------------------------------------

fn days_from_civil(year: i64, month: u32, day: u32) -> i64 {
    let y = if month <= 2 { year - 1 } else { year };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = if month > 2 { month - 3 } else { month + 9 } as i64;
    let doy = (153 * mp + 2) / 5 + i64::from(day) - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

fn days_in_month(year: i64, month: u32) -> u32 {
    match month {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 => {
            if (year % 4 == 0 && year % 100 != 0) || year % 400 == 0 {
                29
            } else {
                28
            }
        }
        _ => 0,
    }
}

struct DateTimeParts {
    naive_ms: i64,
    offset_seconds: Option<i64>,
}

/// ISO local date-time with an optional offset, the shapes
/// `OffsetDateTime.parse` / `LocalDateTime.parse` accept:
/// `yyyy-MM-dd'T'HH:mm[:ss[.fraction]]` plus `Z` or `±HH[:mm[:ss]]`
/// (the colon-less `±HHmm[ss]` offset is also accepted; java.time's
/// ISO offset pattern takes it too). Anything else is `None`, and the
/// caller reports epoch 0 exactly as the Kotlin catch blocks did.
fn parse_iso_date_time(s: &str, allow_offset: bool) -> Option<DateTimeParts> {
    let bytes = s.as_bytes();
    let mut pos = 0usize;
    let take_digits = |pos: &mut usize, count: usize| -> Option<i64> {
        let slice = bytes.get(*pos..*pos + count)?;
        if !slice.iter().all(u8::is_ascii_digit) {
            return None;
        }
        *pos += count;
        std::str::from_utf8(slice).ok()?.parse().ok()
    };
    let expect = |pos: &mut usize, byte: u8| -> Option<()> {
        if bytes.get(*pos) == Some(&byte) {
            *pos += 1;
            Some(())
        } else {
            None
        }
    };

    // Year: exactly four digits, or a sign plus 4..=10 digits.
    let sign = match bytes.first() {
        Some(b'-') => {
            pos = 1;
            -1i64
        }
        Some(b'+') => {
            pos = 1;
            1
        }
        _ => 1,
    };
    let year_start = pos;
    while bytes.get(pos).is_some_and(u8::is_ascii_digit) {
        pos += 1;
    }
    let year_digits = pos - year_start;
    if sign == 1 && year_start == 0 && year_digits != 4 {
        return None;
    }
    if !(4..=10).contains(&year_digits) {
        return None;
    }
    let year: i64 = sign
        * std::str::from_utf8(&bytes[year_start..pos])
            .ok()?
            .parse::<i64>()
            .ok()?;
    expect(&mut pos, b'-')?;
    let month = take_digits(&mut pos, 2)? as u32;
    expect(&mut pos, b'-')?;
    let day = take_digits(&mut pos, 2)? as u32;
    if !(1..=12).contains(&month) || day < 1 || day > days_in_month(year, month) {
        return None;
    }
    expect(&mut pos, b'T')?;
    let hour = take_digits(&mut pos, 2)?;
    expect(&mut pos, b':')?;
    let minute = take_digits(&mut pos, 2)?;
    let mut second = 0i64;
    let mut fraction_ms = 0i64;
    if bytes.get(pos) == Some(&b':') {
        pos += 1;
        second = take_digits(&mut pos, 2)?;
        if bytes.get(pos) == Some(&b'.') {
            pos += 1;
            let frac_start = pos;
            while bytes.get(pos).is_some_and(u8::is_ascii_digit) {
                pos += 1;
            }
            let frac_len = pos - frac_start;
            if frac_len == 0 || frac_len > 9 {
                return None;
            }
            let frac: i64 = std::str::from_utf8(&bytes[frac_start..pos])
                .ok()?
                .parse()
                .ok()?;
            // Nanoseconds truncated to milliseconds, as toEpochMilli does.
            fraction_ms = frac * 10i64.pow(9 - frac_len as u32) / 1_000_000;
        }
    }
    if hour > 23 || minute > 59 || second > 59 {
        return None;
    }
    let days = days_from_civil(year, month, day);
    let naive_ms = days
        .checked_mul(86_400_000)?
        .checked_add((hour * 3600 + minute * 60 + second) * 1000 + fraction_ms)?;

    if pos == bytes.len() {
        return if allow_offset {
            None // OffsetDateTime.parse requires the offset.
        } else {
            Some(DateTimeParts {
                naive_ms,
                offset_seconds: None,
            })
        };
    }
    if !allow_offset {
        return None;
    }
    let offset_seconds = if bytes.get(pos) == Some(&b'Z') {
        pos += 1;
        0
    } else {
        let offset_sign = match bytes.get(pos) {
            Some(b'-') => -1i64,
            Some(b'+') => 1,
            _ => return None,
        };
        pos += 1;
        let offset_hour = take_digits(&mut pos, 2)?;
        let mut offset_minute = 0i64;
        let mut offset_second = 0i64;
        if bytes.get(pos) == Some(&b':') {
            pos += 1;
            offset_minute = take_digits(&mut pos, 2)?;
            if bytes.get(pos) == Some(&b':') {
                pos += 1;
                offset_second = take_digits(&mut pos, 2)?;
            }
        } else if bytes.get(pos).is_some_and(u8::is_ascii_digit) {
            offset_minute = take_digits(&mut pos, 2)?;
            if bytes.get(pos).is_some_and(u8::is_ascii_digit) {
                offset_second = take_digits(&mut pos, 2)?;
            }
        }
        if offset_hour > 18 || offset_minute > 59 || offset_second > 59 {
            return None;
        }
        let total = offset_hour * 3600 + offset_minute * 60 + offset_second;
        if total > 18 * 3600 {
            return None;
        }
        offset_sign * total
    };
    if pos != bytes.len() {
        return None;
    }
    Some(DateTimeParts {
        naive_ms,
        offset_seconds: Some(offset_seconds),
    })
}

fn parse_timestamp(timestamp: &str, zone: &ZoneTable, jellyfin: bool) -> i64 {
    if is_blank(timestamp) {
        return 0;
    }
    if let Some(parts) = parse_iso_date_time(timestamp, true) {
        if let Some(offset) = parts.offset_seconds {
            // toEpochMilli throws on overflow; the Kotlin catch reports 0.
            return parts.naive_ms.checked_sub(offset * 1000).unwrap_or(0);
        }
    }
    let local = if jellyfin {
        timestamp.split('.').next().unwrap_or(timestamp)
    } else {
        timestamp
    };
    match parse_iso_date_time(local, false) {
        Some(parts) => zone.local_to_epoch_ms(parts.naive_ms),
        None => 0,
    }
}

// ---------------------------------------------------------------------------
// Record writers. Field order mirrors the Kotlin model constructors; the
// Kotlin decoders in CoreEngines read the same order.
// ---------------------------------------------------------------------------

fn write_opt_i32(w: &mut Writer, value: Option<i32>) {
    match value {
        Some(v) => {
            w.bool(true);
            w.i32(v);
        }
        None => w.bool(false),
    }
}

fn write_opt_i64(w: &mut Writer, value: Option<i64>) {
    match value {
        Some(v) => {
            w.bool(true);
            w.i64(v);
        }
        None => w.bool(false),
    }
}

/// Writes the page header (raw object count before record mapping, server
/// total) and the record count. `None` over the record cap fails closed.
fn write_header(w: &mut Writer, raw_count: usize, total_count: i32, records: usize) -> Option<()> {
    if records > MAX_RECORDS || raw_count > MAX_RECORDS {
        return None;
    }
    w.i32(raw_count as i32);
    w.i32(total_count);
    w.u32(records as u32);
    Some(())
}

// ---------------------------------------------------------------------------
// Navidrome / Subsonic
// ---------------------------------------------------------------------------

/// OpenSubsonic `genres: [{"name": ...}]` wins over the legacy single
/// `genre` string.
fn navidrome_genre(json: &Json) -> Option<String> {
    let names: Vec<String> = opt_array(json, "genres")
        .map(|array| {
            array
                .iter()
                .enumerate()
                .map(|(index, item)| match item {
                    Json::Obj(_) => opt_string(item, "name", ""),
                    _ => array_opt_string(array, index),
                })
                .collect()
        })
        .unwrap_or_default();
    join_genre_values(names.iter().map(String::as_str))
        .or_else(|| non_empty(opt_string(json, "genre", "")))
}

fn write_navidrome_folder(w: &mut Writer, json: &Json) {
    w.string(&opt_string(json, "id", ""));
    w.string(&opt_string(json, "name", "Unknown Folder"));
}

fn write_navidrome_artist(w: &mut Writer, json: &Json) {
    w.string(&opt_string(json, "id", ""));
    w.string(&opt_string(json, "name", "Unknown Artist"));
    w.opt_string(&non_empty(opt_string(json, "coverArt", "")));
    w.i32(opt_int(json, "albumCount", 0));
    w.opt_string(&non_empty(opt_string(json, "artistImageUrl", "")));
}

fn write_navidrome_album(w: &mut Writer, json: &Json) {
    w.string(&opt_string(json, "id", ""));
    w.string(&opt_string(json, "name", "Unknown Album"));
    w.string(&opt_string(json, "artist", "Unknown Artist"));
    w.opt_string(&non_empty(opt_string(json, "artistId", "")));
    w.opt_string(&non_empty(opt_string(json, "coverArt", "")));
    w.i32(opt_int(json, "songCount", 0));
    // Wrapping multiply, as Kotlin Long arithmetic does.
    w.i64(opt_long(json, "duration", 0).wrapping_mul(1000));
    w.i32(opt_int(json, "playCount", 0));
    w.i32(opt_int(json, "year", 0));
    w.opt_string(&navidrome_genre(json));
}

fn write_navidrome_song(w: &mut Writer, json: &Json, zone: &ZoneTable) {
    w.string(&opt_string(json, "id", ""));
    let title_fallback = opt_string(json, "name", "Unknown Title");
    w.string(&opt_string(json, "title", &title_fallback));
    w.string(&opt_string(json, "artist", "Unknown Artist"));
    w.opt_string(&non_empty(opt_string(json, "artistId", "")));
    w.opt_string(&non_empty(opt_string(json, "albumArtist", "")));
    w.string(&opt_string(json, "album", "Unknown Album"));
    w.opt_string(&non_empty(opt_string(json, "albumId", "")));
    w.opt_string(&non_empty(opt_string(json, "coverArt", "")));
    w.i64(opt_long(json, "duration", 0).wrapping_mul(1000));
    w.i32(opt_int(json, "track", 0));
    w.i32(opt_int(json, "discNumber", 0));
    w.i32(opt_int(json, "year", 0));
    w.opt_string(&navidrome_genre(json));
    let bit_rate = opt_int(json, "bitRate", 0);
    write_opt_i32(w, if bit_rate > 0 { Some(bit_rate) } else { None });
    w.opt_string(&non_empty(opt_string(json, "contentType", "")));
    w.opt_string(&non_empty(opt_string(json, "suffix", "")));
    w.string(&opt_string(json, "path", ""));
    let size = opt_long(json, "size", 0);
    write_opt_i64(w, if size > 0 { Some(size) } else { None });
    w.i32(opt_int(json, "playCount", 0));
    w.i64(parse_timestamp(
        &opt_string(json, "created", ""),
        zone,
        false,
    ));
}

fn write_navidrome_playlist(w: &mut Writer, json: &Json, zone: &ZoneTable) {
    w.string(&opt_string(json, "id", ""));
    let name_fallback = opt_string(json, "title", "Unknown Playlist");
    w.string(&opt_string(json, "name", &name_fallback));
    w.opt_string(&non_empty(opt_string(json, "comment", "")));
    w.opt_string(&non_empty(opt_string(json, "owner", "")));
    let entry_count = opt_int(json, "entryCount", 0);
    w.i32(opt_int(json, "songCount", entry_count));
    w.i64(opt_long(json, "duration", 0).wrapping_mul(1000));
    w.opt_string(&non_empty(opt_string(json, "coverArt", "")));
    w.bool(opt_bool(json, "public", false));
    w.i64(parse_timestamp(
        &opt_string(json, "created", ""),
        zone,
        false,
    ));
    w.i64(parse_timestamp(
        &opt_string(json, "changed", ""),
        zone,
        false,
    ));
}

enum NavidromeEnvelope<'a> {
    Ok(&'a Json),
    ApiError(i32, String),
}

/// Validates the `subsonic-response` envelope. `None` is an invalid body
/// (not a JSON object, no envelope object); a `status != "ok"` envelope is
/// an API error carrying the server code/message, which Kotlin needs for
/// the token-to-password auth fallback on error 41.
fn navidrome_envelope(root: &Json) -> Option<NavidromeEnvelope<'_>> {
    if !matches!(root, Json::Obj(_)) {
        return None;
    }
    let response = opt_object(root, "subsonic-response")?;
    if opt_string(response, "status", "failed") != "ok" {
        let (code, message) = match opt_object(response, "error") {
            Some(error) => (
                opt_int(error, "code", -1),
                opt_string(error, "message", "Unknown error"),
            ),
            None => (-1, "Unknown error".to_string()),
        };
        return Some(NavidromeEnvelope::ApiError(code, message));
    }
    Some(NavidromeEnvelope::Ok(response))
}

/// Op 36: one Navidrome response body. Output tag 0 = ok payload, 1 = API
/// error (code, message). `None` = invalid body; Kotlin fails the call.
pub(crate) fn navidrome(r: &mut Reader) -> Option<Vec<u8>> {
    let kind = r.u8()?;
    let zone = ZoneTable::read(r)?;
    let raw = r.string()?;
    let root = parse_json(&raw)?;
    let response = match navidrome_envelope(&root)? {
        NavidromeEnvelope::ApiError(code, message) => {
            let mut w = Writer::default();
            w.u8(1);
            w.i32(code);
            w.string(&message);
            return Some(w.buf);
        }
        NavidromeEnvelope::Ok(response) => response,
    };
    let mut w = Writer::default();
    w.u8(0);
    match kind {
        NAVI_STATUS => {
            write_header(&mut w, 0, 0, 0)?;
        }
        NAVI_FOLDERS => {
            let folders = object_items(
                opt_object(response, "musicFolders")
                    .and_then(|container| opt_array(container, "musicFolder")),
            );
            write_header(&mut w, folders.len(), 0, folders.len())?;
            for folder in folders {
                write_navidrome_folder(&mut w, folder);
            }
        }
        NAVI_ARTISTS => {
            // getArtists nests artists under index buckets; flatten them.
            let mut artists: Vec<&Json> = Vec::new();
            let indexes = object_items(
                opt_object(response, "artists").and_then(|container| opt_array(container, "index")),
            );
            for index in indexes {
                artists.extend(object_items(opt_array(index, "artist")));
            }
            write_header(&mut w, artists.len(), 0, artists.len())?;
            for artist in artists {
                write_navidrome_artist(&mut w, artist);
            }
        }
        NAVI_ALBUMS => {
            let albums = object_items(
                opt_object(response, "albumList2")
                    .and_then(|container| opt_array(container, "album")),
            );
            write_header(&mut w, albums.len(), 0, albums.len())?;
            for album in albums {
                write_navidrome_album(&mut w, album);
            }
        }
        NAVI_ALBUM_SONGS => {
            let songs = object_items(
                opt_object(response, "album").and_then(|album| opt_array(album, "song")),
            );
            write_header(&mut w, songs.len(), 0, songs.len())?;
            for song in songs {
                write_navidrome_song(&mut w, song, &zone);
            }
        }
        NAVI_PLAYLISTS => {
            let playlists = match opt_object(response, "playlists")
                .and_then(|container| opt_array(container, "playlist"))
            {
                Some(array) => object_items(Some(array)),
                // Some servers put the array at the envelope top level.
                None => object_items(opt_array(response, "playlist")),
            };
            write_header(&mut w, playlists.len(), 0, playlists.len())?;
            for playlist in playlists {
                write_navidrome_playlist(&mut w, playlist, &zone);
            }
        }
        NAVI_PLAYLIST_DETAIL => {
            let empty = Json::Obj(Vec::new());
            let playlist = opt_object(response, "playlist").unwrap_or(&empty);
            let entries = match opt_array(playlist, "entry") {
                Some(array) => object_items(Some(array)),
                None => object_items(opt_array(playlist, "song")),
            };
            write_header(&mut w, entries.len(), 0, entries.len())?;
            write_navidrome_playlist(&mut w, playlist, &zone);
            for song in entries {
                write_navidrome_song(&mut w, song, &zone);
            }
        }
        NAVI_SEARCH => {
            let empty = Json::Obj(Vec::new());
            let result = opt_object(response, "searchResult3").unwrap_or(&empty);
            let artists = object_items(opt_array(result, "artist"));
            let albums = object_items(opt_array(result, "album"));
            let songs = object_items(opt_array(result, "song"));
            let raw_count = artists.len() + albums.len() + songs.len();
            write_header(&mut w, raw_count, 0, raw_count)?;
            w.u32(artists.len() as u32);
            for artist in artists {
                write_navidrome_artist(&mut w, artist);
            }
            w.u32(albums.len() as u32);
            for album in albums {
                write_navidrome_album(&mut w, album);
            }
            w.u32(songs.len() as u32);
            for song in songs {
                write_navidrome_song(&mut w, song, &zone);
            }
        }
        NAVI_LYRICS => {
            write_header(&mut w, 0, 0, 0)?;
            let lyrics = opt_object(response, "lyrics")
                .map(|obj| opt_string(obj, "value", ""))
                .unwrap_or_default();
            w.string(&lyrics);
        }
        NAVI_STRUCTURED_LYRICS => {
            write_header(&mut w, 0, 0, 0)?;
            let lines = opt_object(response, "lyricsList")
                .and_then(|list| opt_array(list, "structuredLyrics"))
                .and_then(|array| array.first())
                .and_then(|first| match first {
                    Json::Obj(_) => opt_array(first, "line"),
                    _ => None,
                });
            let text = match lines {
                Some(lines) if !lines.is_empty() => lines
                    .iter()
                    .filter_map(|line| match line {
                        Json::Obj(_) => Some(opt_string(line, "value", "")),
                        _ => None,
                    })
                    .collect::<Vec<_>>()
                    .join("\n"),
                _ => String::new(),
            };
            w.string(&text);
        }
        NAVI_ARTIST_DETAIL => {
            let artist = opt_object(response, "artist");
            let albums = object_items(artist.and_then(|obj| opt_array(obj, "album")));
            write_header(&mut w, albums.len(), 0, albums.len())?;
            w.bool(artist.is_some());
            if let Some(artist) = artist {
                write_navidrome_artist(&mut w, artist);
            }
            for album in albums {
                write_navidrome_album(&mut w, album);
            }
        }
        NAVI_SONG => {
            let song = opt_object(response, "song");
            write_header(&mut w, usize::from(song.is_some()), 0, 0)?;
            w.bool(song.is_some());
            if let Some(song) = song {
                write_navidrome_song(&mut w, song, &zone);
            }
        }
        _ => return None,
    }
    Some(w.buf)
}

// ---------------------------------------------------------------------------
// Jellyfin
// ---------------------------------------------------------------------------

fn jellyfin_genre(json: &Json) -> Option<String> {
    let names: Vec<String> = opt_array(json, "Genres")
        .map(|array| {
            array
                .iter()
                .enumerate()
                .map(|(index, _)| array_opt_string(array, index))
                .collect()
        })
        .unwrap_or_default();
    join_genre_values(names.iter().map(String::as_str))
}

fn container_to_mime_type(container: &str) -> Option<String> {
    if is_blank(container) {
        return None;
    }
    let mime = match container.to_lowercase().as_str() {
        "mp3" => "audio/mpeg",
        "flac" => "audio/flac",
        "ogg" | "oga" => "audio/ogg",
        "m4a" | "mp4" | "aac" => "audio/mp4",
        "wav" => "audio/wav",
        "wma" => "audio/x-ms-wma",
        "opus" => "audio/opus",
        "webm" => "audio/webm",
        _ => return Some(format!("audio/{container}")),
    };
    Some(mime.to_string())
}

fn write_jellyfin_song(w: &mut Writer, json: &Json) {
    let artist_names: Vec<String> = opt_array(json, "Artists")
        .map(|array| {
            array
                .iter()
                .enumerate()
                .filter_map(|(index, _)| non_blank(array_opt_string(array, index)))
                .collect()
        })
        .unwrap_or_default();
    let album_artist = non_blank(opt_string(json, "AlbumArtist", ""));
    let joined_artists = artist_names.join(", ");
    let artist = if is_blank(&joined_artists) {
        album_artist
            .clone()
            .unwrap_or_else(|| "Unknown Artist".to_string())
    } else {
        joined_artists
    };
    let artist_id = opt_array(json, "ArtistItems").and_then(|array| {
        array.iter().find_map(|item| match item {
            Json::Obj(_) => Some(opt_string(item, "Id", "")),
            _ => None,
        })
    });
    let first_source = opt_array(json, "MediaSources")
        .and_then(|array| array.first())
        .filter(|item| matches!(item, Json::Obj(_)));

    w.string(&opt_string(json, "Id", ""));
    w.string(&opt_string(json, "Name", "Unknown Title"));
    w.string(&artist);
    w.opt_string(&artist_id);
    w.opt_string(&album_artist);
    w.string(&opt_string(json, "Album", "Unknown Album"));
    w.opt_string(&non_blank(opt_string(json, "AlbumId", "")));
    // RunTimeTicks are 100ns units; truncating division, as Kotlin Long /.
    w.i64(opt_long(json, "RunTimeTicks", 0) / 10_000);
    w.i32(opt_int(json, "IndexNumber", 0));
    w.i32(opt_int(json, "ParentIndexNumber", 0));
    w.i32(opt_int(json, "ProductionYear", 0));
    w.opt_string(&jellyfin_genre(json));
    // A present source with no Bitrate reads 0 (optInt default), not null.
    write_opt_i32(
        w,
        first_source.map(|source| opt_int(source, "Bitrate", 0) / 1000),
    );
    w.opt_string(
        &first_source
            .and_then(|source| container_to_mime_type(&opt_string(source, "Container", ""))),
    );
    let path = match first_source {
        Some(source) => opt_string(source, "Path", ""),
        None => opt_string(json, "Path", ""),
    };
    w.string(&path);
    write_opt_i64(w, first_source.map(|source| opt_long(source, "Size", 0)));
    let play_count = opt_object(json, "UserData")
        .map(|user_data| opt_int(user_data, "PlayCount", 0))
        .unwrap_or(0);
    w.i32(play_count);
}

fn write_jellyfin_album(w: &mut Writer, json: &Json) {
    w.string(&opt_string(json, "Id", ""));
    w.string(&opt_string(json, "Name", "Unknown Album"));
    w.string(&opt_string(json, "AlbumArtist", "Unknown Artist"));
    let artist_id = opt_array(json, "ArtistItems")
        .and_then(|array| array.first())
        .and_then(|first| match first {
            Json::Obj(_) => Some(opt_string(first, "Id", "")),
            _ => None,
        });
    w.opt_string(&artist_id);
    let song_count = opt_int(json, "SongCount", 0);
    w.i32(opt_int(json, "ChildCount", song_count));
    w.i64(opt_long(json, "RunTimeTicks", 0) / 10_000);
    w.i32(opt_int(json, "ProductionYear", 0));
    w.opt_string(&jellyfin_genre(json));
}

fn write_jellyfin_artist(w: &mut Writer, json: &Json) {
    w.string(&opt_string(json, "Id", ""));
    w.string(&opt_string(json, "Name", "Unknown Artist"));
    w.i32(opt_int(json, "AlbumCount", 0));
}

fn write_jellyfin_library(w: &mut Writer, json: &Json) {
    w.string(&opt_string(json, "Id", ""));
    w.string(&opt_string(json, "Name", "Unknown Library"));
    w.opt_string(&non_blank(opt_string(json, "CollectionType", "")));
}

fn write_jellyfin_playlist(w: &mut Writer, json: &Json, zone: &ZoneTable) {
    w.string(&opt_string(json, "Id", ""));
    w.string(&opt_string(json, "Name", "Unknown Playlist"));
    let song_count = opt_int(json, "SongCount", 0);
    w.i32(opt_int(json, "ChildCount", song_count));
    w.i64(opt_long(json, "RunTimeTicks", 0) / 10_000);
    w.i64(parse_timestamp(
        &opt_string(json, "DateCreated", ""),
        zone,
        true,
    ));
    let created_fallback = opt_string(json, "DateCreated", "");
    w.i64(parse_timestamp(
        &opt_string(json, "DateLastMediaAdded", &created_fallback),
        zone,
        true,
    ));
}

/// Since Jellyfin 10.10 playlists can hold mixed content, so audio
/// playlists are frequently reported with an empty or `Unknown`
/// MediaType. Only playlists that explicitly declare another media type
/// are rejected.
fn is_audio_playlist(json: &Json) -> bool {
    match non_blank(opt_string(json, "MediaType", "")) {
        None => true,
        Some(media_type) => {
            media_type.eq_ignore_ascii_case("Audio") || media_type.eq_ignore_ascii_case("Unknown")
        }
    }
}

/// Playlist children are concrete media items, so anything that does not
/// declare itself audio is skipped rather than persisted as a song.
fn is_audio_item(json: &Json) -> bool {
    opt_string(json, "MediaType", "").eq_ignore_ascii_case("Audio")
        || opt_string(json, "Type", "").eq_ignore_ascii_case("Audio")
}

/// Op 37: one Jellyfin response body. `None` = invalid body (not a JSON
/// object); Kotlin fails the call instead of succeeding with an empty list.
pub(crate) fn jellyfin(r: &mut Reader) -> Option<Vec<u8>> {
    let kind = r.u8()?;
    let zone = ZoneTable::read(r)?;
    let raw = r.string()?;
    let root = parse_json(&raw)?;
    if !matches!(root, Json::Obj(_)) {
        return None;
    }
    let mut w = Writer::default();
    match kind {
        JELLY_LIBRARIES | JELLY_SONGS | JELLY_ALBUMS | JELLY_ARTISTS | JELLY_PLAYLISTS
        | JELLY_PLAYLIST_SONGS => {
            let items = object_items(opt_array(&root, "Items"));
            let total_count = opt_int(&root, "TotalRecordCount", 0);
            // The raw count is what the old code paged and guarded on: the
            // object items after the audio filter, before record mapping.
            let kept: Vec<&Json> = match kind {
                JELLY_PLAYLISTS => items
                    .into_iter()
                    .filter(|item| is_audio_playlist(item))
                    .collect(),
                JELLY_PLAYLIST_SONGS => items
                    .into_iter()
                    .filter(|item| is_audio_item(item))
                    .collect(),
                _ => items,
            };
            write_header(&mut w, kept.len(), total_count, kept.len())?;
            for item in kept {
                match kind {
                    JELLY_LIBRARIES => write_jellyfin_library(&mut w, item),
                    JELLY_SONGS | JELLY_PLAYLIST_SONGS => write_jellyfin_song(&mut w, item),
                    JELLY_ALBUMS => write_jellyfin_album(&mut w, item),
                    JELLY_ARTISTS => write_jellyfin_artist(&mut w, item),
                    _ => write_jellyfin_playlist(&mut w, item, &zone),
                }
            }
        }
        JELLY_LYRICS => {
            write_header(&mut w, 0, 0, 0)?;
            let mut text = String::new();
            if let Some(lines) = opt_array(&root, "Lyrics") {
                for line in lines {
                    if let Json::Obj(_) = line {
                        let line_text = opt_string(line, "Text", "");
                        if !is_blank(&line_text) {
                            text.push_str(&line_text);
                            text.push('\n');
                        }
                    }
                }
            }
            // Kotlin String.trim: whitespace (Char.isWhitespace) both ends.
            let trimmed = text
                .trim_matches(|c: char| c.is_whitespace() || ('\u{1c}'..='\u{1f}').contains(&c));
            w.string(trimmed);
        }
        _ => return None,
    }
    Some(w.buf)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn zone_fixed(offset_seconds: i32) -> ZoneTable {
        ZoneTable {
            initial_offset_seconds: offset_seconds,
            transitions: Vec::new(),
        }
    }

    fn input(kind: u8, zone: &ZoneTable, body: &str) -> Vec<u8> {
        let mut w = Writer::default();
        w.u8(kind);
        w.i32(zone.initial_offset_seconds);
        w.u32(zone.transitions.len() as u32);
        for (ms, offset) in &zone.transitions {
            w.i64(*ms);
            w.i32(*offset);
        }
        w.string(body);
        w.buf
    }

    fn navi(kind: u8, body: &str) -> Vec<u8> {
        let zone = zone_fixed(12_600); // Asia/Tehran, no DST.
        navidrome(&mut Reader::new(&input(kind, &zone, body))).expect("navidrome parse")
    }

    fn jelly(kind: u8, body: &str) -> Vec<u8> {
        let zone = zone_fixed(12_600);
        jellyfin(&mut Reader::new(&input(kind, &zone, body))).expect("jellyfin parse")
    }

    /// Skips tag (Navidrome) + header; returns (reader, raw, total, count).
    fn navi_records(out: &[u8]) -> (Reader<'_>, i32, i32, u32) {
        let mut r = Reader::new(out);
        assert_eq!(r.u8(), Some(0));
        let raw = r.i32().unwrap();
        let total = r.i32().unwrap();
        let count = r.u32().unwrap();
        (r, raw, total, count)
    }

    fn jelly_records(out: &[u8]) -> (Reader<'_>, i32, i32, u32) {
        let mut r = Reader::new(out);
        let raw = r.i32().unwrap();
        let total = r.i32().unwrap();
        let count = r.u32().unwrap();
        (r, raw, total, count)
    }

    fn read_navi_song(r: &mut Reader) -> Vec<String> {
        // id, title, artist for the assertions that need them; the rest is
        // consumed in field order and spot-checked by dedicated tests.
        let id = r.string().unwrap();
        let title = r.string().unwrap();
        let artist = r.string().unwrap();
        r.opt_string().unwrap();
        r.opt_string().unwrap();
        let album = r.string().unwrap();
        r.opt_string().unwrap();
        r.opt_string().unwrap();
        let duration = r.i64().unwrap();
        let track = r.i32().unwrap();
        let disc = r.i32().unwrap();
        let year = r.i32().unwrap();
        let genre = r.opt_string().unwrap().unwrap_or_default();
        let bit_rate = if r.bool().unwrap() {
            r.i32().unwrap().to_string()
        } else {
            String::new()
        };
        r.opt_string().unwrap();
        r.opt_string().unwrap();
        r.string().unwrap();
        if r.bool().unwrap() {
            r.i64().unwrap();
        }
        r.i32().unwrap();
        let created = r.i64().unwrap();
        vec![
            id,
            title,
            artist,
            album,
            duration.to_string(),
            track.to_string(),
            disc.to_string(),
            year.to_string(),
            genre,
            bit_rate,
            created.to_string(),
        ]
    }

    #[test]
    fn navidrome_song_golden_opensubsonic_genres() {
        let body = r#"{"subsonic-response":{"status":"ok","album":{"song":[
            {"id":"s1","title":"Track","artist":"Artist","artistId":"a1",
             "album":"Album","albumId":"al1","coverArt":"c1","duration":180,
             "track":3,"discNumber":2,"year":2024,"genre":"House",
             "genres":[{"name":"House"},{"name":"Electronic"},{"name":"house"}],
             "bitRate":320,"contentType":"audio/mpeg","suffix":"mp3",
             "path":"a/b.mp3","size":12345,"playCount":7,
             "created":"2024-03-15T10:20:30.123Z"}
        ]}}}"#;
        let out = navi(NAVI_ALBUM_SONGS, body);
        let (mut r, raw, _, count) = navi_records(&out);
        assert_eq!((raw, count), (1, 1));
        let song = read_navi_song(&mut r);
        assert_eq!(song[0], "s1");
        assert_eq!(song[1], "Track");
        assert_eq!(song[4], "180000");
        assert_eq!(song[5], "3");
        assert_eq!(song[6], "2");
        assert_eq!(song[8], "House; Electronic");
        assert_eq!(song[9], "320");
        assert_eq!(song[10], "1710498030123");
    }

    #[test]
    fn navidrome_legacy_genre_and_empty_genres_list() {
        let body = r#"{"subsonic-response":{"status":"ok","albumList2":{"album":[
            {"id":"1","name":"A","artist":"X","genre":"Jazz"},
            {"id":"2","name":"B","artist":"X","genre":"Jazz","genres":[]},
            {"id":"3","name":"C","artist":"X"},
            {"id":"4","name":"D","artist":"X","genre":" ","genres":[{"name":"  "}]}
        ]}}}"#;
        let out = navi(NAVI_ALBUMS, body);
        let (mut r, raw, _, count) = navi_records(&out);
        assert_eq!((raw, count), (4, 4));
        let mut genres = Vec::new();
        for _ in 0..4 {
            r.string().unwrap();
            r.string().unwrap();
            r.string().unwrap();
            r.opt_string().unwrap();
            r.opt_string().unwrap();
            r.i32().unwrap();
            r.i64().unwrap();
            r.i32().unwrap();
            r.i32().unwrap();
            genres.push(r.opt_string().unwrap());
        }
        assert_eq!(genres[0].as_deref(), Some("Jazz"));
        assert_eq!(genres[1].as_deref(), Some("Jazz"));
        assert_eq!(genres[2], None);
        // Blank genre names join to nothing; the legacy single space is
        // kept because the old code checked isNotEmpty, not isNotBlank.
        assert_eq!(genres[3].as_deref(), Some(" "));
    }

    #[test]
    fn navidrome_envelope_errors_and_invalid_bodies() {
        let zone = zone_fixed(0);
        // Error 41 must surface with its code for the auth fallback.
        let body = r#"{"subsonic-response":{"status":"failed","error":{"code":41,"message":"Token auth not supported"}}}"#;
        let out = navidrome(&mut Reader::new(&input(NAVI_STATUS, &zone, body))).unwrap();
        let mut r = Reader::new(&out);
        assert_eq!(r.u8(), Some(1));
        assert_eq!(r.i32(), Some(41));
        assert_eq!(r.string().as_deref(), Some("Token auth not supported"));
        // Missing status defaults to failed, missing error to -1/Unknown.
        let out = navi(NAVI_STATUS, r#"{"subsonic-response":{}}"#);
        let mut r = Reader::new(&out);
        assert_eq!(r.u8(), Some(1));
        assert_eq!(r.i32(), Some(-1));
        // Invalid bodies are None (Kotlin failure), never empty success.
        for bad in ["", "not json", "[]", "{}", r#"{"subsonic-response":"ok"}"#] {
            assert!(
                navidrome(&mut Reader::new(&input(NAVI_PLAYLISTS, &zone, bad))).is_none(),
                "body {bad:?} must fail"
            );
        }
        // A valid envelope with no container is an empty success, as before.
        let out = navi(NAVI_PLAYLISTS, r#"{"subsonic-response":{"status":"ok"}}"#);
        let (_, raw, _, count) = navi_records(&out);
        assert_eq!((raw, count), (0, 0));
        // Single object instead of an array: optJSONArray returned null.
        let out = navi(
            NAVI_PLAYLISTS,
            r#"{"subsonic-response":{"status":"ok","playlists":{"playlist":{"id":"p1"}}}}"#,
        );
        let (_, raw, _, count) = navi_records(&out);
        assert_eq!((raw, count), (0, 0));
    }

    #[test]
    fn navidrome_playlists_top_level_fallback_and_detail() {
        let body = r#"{"subsonic-response":{"status":"ok","playlist":[
            {"id":"p1","name":"Mix","entryCount":5,"duration":60,"public":"true",
             "created":"2024-03-15T10:20:30+03:30","changed":"bad"}
        ]}}"#;
        let out = navi(NAVI_PLAYLISTS, body);
        let (mut r, raw, _, count) = navi_records(&out);
        assert_eq!((raw, count), (1, 1));
        assert_eq!(r.string().as_deref(), Some("p1"));
        assert_eq!(r.string().as_deref(), Some("Mix"));
        r.opt_string().unwrap();
        r.opt_string().unwrap();
        assert_eq!(r.i32(), Some(5)); // entryCount fallback
        assert_eq!(r.i64(), Some(60_000));
        r.opt_string().unwrap();
        assert_eq!(r.bool(), Some(true)); // "true" string coerces
        assert_eq!(r.i64(), Some(1710485430000));
        assert_eq!(r.i64(), Some(0));

        // Detail: entry[] wins; non-object entries are skipped, raw count
        // counts only objects (the repository guard input).
        let body = r#"{"subsonic-response":{"status":"ok","playlist":{
            "id":"p1","name":"Mix","entry":[{"id":"s1","title":"One"},42,null,{"id":"s2"}],
            "song":[{"id":"other"}]}}}"#;
        let out = navi(NAVI_PLAYLIST_DETAIL, body);
        let (mut r, raw, _, count) = navi_records(&out);
        assert_eq!((raw, count), (2, 2));
        assert_eq!(r.string().as_deref(), Some("p1")); // playlist record first
        r.string().unwrap();
        r.opt_string().unwrap();
        r.opt_string().unwrap();
        r.i32().unwrap();
        r.i64().unwrap();
        r.opt_string().unwrap();
        r.bool().unwrap();
        r.i64().unwrap();
        r.i64().unwrap();
        assert_eq!(read_navi_song(&mut r)[0], "s1");
        assert_eq!(read_navi_song(&mut r)[0], "s2");
    }

    #[test]
    fn navidrome_folders_artists_search_lyrics_song() {
        let out = navi(
            NAVI_FOLDERS,
            r#"{"subsonic-response":{"status":"ok","musicFolders":{"musicFolder":[
                {"id":1,"name":"Music"},{"id":"2"}]}}}"#,
        );
        let (mut r, raw, _, _) = navi_records(&out);
        assert_eq!(raw, 2);
        assert_eq!(r.string().as_deref(), Some("1")); // number coerces
        assert_eq!(r.string().as_deref(), Some("Music"));
        assert_eq!(r.string().as_deref(), Some("2"));
        assert_eq!(r.string().as_deref(), Some("Unknown Folder"));

        let out = navi(
            NAVI_ARTISTS,
            r#"{"subsonic-response":{"status":"ok","artists":{"index":[
                {"name":"A","artist":[{"id":"a1","name":"Alpha","albumCount":"3"}]},
                {"name":"B","artist":[{"id":"b1","name":"Beta"}]}]}}}"#,
        );
        let (mut r, raw, _, count) = navi_records(&out);
        assert_eq!((raw, count), (2, 2));
        assert_eq!(r.string().as_deref(), Some("a1"));
        r.string().unwrap();
        r.opt_string().unwrap();
        assert_eq!(r.i32(), Some(3)); // numeric string coerces
        r.opt_string().unwrap();

        let out = navi(
            NAVI_SEARCH,
            r#"{"subsonic-response":{"status":"ok","searchResult3":{
                "artist":[{"id":"a1"}],"album":[{"id":"al1"}],
                "song":[{"id":"s1"},{"id":"s2"}]}}}"#,
        );
        let (mut r, raw, _, _) = navi_records(&out);
        assert_eq!(raw, 4);
        assert_eq!(r.u32(), Some(1));
        assert_eq!(r.string().as_deref(), Some("a1"));
        r.string().unwrap();
        r.opt_string().unwrap();
        r.i32().unwrap();
        r.opt_string().unwrap();
        assert_eq!(r.u32(), Some(1));
        assert_eq!(r.string().as_deref(), Some("al1"));

        let out = navi(
            NAVI_LYRICS,
            r#"{"subsonic-response":{"status":"ok","lyrics":{"value":"line one"}}}"#,
        );
        let (mut r, _, _, _) = navi_records(&out);
        assert_eq!(r.string().as_deref(), Some("line one"));

        // Structured lyrics: objects without value contribute empty lines,
        // non-objects are skipped, exactly as the Kotlin join did.
        let out = navi(
            NAVI_STRUCTURED_LYRICS,
            r#"{"subsonic-response":{"status":"ok","lyricsList":{"structuredLyrics":[
                {"line":[{"value":"one"},{},"skip",{"value":"three"}]}]}}}"#,
        );
        let (mut r, _, _, _) = navi_records(&out);
        assert_eq!(r.string().as_deref(), Some("one\n\nthree"));

        let out = navi(
            NAVI_SONG,
            r#"{"subsonic-response":{"status":"ok","song":{"id":"s9","name":"By Name"}}}"#,
        );
        let (mut r, raw, _, _) = navi_records(&out);
        assert_eq!(raw, 1);
        assert_eq!(r.bool(), Some(true));
        let song = read_navi_song(&mut r);
        assert_eq!(song[1], "By Name"); // title falls back to name
    }

    #[test]
    fn org_json_coercion_parity() {
        let obj = parse_json(
            r#"{"n":42,"f":1.50,"big":10000000.0,"small":0.0001,"b":true,
                "z":null,"s":"3.9","t":" 7 ","hex":"0x1.8p1","nan":"NaN",
                "o":{"x":1},"a":[1,"two"],"dup":1,"dup":2}"#,
        )
        .unwrap();
        assert_eq!(opt_string(&obj, "n", "fb"), "42");
        assert_eq!(opt_string(&obj, "f", "fb"), "1.5");
        assert_eq!(opt_string(&obj, "big", "fb"), "1.0E7");
        assert_eq!(opt_string(&obj, "small", "fb"), "1.0E-4");
        assert_eq!(opt_string(&obj, "b", "fb"), "true");
        assert_eq!(opt_string(&obj, "z", "fb"), "null");
        assert_eq!(opt_string(&obj, "missing", "fb"), "fb");
        assert_eq!(opt_string(&obj, "o", "fb"), r#"{"x":1}"#);
        assert_eq!(opt_string(&obj, "a", "fb"), r#"[1,"two"]"#);
        assert_eq!(opt_int(&obj, "dup", 0), 2); // last duplicate wins
        assert_eq!(opt_int(&obj, "s", 0), 3); // numeric string truncates
        assert_eq!(opt_int(&obj, "t", 0), 7); // Double.parseDouble trims
        assert_eq!(opt_int(&obj, "hex", 0), 3);
        assert_eq!(opt_int(&obj, "nan", 9), 0);
        assert_eq!(opt_int(&obj, "b", 9), 9); // boolean yields fallback
        assert_eq!(opt_int(&obj, "z", 9), 9);
        assert_eq!(opt_int(&obj, "o", 9), 9);
        assert_eq!(opt_long(&obj, "f", 0), 1);
        assert!(opt_bool(&obj, "b", false));
    }

    #[test]
    fn timestamps_offset_local_and_dst() {
        let tehran = zone_fixed(12_600);
        assert_eq!(
            parse_timestamp("2024-03-15T10:20:30.123456789Z", &tehran, false),
            1710498030123
        );
        assert_eq!(
            parse_timestamp("2024-03-15T10:20:30+03:30", &tehran, false),
            1710485430000
        );
        // No offset: system zone applies.
        assert_eq!(
            parse_timestamp("2024-03-15T10:20:30", &tehran, false),
            1710485430000
        );
        assert_eq!(parse_timestamp("not-a-date", &tehran, false), 0);
        assert_eq!(parse_timestamp("  ", &tehran, false), 0);
        assert_eq!(parse_timestamp("2024-02-30T10:20:30Z", &tehran, false), 0);
        // Jellyfin fallback cuts at the first dot.
        assert_eq!(
            parse_timestamp("2024-03-15T10:20:30.9999999", &tehran, true),
            1710485430000
        );
        // Navidrome keeps fractional local seconds.
        assert_eq!(
            parse_timestamp("2024-03-15T10:20:30.5", &tehran, false),
            1710485430500
        );

        // America/New_York 2024: spring forward 2024-03-10T07:00Z
        // (-05:00 -> -04:00), fall back 2024-11-03T06:00Z.
        let new_york = ZoneTable {
            initial_offset_seconds: -5 * 3600,
            transitions: vec![(1710054000000, -4 * 3600), (1730613600000, -5 * 3600)],
        };
        // Gap 02:30 shifts forward to 03:30 EDT = 07:30Z.
        assert_eq!(
            parse_timestamp("2024-03-10T02:30:00", &new_york, false),
            1710055800000
        );
        // Overlap 01:30 keeps the earlier offset (EDT) = 05:30Z.
        assert_eq!(
            parse_timestamp("2024-11-03T01:30:00", &new_york, false),
            1730611800000
        );
        // Winter/summer locals resolve with their own offset.
        assert_eq!(
            parse_timestamp("2024-01-15T12:00:00", &new_york, false),
            1705320000000 + 5 * 3600 * 1000
        );
        assert_eq!(
            parse_timestamp("2024-07-15T12:00:00", &new_york, false),
            1721044800000 + 4 * 3600 * 1000
        );
    }

    #[test]
    fn jellyfin_song_golden_and_media_source_defaults() {
        let body = r#"{"TotalRecordCount":2,"Items":[
            {"Id":"s1","Name":"Track","Artists":["Alpha","Beta"],
             "ArtistItems":[{"Id":"a1"}],"AlbumArtist":"Alpha","Album":"Album",
             "AlbumId":"al1","RunTimeTicks":1800000000,"IndexNumber":3,
             "ParentIndexNumber":2,"ProductionYear":2024,
             "Genres":["House","Electronic","house"],
             "MediaSources":[{"Bitrate":320499,"Container":"FLAC",
                              "Path":"/music/a.flac","Size":999}],
             "UserData":{"PlayCount":4}},
            {"Id":"s2","Name":"Bare","RunTimeTicks":9999,
             "MediaSources":[{}]}
        ]}"#;
        let out = jelly(JELLY_SONGS, body);
        let (mut r, raw, total, count) = jelly_records(&out);
        assert_eq!((raw, total, count), (2, 2, 2));
        assert_eq!(r.string().as_deref(), Some("s1"));
        assert_eq!(r.string().as_deref(), Some("Track"));
        assert_eq!(r.string().as_deref(), Some("Alpha, Beta"));
        assert_eq!(r.opt_string().unwrap().as_deref(), Some("a1"));
        assert_eq!(r.opt_string().unwrap().as_deref(), Some("Alpha"));
        assert_eq!(r.string().as_deref(), Some("Album"));
        assert_eq!(r.opt_string().unwrap().as_deref(), Some("al1"));
        assert_eq!(r.i64(), Some(180_000));
        assert_eq!(r.i32(), Some(3));
        assert_eq!(r.i32(), Some(2));
        assert_eq!(r.i32(), Some(2024));
        assert_eq!(
            r.opt_string().unwrap().as_deref(),
            Some("House; Electronic")
        );
        assert_eq!(r.bool(), Some(true));
        assert_eq!(r.i32(), Some(320)); // Bitrate/1000 truncates
        assert_eq!(r.opt_string().unwrap().as_deref(), Some("audio/flac"));
        assert_eq!(r.string().as_deref(), Some("/music/a.flac"));
        assert_eq!(r.bool(), Some(true));
        assert_eq!(r.i64(), Some(999));
        assert_eq!(r.i32(), Some(4));
        // Second song: ticks truncate to 0ms; a present-but-empty source
        // yields bitRate 0, size 0 and empty path, not nulls.
        assert_eq!(r.string().as_deref(), Some("s2"));
        r.string().unwrap();
        assert_eq!(r.string().as_deref(), Some("Unknown Artist"));
        r.opt_string().unwrap();
        r.opt_string().unwrap();
        r.string().unwrap();
        r.opt_string().unwrap();
        assert_eq!(r.i64(), Some(0));
        r.i32().unwrap();
        r.i32().unwrap();
        r.i32().unwrap();
        assert_eq!(r.opt_string().unwrap(), None);
        assert_eq!(r.bool(), Some(true));
        assert_eq!(r.i32(), Some(0));
        assert_eq!(r.opt_string().unwrap(), None);
        assert_eq!(r.string().as_deref(), Some(""));
        assert_eq!(r.bool(), Some(true));
        assert_eq!(r.i64(), Some(0));
        assert_eq!(r.i32(), Some(0));
    }

    #[test]
    fn jellyfin_huge_runtime_ticks_saturate() {
        // Beyond i64 the Android parser stores a Double; longValue
        // saturates instead of wrapping.
        let body = r#"{"Items":[{"Id":"s1","RunTimeTicks":99999999999999999999}]}"#;
        let out = jelly(JELLY_SONGS, body);
        let (mut r, _, _, _) = jelly_records(&out);
        r.string().unwrap();
        r.string().unwrap();
        r.string().unwrap();
        r.opt_string().unwrap();
        r.opt_string().unwrap();
        r.string().unwrap();
        r.opt_string().unwrap();
        assert_eq!(r.i64(), Some(i64::MAX / 10_000));
    }

    #[test]
    fn jellyfin_mixed_playlists_and_items() {
        let body = r#"{"Items":[
            {"Id":"p1","Name":"Audio","MediaType":"Audio","ChildCount":3},
            {"Id":"p2","Name":"Mixed","MediaType":"Unknown"},
            {"Id":"p3","Name":"NoType"},
            {"Id":"p4","Name":"Blank","MediaType":""},
            {"Id":"p5","Name":"Movies","MediaType":"Video"},
            {"Id":"p6","Name":"Photos","MediaType":"Photo"}
        ]}"#;
        let out = jelly(JELLY_PLAYLISTS, body);
        let (mut r, raw, _, count) = jelly_records(&out);
        assert_eq!((raw, count), (4, 4));
        let mut ids = Vec::new();
        for _ in 0..4 {
            ids.push(r.string().unwrap());
            r.string().unwrap();
            r.i32().unwrap();
            r.i64().unwrap();
            r.i64().unwrap();
            r.i64().unwrap();
        }
        assert_eq!(ids, ["p1", "p2", "p3", "p4"]);

        let body = r#"{"Items":[
            {"Id":"s1","Type":"Audio","MediaType":"Audio"},
            {"Id":"s2","Type":"Audio"},
            {"Id":"e1","Type":"Episode","MediaType":"Video"},
            {"Id":"m1","Type":"Movie","MediaType":"Video"},
            {"Id":"x1"}
        ]}"#;
        let out = jelly(JELLY_PLAYLIST_SONGS, body);
        let (_, raw, _, count) = jelly_records(&out);
        assert_eq!((raw, count), (2, 2));
    }

    #[test]
    fn jellyfin_libraries_albums_artists_lyrics_and_invalid() {
        let out = jelly(
            JELLY_LIBRARIES,
            r#"{"Items":[{"Id":"a","Name":"Music","CollectionType":"music"},
                         {"Id":"b","Name":"Mixed"}]}"#,
        );
        let (mut r, raw, _, _) = jelly_records(&out);
        assert_eq!(raw, 2);
        assert_eq!(r.string().as_deref(), Some("a"));
        r.string().unwrap();
        assert_eq!(r.opt_string().unwrap().as_deref(), Some("music"));
        assert_eq!(r.string().as_deref(), Some("b"));
        r.string().unwrap();
        assert_eq!(r.opt_string().unwrap(), None);

        let out = jelly(
            JELLY_ALBUMS,
            r#"{"TotalRecordCount":9,"Items":[{"Id":"al1","Name":"Album",
                "AlbumArtist":"Artist","ArtistItems":[{"Id":"a1"}],
                "SongCount":8,"RunTimeTicks":36000000000,
                "ProductionYear":1999,"Genres":["Rap/Hip-Hop"]}]}"#,
        );
        let (mut r, _, total, _) = jelly_records(&out);
        assert_eq!(total, 9);
        assert_eq!(r.string().as_deref(), Some("al1"));
        r.string().unwrap();
        r.string().unwrap();
        assert_eq!(r.opt_string().unwrap().as_deref(), Some("a1"));
        assert_eq!(r.i32(), Some(8)); // SongCount fallback for ChildCount
        assert_eq!(r.i64(), Some(3_600_000));
        assert_eq!(r.i32(), Some(1999));
        assert_eq!(r.opt_string().unwrap().as_deref(), Some("Rap/Hip-Hop"));

        let out = jelly(
            JELLY_LYRICS,
            r#"{"Lyrics":[{"Text":"one"},{"Text":"  "},{"Text":"two"},{}]}"#,
        );
        let (mut r, _, _, _) = jelly_records(&out);
        assert_eq!(r.string().as_deref(), Some("one\ntwo"));

        let zone = zone_fixed(0);
        for bad in ["", "not json", "[]", "\"text\""] {
            assert!(
                jellyfin(&mut Reader::new(&input(JELLY_SONGS, &zone, bad))).is_none(),
                "body {bad:?} must fail"
            );
        }
        // Missing Items is an empty page, as optJSONArray behaved.
        let out = jelly(JELLY_SONGS, "{}");
        let (_, raw, _, count) = jelly_records(&out);
        assert_eq!((raw, count), (0, 0));
    }

    #[test]
    fn wrapping_duration_and_wrong_typed_fields() {
        // duration * 1000 wraps like Kotlin Long arithmetic.
        let body = r#"{"subsonic-response":{"status":"ok","album":{"song":[
            {"id":"s1","duration":9223372036854775807,"title":null,
             "artist":true,"track":"2.9","bitRate":-5,"size":0}
        ]}}}"#;
        let out = navi(NAVI_ALBUM_SONGS, body);
        let (mut r, _, _, _) = navi_records(&out);
        let song = read_navi_song(&mut r);
        assert_eq!(song[1], "null"); // JSON null title, not the fallback
        assert_eq!(song[2], "true");
        assert_eq!(
            song[4],
            9223372036854775807i64.wrapping_mul(1000).to_string()
        );
        assert_eq!(song[5], "2");
        assert_eq!(song[9], ""); // non-positive bitRate is null
    }
}
