//! Bounded Rust text engine: lyrics (LRC / enhanced LRC / Kugou), subtitle
//! decoding + cue shifting, and M3U playlist parsing/generation.
//!
//! This is a faithful port of the Kotlin logic in:
//! - `utils/LyricsUtils.kt` (`parseLyrics` and its helpers),
//! - `data/media/VideoSubtitleNormalizer.kt` (`decode` + `shift`),
//! - `data/playlist/M3uManager.kt` (`parseContent` / `generateContent`),
//! with the shapes from `data/model/Lyrics.kt`.
//!
//! Deliberately NOT ported (the Kotlin side still does these around the
//! engine, and keeps its fallback):
//! - TTML: Kotlin converts TTML to enhanced LRC before calling here.
//! - Romanization: Kotlin applies it to parsed lines afterwards.
//! - Unicode NFC normalization of the input (no external crates); combining
//!   marks are still folded into the previous syllable, just not composed.
//!
//! No external crates. Nothing here unwraps/expects/panics on untrusted
//! input; all loops are bounded by the input length (plus the explicit caps
//! in [`parse_lyrics`] and [`parse_m3u`]).

use std::collections::HashMap;

// ---------------------------------------------------------------------------
// Public types (mirroring data/model/Lyrics.kt, minus romanization)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SyncedWord {
    pub time_ms: i32,
    pub word: String,
    pub starts_new_word: bool,
    pub end_time_ms: Option<i32>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BackgroundVocals {
    pub text: String,
    pub words: Option<Vec<SyncedWord>>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SyncedLine {
    pub time_ms: i32,
    pub line: String,
    pub words: Option<Vec<SyncedWord>>,
    pub translation: Option<String>,
    pub voice: Option<i32>,
    pub background: Option<BackgroundVocals>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Lyrics {
    Plain(Vec<String>),
    Synced(Vec<SyncedLine>),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DecodedSubtitle {
    pub text: String,
    pub was_utf8: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct M3uEntryResolution {
    pub playlist_id: Option<String>,
    pub resolved_indices: Vec<usize>,
    pub unresolved: Vec<String>,
    pub ambiguous: Vec<String>,
}

// ---------------------------------------------------------------------------
// Small shared helpers (Kotlin semantics)
// ---------------------------------------------------------------------------

fn is_ws(c: char) -> bool {
    c.is_whitespace()
}

fn trim_k(s: &str) -> &str {
    s.trim_matches(is_ws)
}

fn trim_start_k(s: &str) -> &str {
    s.trim_start_matches(is_ws)
}

fn is_blank(s: &str) -> bool {
    s.chars().all(is_ws)
}

/// Kotlin `String.lines()` / `lineSequence()`: splits on `\n`, `\r\n` or `\r`;
/// a trailing line terminator does not produce a final empty line, and the
/// empty string yields one empty line.
fn split_lines(s: &str) -> Vec<&str> {
    let bytes = s.as_bytes();
    let mut out: Vec<&str> = Vec::new();
    let mut start = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        match bytes[i] {
            b'\n' => {
                out.push(&s[start..i]);
                i += 1;
                start = i;
            }
            b'\r' => {
                out.push(&s[start..i]);
                i += if i + 1 < bytes.len() && bytes[i + 1] == b'\n' {
                    2
                } else {
                    1
                };
                start = i;
            }
            _ => i += 1,
        }
    }
    if start < bytes.len() || out.is_empty() {
        out.push(&s[start..]);
    }
    out
}

/// Unicode general category Cf (format characters), as Kotlin's
/// `CharCategory.FORMAT` / `Character.FORMAT` check sees them. Ranges are
/// the Cf assignments; a few very new additions may be missing, which only
/// means such a character survives stripping instead of being removed.
fn is_format_char(c: char) -> bool {
    matches!(c,
        '\u{00AD}'
        | '\u{0600}'..='\u{0605}'
        | '\u{061C}'
        | '\u{06DD}'
        | '\u{070F}'
        | '\u{0890}'..='\u{0891}'
        | '\u{08E2}'
        | '\u{180E}'
        | '\u{200B}'..='\u{200F}'
        | '\u{202A}'..='\u{202E}'
        | '\u{2060}'..='\u{2064}'
        | '\u{2066}'..='\u{206F}'
        | '\u{FEFF}'
        | '\u{FFF9}'..='\u{FFFB}'
        | '\u{110BD}'
        | '\u{110CD}'
        | '\u{13430}'..='\u{1343F}'
        | '\u{1BCA0}'..='\u{1BCA3}'
        | '\u{1D173}'..='\u{1D17A}'
        | '\u{E0001}'
        | '\u{E0020}'..='\u{E007F}'
    )
}

/// Java `Character.isISOControl`: U+0000..=U+001F and U+007F..=U+009F.
fn is_iso_control(c: char) -> bool {
    matches!(c, '\u{0000}'..='\u{001F}' | '\u{007F}'..='\u{009F}')
}

/// Kotlin `stripFormatCharacters`: drop format chars and ISO controls
/// (except tab); a lone quote character becomes empty (quoted samples).
fn strip_format_characters(value: &str) -> String {
    let cleaned: String = value
        .chars()
        .filter(|&c| !is_format_char(c) && !(is_iso_control(c) && c != '\t'))
        .collect();
    if cleaned == "\"" || cleaned == "'" {
        String::new()
    } else {
        cleaned
    }
}

/// Kotlin `stripLeadingLyricsDocumentNoise`.
fn strip_leading_document_noise(value: &str) -> &str {
    value.trim_start_matches(|c: char| is_ws(c) || c == '\u{FEFF}' || is_format_char(c))
}

/// Kotlin `sanitizeLrcLine`.
fn sanitize_lrc_line(raw_line: &str) -> String {
    if raw_line.is_empty() {
        return String::new();
    }
    let without_terminators: String = raw_line
        .trim_end_matches(['\r', '\n'])
        .chars()
        .filter(|&c| !is_format_char(c) && !(is_iso_control(c) && c != '\t'))
        .collect();
    let without_terminators = without_terminators.trim_end_matches('\u{FEFF}');
    let trimmed_prefix = trim_start_k(without_terminators);
    match trimmed_prefix.find('[') {
        Some(idx) if idx > 0 => trimmed_prefix[idx..].to_string(),
        _ => trimmed_prefix.to_string(),
    }
}

/// Parses exactly `len` ASCII digits at byte offset `at`.
fn digits_at(bytes: &[u8], at: usize, len: usize) -> Option<i64> {
    if at + len > bytes.len() {
        return None;
    }
    let mut value: i64 = 0;
    for k in 0..len {
        let b = *bytes.get(at + k)?;
        if !b.is_ascii_digit() {
            return None;
        }
        value = value * 10 + i64::from(b - b'0');
    }
    Some(value)
}

fn byte_at(bytes: &[u8], at: usize) -> Option<u8> {
    bytes.get(at).copied()
}

/// Kotlin `stripLrcTimestamps`: remove `\[\d{1,2}:\d{2}([.:]\d{1,3})?\]`
/// everywhere (regex backtracking order), then trim leading whitespace.
fn strip_lrc_timestamps(value: &str) -> String {
    if value.is_empty() {
        return String::new();
    }
    let bytes = value.as_bytes();
    let mut out = String::with_capacity(value.len());
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'[' {
            if let Some(end) = match_timestamp_tag(bytes, i) {
                i = end;
                continue;
            }
        }
        // Copy one whole char (i is always on a char boundary: we only
        // advance past ASCII matches or whole chars).
        let ch_len = utf8_len(bytes[i]);
        let end = (i + ch_len).min(bytes.len());
        out.push_str(&value[i..end]);
        i = end;
    }
    trim_start_k(&out).to_string()
}

fn utf8_len(first: u8) -> usize {
    if first < 0x80 {
        1
    } else if first >> 5 == 0b110 {
        2
    } else if first >> 4 == 0b1110 {
        3
    } else if first >> 3 == 0b11110 {
        4
    } else {
        1
    }
}

/// Matches `\[\d{1,2}:\d{2}(?:[.:]\d{1,3})?\]` at `at`; returns end offset.
fn match_timestamp_tag(bytes: &[u8], at: usize) -> Option<usize> {
    for minute_len in [2usize, 1] {
        let colon = at + 1 + minute_len;
        if digits_at(bytes, at + 1, minute_len).is_none() || byte_at(bytes, colon) != Some(b':') {
            continue;
        }
        let sec_at = colon + 1;
        if digits_at(bytes, sec_at, 2).is_none() {
            continue;
        }
        let after_sec = sec_at + 2;
        // Optional fraction, greedy 3..1 digits, then absent.
        for frac_len in [3usize, 2, 1] {
            let sep = byte_at(bytes, after_sec);
            if (sep == Some(b'.') || sep == Some(b':'))
                && digits_at(bytes, after_sec + 1, frac_len).is_some()
                && byte_at(bytes, after_sec + 1 + frac_len) == Some(b']')
            {
                return Some(after_sec + 1 + frac_len + 1);
            }
        }
        if byte_at(bytes, after_sec) == Some(b']') {
            return Some(after_sec + 1);
        }
    }
    None
}

/// Kotlin `LRC_METADATA_PATTERN`: `^\[[a-zA-Z]+:.*]$` (`.` excludes newlines).
fn is_metadata_line(line: &str) -> bool {
    let bytes = line.as_bytes();
    if bytes.len() < 4 || bytes[0] != b'[' || bytes[bytes.len() - 1] != b']' {
        return false;
    }
    let mut i = 1usize;
    while i < bytes.len() && bytes[i].is_ascii_alphabetic() {
        i += 1;
    }
    if i == 1 || byte_at(bytes, i) != Some(b':') {
        return false;
    }
    !line[i + 1..line.len() - 1].contains(['\n', '\r'])
}

/// Matches `^\[bg:(.*)]$` / `^\[tr:(.*)]$` case-insensitively; returns body.
fn bracket_tag_body<'a>(line: &'a str, tag: &[u8; 2]) -> Option<&'a str> {
    let bytes = line.as_bytes();
    if bytes.len() < 5
        || bytes[0] != b'['
        || !bytes[1].eq_ignore_ascii_case(&tag[0])
        || !bytes[2].eq_ignore_ascii_case(&tag[1])
        || bytes[3] != b':'
        || bytes[bytes.len() - 1] != b']'
    {
        return None;
    }
    let body = &line[4..line.len() - 1];
    if body.contains(['\n', '\r']) {
        return None;
    }
    Some(body)
}

// ---------------------------------------------------------------------------
// Lyrics parsing (LyricsUtils.parseLyrics and helpers)
// ---------------------------------------------------------------------------

/// Matches an LRC line `^\[(\d{2}):(\d{2})[.:](\d{2,3})\](.*)$`.
/// Returns (timestamp_ms, rest).
fn match_lrc_line(line: &str) -> Option<(i64, &str)> {
    let bytes = line.as_bytes();
    if byte_at(bytes, 0) != Some(b'[') {
        return None;
    }
    let minutes = digits_at(bytes, 1, 2)?;
    if byte_at(bytes, 3) != Some(b':') {
        return None;
    }
    let seconds = digits_at(bytes, 4, 2)?;
    let sep = byte_at(bytes, 6)?;
    if sep != b'.' && sep != b':' {
        return None;
    }
    for frac_len in [3usize, 2] {
        if let Some(fraction) = digits_at(bytes, 7, frac_len) {
            if byte_at(bytes, 7 + frac_len) == Some(b']') {
                let millis = if frac_len == 2 {
                    fraction * 10
                } else {
                    fraction
                };
                let ts = minutes * 60_000 + seconds * 1_000 + millis;
                return Some((ts, &line[7 + frac_len + 1..]));
            }
        }
    }
    None
}

/// Matches a word tag `<(\d{2}):(\d{2})[.:](\d{2,3})>` at byte offset `at`.
/// Returns (timestamp_ms, end_offset).
fn match_word_tag(bytes: &[u8], at: usize) -> Option<(i64, usize)> {
    if byte_at(bytes, at) != Some(b'<') {
        return None;
    }
    let minutes = digits_at(bytes, at + 1, 2)?;
    if byte_at(bytes, at + 3) != Some(b':') {
        return None;
    }
    let seconds = digits_at(bytes, at + 4, 2)?;
    let sep = byte_at(bytes, at + 6)?;
    if sep != b'.' && sep != b':' {
        return None;
    }
    for frac_len in [3usize, 2] {
        if let Some(fraction) = digits_at(bytes, at + 7, frac_len) {
            if byte_at(bytes, at + 7 + frac_len) == Some(b'>') {
                let millis = if frac_len == 2 {
                    fraction * 10
                } else {
                    fraction
                };
                let ts = minutes * 60_000 + seconds * 1_000 + millis;
                return Some((ts, at + 7 + frac_len + 1));
            }
        }
    }
    None
}

fn contains_word_tag(text: &str) -> bool {
    let bytes = text.as_bytes();
    (0..bytes.len()).any(|i| bytes[i] == b'<' && match_word_tag(bytes, i).is_some())
}

/// Kotlin `LRC_WORD_TAG_REGEX.replace(text, "")`.
fn remove_word_tags(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out = String::with_capacity(text.len());
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'<' {
            if let Some((_, end)) = match_word_tag(bytes, i) {
                i = end;
                continue;
            }
        }
        let end = (i + utf8_len(bytes[i])).min(bytes.len());
        out.push_str(&text[i..end]);
        i = end;
    }
    out
}

/// Java regex `\s` is `[ \t\n\x0B\f\r]`.
fn is_regex_space(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\n' | '\u{000B}' | '\u{000C}' | '\r')
}

/// Kotlin `splitVoicePrefix`:
/// `^(<\d{2}:\d{2}[.:]\d{2,3}>)?\s*v(\d{1,4})\s*:\s*` case-insensitive.
/// A word tag that came before the prefix is kept in the returned text.
fn split_voice_prefix(text: &str) -> (Option<i32>, String) {
    // Regex tries the optional tag first, then without it.
    let tag_len = match_word_tag(text.as_bytes(), 0).map(|(_, end)| end);
    for prefix_len in [tag_len, Some(0)] {
        let Some(prefix_len) = prefix_len else {
            continue;
        };
        let rest = &text[prefix_len..];
        let after_space = rest.trim_start_matches(is_regex_space);
        let mut chars = after_space.char_indices();
        match chars.next() {
            Some((_, c)) if c == 'v' || c == 'V' => {}
            _ => continue,
        }
        let after_v = &after_space[1..];
        let digit_count = after_v.bytes().take_while(|b| b.is_ascii_digit()).count();
        if digit_count == 0 || digit_count > 4 {
            // \d{1,4} followed by \s*: cannot match a longer digit run.
            continue;
        }
        let voice: i32 = match after_v[..digit_count].parse() {
            Ok(v) => v,
            Err(_) => continue,
        };
        let after_digits = after_v[digit_count..].trim_start_matches(is_regex_space);
        if let Some(after_colon) = after_digits.strip_prefix(':') {
            let remainder = after_colon.trim_start_matches(is_regex_space);
            return (Some(voice), format!("{}{}", &text[..prefix_len], remainder));
        }
    }
    (None, text.to_string())
}

fn substring_before<'a>(s: &'a str, needle: &str) -> &'a str {
    match s.find(needle) {
        Some(idx) => &s[..idx],
        None => s,
    }
}

/// Combining marks (Unicode Mn / Me / Mc), common ranges. Used only to fold
/// a syllable that starts with one into the previous syllable, like Kotlin's
/// `startsWithCombiningMark`; an unlisted rare mark simply stays separate.
fn starts_with_combining_mark(s: &str) -> bool {
    let Some(c) = s.chars().next() else {
        return false;
    };
    matches!(c,
        '\u{0300}'..='\u{036F}'
        | '\u{0483}'..='\u{0489}'
        | '\u{0591}'..='\u{05BD}'
        | '\u{05BF}'
        | '\u{05C1}'..='\u{05C2}'
        | '\u{05C4}'..='\u{05C7}'
        | '\u{0610}'..='\u{061A}'
        | '\u{064B}'..='\u{065F}'
        | '\u{0670}'
        | '\u{06D6}'..='\u{06DC}'
        | '\u{06DF}'..='\u{06E4}'
        | '\u{06E7}'..='\u{06E8}'
        | '\u{06EA}'..='\u{06ED}'
        | '\u{0711}'
        | '\u{0730}'..='\u{074A}'
        | '\u{07A6}'..='\u{07B0}'
        | '\u{07EB}'..='\u{07F3}'
        | '\u{0816}'..='\u{0819}'
        | '\u{081B}'..='\u{0823}'
        | '\u{0825}'..='\u{0827}'
        | '\u{0829}'..='\u{082D}'
        | '\u{0859}'..='\u{085B}'
        | '\u{08D3}'..='\u{08E1}'
        | '\u{08E3}'..='\u{0902}'
        | '\u{093A}'..='\u{094F}'
        | '\u{0951}'..='\u{0957}'
        | '\u{0962}'..='\u{0963}'
        | '\u{0981}'..='\u{09C4}'
        | '\u{09C7}'..='\u{09C8}'
        | '\u{09CB}'..='\u{09D7}'
        | '\u{09E2}'..='\u{09E3}'
        | '\u{0A01}'..='\u{0A75}'
        | '\u{0A81}'..='\u{0AC9}'
        | '\u{0ACB}'..='\u{0AE3}'
        | '\u{0B01}'..='\u{0B57}'
        | '\u{0B62}'..='\u{0B63}'
        | '\u{0B82}'..='\u{0BD2}'
        | '\u{0C00}'..='\u{0C56}'
        | '\u{0C62}'..='\u{0C63}'
        | '\u{0C81}'..='\u{0CC6}'
        | '\u{0CC7}'..='\u{0CD6}'
        | '\u{0D01}'..='\u{0D57}'
        | '\u{0D62}'..='\u{0D63}'
        | '\u{0DCA}'..='\u{0DF3}'
        | '\u{0E31}'
        | '\u{0E34}'..='\u{0E3A}'
        | '\u{0E47}'..='\u{0E4E}'
        | '\u{0EB1}'
        | '\u{0EB4}'..='\u{0EBC}'
        | '\u{0EC8}'..='\u{0ECE}'
        | '\u{0F18}'..='\u{0F19}'
        | '\u{0F35}'
        | '\u{0F37}'
        | '\u{0F39}'
        | '\u{0F3E}'..='\u{0F3F}'
        | '\u{0F71}'..='\u{0F84}'
        | '\u{0F86}'..='\u{0F87}'
        | '\u{0F8D}'..='\u{0F97}'
        | '\u{0F99}'..='\u{0FBC}'
        | '\u{0FC6}'
        | '\u{102B}'..='\u{103E}'
        | '\u{1056}'..='\u{1059}'
        | '\u{105E}'..='\u{1060}'
        | '\u{1062}'..='\u{1064}'
        | '\u{1067}'..='\u{106D}'
        | '\u{1071}'..='\u{1074}'
        | '\u{1082}'..='\u{108D}'
        | '\u{109D}'
        | '\u{135D}'..='\u{135F}'
        | '\u{1712}'..='\u{1714}'
        | '\u{1732}'..='\u{1734}'
        | '\u{1752}'..='\u{1753}'
        | '\u{1772}'..='\u{1773}'
        | '\u{17B4}'..='\u{17D3}'
        | '\u{17DD}'
        | '\u{180B}'..='\u{180E}'
        | '\u{18A9}'
        | '\u{1920}'..='\u{192B}'
        | '\u{1930}'..='\u{193B}'
        | '\u{1A17}'..='\u{1A1B}'
        | '\u{1A55}'..='\u{1A5E}'
        | '\u{1A60}'..='\u{1A7C}'
        | '\u{1A7F}'
        | '\u{1B00}'..='\u{1B44}'
        | '\u{1B80}'..='\u{1BAD}'
        | '\u{1BE6}'..='\u{1BF3}'
        | '\u{1C24}'..='\u{1C37}'
        | '\u{1CD0}'..='\u{1CF9}'
        | '\u{1DC0}'..='\u{1DFF}'
        | '\u{200C}'..='\u{200D}'
        | '\u{20D0}'..='\u{20F0}'
        | '\u{2CEF}'..='\u{2CF1}'
        | '\u{2D7F}'
        | '\u{2DE0}'..='\u{2DFF}'
        | '\u{302A}'..='\u{302F}'
        | '\u{3099}'..='\u{309A}'
        | '\u{A66F}'..='\u{A672}'
        | '\u{A674}'..='\u{A67D}'
        | '\u{A69E}'..='\u{A69F}'
        | '\u{A6F0}'..='\u{A6F1}'
        | '\u{A802}'
        | '\u{A806}'
        | '\u{A80B}'
        | '\u{A825}'..='\u{A82C}'
        | '\u{A8C4}'..='\u{A8C5}'
        | '\u{A8E0}'..='\u{A8F1}'
        | '\u{A8FF}'
        | '\u{A926}'..='\u{A92D}'
        | '\u{A947}'..='\u{A953}'
        | '\u{A980}'..='\u{A983}'
        | '\u{A9B3}'..='\u{A9C0}'
        | '\u{A9E5}'
        | '\u{AA29}'..='\u{AA36}'
        | '\u{AA43}'
        | '\u{AA4C}'
        | '\u{AA7C}'
        | '\u{AAB0}'
        | '\u{AAB2}'..='\u{AAB4}'
        | '\u{AAB7}'..='\u{AAB8}'
        | '\u{AABE}'..='\u{AABF}'
        | '\u{AAC1}'
        | '\u{AAEC}'..='\u{AAED}'
        | '\u{AAF6}'
        | '\u{ABE5}'..='\u{ABEA}'
        | '\u{ABEC}'..='\u{ABED}'
        | '\u{FB1E}'
        | '\u{FE00}'..='\u{FE0F}'
        | '\u{FE20}'..='\u{FE2F}'
        | '\u{101FD}'
        | '\u{102E0}'
        | '\u{10376}'..='\u{1037A}'
        | '\u{10A01}'..='\u{10A0F}'
        | '\u{10AE5}'..='\u{10AE6}'
        | '\u{11000}'..='\u{1104D}'
        | '\u{11070}'..='\u{11082}'
        | '\u{110B0}'..='\u{110C2}'
        | '\u{11100}'..='\u{11134}'
        | '\u{11173}'
        | '\u{11180}'..='\u{111C4}'
        | '\u{111C9}'..='\u{111CC}'
        | '\u{1122C}'..='\u{11237}'
        | '\u{112DF}'..='\u{112EA}'
        | '\u{11300}'..='\u{1134D}'
        | '\u{11357}'
        | '\u{11362}'..='\u{11363}'
        | '\u{11366}'..='\u{1136C}'
        | '\u{11370}'..='\u{11374}'
        | '\u{11438}'..='\u{1144A}'
        | '\u{114B0}'..='\u{114C3}'
        | '\u{115B0}'..='\u{115DD}'
        | '\u{11630}'..='\u{11640}'
        | '\u{116AB}'..='\u{116B7}'
        | '\u{1171D}'..='\u{1172B}'
        | '\u{11A01}'..='\u{11A0A}'
        | '\u{11A33}'..='\u{11A47}'
        | '\u{11A51}'..='\u{11A99}'
        | '\u{11C30}'..='\u{11C5F}'
        | '\u{11C92}'..='\u{11CA7}'
        | '\u{11CAA}'..='\u{11CB6}'
        | '\u{16AF0}'..='\u{16AF4}'
        | '\u{16B30}'..='\u{16B36}'
        | '\u{16F4F}'..='\u{16F92}'
        | '\u{16FE4}'
        | '\u{1BC9D}'..='\u{1BC9E}'
        | '\u{1BCA0}'..='\u{1BCA3}'
        | '\u{1D165}'..='\u{1D169}'
        | '\u{1D16D}'..='\u{1D172}'
        | '\u{1D17B}'..='\u{1D182}'
        | '\u{1D185}'..='\u{1D18B}'
        | '\u{1D1AA}'..='\u{1D1AD}'
        | '\u{1D242}'..='\u{1D244}'
        | '\u{1DA00}'..='\u{1DAAF}'
        | '\u{1E000}'..='\u{1E006}'
        | '\u{1E008}'..='\u{1E018}'
        | '\u{1E01B}'..='\u{1E021}'
        | '\u{1E023}'..='\u{1E024}'
        | '\u{1E026}'..='\u{1E02A}'
        | '\u{1E130}'..='\u{1E136}'
        | '\u{1E2AE}'
        | '\u{1E2EC}'..='\u{1E2EF}'
        | '\u{1E8D0}'..='\u{1E8D6}'
        | '\u{1E944}'..='\u{1E94A}'
        | '\u{E0100}'..='\u{E01EF}'
    )
}

fn end_last_syllable_at(words: &mut [SyncedWord], time_ms: i32) {
    if let Some(last) = words.last_mut() {
        if last.end_time_ms.is_none() && time_ms > last.time_ms {
            last.end_time_ms = Some(time_ms);
        }
    }
}


/// Bounded Latin NFC composition (vowels incl. Vietnamese stacked tones),
/// mirroring the Kotlin addSyllable NFC step for folded syllables. Marks or
/// bases outside the table stay decomposed, as before.
fn compose_latin(word: &str) -> String {
    let mut out: Vec<char> = Vec::with_capacity(word.chars().count());
    for c in word.chars() {
        if let Some(&base) = out.last() {
            let composed = match (base, c) {
        ('A', '\u{0300}') => Some('À'),
        ('A', '\u{0301}') => Some('Á'),
        ('A', '\u{0302}') => Some('Â'),
        ('A', '\u{0303}') => Some('Ã'),
        ('A', '\u{0304}') => Some('Ā'),
        ('A', '\u{0306}') => Some('Ă'),
        ('A', '\u{0307}') => Some('Ȧ'),
        ('A', '\u{0308}') => Some('Ä'),
        ('A', '\u{0309}') => Some('Ả'),
        ('A', '\u{030A}') => Some('Å'),
        ('A', '\u{030C}') => Some('Ǎ'),
        ('A', '\u{0323}') => Some('Ạ'),
        ('A', '\u{0328}') => Some('Ą'),
        ('E', '\u{0300}') => Some('È'),
        ('E', '\u{0301}') => Some('É'),
        ('E', '\u{0302}') => Some('Ê'),
        ('E', '\u{0303}') => Some('Ẽ'),
        ('E', '\u{0304}') => Some('Ē'),
        ('E', '\u{0306}') => Some('Ĕ'),
        ('E', '\u{0307}') => Some('Ė'),
        ('E', '\u{0308}') => Some('Ë'),
        ('E', '\u{0309}') => Some('Ẻ'),
        ('E', '\u{030C}') => Some('Ě'),
        ('E', '\u{0323}') => Some('Ẹ'),
        ('E', '\u{0327}') => Some('Ȩ'),
        ('E', '\u{0328}') => Some('Ę'),
        ('I', '\u{0300}') => Some('Ì'),
        ('I', '\u{0301}') => Some('Í'),
        ('I', '\u{0302}') => Some('Î'),
        ('I', '\u{0303}') => Some('Ĩ'),
        ('I', '\u{0304}') => Some('Ī'),
        ('I', '\u{0306}') => Some('Ĭ'),
        ('I', '\u{0307}') => Some('İ'),
        ('I', '\u{0308}') => Some('Ï'),
        ('I', '\u{0309}') => Some('Ỉ'),
        ('I', '\u{030C}') => Some('Ǐ'),
        ('I', '\u{0323}') => Some('Ị'),
        ('I', '\u{0328}') => Some('Į'),
        ('O', '\u{0300}') => Some('Ò'),
        ('O', '\u{0301}') => Some('Ó'),
        ('O', '\u{0302}') => Some('Ô'),
        ('O', '\u{0303}') => Some('Õ'),
        ('O', '\u{0304}') => Some('Ō'),
        ('O', '\u{0306}') => Some('Ŏ'),
        ('O', '\u{0307}') => Some('Ȯ'),
        ('O', '\u{0308}') => Some('Ö'),
        ('O', '\u{0309}') => Some('Ỏ'),
        ('O', '\u{030B}') => Some('Ő'),
        ('O', '\u{030C}') => Some('Ǒ'),
        ('O', '\u{031B}') => Some('Ơ'),
        ('O', '\u{0323}') => Some('Ọ'),
        ('O', '\u{0328}') => Some('Ǫ'),
        ('U', '\u{0300}') => Some('Ù'),
        ('U', '\u{0301}') => Some('Ú'),
        ('U', '\u{0302}') => Some('Û'),
        ('U', '\u{0303}') => Some('Ũ'),
        ('U', '\u{0304}') => Some('Ū'),
        ('U', '\u{0306}') => Some('Ŭ'),
        ('U', '\u{0308}') => Some('Ü'),
        ('U', '\u{0309}') => Some('Ủ'),
        ('U', '\u{030A}') => Some('Ů'),
        ('U', '\u{030B}') => Some('Ű'),
        ('U', '\u{030C}') => Some('Ǔ'),
        ('U', '\u{031B}') => Some('Ư'),
        ('U', '\u{0323}') => Some('Ụ'),
        ('U', '\u{0328}') => Some('Ų'),
        ('Y', '\u{0300}') => Some('Ỳ'),
        ('Y', '\u{0301}') => Some('Ý'),
        ('Y', '\u{0302}') => Some('Ŷ'),
        ('Y', '\u{0303}') => Some('Ỹ'),
        ('Y', '\u{0304}') => Some('Ȳ'),
        ('Y', '\u{0307}') => Some('Ẏ'),
        ('Y', '\u{0308}') => Some('Ÿ'),
        ('Y', '\u{0309}') => Some('Ỷ'),
        ('Y', '\u{0323}') => Some('Ỵ'),
        ('a', '\u{0300}') => Some('à'),
        ('a', '\u{0301}') => Some('á'),
        ('a', '\u{0302}') => Some('â'),
        ('a', '\u{0303}') => Some('ã'),
        ('a', '\u{0304}') => Some('ā'),
        ('a', '\u{0306}') => Some('ă'),
        ('a', '\u{0307}') => Some('ȧ'),
        ('a', '\u{0308}') => Some('ä'),
        ('a', '\u{0309}') => Some('ả'),
        ('a', '\u{030A}') => Some('å'),
        ('a', '\u{030C}') => Some('ǎ'),
        ('a', '\u{0323}') => Some('ạ'),
        ('a', '\u{0328}') => Some('ą'),
        ('e', '\u{0300}') => Some('è'),
        ('e', '\u{0301}') => Some('é'),
        ('e', '\u{0302}') => Some('ê'),
        ('e', '\u{0303}') => Some('ẽ'),
        ('e', '\u{0304}') => Some('ē'),
        ('e', '\u{0306}') => Some('ĕ'),
        ('e', '\u{0307}') => Some('ė'),
        ('e', '\u{0308}') => Some('ë'),
        ('e', '\u{0309}') => Some('ẻ'),
        ('e', '\u{030C}') => Some('ě'),
        ('e', '\u{0323}') => Some('ẹ'),
        ('e', '\u{0327}') => Some('ȩ'),
        ('e', '\u{0328}') => Some('ę'),
        ('i', '\u{0300}') => Some('ì'),
        ('i', '\u{0301}') => Some('í'),
        ('i', '\u{0302}') => Some('î'),
        ('i', '\u{0303}') => Some('ĩ'),
        ('i', '\u{0304}') => Some('ī'),
        ('i', '\u{0306}') => Some('ĭ'),
        ('i', '\u{0308}') => Some('ï'),
        ('i', '\u{0309}') => Some('ỉ'),
        ('i', '\u{030C}') => Some('ǐ'),
        ('i', '\u{0323}') => Some('ị'),
        ('i', '\u{0328}') => Some('į'),
        ('o', '\u{0300}') => Some('ò'),
        ('o', '\u{0301}') => Some('ó'),
        ('o', '\u{0302}') => Some('ô'),
        ('o', '\u{0303}') => Some('õ'),
        ('o', '\u{0304}') => Some('ō'),
        ('o', '\u{0306}') => Some('ŏ'),
        ('o', '\u{0307}') => Some('ȯ'),
        ('o', '\u{0308}') => Some('ö'),
        ('o', '\u{0309}') => Some('ỏ'),
        ('o', '\u{030B}') => Some('ő'),
        ('o', '\u{030C}') => Some('ǒ'),
        ('o', '\u{031B}') => Some('ơ'),
        ('o', '\u{0323}') => Some('ọ'),
        ('o', '\u{0328}') => Some('ǫ'),
        ('u', '\u{0300}') => Some('ù'),
        ('u', '\u{0301}') => Some('ú'),
        ('u', '\u{0302}') => Some('û'),
        ('u', '\u{0303}') => Some('ũ'),
        ('u', '\u{0304}') => Some('ū'),
        ('u', '\u{0306}') => Some('ŭ'),
        ('u', '\u{0308}') => Some('ü'),
        ('u', '\u{0309}') => Some('ủ'),
        ('u', '\u{030A}') => Some('ů'),
        ('u', '\u{030B}') => Some('ű'),
        ('u', '\u{030C}') => Some('ǔ'),
        ('u', '\u{031B}') => Some('ư'),
        ('u', '\u{0323}') => Some('ụ'),
        ('u', '\u{0328}') => Some('ų'),
        ('y', '\u{0300}') => Some('ỳ'),
        ('y', '\u{0301}') => Some('ý'),
        ('y', '\u{0302}') => Some('ŷ'),
        ('y', '\u{0303}') => Some('ỹ'),
        ('y', '\u{0304}') => Some('ȳ'),
        ('y', '\u{0307}') => Some('ẏ'),
        ('y', '\u{0308}') => Some('ÿ'),
        ('y', '\u{0309}') => Some('ỷ'),
        ('y', '\u{030A}') => Some('ẙ'),
        ('y', '\u{0323}') => Some('ỵ'),
        ('Â', '\u{0300}') => Some('Ầ'),
        ('Â', '\u{0301}') => Some('Ấ'),
        ('Â', '\u{0303}') => Some('Ẫ'),
        ('Â', '\u{0309}') => Some('Ẩ'),
        ('Â', '\u{0323}') => Some('Ậ'),
        ('Ä', '\u{0304}') => Some('Ǟ'),
        ('Ê', '\u{0300}') => Some('Ề'),
        ('Ê', '\u{0301}') => Some('Ế'),
        ('Ê', '\u{0303}') => Some('Ễ'),
        ('Ê', '\u{0309}') => Some('Ể'),
        ('Ê', '\u{0323}') => Some('Ệ'),
        ('Ï', '\u{0301}') => Some('Ḯ'),
        ('Ô', '\u{0300}') => Some('Ồ'),
        ('Ô', '\u{0301}') => Some('Ố'),
        ('Ô', '\u{0303}') => Some('Ỗ'),
        ('Ô', '\u{0309}') => Some('Ổ'),
        ('Ô', '\u{0323}') => Some('Ộ'),
        ('Ö', '\u{0304}') => Some('Ȫ'),
        ('Ü', '\u{0300}') => Some('Ǜ'),
        ('Ü', '\u{0301}') => Some('Ǘ'),
        ('Ü', '\u{0304}') => Some('Ǖ'),
        ('Ü', '\u{030C}') => Some('Ǚ'),
        ('â', '\u{0300}') => Some('ầ'),
        ('â', '\u{0301}') => Some('ấ'),
        ('â', '\u{0303}') => Some('ẫ'),
        ('â', '\u{0309}') => Some('ẩ'),
        ('â', '\u{0323}') => Some('ậ'),
        ('ä', '\u{0304}') => Some('ǟ'),
        ('å', '\u{0301}') => Some('ǻ'),
        ('æ', '\u{0301}') => Some('ǽ'),
        ('æ', '\u{0304}') => Some('ǣ'),
        ('ç', '\u{0301}') => Some('ḉ'),
        ('ê', '\u{0300}') => Some('ề'),
        ('ê', '\u{0301}') => Some('ế'),
        ('ê', '\u{0303}') => Some('ễ'),
        ('ê', '\u{0309}') => Some('ể'),
        ('ê', '\u{0323}') => Some('ệ'),
        ('ï', '\u{0301}') => Some('ḯ'),
        ('ò', '\u{031B}') => Some('ờ'),
        ('ó', '\u{031B}') => Some('ớ'),
        ('ô', '\u{0300}') => Some('ồ'),
        ('ô', '\u{0301}') => Some('ố'),
        ('ô', '\u{0303}') => Some('ỗ'),
        ('ô', '\u{0309}') => Some('ổ'),
        ('ô', '\u{0323}') => Some('ộ'),
        ('õ', '\u{0301}') => Some('ṍ'),
        ('õ', '\u{0304}') => Some('ȭ'),
        ('õ', '\u{0308}') => Some('ṏ'),
        ('õ', '\u{031B}') => Some('ỡ'),
        ('ö', '\u{0304}') => Some('ȫ'),
        ('ø', '\u{0301}') => Some('ǿ'),
        ('ù', '\u{031B}') => Some('ừ'),
        ('ú', '\u{031B}') => Some('ứ'),
        ('ü', '\u{0300}') => Some('ǜ'),
        ('ü', '\u{0301}') => Some('ǘ'),
        ('ü', '\u{0304}') => Some('ǖ'),
        ('ü', '\u{030C}') => Some('ǚ'),
        ('Ă', '\u{0300}') => Some('Ằ'),
        ('Ă', '\u{0301}') => Some('Ắ'),
        ('Ă', '\u{0303}') => Some('Ẵ'),
        ('Ă', '\u{0309}') => Some('Ẳ'),
        ('Ă', '\u{0323}') => Some('Ặ'),
        ('ă', '\u{0300}') => Some('ằ'),
        ('ă', '\u{0301}') => Some('ắ'),
        ('ă', '\u{0303}') => Some('ẵ'),
        ('ă', '\u{0309}') => Some('ẳ'),
        ('ă', '\u{0323}') => Some('ặ'),
        ('Ơ', '\u{0300}') => Some('Ờ'),
        ('Ơ', '\u{0301}') => Some('Ớ'),
        ('Ơ', '\u{0303}') => Some('Ỡ'),
        ('Ơ', '\u{0309}') => Some('Ở'),
        ('Ơ', '\u{0323}') => Some('Ợ'),
        ('ơ', '\u{0300}') => Some('ờ'),
        ('ơ', '\u{0301}') => Some('ớ'),
        ('ơ', '\u{0303}') => Some('ỡ'),
        ('ơ', '\u{0309}') => Some('ở'),
        ('ơ', '\u{0323}') => Some('ợ'),
        ('Ư', '\u{0300}') => Some('Ừ'),
        ('Ư', '\u{0301}') => Some('Ứ'),
        ('Ư', '\u{0303}') => Some('Ữ'),
        ('Ư', '\u{0309}') => Some('Ử'),
        ('Ư', '\u{0323}') => Some('Ự'),
        ('ư', '\u{0300}') => Some('ừ'),
        ('ư', '\u{0301}') => Some('ứ'),
        ('ư', '\u{0303}') => Some('ữ'),
        ('ư', '\u{0309}') => Some('ử'),
        ('ư', '\u{0323}') => Some('ự'),
                _ => None,
            };
            if let Some(composed) = composed {
                *out.last_mut().unwrap() = composed;
                continue;
            }
        }
        out.push(c);
    }
    out.into_iter().collect()
}

/// Kotlin `addSyllable`: fold a syllable starting with a combining mark
/// into the previous one and NFC-compose the result (Latin table above).
fn add_syllable(words: &mut Vec<SyncedWord>, syllable: SyncedWord) {
    match words.last_mut() {
        Some(previous) if starts_with_combining_mark(&syllable.word) => {
            previous.word.push_str(&syllable.word);
            previous.word = compose_latin(&previous.word);
            previous.end_time_ms = match (previous.end_time_ms, syllable.end_time_ms) {
                (Some(a), Some(b)) => Some(a.max(b)),
                (Some(a), None) => Some(a),
                (None, other) => other,
            };
        }
        _ => words.push(syllable),
    }
}

/// Kotlin `parseTimedWords`. A syllable starts a new visual word only when
/// whitespace separates it from the one before; a tag with no text after it
/// marks when the previous syllable ends.
fn parse_timed_words(text: &str, line_timestamp_ms: i64) -> Vec<SyncedWord> {
    // Kotlin splits with the lookahead (?=<mm:ss.xx>): parts start at each
    // word tag, plus any leading untagged text.
    let bytes = text.as_bytes();
    let mut split_points: Vec<usize> = Vec::new();
    for i in 0..bytes.len() {
        if bytes[i] == b'<' && match_word_tag(bytes, i).is_some() {
            split_points.push(i);
        }
    }
    let mut parts: Vec<&str> = Vec::with_capacity(split_points.len() + 1);
    let mut prev = 0usize;
    for &point in &split_points {
        parts.push(&text[prev..point]);
        prev = point;
    }
    parts.push(&text[prev..]);

    let mut words: Vec<SyncedWord> = Vec::new();
    let mut pending_word_boundary = false;

    for part in parts {
        if part.is_empty() {
            continue;
        }
        let part_bytes = part.as_bytes();
        let tag = (0..part_bytes.len()).find_map(|i| {
            if part_bytes[i] == b'<' {
                match_word_tag(part_bytes, i).map(|(ts, end)| (ts, end))
            } else {
                None
            }
        });
        match tag {
            Some((word_timestamp, tag_end)) => {
                let after_tag = &part[tag_end..];
                let raw_word = match after_tag.find('<') {
                    Some(idx) => &after_tag[..idx],
                    None => after_tag,
                };
                let word_text = strip_format_characters(raw_word);
                let timed_raw = substring_before(
                    substring_before(
                        substring_before(substring_before(&word_text, "\n"), "\r"),
                        "\\n",
                    ),
                    "\\r",
                );
                let starts_new_word = words.is_empty()
                    || pending_word_boundary
                    || timed_raw.chars().next().map_or(false, is_ws);
                let timed_text = trim_k(timed_raw);
                let ends_with_whitespace = timed_raw.chars().last().map_or(false, is_ws);
                // A bare closing tag neither starts nor cancels a word break.
                pending_word_boundary = if timed_text.is_empty() {
                    pending_word_boundary || ends_with_whitespace
                } else {
                    ends_with_whitespace
                };
                if timed_text.is_empty() {
                    end_last_syllable_at(&mut words, word_timestamp as i32);
                } else {
                    add_syllable(
                        &mut words,
                        SyncedWord {
                            time_ms: word_timestamp as i32,
                            word: timed_text.to_string(),
                            starts_new_word,
                            end_time_ms: None,
                        },
                    );
                }
            }
            None => {
                if words.is_empty() {
                    let leading = strip_format_characters(part);
                    let starts_new_word =
                        pending_word_boundary || leading.chars().next().map_or(false, is_ws);
                    let visible_leading = trim_k(&leading);
                    pending_word_boundary = leading.chars().last().map_or(false, is_ws);
                    if !visible_leading.is_empty() {
                        words.push(SyncedWord {
                            time_ms: line_timestamp_ms as i32,
                            word: visible_leading.to_string(),
                            starts_new_word: words.is_empty() || starts_new_word,
                            end_time_ms: None,
                        });
                    }
                } else if part.chars().any(is_ws) {
                    pending_word_boundary = true;
                }
            }
        }
    }
    words
}

/// Kotlin `parseBackgroundVocals`.
fn parse_background_vocals(raw_body: &str, anchor_time_ms: i64) -> Option<BackgroundVocals> {
    let body_owned = strip_format_characters(raw_body);
    let body = trim_k(&body_owned);
    let text = trim_k(&remove_word_tags(body)).to_string();
    if text.is_empty() {
        return None;
    }
    let words = if contains_word_tag(body) {
        parse_timed_words(body, anchor_time_ms)
    } else {
        Vec::new()
    };
    Some(BackgroundVocals {
        text,
        words: if words.is_empty() { None } else { Some(words) },
    })
}

/// Kotlin `BackgroundVocals?.mergedWith`.
fn merge_background(
    existing: Option<BackgroundVocals>,
    next: BackgroundVocals,
) -> BackgroundVocals {
    let Some(existing) = existing else {
        return next;
    };
    let merged_words = match (existing.words, next.words) {
        (Some(mut words), Some(next_words)) => {
            for (index, mut word) in next_words.into_iter().enumerate() {
                if index == 0 {
                    word.starts_new_word = true;
                }
                words.push(word);
            }
            Some(words)
        }
        _ => None,
    };
    BackgroundVocals {
        text: format!("{} {}", existing.text, next.text),
        words: merged_words,
    }
}

/// Kotlin `isTranslationCreditLine`: `^\s*by\s*[:：].+` case-insensitive,
/// after stripping LRC timestamps and trimming (`.` excludes newlines).
fn is_translation_credit_line(line: &str) -> bool {
    let normalized_owned = strip_lrc_timestamps(line);
    let normalized = trim_k(&normalized_owned);
    if normalized.is_empty() {
        return false;
    }
    let rest = normalized.trim_start_matches(is_regex_space);
    let mut chars = rest.chars();
    match (chars.next(), chars.next()) {
        (Some(b), Some(y)) if (b == 'b' || b == 'B') && (y == 'y' || y == 'Y') => {}
        _ => return false,
    }
    let after_by = rest[2..].trim_start_matches(is_regex_space);
    let after_colon = match after_by
        .strip_prefix(':')
        .or_else(|| after_by.strip_prefix('\u{FF1A}'))
    {
        Some(s) => s,
        None => return false,
    };
    !after_colon.is_empty() && !after_colon.contains(['\n', '\r'])
}

/// Kotlin `pairTranslationLines`: consecutive lines sharing a timestamp pair
/// up as original + translation (one translation per original; a different
/// voice is a duet part; an empty main line takes no translation this way;
/// trailing "by: …" credit lines join the translation).
fn pair_translation_lines(lines: Vec<SyncedLine>) -> Vec<SyncedLine> {
    if lines.len() < 2 {
        return lines;
    }
    let mut result: Vec<SyncedLine> = Vec::with_capacity(lines.len());
    let mut i = 0usize;
    while i < lines.len() {
        let current = &lines[i];
        let next = lines.get(i + 1);
        let pairable = match next {
            Some(next) => {
                next.time_ms == current.time_ms
                    && current.translation.is_none()
                    && !is_blank(&current.line)
                    && !is_blank(&next.line)
                    && (next.voice.is_none() || next.voice == current.voice)
            }
            None => false,
        };
        if pairable {
            let next = &lines[i + 1];
            let mut translation_parts: Vec<String> = vec![next.line.clone()];
            let mut consumed = 2usize;
            while let Some(trailing) = lines.get(i + consumed) {
                if trailing.time_ms != current.time_ms
                    || !is_translation_credit_line(&trailing.line)
                {
                    break;
                }
                translation_parts.push(trailing.line.clone());
                consumed += 1;
            }
            let mut paired = current.clone();
            paired.translation = Some(translation_parts.join("\n"));
            if paired.background.is_none() {
                paired.background = next.background.clone();
            }
            result.push(paired);
            i += consumed;
        } else {
            result.push(current.clone());
            i += 1;
        }
    }
    result
}

/// Matches `^\[(\d+),(\d+)\](.*)$`; returns (group1, group2, body) as raw
/// digit strings so overflow handling can mirror Kotlin's `toLongOrNull`.
fn match_kugou_line(line: &str) -> Option<(&str, &str, &str)> {
    let bytes = line.as_bytes();
    if byte_at(bytes, 0) != Some(b'[') {
        return None;
    }
    let mut i = 1usize;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
    }
    if i == 1 || byte_at(bytes, i) != Some(b',') {
        return None;
    }
    let first = &line[1..i];
    let second_start = i + 1;
    let mut j = second_start;
    while j < bytes.len() && bytes[j].is_ascii_digit() {
        j += 1;
    }
    if j == second_start || byte_at(bytes, j) != Some(b']') {
        return None;
    }
    Some((first, &line[second_start..j], &line[j + 1..]))
}

/// Kotlin `String.toLongOrNull()` for a digit string (no sign): `None` on
/// overflow. (Signs are handled by [`parse_kotlin_long`].)
fn parse_digits_long(digits: &str) -> Option<i64> {
    let mut value: i64 = 0;
    for b in digits.bytes() {
        if !b.is_ascii_digit() {
            return None;
        }
        value = value.checked_mul(10)?.checked_add(i64::from(b - b'0'))?;
    }
    Some(value)
}

/// Kotlin `String.toLongOrNull()`: optional sign, digits only, no spaces.
fn parse_kotlin_long(s: &str) -> Option<i64> {
    let (negative, digits) = match s.strip_prefix('-') {
        Some(rest) => (true, rest),
        None => (false, s.strip_prefix('+').unwrap_or(s)),
    };
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    if negative {
        // Accumulate negatively so i64::MIN parses.
        let mut value: i64 = 0;
        for b in digits.bytes() {
            value = value.checked_mul(10)?.checked_sub(i64::from(b - b'0'))?;
        }
        Some(value)
    } else {
        parse_digits_long(digits)
    }
}

/// Kotlin `looksLikeKugouFormat`.
fn looks_like_kugou(text: &str) -> bool {
    split_lines(text).iter().any(|raw| {
        let line = trim_k(raw);
        if line.is_empty() || is_metadata_line(line) {
            return false;
        }
        match match_kugou_line(line) {
            Some((first, _, _)) => parse_digits_long(first).unwrap_or(0) > 999,
            None => false,
        }
    })
}

/// One Kugou word token `<offsetMs,durationMs,flag>text` found by scanning.
struct KugouToken<'a> {
    start: usize,
    end: usize, // end of the whole match, including the text group
    offset_raw: &'a str,
    duration_raw: &'a str,
    text: &'a str,
}

fn find_kugou_token(body: &str, from: usize) -> Option<KugouToken<'_>> {
    let bytes = body.as_bytes();
    let mut i = from;
    while i < bytes.len() {
        if bytes[i] != b'<' {
            i += 1;
            continue;
        }
        if let Some(token) = match_kugou_token_at(body, i) {
            return Some(token);
        }
        i += 1;
    }
    None
}

fn match_kugou_token_at(body: &str, at: usize) -> Option<KugouToken<'_>> {
    let bytes = body.as_bytes();
    let mut groups: [&str; 3] = ["", "", ""];
    let mut i = at + 1;
    for (g, group) in groups.iter_mut().enumerate() {
        let start = i;
        while i < bytes.len() && bytes[i].is_ascii_digit() {
            i += 1;
        }
        if i == start {
            return None;
        }
        *group = &body[start..i];
        let expected = if g < 2 { b',' } else { b'>' };
        if byte_at(bytes, i) != Some(expected) {
            return None;
        }
        i += 1;
    }
    let text_start = i;
    while i < bytes.len() && bytes[i] != b'<' {
        i += 1;
    }
    Some(KugouToken {
        start: at,
        end: i,
        offset_raw: groups[0],
        duration_raw: groups[1],
        text: &body[text_start..i],
    })
}

/// Scripts that normally do not put a space between every timed glyph
/// (Kotlin `usesVisibleInterWordSpacing`, inverted).
fn uses_visible_inter_word_spacing(c: char) -> bool {
    !matches!(c,
        // Han
        '\u{3400}'..='\u{4DBF}'
        | '\u{4E00}'..='\u{9FFF}'
        | '\u{F900}'..='\u{FAFF}'
        | '\u{20000}'..='\u{2FA1F}'
        // Hiragana / Katakana
        | '\u{3040}'..='\u{309F}'
        | '\u{30A0}'..='\u{30FF}'
        | '\u{31F0}'..='\u{31FF}'
        | '\u{FF66}'..='\u{FF9D}'
        | '\u{1B001}'..='\u{1B11F}'
        // Hangul
        | '\u{1100}'..='\u{11FF}'
        | '\u{3130}'..='\u{318F}'
        | '\u{A960}'..='\u{A97F}'
        | '\u{AC00}'..='\u{D7AF}'
        | '\u{D7B0}'..='\u{D7FF}'
        // Thai / Lao / Khmer / Myanmar
        | '\u{0E00}'..='\u{0E7F}'
        | '\u{0E80}'..='\u{0EFF}'
        | '\u{1780}'..='\u{17FF}'
        | '\u{1000}'..='\u{109F}'
        | '\u{A9E0}'..='\u{A9FF}'
        | '\u{AA60}'..='\u{AA7F}'
    )
}

/// Kotlin `shouldSeparateKugouTokens`.
fn should_separate_kugou_tokens(previous: Option<&str>, current: &str) -> bool {
    let previous_char = match previous.and_then(|p| p.chars().rev().find(|&c| !is_ws(c))) {
        Some(c) => c,
        None => return false,
    };
    let current_char = match current.chars().find(|&c| !is_ws(c)) {
        Some(c) => c,
        None => return false,
    };
    if current_char.is_alphanumeric() {
        if previous_char.is_alphanumeric() {
            uses_visible_inter_word_spacing(previous_char)
                && uses_visible_inter_word_spacing(current_char)
        } else {
            !matches!(
                previous_char,
                '\'' | '\u{2019}' | '-' | '\u{2010}' | '\u{2011}'
            )
        }
    } else {
        false
    }
}

/// Kotlin `parseKugouLyrics`. Word offsets are relative to the line start;
/// an optional `[offset:N]` header shifts all timestamps.
fn parse_kugou_lyrics(text: &str) -> Lyrics {
    let lines = split_lines(text);
    // Kotlin: first line whose trim starts with "[offset:" (ignoreCase),
    // then a case-SENSITIVE removePrefix("[offset:") — so "[OFFSET:500]"
    // fails to parse and the offset stays 0. Mirrored exactly.
    let global_offset_ms: i64 = lines
        .iter()
        .map(|raw| trim_k(raw))
        .find(|line| line.len() >= 8 && line.as_bytes()[..8].eq_ignore_ascii_case(b"[offset:"))
        .and_then(|line| {
            let without_prefix = line.strip_prefix("[offset:").unwrap_or(line);
            let without_suffix = without_prefix.strip_suffix(']').unwrap_or(without_prefix);
            parse_kotlin_long(trim_k(without_suffix))
        })
        .unwrap_or(0);

    let mut synced_lines: Vec<SyncedLine> = Vec::new();

    for raw in &lines {
        let line = trim_k(raw);
        if line.is_empty() || is_metadata_line(line) {
            continue;
        }
        let Some((start_raw, _duration_raw, body)) = match_kugou_line(line) else {
            continue;
        };
        let Some(line_start_base) = parse_digits_long(start_raw) else {
            continue;
        };
        let line_start_ms = line_start_base.wrapping_add(global_offset_ms);
        if line_start_ms <= 999 && global_offset_ms == 0 {
            continue;
        }

        let mut words: Vec<SyncedWord> = Vec::new();
        let mut previous_ends_with_space = true;
        let mut search_from = 0usize;
        while let Some(token) = find_kugou_token(body, search_from) {
            search_from = token.end;
            let word_offset_ms = parse_digits_long(token.offset_raw).unwrap_or(0);
            let word_duration_ms = parse_digits_long(token.duration_raw).unwrap_or(0);
            let raw_text = token.text;
            let word_text = trim_k(raw_text);
            let starts_new = words.is_empty()
                || previous_ends_with_space
                || raw_text.chars().next().map_or(false, is_ws)
                || (word_offset_ms > 0
                    && should_separate_kugou_tokens(
                        words.last().map(|w| w.word.as_str()),
                        word_text,
                    ));
            previous_ends_with_space = raw_text.chars().last().map_or(false, is_ws);
            if word_text.is_empty() {
                continue;
            }
            let word_start_ms = line_start_ms.wrapping_add(word_offset_ms);
            add_syllable(
                &mut words,
                SyncedWord {
                    time_ms: word_start_ms as i32,
                    word: word_text.to_string(),
                    starts_new_word: starts_new,
                    end_time_ms: if word_duration_ms > 0 {
                        Some(word_start_ms.wrapping_add(word_duration_ms) as i32)
                    } else {
                        None
                    },
                },
            );
        }

        // Plain text: word tokens replaced by their text group, trimmed.
        let mut plain = String::with_capacity(body.len());
        let mut copied_up_to = 0usize;
        let mut search_from = 0usize;
        while let Some(token) = find_kugou_token(body, search_from) {
            plain.push_str(&body[copied_up_to..token.start]);
            plain.push_str(token.text);
            copied_up_to = token.end;
            search_from = token.end;
        }
        plain.push_str(&body[copied_up_to..]);
        let plain_text = trim_k(&plain).to_string();

        if plain_text.is_empty() && words.is_empty() {
            continue;
        }
        synced_lines.push(SyncedLine {
            time_ms: line_start_ms as i32,
            line: plain_text,
            words: if words.is_empty() { None } else { Some(words) },
            translation: None,
            voice: None,
            background: None,
        });
    }

    if synced_lines.is_empty() {
        return Lyrics::Plain(Vec::new());
    }
    synced_lines.sort_by_key(|line| line.time_ms);
    Lyrics::Synced(pair_translation_lines(synced_lines))
}

/// Parses lyrics text in LRC (plain / enhanced / with `[bg:]`, `[tr:]`,
/// `vN:` voices and same-timestamp translations) or Kugou word-by-word
/// format; anything else comes back as plain lines. Mirrors Kotlin
/// `LyricsUtils.parseLyrics`, except: TTML must be converted to LRC by the
/// caller first, romanization is applied by the caller afterwards, and the
/// input is not NFC-normalized.
///
/// Input cap: more than 2,000,000 bytes returns `Plain(empty)`.
pub fn parse_lyrics(text: &str) -> Lyrics {
    if text.len() > 2_000_000 {
        return Lyrics::Plain(Vec::new());
    }
    if text.is_empty() {
        return Lyrics::Plain(Vec::new());
    }

    let normalized_input = strip_leading_document_noise(text);

    if looks_like_kugou(normalized_input) {
        return parse_kugou_lyrics(normalized_input);
    }

    let mut synced_lines: Vec<SyncedLine> = Vec::new();
    let mut plain_lines: Vec<String> = Vec::new();
    let mut is_synced = false;
    // True while the only synced line is the empty one made for backing
    // vocals before any sung line.
    let mut holds_opening_background = false;

    for raw_line in split_lines(normalized_input) {
        let line = sanitize_lrc_line(raw_line);
        if line.is_empty() {
            continue;
        }

        // Checked before the metadata pattern, which "[bg: …]" would match.
        if let Some(body) = bracket_tag_body(&line, b"bg") {
            let anchor = synced_lines.last().map_or(0i64, |l| i64::from(l.time_ms));
            let Some(background) = parse_background_vocals(body, anchor) else {
                continue;
            };
            if let Some(previous) = synced_lines.last_mut() {
                let existing = previous.background.take();
                previous.background = Some(merge_background(existing, background));
            } else if let Some(bg_words) = background.words.as_ref().filter(|w| !w.is_empty()) {
                // Backing vocals before the first sung line get an empty
                // main line of their own.
                is_synced = true;
                holds_opening_background = true;
                let first_time = bg_words.first().map_or(0, |w| w.time_ms);
                synced_lines.push(SyncedLine {
                    time_ms: first_time,
                    line: String::new(),
                    words: None,
                    translation: None,
                    voice: None,
                    background: Some(background),
                });
            }
            continue;
        }

        // Also before metadata. Only read under a line with no main text.
        if let Some(body) = bracket_tag_body(&line, b"tr") {
            let translation = trim_k(&strip_format_characters(body)).to_string();
            if let Some(previous) = synced_lines.last_mut() {
                if is_blank(&previous.line) && !translation.is_empty() {
                    previous.translation = Some(match previous.translation.take() {
                        Some(existing) => format!("{existing}\n{translation}"),
                        None => translation,
                    });
                }
            }
            continue;
        }

        if is_metadata_line(&line) {
            continue;
        }

        if let Some((line_timestamp, rest)) = match_lrc_line(&line) {
            is_synced = true;
            let text_with_tags = strip_format_characters(trim_k(rest));
            let (voice, text) = split_voice_prefix(&strip_lrc_timestamps(&text_with_tags));

            let synced_line = if contains_word_tag(&text) {
                let words = parse_timed_words(&text, line_timestamp);
                SyncedLine {
                    time_ms: line_timestamp as i32,
                    line: remove_word_tags(&text),
                    words: if words.is_empty() { None } else { Some(words) },
                    translation: None,
                    voice,
                    background: None,
                }
            } else {
                SyncedLine {
                    time_ms: line_timestamp as i32,
                    line: text,
                    words: None,
                    translation: None,
                    voice,
                    background: None,
                }
            };

            // Backing vocals written just before a line at that line's own
            // time are sung with it, unless a `[tr: …]` line already gave
            // them a translation of their own.
            let opening_background = if holds_opening_background && synced_lines.len() == 1 {
                match synced_lines.first() {
                    Some(opening)
                        if is_blank(&opening.line)
                            && opening.translation.is_none()
                            && opening.time_ms == synced_line.time_ms =>
                    {
                        opening.background.clone()
                    }
                    _ => None,
                }
            } else {
                None
            };
            holds_opening_background = false;
            if let Some(background) = opening_background {
                let mut merged = synced_line;
                merged.background = Some(background);
                if let Some(slot) = synced_lines.first_mut() {
                    *slot = merged;
                }
            } else {
                synced_lines.push(synced_line);
            }
        } else {
            let stripped = strip_lrc_timestamps(&strip_format_characters(&line));
            if is_synced && !synced_lines.is_empty() {
                if let Some(last) = synced_lines.last_mut() {
                    if last.line.is_empty() {
                        last.line = stripped;
                    } else {
                        last.line.push('\n');
                        last.line.push_str(&stripped);
                    }
                }
            } else {
                plain_lines.push(stripped);
            }
        }
    }

    if is_synced && !synced_lines.is_empty() {
        synced_lines.sort_by_key(|line| line.time_ms);
        Lyrics::Synced(pair_translation_lines(synced_lines))
    } else {
        Lyrics::Plain(plain_lines)
    }
}

// ---------------------------------------------------------------------------
// Subtitle decoding (VideoSubtitleNormalizer.decode)
// ---------------------------------------------------------------------------

/// Windows-1256 mapping for bytes 0x80..=0xFF (0x00..=0x7F are identity).
const WINDOWS_1256_HIGH: [char; 128] = [
    '\u{20AC}', '\u{067E}', '\u{201A}', '\u{0192}', '\u{201E}', '\u{2026}', '\u{2020}', '\u{2021}',
    '\u{02C6}', '\u{2030}', '\u{0679}', '\u{2039}', '\u{0152}', '\u{0686}', '\u{0698}', '\u{0688}',
    '\u{06AF}', '\u{2018}', '\u{2019}', '\u{201C}', '\u{201D}', '\u{2022}', '\u{2013}', '\u{2014}',
    '\u{06A9}', '\u{2122}', '\u{0691}', '\u{203A}', '\u{0153}', '\u{200C}', '\u{200D}', '\u{06BA}',
    '\u{00A0}', '\u{060C}', '\u{00A2}', '\u{00A3}', '\u{00A4}', '\u{00A5}', '\u{00A6}', '\u{00A7}',
    '\u{00A8}', '\u{00A9}', '\u{06BE}', '\u{00AB}', '\u{00AC}', '\u{00AD}', '\u{00AE}', '\u{00AF}',
    '\u{00B0}', '\u{00B1}', '\u{00B2}', '\u{00B3}', '\u{00B4}', '\u{00B5}', '\u{00B6}', '\u{00B7}',
    '\u{00B8}', '\u{00B9}', '\u{061B}', '\u{00BB}', '\u{00BC}', '\u{00BD}', '\u{00BE}', '\u{061F}',
    '\u{06C1}', '\u{0621}', '\u{0622}', '\u{0623}', '\u{0624}', '\u{0625}', '\u{0626}', '\u{0627}',
    '\u{0628}', '\u{0629}', '\u{062A}', '\u{062B}', '\u{062C}', '\u{062D}', '\u{062E}', '\u{062F}',
    '\u{0630}', '\u{0631}', '\u{0632}', '\u{0633}', '\u{0634}', '\u{0635}', '\u{0636}', '\u{00D7}',
    '\u{0637}', '\u{0638}', '\u{0639}', '\u{063A}', '\u{0640}', '\u{0641}', '\u{0642}', '\u{0643}',
    '\u{00E0}', '\u{0644}', '\u{00E2}', '\u{0645}', '\u{0646}', '\u{0647}', '\u{0648}', '\u{00E7}',
    '\u{00E8}', '\u{00E9}', '\u{00EA}', '\u{00EB}', '\u{0649}', '\u{064A}', '\u{00EE}', '\u{00EF}',
    '\u{064B}', '\u{064C}', '\u{064D}', '\u{064E}', '\u{00F4}', '\u{064F}', '\u{0650}', '\u{00F7}',
    '\u{0651}', '\u{00F9}', '\u{0652}', '\u{00FB}', '\u{00FC}', '\u{200E}', '\u{200F}', '\u{06D2}',
];

/// Windows-1252 mapping for bytes 0x80..=0xFF (0x00..=0x7F are identity).
/// The five undefined bytes (0x81, 0x8D, 0x8F, 0x90, 0x9D) decode to
/// U+FFFD, matching a replacing charset decoder.
const WINDOWS_1252_HIGH: [char; 128] = [
    '\u{20AC}', '\u{FFFD}', '\u{201A}', '\u{0192}', '\u{201E}', '\u{2026}', '\u{2020}', '\u{2021}',
    '\u{02C6}', '\u{2030}', '\u{0160}', '\u{2039}', '\u{0152}', '\u{FFFD}', '\u{017D}', '\u{FFFD}',
    '\u{FFFD}', '\u{2018}', '\u{2019}', '\u{201C}', '\u{201D}', '\u{2022}', '\u{2013}', '\u{2014}',
    '\u{02DC}', '\u{2122}', '\u{0161}', '\u{203A}', '\u{0153}', '\u{FFFD}', '\u{017E}', '\u{0178}',
    '\u{00A0}', '\u{00A1}', '\u{00A2}', '\u{00A3}', '\u{00A4}', '\u{00A5}', '\u{00A6}', '\u{00A7}',
    '\u{00A8}', '\u{00A9}', '\u{00AA}', '\u{00AB}', '\u{00AC}', '\u{00AD}', '\u{00AE}', '\u{00AF}',
    '\u{00B0}', '\u{00B1}', '\u{00B2}', '\u{00B3}', '\u{00B4}', '\u{00B5}', '\u{00B6}', '\u{00B7}',
    '\u{00B8}', '\u{00B9}', '\u{00BA}', '\u{00BB}', '\u{00BC}', '\u{00BD}', '\u{00BE}', '\u{00BF}',
    '\u{00C0}', '\u{00C1}', '\u{00C2}', '\u{00C3}', '\u{00C4}', '\u{00C5}', '\u{00C6}', '\u{00C7}',
    '\u{00C8}', '\u{00C9}', '\u{00CA}', '\u{00CB}', '\u{00CC}', '\u{00CD}', '\u{00CE}', '\u{00CF}',
    '\u{00D0}', '\u{00D1}', '\u{00D2}', '\u{00D3}', '\u{00D4}', '\u{00D5}', '\u{00D6}', '\u{00D7}',
    '\u{00D8}', '\u{00D9}', '\u{00DA}', '\u{00DB}', '\u{00DC}', '\u{00DD}', '\u{00DE}', '\u{00DF}',
    '\u{00E0}', '\u{00E1}', '\u{00E2}', '\u{00E3}', '\u{00E4}', '\u{00E5}', '\u{00E6}', '\u{00E7}',
    '\u{00E8}', '\u{00E9}', '\u{00EA}', '\u{00EB}', '\u{00EC}', '\u{00ED}', '\u{00EE}', '\u{00EF}',
    '\u{00F0}', '\u{00F1}', '\u{00F2}', '\u{00F3}', '\u{00F4}', '\u{00F5}', '\u{00F6}', '\u{00F7}',
    '\u{00F8}', '\u{00F9}', '\u{00FA}', '\u{00FB}', '\u{00FC}', '\u{00FD}', '\u{00FE}', '\u{00FF}',
];

fn decode_single_byte(bytes: &[u8], high_table: &[char; 128]) -> String {
    let mut out = String::with_capacity(bytes.len());
    for &b in bytes {
        if b < 0x80 {
            out.push(char::from(b));
        } else if let Some(&c) = high_table.get(usize::from(b - 0x80)) {
            out.push(c);
        }
    }
    out
}

fn decode_utf16(bytes: &[u8], little_endian: bool) -> String {
    let unit_at = |i: usize| -> Option<u16> {
        let a = *bytes.get(i)?;
        let b = *bytes.get(i + 1)?;
        Some(if little_endian {
            u16::from_le_bytes([a, b])
        } else {
            u16::from_be_bytes([a, b])
        })
    };
    let mut out = String::with_capacity(bytes.len() / 2);
    let mut i = 0usize;
    while i < bytes.len() {
        let Some(unit) = unit_at(i) else {
            // Odd trailing byte: incomplete sequence, replaced like Java.
            out.push('\u{FFFD}');
            break;
        };
        i += 2;
        if (0xD800..0xDC00).contains(&unit) {
            // High surrogate: combine with a following low surrogate.
            match unit_at(i) {
                Some(low) if (0xDC00..0xE000).contains(&low) => {
                    i += 2;
                    let code =
                        0x1_0000 + ((u32::from(unit) - 0xD800) << 10) + (u32::from(low) - 0xDC00);
                    out.push(char::from_u32(code).unwrap_or('\u{FFFD}'));
                }
                _ => out.push('\u{FFFD}'),
            }
        } else if (0xDC00..0xE000).contains(&unit) {
            out.push('\u{FFFD}');
        } else {
            out.push(char::from_u32(u32::from(unit)).unwrap_or('\u{FFFD}'));
        }
    }
    out
}

/// Kotlin `looksArabic`: at least one non-ASCII char, and at least half of
/// the non-ASCII chars are in the Arabic block U+0600..=U+06FF.
fn looks_arabic(text: &str) -> bool {
    let mut non_ascii: u64 = 0;
    let mut arabic: u64 = 0;
    for c in text.chars() {
        if (c as u32) > 127 {
            non_ascii += 1;
            if ('\u{0600}'..='\u{06FF}').contains(&c) {
                arabic += 1;
            }
        }
    }
    non_ascii > 0 && arabic * 2 >= non_ascii
}

/// Decodes subtitle bytes like Kotlin `VideoSubtitleNormalizer.decode`:
/// UTF-8 / UTF-16LE / UTF-16BE BOMs first (all reported `was_utf8: false`,
/// as in Kotlin), then strict UTF-8 (`was_utf8: true`), then windows-1256
/// when the result really looks Arabic/Persian, else windows-1252.
/// `persian_letters` converts Arabic yeh/kaf (U+064A/U+0643) to the Persian
/// letters (U+06CC/U+06A9) on the windows-1256 path, as Kotlin does for a
/// Persian locale.
pub fn decode_subtitle(bytes: &[u8], persian_letters: bool) -> DecodedSubtitle {
    if bytes.len() >= 3 && bytes[0] == 0xEF && bytes[1] == 0xBB && bytes[2] == 0xBF {
        return DecodedSubtitle {
            text: String::from_utf8_lossy(&bytes[3..]).into_owned(),
            was_utf8: false,
        };
    }
    if bytes.len() >= 2 && bytes[0] == 0xFF && bytes[1] == 0xFE {
        return DecodedSubtitle {
            text: decode_utf16(&bytes[2..], true),
            was_utf8: false,
        };
    }
    if bytes.len() >= 2 && bytes[0] == 0xFE && bytes[1] == 0xFF {
        return DecodedSubtitle {
            text: decode_utf16(&bytes[2..], false),
            was_utf8: false,
        };
    }
    if let Ok(text) = std::str::from_utf8(bytes) {
        return DecodedSubtitle {
            text: text.to_string(),
            was_utf8: true,
        };
    }

    // Not valid UTF-8: legacy 8-bit encoding.
    let arabic = decode_single_byte(bytes, &WINDOWS_1256_HIGH);
    if looks_arabic(&arabic) {
        let text = if persian_letters {
            arabic
                .replace('\u{064A}', "\u{06CC}")
                .replace('\u{0643}', "\u{06A9}")
        } else {
            arabic
        };
        return DecodedSubtitle {
            text,
            was_utf8: false,
        };
    }
    DecodedSubtitle {
        text: decode_single_byte(bytes, &WINDOWS_1252_HIGH),
        was_utf8: false,
    }
}

// ---------------------------------------------------------------------------
// Subtitle shifting (VideoSubtitleNormalizer.shift)
// ---------------------------------------------------------------------------

/// One match of `(?:(\d{1,2}):)?(\d{1,2}):(\d{2})[.,](\d{2,3})`.
struct CueTimeMatch {
    start: usize,
    end: usize,
    had_hours: bool,
    total_ms: i128,
    separator: char,
}

fn find_cue_time(bytes: &[u8], from: usize) -> Option<CueTimeMatch> {
    for start in from..bytes.len() {
        if !bytes[start].is_ascii_digit() {
            continue;
        }
        // Regex backtracking order: optional hours present (2 then 1
        // digits), then absent; minutes 2 then 1; fraction 3 then 2.
        for hours_len in [Some(2usize), Some(1), None] {
            let (hours, minutes_at) = match hours_len {
                Some(len) => {
                    let Some(hours) = digits_at(bytes, start, len) else {
                        continue;
                    };
                    if byte_at(bytes, start + len) != Some(b':') {
                        continue;
                    }
                    (hours, start + len + 1)
                }
                None => (0, start),
            };
            for minutes_len in [2usize, 1] {
                let Some(minutes) = digits_at(bytes, minutes_at, minutes_len) else {
                    continue;
                };
                let seconds_at = minutes_at + minutes_len + 1;
                if byte_at(bytes, minutes_at + minutes_len) != Some(b':') {
                    continue;
                }
                let Some(seconds) = digits_at(bytes, seconds_at, 2) else {
                    continue;
                };
                let sep_at = seconds_at + 2;
                let separator = match byte_at(bytes, sep_at) {
                    Some(b',') => ',',
                    Some(b'.') => '.',
                    _ => continue,
                };
                for frac_len in [3usize, 2] {
                    if let Some(fraction) = digits_at(bytes, sep_at + 1, frac_len) {
                        let millis = if frac_len == 2 {
                            fraction * 10
                        } else {
                            fraction
                        };
                        let total_ms =
                            i128::from(((hours * 60 + minutes) * 60 + seconds) * 1000 + millis);
                        return Some(CueTimeMatch {
                            start,
                            end: sep_at + 1 + frac_len,
                            had_hours: hours_len.is_some(),
                            total_ms,
                            separator,
                        });
                    }
                }
            }
        }
    }
    None
}

fn format_shifted_cue_time(m: &CueTimeMatch, delay_ms: i64) -> String {
    let total = (m.total_ms + i128::from(delay_ms)).max(0);
    let h = total / 3_600_000;
    let mm = (total / 60_000) % 60;
    let s = (total / 1_000) % 60;
    let ms = total % 1_000;
    // Keep the original shape: SRT always has hours, VTT may omit them.
    if m.had_hours || h > 0 {
        format!("{h:02}:{mm:02}:{s:02}{}{ms:03}", m.separator)
    } else {
        format!("{mm:02}:{s:02}{}{ms:03}", m.separator)
    }
}

fn shift_cue_line(line: &str, delay_ms: i64) -> String {
    let bytes = line.as_bytes();
    let mut out = String::with_capacity(line.len());
    let mut copied_up_to = 0usize;
    let mut search_from = 0usize;
    while let Some(m) = find_cue_time(bytes, search_from) {
        out.push_str(&line[copied_up_to..m.start]);
        out.push_str(&format_shifted_cue_time(&m, delay_ms));
        copied_up_to = m.end;
        search_from = m.end;
    }
    out.push_str(&line[copied_up_to..]);
    out
}

/// Parses an ASS time `(\d+):(\d{2}):(\d{2})\.(\d{2})` in full; returns
/// total milliseconds. Absurd hour counts that would overflow are rejected
/// (Kotlin would throw on `toLong()`; here the field is left unchanged).
fn parse_ass_time(field: &str) -> Option<i128> {
    let bytes = field.as_bytes();
    let mut i = 0usize;
    let mut hours: i128 = 0;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        hours = hours
            .checked_mul(10)?
            .checked_add(i128::from(bytes[i] - b'0'))?;
        if hours > 1_000_000_000_000 {
            return None;
        }
        i += 1;
    }
    if i == 0 || byte_at(bytes, i) != Some(b':') {
        return None;
    }
    let minutes = digits_at(bytes, i + 1, 2)?;
    if byte_at(bytes, i + 3) != Some(b':') {
        return None;
    }
    let seconds = digits_at(bytes, i + 4, 2)?;
    if byte_at(bytes, i + 6) != Some(b'.') {
        return None;
    }
    let centis = digits_at(bytes, i + 7, 2)?;
    if i + 9 != bytes.len() {
        return None;
    }
    Some(
        ((hours * 60 + i128::from(minutes)) * 60 + i128::from(seconds)) * 1000
            + i128::from(centis) * 10,
    )
}

fn shift_ass_line(line: &str, delay_ms: i64) -> String {
    // Kotlin split(",", limit = 10): at most 10 parts, text keeps its commas.
    let mut parts: Vec<String> = line.splitn(10, ',').map(str::to_string).collect();
    if parts.len() < 10 {
        return line.to_string();
    }
    for i in 1..=2usize {
        let Some(total) = parts.get(i).and_then(|field| parse_ass_time(trim_k(field))) else {
            continue;
        };
        let t = (total + i128::from(delay_ms)).max(0);
        if let Some(slot) = parts.get_mut(i) {
            *slot = format!(
                "{}:{:02}:{:02}.{:02}",
                t / 3_600_000,
                (t / 60_000) % 60,
                (t / 1_000) % 60,
                (t % 1_000) / 10
            );
        }
    }
    parts.join(",")
}

/// Shifts every cue by `delay_ms` (clamped at zero), like Kotlin
/// `VideoSubtitleNormalizer.shift`: ASS/SSA `Dialogue:` lines when the mime
/// type mentions `ssa`/`ass`, otherwise SRT/VTT `-->` lines. Line endings
/// are normalized to `\n` and a trailing newline is dropped, matching
/// Kotlin's `lineSequence().joinToString("\n")`.
pub fn shift_subtitle(text: &str, mime_type: &str, delay_ms: i64) -> String {
    let mime_lower = mime_type.to_ascii_lowercase();
    let is_ass = mime_lower.contains("ssa") || mime_lower.contains("ass");
    split_lines(text)
        .iter()
        .map(|line| {
            if is_ass && line.starts_with("Dialogue:") {
                shift_ass_line(line, delay_ms)
            } else if !is_ass && line.contains("-->") {
                shift_cue_line(line, delay_ms)
            } else {
                (*line).to_string()
            }
        })
        .collect::<Vec<_>>()
        .join("\n")
}

// ---------------------------------------------------------------------------
// M3U playlists (M3uManager.parseContent / generateContent)
// ---------------------------------------------------------------------------

const PLAYLIST_ID_MARKER: &str = "#SOLINA-PLAYLIST-ID:";
const MAX_M3U_CHARACTERS: usize = 8 * 1024 * 1024;

/// Kotlin `normalizeEntry`.
fn normalize_entry(value: &str) -> String {
    trim_k(value).replace('\\', "/")
}

fn basename_of(normalized: &str) -> &str {
    match normalized.rfind('/') {
        Some(idx) => &normalized[idx + 1..],
        None => normalized,
    }
}

/// Inserts a song index for a key, keeping distinct indices but capping the
/// list at two: callers only need to tell 0 / 1 / many apart, and which song
/// when there is exactly one (Kotlin `distinctBy(Song::id)`).
fn insert_candidate(map: &mut HashMap<String, Vec<usize>>, key: String, song_index: usize) {
    let candidates = map.entry(key).or_default();
    if candidates.len() < 2 && !candidates.contains(&song_index) {
        candidates.push(song_index);
    }
}

/// Resolves M3U entries against the library, like Kotlin
/// `M3uManager.parseContent`. `song_keys` holds `(path, content_uri)` per
/// song, in library order; resolved entries come back as indices into it,
/// in playlist order, repeats preserved. Matching is exact (after trimming
/// and `\` → `/` normalization) first, then by basename; more than one
/// distinct song for an entry makes it ambiguous instead of picking one.
/// The `#SOLINA-PLAYLIST-ID:` marker is captured (last one wins, blank or
/// over-200-char values reset it to `None`, as in Kotlin).
///
/// Cap: content over 8 Mi characters returns an empty result.
pub fn parse_m3u(content: &str, song_keys: &[(String, String)]) -> M3uEntryResolution {
    let empty = M3uEntryResolution {
        playlist_id: None,
        resolved_indices: Vec::new(),
        unresolved: Vec::new(),
        ambiguous: Vec::new(),
    };
    if content.chars().take(MAX_M3U_CHARACTERS + 1).count() > MAX_M3U_CHARACTERS {
        return empty;
    }

    let mut exact_matches: HashMap<String, Vec<usize>> = HashMap::new();
    let mut basename_matches: HashMap<String, Vec<usize>> = HashMap::new();
    for (index, (path, content_uri)) in song_keys.iter().enumerate() {
        for entry in [path, content_uri] {
            if is_blank(entry) {
                continue;
            }
            let normalized = normalize_entry(entry);
            insert_candidate(
                &mut basename_matches,
                basename_of(&normalized).to_string(),
                index,
            );
            insert_candidate(&mut exact_matches, normalized, index);
        }
    }

    let mut playlist_id: Option<String> = None;
    let mut resolved_indices: Vec<usize> = Vec::new();
    let mut unresolved: Vec<String> = Vec::new();
    let mut ambiguous: Vec<String> = Vec::new();

    for raw_line in split_lines(content) {
        let line = trim_k(raw_line.strip_prefix('\u{FEFF}').unwrap_or(raw_line));
        if line.is_empty() {
            continue;
        }
        if let Some(rest) = line.strip_prefix(PLAYLIST_ID_MARKER) {
            let value = trim_k(rest);
            // Kotlin checks `length <= 200` in UTF-16 code units.
            let utf16_len: usize = value.chars().take(201).map(char::len_utf16).sum();
            playlist_id = if !value.is_empty() && utf16_len <= 200 {
                Some(value.to_string())
            } else {
                None
            };
            continue;
        }
        if line.starts_with('#') {
            continue;
        }

        let normalized = normalize_entry(line);
        let exact: &[usize] = exact_matches
            .get(&normalized)
            .map_or(&[], |candidates| candidates.as_slice());
        match exact.len() {
            1 => {
                if let Some(&index) = exact.first() {
                    resolved_indices.push(index);
                }
                continue;
            }
            n if n > 1 => {
                ambiguous.push(line.to_string());
                continue;
            }
            _ => {}
        }

        let candidates: &[usize] = basename_matches
            .get(basename_of(&normalized))
            .map_or(&[], |candidates| candidates.as_slice());
        match candidates.len() {
            1 => {
                if let Some(&index) = candidates.first() {
                    resolved_indices.push(index);
                }
            }
            0 => unresolved.push(line.to_string()),
            _ => ambiguous.push(line.to_string()),
        }
    }

    M3uEntryResolution {
        playlist_id,
        resolved_indices,
        unresolved,
        ambiguous,
    }
}

/// Generates M3U content exactly like Kotlin `M3uManager.generateContent`.
/// `entries` holds `(duration_ms, artist, title, location)` per song, where
/// `location` is already the chosen path-or-content-uri; a blank location
/// still gets its `#EXTINF` line but no location line.
pub fn generate_m3u(playlist_id: &str, entries: &[(i64, String, String, String)]) -> String {
    let mut sb = String::new();
    sb.push_str("#EXTM3U\n");
    sb.push_str(PLAYLIST_ID_MARKER);
    sb.push_str(playlist_id);
    sb.push('\n');
    for (duration_ms, artist, title, location) in entries {
        sb.push_str(&format!(
            "#EXTINF:{},{} - {}\n",
            duration_ms / 1000,
            artist,
            title
        ));
        if !is_blank(location) {
            sb.push_str(location);
            sb.push('\n');
        }
    }
    sb
}

// ---------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;

    fn synced_lines(text: &str) -> Vec<SyncedLine> {
        match parse_lyrics(text) {
            Lyrics::Synced(lines) => lines,
            other => panic!("expected synced lyrics, got {other:?}"),
        }
    }

    fn plain_lines(text: &str) -> Vec<String> {
        match parse_lyrics(text) {
            Lyrics::Plain(lines) => lines,
            other => panic!("expected plain lyrics, got {other:?}"),
        }
    }

    fn word_tuples(words: &Option<Vec<SyncedWord>>) -> Vec<(i32, String, bool, Option<i32>)> {
        words
            .as_ref()
            .map(|ws| {
                ws.iter()
                    .map(|w| (w.time_ms, w.word.clone(), w.starts_new_word, w.end_time_ms))
                    .collect()
            })
            .unwrap_or_default()
    }

    // -- plain / basic LRC --------------------------------------------------

    #[test]
    fn plain_text_lines() {
        assert_eq!(
            plain_lines("First line\nSecond line"),
            vec!["First line", "Second line"]
        );
        assert_eq!(plain_lines(""), Vec::<String>::new());
        assert_eq!(plain_lines("  \n\n"), Vec::<String>::new());
    }

    #[test]
    fn plain_persian_lines() {
        assert_eq!(
            plain_lines("سلام دنیا\nخداحافظ"),
            vec!["سلام دنیا", "خداحافظ"]
        );
    }

    #[test]
    fn metadata_lines_are_skipped() {
        assert_eq!(plain_lines("[ti:Title]\n[ar:Artist]\nHello"), vec!["Hello"]);
        let lines = synced_lines("[ti:Title]\n[offset:500]\n[00:01.00]Hello");
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].time_ms, 1000);
        assert_eq!(lines[0].line, "Hello");
    }

    #[test]
    fn synced_persian_lines() {
        let lines = synced_lines("[00:01.00]سلام دنیا\n[00:03.50]خداحافظ");
        assert_eq!(lines.len(), 2);
        assert_eq!(
            (lines[0].time_ms, lines[0].line.as_str()),
            (1000, "سلام دنیا")
        );
        assert_eq!(
            (lines[1].time_ms, lines[1].line.as_str()),
            (3500, "خداحافظ")
        );
    }

    #[test]
    fn bom_whitespace_and_format_chars_around_timestamps() {
        let lines =
            synced_lines("\u{FEFF}   [00:03.80]Time is standing still\r\n\t[00:09.86]Tracing");
        assert_eq!(lines.len(), 2);
        assert_eq!(
            (lines[0].time_ms, lines[0].line.as_str()),
            (3800, "Time is standing still")
        );
        assert_eq!(
            (lines[1].time_ms, lines[1].line.as_str()),
            (9860, "Tracing")
        );

        let lines = synced_lines("\u{202A}[00:03.80\u{202C}]Time\n[00:09.86]Tracing");
        assert_eq!(lines[0].line, "Time");
        assert_eq!(lines[1].time_ms, 9860);
    }

    #[test]
    fn quoted_sample_and_empty_last_line() {
        let lines = synced_lines("\"[00:01.00]Hello\n[00:02.00]\"");
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].line, "Hello");
        assert_eq!((lines[1].time_ms, lines[1].line.as_str()), (2000, ""));
    }

    #[test]
    fn lines_are_sorted_and_colon_fraction_works() {
        let lines = synced_lines("[00:09.86]B\n[00:03:80]A\n[00:12.000]C");
        let times: Vec<i32> = lines.iter().map(|l| l.time_ms).collect();
        assert_eq!(times, vec![3800, 9860, 12000]);
        assert_eq!(lines[0].line, "A");
    }

    #[test]
    fn extra_lrc_timestamps_are_stripped_from_text() {
        let lines = synced_lines("[00:01.00][00:02.00]Hello [00:03.00]world");
        assert_eq!(lines[0].line, "Hello world");
    }

    #[test]
    fn untimestamped_line_merges_into_previous_synced_line() {
        let lines = synced_lines("[00:01.00]Hello\nworld again\n[00:02.00]Next");
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].line, "Hello\nworld again");
        assert_eq!(lines[1].line, "Next");
    }

    #[test]
    fn plain_lines_before_first_synced_line_are_dropped() {
        let lines = synced_lines("intro text\n[00:01.00]Hello");
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].line, "Hello");
    }

    #[test]
    fn oversized_input_returns_empty_plain() {
        let big = "a".repeat(2_000_001);
        assert_eq!(parse_lyrics(&big), Lyrics::Plain(Vec::new()));
    }

    // -- enhanced LRC words / voices ----------------------------------------

    #[test]
    fn enhanced_syllables_form_visual_words() {
        let lines = synced_lines("[00:45.00]<00:45.73>whis<00:46.29>per <00:47.00>now");
        assert_eq!(lines[0].line, "whisper now");
        assert_eq!(
            word_tuples(&lines[0].words),
            vec![
                (45730, "whis".to_string(), true, None),
                (46290, "per".to_string(), false, None),
                (47000, "now".to_string(), true, None),
            ]
        );
    }

    #[test]
    fn leading_untagged_word_and_trailing_closing_tag() {
        let lines = synced_lines("[00:10.00]Hello <00:10.50>world<00:11.00>");
        assert_eq!(lines[0].line, "Hello world");
        assert_eq!(
            word_tuples(&lines[0].words),
            vec![
                (10000, "Hello".to_string(), true, None),
                (10500, "world".to_string(), true, Some(11000)),
            ]
        );
    }

    #[test]
    fn bare_closing_tag_keeps_word_break() {
        let lines = synced_lines("[00:01.00]<00:01.00>one<00:01.50> <00:02.00>two");
        assert_eq!(
            word_tuples(&lines[0].words),
            vec![
                (1000, "one".to_string(), true, Some(1500)),
                (2000, "two".to_string(), true, None),
            ]
        );
    }

    #[test]
    fn colon_fraction_word_tags() {
        let lines = synced_lines("[00:01:00]<00:01:50>Hi");
        assert_eq!(lines[0].time_ms, 1000);
        assert_eq!(
            word_tuples(&lines[0].words),
            vec![(1500, "Hi".to_string(), true, None)]
        );
    }

    #[test]
    fn combining_mark_syllable_folds_into_previous() {
        let lines = synced_lines("[00:01.00]<00:01.00>e<00:01.20>\u{0301}");
        assert_eq!(
            word_tuples(&lines[0].words),
            vec![(1000, "\u{00E9}".to_string(), true, None)]
        );
    }

    #[test]
    fn voice_prefix_before_and_after_word_tag() {
        let lines = synced_lines("[00:01.00]v1: <00:01.00>Hello\n[00:02.00]<00:02.00>v2:Hi there");
        assert_eq!(lines[0].voice, Some(1));
        assert_eq!(lines[0].line, "Hello");
        assert_eq!(
            word_tuples(&lines[0].words),
            vec![(1000, "Hello".to_string(), true, None)]
        );
        assert_eq!(lines[1].voice, Some(2));
        assert_eq!(lines[1].line, "Hi there");
        assert_eq!(
            word_tuples(&lines[1].words),
            vec![(2000, "Hi there".to_string(), true, None)]
        );
    }

    #[test]
    fn voice_prefix_case_insensitive_and_non_voice_text_kept() {
        let lines = synced_lines("[00:01.00]V3: plain line\n[00:02.00]verse: not a voice");
        assert_eq!(lines[0].voice, Some(3));
        assert_eq!(lines[0].line, "plain line");
        assert_eq!(lines[1].voice, None);
        assert_eq!(lines[1].line, "verse: not a voice");
    }

    // -- translation pairing --------------------------------------------------

    #[test]
    fn same_timestamp_lines_pair_as_translation() {
        let lines = synced_lines("[00:01.00]Hello\n[00:01.00]سلام\n[00:02.00]Next");
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].line, "Hello");
        assert_eq!(lines[0].translation.as_deref(), Some("سلام"));
        assert_eq!(lines[1].translation, None);
    }

    #[test]
    fn third_line_at_same_timestamp_stays_separate() {
        let lines = synced_lines("[00:01.00]A\n[00:01.00]B\n[00:01.00]C");
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].translation.as_deref(), Some("B"));
        assert_eq!(lines[1].line, "C");
        assert_eq!(lines[1].translation, None);
    }

    #[test]
    fn translation_credit_line_joins_translation() {
        let lines =
            synced_lines("[00:01.00]Hello\n[00:01.00]سلام\n[00:01.00]by: Someone\n[00:02.00]Next");
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].translation.as_deref(), Some("سلام\nby: Someone"));
    }

    #[test]
    fn different_voices_at_same_timestamp_are_duet_not_translation() {
        let lines = synced_lines("[00:01.00]v1: Hello\n[00:01.00]v2: Hi");
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].translation, None);
        assert_eq!(lines[1].voice, Some(2));
    }

    #[test]
    fn untagged_line_is_translation_of_voiced_line() {
        let lines = synced_lines("[00:01.00]v1: Hello\n[00:01.00]سلام");
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].voice, Some(1));
        assert_eq!(lines[0].translation.as_deref(), Some("سلام"));
    }

    // -- background vocals / [tr:] -------------------------------------------

    #[test]
    fn timed_background_line_attaches_to_previous() {
        let lines = synced_lines("[00:10.00]Main line\n[bg: <00:10.20>(oh <00:10.60>yeah)]");
        assert_eq!(lines.len(), 1);
        let bg = lines[0].background.as_ref().expect("background");
        assert_eq!(bg.text, "(oh yeah)");
        assert_eq!(
            word_tuples(&bg.words),
            vec![
                (10200, "(oh".to_string(), true, None),
                (10600, "yeah)".to_string(), true, None),
            ]
        );
    }

    #[test]
    fn plain_background_lines_are_joined() {
        let lines = synced_lines("[00:10.00]Main\n[bg: oh]\n[bg: yeah]");
        let bg = lines[0].background.as_ref().expect("background");
        assert_eq!(bg.text, "oh yeah");
        assert_eq!(bg.words, None);
    }

    #[test]
    fn opening_background_becomes_empty_line() {
        let lines = synced_lines("[bg: <00:05.00>oh]\n[00:06.00]Main");
        assert_eq!(lines.len(), 2);
        assert_eq!((lines[0].time_ms, lines[0].line.as_str()), (5000, ""));
        assert_eq!(
            lines[0].background.as_ref().map(|b| b.text.as_str()),
            Some("oh")
        );
        assert_eq!(lines[1].line, "Main");
    }

    #[test]
    fn opening_background_at_line_time_merges_under_it() {
        let lines = synced_lines("[bg: <00:05.00>oh]\n[00:05.00]Main");
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].line, "Main");
        assert_eq!(
            lines[0].background.as_ref().map(|b| b.text.as_str()),
            Some("oh")
        );
        assert_eq!(lines[0].translation, None);
    }

    #[test]
    fn tr_line_under_background_only_line_is_its_translation() {
        let lines = synced_lines("[bg: <00:05.00>oh]\n[tr: اوه]\n[00:05.00]Main");
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].line, "");
        assert_eq!(lines[0].translation.as_deref(), Some("اوه"));
        assert_eq!(lines[1].line, "Main");
        assert_eq!(lines[1].background, None);
    }

    #[test]
    fn tr_line_under_text_line_is_skipped() {
        let lines = synced_lines("[00:05.00]Main\n[tr: اصلی]");
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].translation, None);
    }

    // -- Kugou ----------------------------------------------------------------

    #[test]
    fn kugou_words_durations_and_separation() {
        let lines = synced_lines(
            "[10000,3000]<0,500,0>Hello<500,500,0>world<1000,500,0>again\n\
             [20000,1000]<0,500,0>Next line",
        );
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].time_ms, 10000);
        assert_eq!(lines[0].line, "Helloworldagain");
        assert_eq!(
            word_tuples(&lines[0].words),
            vec![
                (10000, "Hello".to_string(), true, Some(10500)),
                (10500, "world".to_string(), true, Some(11000)),
                (11000, "again".to_string(), true, Some(11500)),
            ]
        );
        assert_eq!(lines[1].line, "Next line");
    }


    #[test]
    fn kugou_token_starting_with_tone_mark_folds_and_composes() {
        // Producer split decomposed "Ti\u{1EBF}ng" across tokens.
        let lines = synced_lines("[2000,1000]<0,500,0>Ti\u{00EA}<500,500,0>\u{0301}ng");
        assert_eq!(
            word_tuples(&lines[0].words),
            vec![(2000, "Ti\u{1EBF}ng".to_string(), true, Some(3000))]
        );
    }

    #[test]
    fn kugou_cjk_tokens_do_not_gain_gaps() {
        let lines = synced_lines("[10000,2000]<0,500,0>你<500,500,0>好");
        assert_eq!(
            word_tuples(&lines[0].words),
            vec![
                (10000, "你".to_string(), true, Some(10500)),
                (10500, "好".to_string(), false, Some(11000)),
            ]
        );
    }

    #[test]
    fn kugou_offset_header_shifts_times() {
        let lines = synced_lines("[offset:500]\n[10000,1000]<0,500,0>Hi");
        assert_eq!(lines[0].time_ms, 10500);
        assert_eq!(
            word_tuples(&lines[0].words),
            vec![(10500, "Hi".to_string(), true, Some(11000))]
        );
    }

    #[test]
    fn kugou_small_start_lines_skipped_without_offset() {
        let lines = synced_lines("[500,1000]<0,100,0>early\n[10000,1000]<0,100,0>late");
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].line, "late");
    }

    #[test]
    fn kugou_same_start_lines_pair_as_translation() {
        let lines = synced_lines("[10000,1000]<0,500,0>Hello\n[10000,1000]<0,500,0>سلام");
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].translation.as_deref(), Some("سلام"));
    }

    // -- subtitle decoding ------------------------------------------------------

    #[test]
    fn decode_valid_utf8_flagged() {
        let decoded = decode_subtitle("سلام دنیا".as_bytes(), true);
        assert_eq!(decoded.text, "سلام دنیا");
        assert!(decoded.was_utf8);
        let decoded = decode_subtitle(b"hello", false);
        assert_eq!(decoded.text, "hello");
        assert!(decoded.was_utf8);
        let decoded = decode_subtitle(b"", false);
        assert_eq!(decoded.text, "");
        assert!(decoded.was_utf8);
    }

    #[test]
    fn decode_utf8_bom_stripped_not_flagged() {
        let mut bytes = vec![0xEF, 0xBB, 0xBF];
        bytes.extend_from_slice(b"hello");
        let decoded = decode_subtitle(&bytes, false);
        assert_eq!(decoded.text, "hello");
        assert!(!decoded.was_utf8);
    }

    #[test]
    fn decode_utf16_boms() {
        // "سلام" in UTF-16LE / BE with BOM.
        let le: Vec<u8> = [0xFF, 0xFE]
            .into_iter()
            .chain("سلام".encode_utf16().flat_map(|u| u.to_le_bytes()))
            .collect();
        let decoded = decode_subtitle(&le, false);
        assert_eq!(decoded.text, "سلام");
        assert!(!decoded.was_utf8);

        let be: Vec<u8> = [0xFE, 0xFF]
            .into_iter()
            .chain("سلام".encode_utf16().flat_map(|u| u.to_be_bytes()))
            .collect();
        let decoded = decode_subtitle(&be, false);
        assert_eq!(decoded.text, "سلام");
        assert!(!decoded.was_utf8);
    }

    #[test]
    fn decode_windows1256_persian() {
        // "سلام دنيا" (Arabic yeh) in windows-1256 bytes.
        let bytes: [u8; 9] = [0xD3, 0xE1, 0xC7, 0xE3, b' ', 0xCF, 0xE4, 0xED, 0xC7];
        let decoded = decode_subtitle(&bytes, false);
        assert_eq!(decoded.text, "سلام دنيا");
        assert!(!decoded.was_utf8);

        let decoded = decode_subtitle(&bytes, true);
        assert_eq!(decoded.text, "سلام دنیا");
    }

    #[test]
    fn decode_windows1256_persian_yeh_and_kaf() {
        // "كتاب دنيا" (Arabic kaf/yeh) in windows-1256 bytes.
        let bytes: [u8; 9] = [0xDF, 0xCA, 0xC7, 0xC8, b' ', 0xCF, 0xE4, 0xED, 0xC7];
        assert_eq!(decode_subtitle(&bytes, false).text, "كتاب دنيا");
        assert_eq!(decode_subtitle(&bytes, true).text, "کتاب دنیا");
    }

    #[test]
    fn decode_windows1256_persian_only_letters() {
        // گ (0x90), پ (0x81), ط (0xD8) exist only in the 1256 table here.
        let decoded = decode_subtitle(&[0x90, 0x81, 0xD8], false);
        assert_eq!(decoded.text, "گپط");
        assert!(!decoded.was_utf8);
    }

    #[test]
    fn decode_windows1252_western() {
        // café “hi” — 1256 decoding has no Arabic chars, so 1252 wins.
        let bytes: [u8; 10] = [b'c', b'a', b'f', 0xE9, b' ', 0x93, b'h', b'i', 0x94, b'!'];
        let decoded = decode_subtitle(&bytes, true);
        assert_eq!(decoded.text, "café “hi”!");
        assert!(!decoded.was_utf8);
    }

    #[test]
    fn decode_windows1252_undefined_byte_replaced() {
        // é è + undefined 0x81: mostly non-Arabic, so 1252 with U+FFFD.
        let decoded = decode_subtitle(&[0xE9, 0xE8, 0x81], false);
        assert_eq!(decoded.text, "éè\u{FFFD}");
    }

    #[test]
    fn decode_arabic_threshold_exactly_half() {
        // ا (0xC7 in 1256) + é (0xE9): 1 of 2 non-ASCII is Arabic -> 1256.
        let decoded = decode_subtitle(&[0xC7, 0xE9], false);
        assert_eq!(decoded.text, "اé");
    }

    #[test]
    fn decode_persian_letters_not_applied_to_utf8() {
        let decoded = decode_subtitle("كتاب".as_bytes(), true);
        assert_eq!(decoded.text, "كتاب");
        assert!(decoded.was_utf8);
    }

    // -- subtitle shifting -------------------------------------------------------

    #[test]
    fn shift_srt_forward_and_clamped_back() {
        let srt = "1\n00:00:01,000 --> 00:00:02,500\nHello\n";
        assert_eq!(
            shift_subtitle(srt, "application/x-subrip", 1_500),
            "1\n00:00:02,500 --> 00:00:04,000\nHello"
        );
        assert_eq!(
            shift_subtitle(srt, "application/x-subrip", -5_000),
            "1\n00:00:00,000 --> 00:00:00,000\nHello"
        );
        assert_eq!(
            shift_subtitle(srt, "application/x-subrip", -500),
            "1\n00:00:00,500 --> 00:00:02,000\nHello"
        );
    }

    #[test]
    fn shift_vtt_without_hours_keeps_short_form() {
        let vtt = "WEBVTT\n\n00:01.000 --> 00:03.000\nHi\n";
        assert_eq!(
            shift_subtitle(vtt, "text/vtt", 500),
            "WEBVTT\n\n00:01.500 --> 00:03.500\nHi"
        );
    }

    #[test]
    fn shift_vtt_crossing_an_hour_gains_hours() {
        assert_eq!(
            shift_subtitle("59:59.500 --> 59:59.900", "text/vtt", 1_000),
            "01:00:00.500 --> 01:00:00.900"
        );
    }

    #[test]
    fn shift_two_digit_fraction_reformats_to_millis() {
        assert_eq!(
            shift_subtitle("00:01,50 --> 00:02,25", "application/x-subrip", 0),
            "00:01,500 --> 00:02,250"
        );
    }

    #[test]
    fn shift_leaves_non_cue_lines_alone() {
        let text = "at 00:01:02,000 noon\r\nDialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,Hi";
        assert_eq!(
            shift_subtitle(text, "application/x-subrip", 5_000),
            "at 00:01:02,000 noon\nDialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,Hi"
        );
    }

    #[test]
    fn shift_ass_dialogue() {
        let ass = "Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,Text, with comma";
        assert_eq!(
            shift_subtitle(ass, "text/x-ssa", 2_000),
            "Dialogue: 0,0:00:03.00,0:00:05.00,Default,,0,0,0,,Text, with comma"
        );
        // Negative delay clamps at zero; centiseconds truncate.
        assert_eq!(
            shift_subtitle(ass, "text/x-ASS", -5_000),
            "Dialogue: 0,0:00:00.00,0:00:00.00,Default,,0,0,0,,Text, with comma"
        );
        assert_eq!(
            shift_subtitle(ass, "text/x-ssa", 1_999),
            "Dialogue: 0,0:00:02.99,0:00:04.99,Default,,0,0,0,,Text, with comma"
        );
    }

    #[test]
    fn shift_ass_ignores_other_lines_and_short_dialogue() {
        let text = "Comment: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,Hi\nDialogue: too,short";
        assert_eq!(shift_subtitle(text, "text/x-ssa", 2_000), text);
    }

    // -- M3U -----------------------------------------------------------------------

    fn song_keys(entries: &[(&str, &str)]) -> Vec<(String, String)> {
        entries
            .iter()
            .map(|(path, uri)| (path.to_string(), uri.to_string()))
            .collect()
    }

    #[test]
    fn m3u_marker_order_ambiguous_and_unresolved() {
        let songs = song_keys(&[
            ("/Music/Album/one.flac", "content://media/1"),
            ("/Music/A/shared.flac", "content://media/2"),
            ("/Music/B/shared.flac", "content://media/3"),
        ]);
        let content = "#EXTM3U\n#SOLINA-PLAYLIST-ID:playlist-42\n/Music/Album/one.flac\nshared.flac\nmissing.flac\n";
        let result = parse_m3u(content, &songs);
        assert_eq!(result.playlist_id.as_deref(), Some("playlist-42"));
        assert_eq!(result.resolved_indices, vec![0]);
        assert_eq!(result.ambiguous, vec!["shared.flac"]);
        assert_eq!(result.unresolved, vec!["missing.flac"]);
    }

    #[test]
    fn m3u_duplicate_exact_locations_are_ambiguous() {
        let songs = song_keys(&[
            ("/Music/duplicate.flac", "content://media/1"),
            ("/Music/duplicate.flac", "content://media/2"),
        ]);
        let result = parse_m3u("/Music/duplicate.flac", &songs);
        assert!(result.resolved_indices.is_empty());
        assert_eq!(result.ambiguous, vec!["/Music/duplicate.flac"]);
    }

    #[test]
    fn m3u_same_song_path_and_uri_is_not_ambiguous() {
        let songs = song_keys(&[("/a/x.flac", "/a/x.flac")]);
        let result = parse_m3u("/a/x.flac\nx.flac", &songs);
        assert_eq!(result.resolved_indices, vec![0, 0]);
        assert!(result.ambiguous.is_empty());
    }

    #[test]
    fn m3u_basename_backslash_and_content_uri_matching() {
        let songs = song_keys(&[
            ("/Music/Album/one.flac", "content://media/1"),
            ("", "navidrome://song-cloud"),
        ]);
        let content = "one.flac\n\\Music\\Album\\one.flac\nnavidrome://song-cloud\nsong-cloud";
        let result = parse_m3u(content, &songs);
        assert_eq!(result.resolved_indices, vec![0, 0, 1, 1]);
        assert!(result.unresolved.is_empty());
        assert!(result.ambiguous.is_empty());
    }

    #[test]
    fn m3u_repeated_tracks_keep_order() {
        let songs = song_keys(&[
            ("/Music/intro.flac", ""),
            ("/Music/chorus.flac", ""),
            ("/Music/outro.flac", ""),
        ]);
        let content =
            "/Music/intro.flac\n/Music/chorus.flac\n/Music/chorus.flac\n/Music/outro.flac";
        let result = parse_m3u(content, &songs);
        assert_eq!(result.resolved_indices, vec![0, 1, 1, 2]);
    }

    #[test]
    fn m3u_comments_blanks_and_bom() {
        let songs = song_keys(&[("/a.flac", "")]);
        let content = "\u{FEFF}#EXTM3U\n\n#EXTINF:60,Artist - Title\n\u{FEFF}/a.flac\n";
        let result = parse_m3u(content, &songs);
        assert_eq!(result.resolved_indices, vec![0]);
        assert_eq!(result.playlist_id, None);
    }

    #[test]
    fn m3u_marker_trim_blank_and_length_rules() {
        let songs = song_keys(&[]);
        let result = parse_m3u("#SOLINA-PLAYLIST-ID:  abc-123  ", &songs);
        assert_eq!(result.playlist_id.as_deref(), Some("abc-123"));

        // A later blank marker resets the id, like Kotlin.
        let result = parse_m3u("#SOLINA-PLAYLIST-ID:abc\n#SOLINA-PLAYLIST-ID:  ", &songs);
        assert_eq!(result.playlist_id, None);

        let long_marker = format!("#SOLINA-PLAYLIST-ID:{}", "x".repeat(201));
        assert_eq!(parse_m3u(&long_marker, &songs).playlist_id, None);
        let max_marker = format!("#SOLINA-PLAYLIST-ID:{}", "x".repeat(200));
        assert_eq!(
            parse_m3u(&max_marker, &songs).playlist_id.map(|s| s.len()),
            Some(200)
        );
    }

    #[test]
    fn m3u_oversized_content_returns_empty() {
        let content = "#".repeat(MAX_M3U_CHARACTERS + 1);
        let result = parse_m3u(&content, &song_keys(&[("/a.flac", "")]));
        assert_eq!(
            result,
            M3uEntryResolution {
                playlist_id: None,
                resolved_indices: Vec::new(),
                unresolved: Vec::new(),
                ambiguous: Vec::new(),
            }
        );
    }

    #[test]
    fn generate_m3u_exact_format() {
        let entries: Vec<(i64, String, String, String)> = vec![
            (
                61_000,
                "Artist".into(),
                "Title".into(),
                "/Music/one.flac".into(),
            ),
            (
                0,
                "Cloud".into(),
                "Song".into(),
                "navidrome://song-cloud".into(),
            ),
            (59_999, "No".into(), "Location".into(), "".into()),
            (5_000, "Blank".into(), "Location".into(), "   ".into()),
        ];
        assert_eq!(
            generate_m3u("playlist-42", &entries),
            "#EXTM3U\n\
             #SOLINA-PLAYLIST-ID:playlist-42\n\
             #EXTINF:61,Artist - Title\n\
             /Music/one.flac\n\
             #EXTINF:0,Cloud - Song\n\
             navidrome://song-cloud\n\
             #EXTINF:59,No - Location\n\
             #EXTINF:5,Blank - Location\n"
        );
    }

    #[test]
    fn generate_then_parse_round_trip() {
        let entries: Vec<(i64, String, String, String)> = vec![
            (
                61_000,
                "Artist".into(),
                "Title".into(),
                "/Music/one.flac".into(),
            ),
            (
                30_000,
                "Artist".into(),
                "Two".into(),
                "/Music/two.flac".into(),
            ),
        ];
        let content = generate_m3u("playlist-42", &entries);
        let songs = song_keys(&[("/Music/one.flac", ""), ("/Music/two.flac", "")]);
        let result = parse_m3u(&content, &songs);
        assert_eq!(result.playlist_id.as_deref(), Some("playlist-42"));
        assert_eq!(result.resolved_indices, vec![0, 1]);
        assert!(result.unresolved.is_empty());
        assert!(result.ambiguous.is_empty());
    }
}
