//! Full playlist-intent / DailyMix / smart-selection engine, ported from the
//! Kotlin `data/playlist/nlp/` package plus `DailyMixManager` selection and
//! `SmartPlaylistBuilder`. The Kotlin types remain as thin data holders and
//! wrappers; every selection decision is made here in one batched call.
//!
//! Parity notes (deliberate, documented deviations from Kotlin where the
//! Kotlin behavior was nondeterministic or platform-bound):
//! - HashMap iteration order in Kotlin (genre/artist spelling ties, mood and
//!   content-stem summation order, artist-name resolution order) is replaced
//!   with explicit deterministic orders: encounter order, enum order, or
//!   UTF-16 lexicographic order, as noted at each site.
//! - `kotlin.random.Random(seed)` is XorWow with the stdlib bounded-`nextInt`
//!   rejection and Fisher-Yates shuffle; `java.util.Random` is the JDK LCG
//!   with `Collections.shuffle`. Seeded results reproduce the Kotlin engine.
//! - Unicode normalization is NFD + Mn removal over generated Unicode 15
//!   tables (see mix_unicode.rs); the JVM/Android Unicode version may differ
//!   for code points assigned after Unicode 15.
//! - Libraries are capped at [`MAX_LIBRARY_SONGS`] songs (first ones in
//!   library order) by the Kotlin wrapper; see CoreEngines. That cap is the
//!   documented behavior above 60k songs instead of a silent partial index
//!   built from an unbounded payload.

use std::cmp::Ordering;
use std::collections::{HashMap, HashSet};
use std::sync::OnceLock;

use crate::intent;
use crate::mix_tables::*;
use crate::mix_unicode::*;

/// Maximum library size one batched mix call considers.
pub const MAX_LIBRARY_SONGS: usize = 60_000;

// ---------------------------------------------------------------------------
// Random: kotlin.random.Random(seed) XorWow + java.util.Random LCG
// ---------------------------------------------------------------------------

/// `kotlin.random.Random(seed: Long)` (XorWowRandom).
#[derive(Clone, Debug)]
pub struct XorWow {
    x: i32,
    y: i32,
    z: i32,
    w: i32,
    v: i32,
    addend: i32,
}

impl XorWow {
    pub fn new(seed: i64) -> Self {
        let seed1 = seed as i32;
        let seed2 = (seed >> 32) as i32;
        let mut rng = Self {
            x: seed1,
            y: seed2,
            z: 0,
            w: 0,
            v: !seed1,
            addend: (seed1 << 10) ^ ((seed2 as u32 >> 4) as i32),
        };
        for _ in 0..64 {
            rng.next_int();
        }
        rng
    }

    pub fn from_state(state: [i32; 6]) -> Self {
        Self {
            x: state[0],
            y: state[1],
            z: state[2],
            w: state[3],
            v: state[4],
            addend: state[5],
        }
    }

    pub fn state(&self) -> [i32; 6] {
        [self.x, self.y, self.z, self.w, self.v, self.addend]
    }

    pub fn next_int(&mut self) -> i32 {
        let mut t = self.x ^ ((self.x as u32 >> 2) as i32);
        self.x = self.y;
        self.y = self.z;
        self.z = self.w;
        let v0 = self.v;
        self.w = v0;
        t = (t ^ (t << 1)) ^ v0 ^ (v0 << 4);
        self.v = t;
        self.addend = self.addend.wrapping_add(362_437);
        t.wrapping_add(self.addend)
    }

    fn next_bits(&mut self, bit_count: u32) -> i32 {
        ((self.next_int() as u32) >> (32 - bit_count)) as i32
    }

    /// Kotlin `Random.nextInt(until)`: modulo with rejection of the biased
    /// tail (the stdlib algorithm; golden-checked against the documented
    /// `Random(42)` sequence).
    pub fn next_int_until(&mut self, until: i32) -> i32 {
        debug_assert!(until > 0);
        loop {
            let value = self.next_bits(31);
            let result = value % until;
            // Reject when value - result + (until - 1) overflows i32, exactly
            // the biased-tail condition.
            if value.wrapping_sub(result).wrapping_add(until - 1) >= 0 {
                return result;
            }
        }
    }

    /// Kotlin `Random.nextInt(from, until)` for the small positive ranges
    /// this engine uses.
    pub fn next_int_range(&mut self, from: i32, until: i32) -> i32 {
        from + self.next_int_until(until - from)
    }

    /// Kotlin `Random.nextDouble()`.
    pub fn next_double(&mut self) -> f64 {
        (self.next_bits(26) as f64 * (1i64 << 27) as f64 + self.next_bits(27) as f64)
            * (1.0 / (1i64 << 53) as f64)
    }

    /// Kotlin `MutableList.shuffle(random)`.
    pub fn shuffle<T>(&mut self, list: &mut [T]) {
        if list.len() < 2 {
            return;
        }
        for i in (1..list.len()).rev() {
            let j = self.next_int_until(i as i32 + 1) as usize;
            list.swap(i, j);
        }
    }
}

/// `java.util.Random(seed)` (48-bit LCG, JDK-specified sequence).
#[derive(Clone, Debug)]
pub struct JavaRandom {
    seed: u64,
}

impl JavaRandom {
    pub fn new(seed: i64) -> Self {
        Self {
            seed: ((seed as u64) ^ 0x5DEE_CE66D) & ((1u64 << 48) - 1),
        }
    }

    fn next(&mut self, bits: u32) -> i32 {
        self.seed = (self.seed.wrapping_mul(0x5DEE_CE66D).wrapping_add(0xB)) & ((1u64 << 48) - 1);
        (self.seed >> (48 - bits)) as i32
    }

    pub fn next_int_until(&mut self, bound: i32) -> i32 {
        debug_assert!(bound > 0);
        if bound & (bound - 1) == 0 {
            return ((bound as i64 * self.next(31) as i64) >> 31) as i32;
        }
        loop {
            let bits = self.next(31);
            let value = bits % bound;
            if bits.wrapping_sub(value).wrapping_add(bound - 1) >= 0 {
                return value;
            }
        }
    }

    pub fn next_double(&mut self) -> f64 {
        (((self.next(26) as i64) << 27) + self.next(27) as i64) as f64 / (1i64 << 53) as f64
    }

    /// `java.util.Collections.shuffle` on a random-access list, which is what
    /// Kotlin's `shuffled(java.util.Random)` delegates to.
    pub fn shuffle<T>(&mut self, list: &mut [T]) {
        for i in (2..=list.len()).rev() {
            let j = self.next_int_until(i as i32) as usize;
            list.swap(i - 1, j);
        }
    }
}

// ---------------------------------------------------------------------------
// Text: NlpText.normalize / tokenize / stem, Kotlin string semantics
// ---------------------------------------------------------------------------

fn in_ranges(ranges: &[(u32, u32)], cp: u32) -> bool {
    ranges
        .binary_search_by(|&(lo, hi)| {
            if cp < lo {
                Ordering::Greater
            } else if cp > hi {
                Ordering::Less
            } else {
                Ordering::Equal
            }
        })
        .is_ok()
}

/// Unicode `\p{L}`.
pub fn is_letter(c: char) -> bool {
    if c.is_ascii() {
        return c.is_ascii_alphabetic();
    }
    in_ranges(LETTER_RANGES, c as u32)
}

/// Unicode `\p{Nd}`.
pub fn is_nd(c: char) -> bool {
    if c.is_ascii() {
        return c.is_ascii_digit();
    }
    in_ranges(ND_RANGES, c as u32)
}

fn is_mn(c: char) -> bool {
    if c.is_ascii() {
        return false;
    }
    in_ranges(MN_RANGES, c as u32)
}

/// Kotlin `String.length` (UTF-16 code units).
pub fn utf16_len(s: &str) -> usize {
    s.chars().map(|c| c.len_utf16()).sum()
}

/// Kotlin `String.compareTo` (UTF-16 code-unit lexicographic).
pub fn cmp_utf16(a: &str, b: &str) -> Ordering {
    a.encode_utf16().cmp(b.encode_utf16())
}

/// Kotlin `String.trim()` (Unicode whitespace; Rust's White_Space property
/// matches Kotlin's isWhitespace for all but a few control characters).
pub fn trim_kotlin(s: &str) -> &str {
    s.trim_matches(|c: char| c.is_whitespace())
}

fn fold_char(c: char, out: &mut String) {
    let cp = c as u32;
    if is_mn(c) {
        return;
    }
    // Hangul syllable decomposition (NFD, algorithmic).
    if (0xAC00..=0xD7A3).contains(&cp) {
        let s_index = cp - 0xAC00;
        let l = 0x1100 + s_index / 588;
        let v = 0x1161 + (s_index % 588) / 28;
        let t = s_index % 28;
        if let Some(ch) = char::from_u32(l) {
            out.push(ch);
        }
        if let Some(ch) = char::from_u32(v) {
            out.push(ch);
        }
        if t > 0 {
            if let Some(ch) = char::from_u32(0x11A7 + t) {
                out.push(ch);
            }
        }
        return;
    }
    if let Ok(idx) = NFD_FOLD.binary_search_by_key(&cp, |&(k, _)| k) {
        out.push_str(NFD_FOLD[idx].1);
    } else {
        out.push(c);
    }
}

/// Kotlin `NlpText.normalize`: lowercase, NFD, drop combining marks.
pub fn normalize(text: &str) -> String {
    if text.is_empty() {
        return String::new();
    }
    if text.is_ascii() {
        // NFD and combining-mark removal are identity on ASCII.
        return text.to_ascii_lowercase();
    }
    let lowered = text.to_lowercase();
    let mut out = String::with_capacity(lowered.len());
    for c in lowered.chars() {
        fold_char(c, &mut out);
    }
    out
}

/// Kotlin `NlpText.tokenize`.
pub fn tokenize(text: &str) -> Vec<String> {
    if text.chars().all(|c| c.is_whitespace()) {
        return Vec::new();
    }
    let normalized = normalize(text);
    split_tokens(&normalized)
        .into_iter()
        .filter(|t| utf16_len(t) > 1)
        .collect()
}

/// Runs of `[\p{L}\p{Nd}#]+` in already-normalized text.
fn split_tokens(normalized: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut current = String::new();
    for c in normalized.chars() {
        if is_letter(c) || is_nd(c) || c == '#' {
            current.push(c);
        } else if !current.is_empty() {
            tokens.push(std::mem::take(&mut current));
        }
    }
    if !current.is_empty() {
        tokens.push(current);
    }
    tokens
}

pub fn stem_tokens(text: &str) -> Vec<String> {
    tokenize(text).iter().map(|t| stem(t)).collect()
}

/// [stem_tokens] for text that is already normalized (normalize is
/// idempotent), avoiding a second normalization pass per field.
fn stem_tokens_normalized(normalized: &str) -> Vec<String> {
    split_tokens(normalized)
        .into_iter()
        .filter(|t| utf16_len(t) > 1)
        .map(|t| stem(&t))
        .collect()
}

const MIN_STEM_LENGTH: usize = 4;

/// Kotlin `NlpText.stem` (lengths are UTF-16 units, as in Kotlin).
pub fn stem(token: &str) -> String {
    if utf16_len(token) <= MIN_STEM_LENGTH {
        return token.to_string();
    }
    // Kotlin Char.isDigit is Nd on UTF-16 units; astral digits do not count.
    if token.chars().any(|c| (c as u32) < 0x10000 && is_nd(c)) {
        return token.to_string();
    }
    let mut t = token.to_string();
    if t.ends_with("ing") && utf16_len(&t) - 3 >= MIN_STEM_LENGTH {
        return undouble(&t[..t.len() - 3]);
    }
    if t.ends_with("ed") && utf16_len(&t) - 2 >= MIN_STEM_LENGTH {
        return undouble(&t[..t.len() - 2]);
    }
    if t.ends_with('s') && utf16_len(&t) - 1 >= MIN_STEM_LENGTH {
        t.truncate(t.len() - 1);
    }
    if t.ends_with('e') && utf16_len(&t) - 1 >= MIN_STEM_LENGTH {
        t.truncate(t.len() - 1);
    }
    if (t.ends_with('o') || t.ends_with('a')) && utf16_len(&t) - 1 >= MIN_STEM_LENGTH {
        t.truncate(t.len() - 1);
    }
    t
}

fn undouble(stem: &str) -> String {
    let chars: Vec<char> = stem.chars().collect();
    if chars.len() <= 3 {
        return stem.to_string();
    }
    let last = chars[chars.len() - 1];
    if last != chars[chars.len() - 2] || "aeioulsz".contains(last) {
        return stem.to_string();
    }
    chars[..chars.len() - 1].iter().collect()
}

// ---------------------------------------------------------------------------
// Genre taxonomy
// ---------------------------------------------------------------------------

/// Owned genre entry (Kotlin `GenreTaxonomy.Entry`); family is the Kotlin
/// `GenreFamily` ordinal.
#[derive(Clone, Debug, PartialEq)]
pub struct GenreEntry {
    pub family: u8,
    pub energy: f64,
    pub song_aliases: Vec<String>,
    pub query_aliases: Vec<String>,
}

impl From<&GenreEntryDef> for GenreEntry {
    fn from(def: &GenreEntryDef) -> Self {
        Self {
            family: def.family,
            energy: def.energy,
            song_aliases: def.song_aliases.iter().map(|s| s.to_string()).collect(),
            query_aliases: def.query_aliases.iter().map(|s| s.to_string()).collect(),
        }
    }
}

/// Kotlin `GenreTaxonomy.resolve`: first entry with a song alias contained
/// in the (already normalized) genre string. No normalization here, exactly
/// as Kotlin.
pub fn genre_resolve(normalized_genre: &str) -> Option<&'static GenreEntryDef> {
    if trim_kotlin(normalized_genre).is_empty() {
        return None;
    }
    GENRE_ENTRIES.iter().find(|entry| {
        entry
            .song_aliases
            .iter()
            .any(|a| normalized_genre.contains(a))
    })
}

fn genre_words(text: &str) -> Vec<String> {
    split_tokens(&normalize(text))
        .iter()
        .map(|w| stem(w))
        .collect()
}

fn phrase_words(phrase: &str) -> Vec<Vec<char>> {
    split_tokens(&normalize(phrase))
        .iter()
        .map(|w| w.chars().collect())
        .collect()
}

/// Regex-equivalent phrase search: `(?<![\p{L}\p{Nd}])word([^\p{L}\p{Nd}_]+word)*
/// (?![\p{L}\p{Nd}])`, leftmost match, greedy separators.
fn find_phrase(chars: &[char], words: &[Vec<char>], from: usize) -> Option<(usize, usize)> {
    if words.is_empty() || chars.is_empty() {
        return None;
    }
    for start in from..chars.len() {
        if start > 0 && (is_letter(chars[start - 1]) || is_nd(chars[start - 1])) {
            continue;
        }
        if let Some(end) = match_phrase_at(chars, words, 0, start) {
            return Some((start, end));
        }
    }
    None
}

fn match_phrase_at(
    chars: &[char],
    words: &[Vec<char>],
    word_idx: usize,
    pos: usize,
) -> Option<usize> {
    let word = &words[word_idx];
    if pos + word.len() > chars.len() || chars[pos..pos + word.len()] != word[..] {
        return None;
    }
    let after = pos + word.len();
    if word_idx + 1 == words.len() {
        if after < chars.len() && (is_letter(chars[after]) || is_nd(chars[after])) {
            return None;
        }
        return Some(after);
    }
    // Separator: one or more chars that are not letter/digit/underscore,
    // greedy with backtracking (regex semantics).
    let mut run = 0;
    while after + run < chars.len() {
        let c = chars[after + run];
        if is_letter(c) || is_nd(c) || c == '_' {
            break;
        }
        run += 1;
    }
    for sep in (1..=run).rev() {
        if let Some(end) = match_phrase_at(chars, words, word_idx + 1, after + sep) {
            return Some(end);
        }
    }
    None
}

/// Kotlin `GenreTaxonomy.containsPhrase`.
pub fn contains_phrase(text: &str, phrase: &str) -> bool {
    let words = phrase_words(phrase);
    if words.is_empty() {
        return false;
    }
    let chars: Vec<char> = text.chars().collect();
    find_phrase(&chars, &words, 0).is_some()
}

/// Kotlin `GenreTaxonomy.maskPhrase`.
pub fn mask_phrase(text: &str, phrase: &str) -> String {
    let words = phrase_words(phrase);
    if words.is_empty() {
        return text.to_string();
    }
    let chars: Vec<char> = text.chars().collect();
    let mut out = String::new();
    let mut pos = 0;
    while let Some((start, end)) = find_phrase(&chars, &words, pos) {
        out.extend(&chars[pos..start]);
        out.push_str("__boundary__");
        pos = end;
    }
    out.extend(&chars[pos..]);
    out
}

fn query_alias_table() -> &'static Vec<(GenreEntry, Vec<String>)> {
    static TABLE: OnceLock<Vec<(GenreEntry, Vec<String>)>> = OnceLock::new();
    TABLE.get_or_init(|| {
        let mut all: Vec<GenreEntry> = PRECISE_GENRES
            .iter()
            .filter_map(|name| {
                genre_resolve(name).map(|def| GenreEntry {
                    family: def.family,
                    energy: def.energy,
                    song_aliases: vec![name.to_string()],
                    query_aliases: vec![name.to_string()],
                })
            })
            .collect();
        all.extend(GENRE_ENTRIES.iter().map(GenreEntry::from));
        let mut pairs: Vec<(GenreEntry, Vec<String>)> = Vec::new();
        for entry in all {
            for alias in &entry.query_aliases {
                if alias != "heavy" {
                    pairs.push((entry.clone(), genre_words(alias)));
                }
            }
        }
        // Kotlin sortedByDescending is stable.
        pairs.sort_by(|a, b| b.1.len().cmp(&a.1.len()));
        pairs
    })
}

/// Kotlin `GenreTaxonomy.queryGenres`, in first-match order.
pub fn query_genres(stems: &HashSet<String>, query: &str) -> Vec<GenreEntry> {
    let words = genre_words(query);
    let mut consumed: HashSet<usize> = HashSet::new();
    let mut result: Vec<GenreEntry> = Vec::new();
    for (entry, target) in query_alias_table() {
        if target.is_empty() || words.len() < target.len() {
            continue;
        }
        if target.len() == 1 && !stems.contains(&target[0]) {
            continue;
        }
        for start in 0..=(words.len() - target.len()) {
            let matches = target
                .iter()
                .enumerate()
                .all(|(i, w)| !consumed.contains(&(start + i)) && &words[start + i] == w);
            if matches {
                if !result.contains(entry) {
                    result.push(entry.clone());
                }
                for i in 0..target.len() {
                    consumed.insert(start + i);
                }
            }
        }
    }
    result
}

/// Kotlin `GenreTaxonomy.queryFamilies` (family ordinals, first-seen order).
pub fn query_families(stems: &HashSet<String>, normalized_query: &str) -> Vec<u8> {
    if stems.is_empty() && trim_kotlin(normalized_query).is_empty() {
        return Vec::new();
    }
    let mut families: Vec<u8> = Vec::new();
    for entry in query_genres(stems, normalized_query) {
        if !families.contains(&entry.family) {
            families.push(entry.family);
        }
    }
    if stems.contains("heavy") && !families.contains(&0) {
        families.push(0); // GUITAR
    }
    families
}

/// Kotlin `GenreTaxonomy.matchesGenre`.
pub fn matches_genre(genre: &str, requirement: &GenreEntry) -> bool {
    let extra: &[&str] = if requirement.song_aliases == ["metal"] {
        &[
            "metalcore",
            "deathcore",
            "grindcore",
            "thrash",
            "djent",
            "mathcore",
        ]
    } else if requirement.song_aliases == ["rock"] {
        &["grunge", "alternative", "indie", "shoegaze", "rockabilly"]
    } else {
        &[]
    };
    if requirement.song_aliases == ["rock"] && !contains_phrase(genre, "rock") {
        let resolved_aliases: &[&str] = genre_resolve(genre)
            .map(|def| def.song_aliases)
            .unwrap_or(&[]);
        if !resolved_aliases.iter().any(|a| extra.contains(a)) {
            return false;
        }
    }
    requirement
        .song_aliases
        .iter()
        .map(|s| s.as_str())
        .chain(extra.iter().copied())
        .any(|alias| contains_phrase(genre, alias))
}

// ---------------------------------------------------------------------------
// Mood profiles
// ---------------------------------------------------------------------------

struct MoodComputed {
    trigger_stems: HashSet<String>,
    normalized_phrases: Vec<String>,
    fused_phrases: Vec<String>,
    normalized_genre_families: Vec<String>,
}

fn mood_computed() -> &'static Vec<MoodComputed> {
    static COMPUTED: OnceLock<Vec<MoodComputed>> = OnceLock::new();
    COMPUTED.get_or_init(|| {
        MOODS
            .iter()
            .map(|mood| {
                let normalized_phrases: Vec<String> =
                    mood.phrases.iter().map(|p| normalize(p)).collect();
                MoodComputed {
                    trigger_stems: mood.synonyms.iter().map(|s| stem(&normalize(s))).collect(),
                    fused_phrases: normalized_phrases
                        .iter()
                        .map(|p| p.replace(' ', ""))
                        .collect(),
                    normalized_phrases,
                    normalized_genre_families: mood
                        .genre_families
                        .iter()
                        .map(|f| normalize(f))
                        .collect(),
                }
            })
            .collect()
    })
}

/// Kotlin `MoodProfile.matchStrength`.
pub fn mood_match_strength(mood: usize, stems: &HashSet<String>, normalized_query: &str) -> f64 {
    let computed = &mood_computed()[mood];
    let single_hits = computed
        .trigger_stems
        .iter()
        .filter(|s| stems.contains(*s))
        .count();
    let mut strength = single_hits as f64 * 0.5;
    let fused_query = normalized_query.replace(' ', "");
    let phrase_hit = computed
        .normalized_phrases
        .iter()
        .any(|p| normalized_query.contains(p.as_str()))
        || computed
            .fused_phrases
            .iter()
            .any(|p| fused_query.contains(p.as_str()));
    if phrase_hit {
        strength += 1.0;
    }
    strength.clamp(0.0, 1.0)
}

/// Kotlin `MoodProfile.matchesGenre`.
pub fn mood_matches_genre(mood: usize, normalized_genre: &str) -> bool {
    if normalized_genre.is_empty() {
        return false;
    }
    mood_computed()[mood]
        .normalized_genre_families
        .iter()
        .any(|family| {
            normalized_genre.contains(family.as_str()) || family.contains(normalized_genre)
        })
}

// ---------------------------------------------------------------------------
// Concept table / artist genre table
// ---------------------------------------------------------------------------

#[derive(Clone, Debug, Default, PartialEq)]
pub struct ConceptWeights {
    pub families: Vec<(u8, f64)>,
    pub moods: Vec<(u8, f64)>,
}

#[derive(Clone, Debug, Default)]
pub struct ConceptTable {
    pub by_stem: HashMap<String, ConceptWeights>,
}

const FAMILY_NAMES: [&str; 12] = [
    "GUITAR",
    "URBAN",
    "RNB_SOUL",
    "ELECTRONIC",
    "POP",
    "LATIN",
    "JAZZ",
    "FOLK_COUNTRY",
    "CLASSICAL",
    "CHILL_AMBIENT",
    "REGGAE",
    "WORLD",
];
const MOOD_NAMES: [&str; 7] = [
    "CHILL",
    "WORKOUT",
    "SAD",
    "HAPPY",
    "FAVORITES",
    "DISCOVERY",
    "RECENT",
];

/// Kotlin `String.toDoubleOrNull` for the shapes an asset can carry
/// (Java Double.parseDouble syntax minus hex floats).
fn parse_double_kotlin(text: &str) -> Option<f64> {
    let trimmed = trim_kotlin(text);
    if trimmed.is_empty() {
        return None;
    }
    let body = trimmed
        .strip_suffix(['f', 'F', 'd', 'D'])
        .unwrap_or(trimmed);
    match body {
        "NaN" | "+NaN" | "-NaN" => return Some(f64::NAN),
        "Infinity" | "+Infinity" => return Some(f64::INFINITY),
        "-Infinity" => return Some(f64::NEG_INFINITY),
        _ => {}
    }
    if body.contains('_') || body.contains(['x', 'X']) {
        return None;
    }
    body.parse::<f64>().ok()
}

fn parse_concept_weights(field: &str, names: &[&str]) -> Vec<(u8, f64)> {
    let trimmed = trim_kotlin(field);
    if trimmed.is_empty() {
        return Vec::new();
    }
    let mut result: Vec<(u8, f64)> = Vec::new();
    for entry in trimmed.split(',') {
        let text = trim_kotlin(entry);
        if text.is_empty() {
            continue;
        }
        let (name, weight_text) = match text.split_once(':') {
            Some((name, weight)) => (name, weight),
            None => (text, ""),
        };
        let key = trim_kotlin(name).to_uppercase();
        let Some(idx) = names.iter().position(|n| *n == key) else {
            continue;
        };
        let Some(weight) = parse_double_kotlin(trim_kotlin(weight_text)) else {
            continue;
        };
        let normalized = (weight / 100.0).clamp(0.0, 1.0);
        // Kotlin: NaN survives coerceIn and the <= 0 check.
        if normalized <= 0.0 {
            continue;
        }
        match result.iter_mut().find(|(k, _)| *k == idx as u8) {
            Some(existing) => existing.1 = existing.1.max(normalized),
            None => result.push((idx as u8, normalized)),
        }
    }
    result
}

fn merge_weights_by_max(a: &[(u8, f64)], b: &[(u8, f64)]) -> Vec<(u8, f64)> {
    let mut result = a.to_vec();
    for &(key, value) in b {
        match result.iter_mut().find(|(k, _)| *k == key) {
            Some(existing) => existing.1 = existing.1.max(value),
            None => result.push((key, value)),
        }
    }
    result
}

/// Kotlin `ConceptTable.parse`.
pub fn parse_concepts<'a>(lines: impl Iterator<Item = &'a str>) -> ConceptTable {
    let mut merged: HashMap<String, ConceptWeights> = HashMap::new();
    for raw in lines {
        let line = trim_kotlin(raw.split('#').next().unwrap_or(""));
        if line.is_empty() {
            continue;
        }
        let fields: Vec<&str> = line.split('|').collect();
        if fields.len() < 3 {
            continue;
        }
        let stemmed = stem(&normalize(trim_kotlin(fields[0])));
        if stemmed.is_empty() {
            continue;
        }
        let families = parse_concept_weights(fields[1], &FAMILY_NAMES);
        let moods = parse_concept_weights(fields[2], &MOOD_NAMES);
        if families.is_empty() && moods.is_empty() {
            continue;
        }
        match merged.get(&stemmed) {
            None => {
                merged.insert(stemmed, ConceptWeights { families, moods });
            }
            Some(existing) => {
                let combined = ConceptWeights {
                    families: merge_weights_by_max(&existing.families, &families),
                    moods: merge_weights_by_max(&existing.moods, &moods),
                };
                merged.insert(stemmed, combined);
            }
        }
    }
    ConceptTable { by_stem: merged }
}

/// Kotlin `ArtistGenreTable.representative`.
pub fn artist_genre_representative(genres: &[String]) -> Option<String> {
    let resolved: Vec<(String, &'static GenreEntryDef)> = genres
        .iter()
        .filter_map(|raw| {
            let genre = trim_kotlin(raw).to_string();
            genre_resolve(&genre).map(|def| (genre, def))
        })
        .collect();
    if resolved.is_empty() {
        return None;
    }
    // Group by family in encounter order.
    let mut families: Vec<(u8, Vec<(String, &'static GenreEntryDef)>)> = Vec::new();
    for item in resolved {
        match families.iter_mut().find(|(f, _)| *f == item.1.family) {
            Some(group) => group.1.push(item),
            None => families.push((item.1.family, vec![item])),
        }
    }
    let top_size = families.iter().map(|(_, g)| g.len()).max().unwrap_or(0);
    let leaders: Vec<&Vec<(String, &'static GenreEntryDef)>> = families
        .iter()
        .filter(|(_, g)| g.len() == top_size)
        .map(|(_, g)| g)
        .collect();
    let mut candidates: Vec<(String, &'static GenreEntryDef)> =
        leaders.iter().flat_map(|g| g.iter().cloned()).collect();
    candidates.sort_by(|a, b| {
        a.1.energy
            .partial_cmp(&b.1.energy)
            .unwrap_or(Ordering::Equal)
            .then_with(|| cmp_utf16(&a.0, &b.0))
    });
    if leaders.len() > 1
        && candidates[candidates.len() - 1].1.energy - candidates[0].1.energy > 0.25
    {
        return None;
    }
    Some(candidates[(candidates.len() - 1) / 2].0.clone())
}

/// Kotlin `ArtistGenreTable.parse`. Returns artist -> genre in encounter
/// order (a repeated artist keeps its first position, latest value).
pub fn parse_artist_genres<'a>(
    lines: impl Iterator<Item = &'a str>,
    wanted: Option<&HashSet<String>>,
) -> Vec<(String, String)> {
    if let Some(wanted) = wanted {
        if wanted.is_empty() {
            return Vec::new();
        }
    }
    let mut result: Vec<(String, String)> = Vec::new();
    for line in lines {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let Some(split) = line.find('|') else {
            continue;
        };
        if split == 0 {
            continue;
        }
        let artist = &line[..split];
        if let Some(wanted) = wanted {
            if !wanted.contains(artist) {
                continue;
            }
        }
        let genres: Vec<String> = line[split + 1..]
            .split(';')
            .map(|s| s.to_string())
            .collect();
        let Some(genre) = artist_genre_representative(&genres) else {
            continue;
        };
        match result.iter_mut().find(|(a, _)| a == artist) {
            Some(existing) => existing.1 = genre,
            None => result.push((artist.to_string(), genre)),
        }
    }
    result
}

// ---------------------------------------------------------------------------
// Library index
// ---------------------------------------------------------------------------

/// The song fields the mix engine reads, serialized by the Kotlin wrapper.
/// `display_artist`/`primary_artist` are the Song model's own derivations,
/// computed Kotlin-side so the model stays the single source for them.
#[derive(Clone, Debug, Default)]
pub struct SongIn {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub display_artist: String,
    pub primary_artist: String,
    /// Name of the first credit flagged primary, if any (suggestion stats
    /// fall back to the raw artist string, unlike `primary_artist`).
    pub first_primary_name: Option<String>,
    pub artist_names: Vec<String>,
    pub album: String,
    pub genre: Option<String>,
    pub year: i32,
    pub duration: i64,
    pub date_added: i64,
    pub is_favorite: bool,
    pub artist_id: i64,
}

#[derive(Clone, Debug, Default)]
pub struct Engagement {
    pub play_count: i32,
    pub total_ms: i64,
    pub last_played: i64,
}

pub fn metadata_key(value: &str) -> String {
    metadata_key_normalized(trim_kotlin(&normalize(value)))
}

/// [metadata_key] for an already normalized, trimmed value.
fn metadata_key_normalized(normalized: &str) -> String {
    match normalized {
        "unknown" | "unknown artist" | "unknown album" | "<unknown>" => String::new(),
        _ => normalized.to_string(),
    }
}

/// Kotlin `LibraryIndex.artistKeysOf`.
pub fn artist_keys(songs: &[SongIn]) -> Vec<String> {
    let mut keys: Vec<String> = Vec::new();
    for song in songs {
        let key = metadata_key(&song.primary_artist);
        if !key.is_empty() && !keys.contains(&key) {
            keys.push(key);
        }
    }
    keys
}

#[derive(Clone, Debug)]
pub struct IndexedSong {
    pub song: SongIn,
    pub title_stems: HashSet<String>,
    pub artist_stems: HashSet<String>,
    pub album_stems: HashSet<String>,
    pub genre_stems: HashSet<String>,
    pub normalized_artist: String,
    pub normalized_genre: String,
    pub inferred_genre: String,
    pub has_recognized_genre: bool,
    pub evidence_genre: String,
    pub genre_family: Option<u8>,
    pub genre_energy: Option<f64>,
    pub genre_moods: Vec<bool>,
    pub normalized_title: String,
    pub normalized_album: String,
    pub artist_key: String,
    pub artist_names: Vec<String>,
    pub album_key: String,
    pub recording_key: String,
}

/// Per-build cache for genre evidence, keyed by evidence genre string:
/// libraries repeat the same few genre tags on most songs.
#[derive(Default)]
struct GenreCache {
    recognized: HashMap<String, bool>,
    evidence: HashMap<String, (Option<u8>, Option<f64>, Vec<bool>)>,
}

impl IndexedSong {
    fn new(song: SongIn, cache: &mut GenreCache) -> Self {
        let normalized_title = trim_kotlin(&normalize(&song.title)).to_string();
        let normalized_album = trim_kotlin(&normalize(&song.album)).to_string();
        let normalized_artist = trim_kotlin(&normalize(&song.display_artist)).to_string();
        let title_stems: HashSet<String> = stem_tokens_normalized(&normalized_title)
            .into_iter()
            .collect();
        let artist_stems: HashSet<String> = stem_tokens_normalized(&normalized_artist)
            .into_iter()
            .collect();
        let album_stems: HashSet<String> = stem_tokens_normalized(&normalized_album)
            .into_iter()
            .collect();
        let normalized_genre = song
            .genre
            .as_deref()
            .map(|g| trim_kotlin(&normalize(g)).to_string())
            .filter(|g| !matches!(g.as_str(), "unknown" | "unknown genre" | "<unknown>"))
            .unwrap_or_default();
        let genre_stems: HashSet<String> = if normalized_genre.is_empty() {
            HashSet::new()
        } else {
            stem_tokens_normalized(&normalized_genre)
                .into_iter()
                .collect()
        };
        let artist_key = metadata_key(&song.primary_artist);
        let raw_names: Vec<String> = if song.artist_names.is_empty() {
            vec![song.artist.clone()]
        } else {
            song.artist_names.clone()
        };
        let mut artist_names: Vec<String> = Vec::new();
        for name in &raw_names {
            let key = metadata_key(name);
            if !key.is_empty() && !artist_names.contains(&key) {
                artist_names.push(key);
            }
        }
        let album_meta = metadata_key_normalized(&normalized_album);
        let album_key = if !album_meta.is_empty() && !artist_key.is_empty() {
            format!("{artist_key}|{album_meta}")
        } else {
            String::new()
        };
        let title_meta = metadata_key_normalized(&normalized_title);
        let recording_key = if !title_meta.is_empty() && !artist_key.is_empty() && song.duration > 0
        {
            format!("{artist_key}|{title_meta}|{}", song.duration / 1000)
        } else {
            format!("id:{}", song.id)
        };
        let mut indexed = Self {
            song,
            title_stems,
            artist_stems,
            album_stems,
            genre_stems,
            normalized_artist,
            normalized_genre,
            inferred_genre: String::new(),
            has_recognized_genre: false,
            evidence_genre: String::new(),
            genre_family: None,
            genre_energy: None,
            genre_moods: vec![false; MOODS.len()],
            normalized_title,
            normalized_album,
            artist_key,
            artist_names,
            album_key,
            recording_key,
        };
        indexed.finalize_genre(cache);
        indexed
    }

    fn finalize_genre(&mut self, cache: &mut GenreCache) {
        self.has_recognized_genre = *cache
            .recognized
            .entry(self.normalized_genre.clone())
            .or_insert_with(|| genre_resolve(&self.normalized_genre).is_some());
        self.evidence_genre = if self.has_recognized_genre || self.inferred_genre.is_empty() {
            self.normalized_genre.clone()
        } else {
            self.inferred_genre.clone()
        };
        let (family, energy, moods) = cache
            .evidence
            .entry(self.evidence_genre.clone())
            .or_insert_with(|| {
                (
                    genre_resolve(&self.evidence_genre).map(|def| def.family),
                    // Genre energy keeps the pre-existing Rust intent engine
                    // semantics (that is what Kotlin GenreTaxonomy.energyOf
                    // already delegated to, including its Persian aliases),
                    // so it does not change here.
                    intent::genre_energy(&self.evidence_genre).map(|e| e as f64 / 100.0),
                    (0..MOODS.len())
                        .map(|mood| mood_matches_genre(mood, &self.evidence_genre))
                        .collect(),
                )
            })
            .clone();
        self.genre_family = family;
        self.genre_energy = energy;
        self.genre_moods = moods;
    }
}

pub struct LibraryIndex {
    pub songs: Vec<IndexedSong>,
    pub known_genres: Vec<String>,
    pub known_genre_stems: HashSet<String>,
    pub document_frequency: HashMap<String, i32>,
    document_count: usize,
}

const MIN_IDF: f64 = 0.05;

impl LibraryIndex {
    pub fn build(songs: &[SongIn], artist_genres: &HashMap<String, String>) -> Self {
        Self::build_owned(songs.to_vec(), artist_genres)
    }

    /// Owned variant: production ops already own the deserialized library,
    /// so indexing moves songs instead of cloning every field.
    pub fn build_owned(songs: Vec<SongIn>, artist_genres: &HashMap<String, String>) -> Self {
        let document_count = songs.len();
        let mut seen_ids: HashSet<String> = HashSet::new();
        let mut indexed: Vec<IndexedSong> = Vec::new();
        let mut known_genres: Vec<String> = Vec::new();
        let mut known_genre_set: HashSet<String> = HashSet::new();
        let mut known_genre_stems: HashSet<String> = HashSet::new();
        let mut document_frequency: HashMap<String, i32> = HashMap::new();
        let mut genre_cache = GenreCache::default();
        for song in songs {
            if !seen_ids.insert(song.id.clone()) {
                continue;
            }
            let entry = IndexedSong::new(song, &mut genre_cache);
            if !entry.normalized_genre.is_empty()
                && known_genre_set.insert(entry.normalized_genre.clone())
            {
                known_genres.push(entry.normalized_genre.clone());
            }
            known_genre_stems.extend(entry.genre_stems.iter().cloned());
            let mut terms: HashSet<&String> = HashSet::new();
            terms.extend(entry.title_stems.iter());
            terms.extend(entry.artist_stems.iter());
            terms.extend(entry.album_stems.iter());
            terms.extend(entry.genre_stems.iter());
            for term in terms {
                *document_frequency.entry(term.clone()).or_insert(0) += 1;
            }
            indexed.push(entry);
        }

        let inherited = inherited_genres(&indexed);
        for entry in indexed.iter_mut() {
            let inferred = if entry.has_recognized_genre || entry.artist_key.is_empty() {
                String::new()
            } else {
                inherited
                    .get(&entry.artist_key)
                    .or_else(|| artist_genres.get(&entry.artist_key))
                    .cloned()
                    .unwrap_or_default()
            };
            if inferred != entry.inferred_genre {
                entry.inferred_genre = inferred;
                entry.finalize_genre(&mut genre_cache);
            }
        }

        Self {
            songs: indexed,
            known_genres,
            known_genre_stems,
            document_frequency,
            document_count,
        }
    }

    fn max_idf(&self) -> f64 {
        (1.0 + self.document_count.max(1) as f64).ln()
    }

    pub fn idf(&self, stem: &str) -> f64 {
        idf_value(
            self.document_frequency.get(stem).copied(),
            self.document_count,
        )
    }

    pub fn term_weight(&self, stem: &str) -> f64 {
        (self.idf(stem) / self.max_idf()).clamp(MIN_IDF, 1.0)
    }
}

/// Kotlin `LibraryIndex.idf` given a term's document frequency.
pub fn idf_value(document_frequency: Option<i32>, document_count: usize) -> f64 {
    let max_idf = (1.0 + document_count.max(1) as f64).ln();
    match document_frequency {
        None => max_idf,
        Some(df) => (1.0 + document_count as f64 / df as f64).ln().max(MIN_IDF),
    }
}

/// Kotlin `LibraryIndex.termWeight` given a term's document frequency.
pub fn term_weight_value(document_frequency: Option<i32>, document_count: usize) -> f64 {
    let max_idf = (1.0 + document_count.max(1) as f64).ln();
    (idf_value(document_frequency, document_count) / max_idf).clamp(MIN_IDF, 1.0)
}

fn inherited_genres(songs: &[IndexedSong]) -> HashMap<String, String> {
    // Artist groups in encounter order.
    let mut by_artist: Vec<(String, Vec<&IndexedSong>)> = Vec::new();
    let mut artist_positions: HashMap<&str, usize> = HashMap::new();
    for song in songs
        .iter()
        .filter(|s| s.has_recognized_genre && !s.artist_key.is_empty())
    {
        match artist_positions.get(song.artist_key.as_str()) {
            Some(&pos) => by_artist[pos].1.push(song),
            None => {
                artist_positions.insert(song.artist_key.as_str(), by_artist.len());
                by_artist.push((song.artist_key.clone(), vec![song]));
            }
        }
    }
    let mut result: HashMap<String, String> = HashMap::new();
    for (artist, artist_songs) in by_artist {
        // Group by resolved taxonomy entry (by table index), encounter order;
        // the dominant group is the first with maximal size, as Kotlin's
        // LinkedHashMap groupBy + maxByOrNull produced.
        let mut by_entry: Vec<(usize, Vec<&IndexedSong>)> = Vec::new();
        for song in &artist_songs {
            let entry_idx = GENRE_ENTRIES
                .iter()
                .position(|def| {
                    def.song_aliases
                        .iter()
                        .any(|a| song.normalized_genre.contains(a))
                })
                .unwrap_or(usize::MAX);
            match by_entry.iter_mut().find(|(idx, _)| *idx == entry_idx) {
                Some(group) => group.1.push(song),
                None => by_entry.push((entry_idx, vec![song])),
            }
        }
        let Some(dominant) = by_entry.iter().map(|(_, g)| g).max_by_key(|g| g.len()) else {
            continue;
        };
        // max_by_key returns the last maximum; Kotlin maxByOrNull returns the
        // first, so re-pick explicitly.
        let dominant_size = dominant.len();
        let dominant = by_entry
            .iter()
            .map(|(_, g)| g)
            .find(|g| g.len() == dominant_size)
            .unwrap();
        if (dominant.len() as f64) < artist_songs.len() as f64 * 0.5 {
            continue;
        }
        let mut spellings: Vec<(String, usize)> = Vec::new();
        for song in dominant {
            match spellings
                .iter_mut()
                .find(|(name, _)| *name == song.normalized_genre)
            {
                Some(existing) => existing.1 += 1,
                None => spellings.push((song.normalized_genre.clone(), 1)),
            }
        }
        spellings.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| cmp_utf16(&a.0, &b.0)));
        result.insert(artist, spellings[0].0.clone());
    }
    result
}

// ---------------------------------------------------------------------------
// Query parsing (PlaylistIntentEngine.parse)
// ---------------------------------------------------------------------------

#[derive(Clone, Debug, Default)]
pub struct ParsedQuery {
    pub normalized_query: String,
    pub content_stems: HashSet<String>,
    pub term_weights: HashMap<String, f64>,
    pub year_range: Option<(i32, i32)>,
    pub matched_genre_stems: HashSet<String>,
    pub moods: Vec<usize>,
    pub target_bpm: Option<f32>,
    pub mood_strengths: Vec<(usize, f64)>,
    pub negated_stems: HashSet<String>,
    pub lexical_negated_stems: HashSet<String>,
    pub similar_to_artist: Option<String>,
    pub similar_seed_genre_stems: HashSet<String>,
    pub query_genre_families: Vec<u8>,
    pub required_artists: Vec<String>,
    pub excluded_artists: Vec<String>,
    pub required_genres: Vec<GenreEntry>,
    pub excluded_genres: Vec<GenreEntry>,
    pub required_genre_tags: Vec<String>,
    pub excluded_year_ranges: Vec<(i32, i32)>,
    pub strict_selection: bool,
    pub required_text_stems: HashSet<String>,
    pub required_moods: Vec<usize>,
    pub requires_measured_bpm: bool,
}

impl ParsedQuery {
    pub fn has_selection_signal(&self) -> bool {
        !self.content_stems.is_empty() || self.year_range.is_some()
    }
    pub fn has_energy_signal(&self) -> bool {
        self.target_bpm.is_some() || self.moods.iter().any(|&m| MOODS[m].kind == 0)
    }
    pub fn effective_target_bpm(&self) -> Option<f32> {
        if let Some(bpm) = self.target_bpm {
            return Some(bpm);
        }
        let prefs: Vec<f32> = self
            .moods
            .iter()
            .filter_map(|&m| MOODS[m].preferred_bpm)
            .collect();
        if prefs.is_empty() {
            None
        } else {
            Some(prefs.iter().sum::<f32>() / prefs.len() as f32)
        }
    }
    pub fn mood_strength(&self, mood: usize) -> f64 {
        self.mood_strengths
            .iter()
            .find(|(m, _)| *m == mood)
            .map(|(_, s)| *s)
            .unwrap_or(1.0)
    }
}

fn is_regex_space(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\n' | '\u{B}' | '\u{C}' | '\r')
}

/// Finds `[Target BPM: n ...]` / `[Target Length: ...]` directives
/// (Kotlin TARGET_BPM_DIRECTIVE / TARGET_LENGTH_DIRECTIVE regexes).
/// Returns (start, end, digits) char ranges.
fn find_directives(chars: &[char], kind: &str) -> Vec<(usize, usize, Option<String>)> {
    let mut matches = Vec::new();
    let mut i = 0;
    while i < chars.len() {
        if chars[i] == '[' {
            if let Some((end, digits)) = match_directive(chars, i, kind) {
                matches.push((i, end, digits));
                i = end;
                continue;
            }
        }
        i += 1;
    }
    matches
}

fn match_directive(chars: &[char], start: usize, kind: &str) -> Option<(usize, Option<String>)> {
    let mut pos = start + 1;
    let skip_spaces = |chars: &[char], mut pos: usize| {
        while pos < chars.len() && is_regex_space(chars[pos]) {
            pos += 1;
        }
        pos
    };
    let match_word = |chars: &[char], pos: usize, word: &str| -> Option<usize> {
        let word_chars: Vec<char> = word.chars().collect();
        if pos + word_chars.len() > chars.len() {
            return None;
        }
        for (offset, expected) in word_chars.iter().enumerate() {
            if !chars[pos + offset].eq_ignore_ascii_case(expected) {
                return None;
            }
        }
        Some(pos + word_chars.len())
    };
    pos = skip_spaces(chars, pos);
    pos = match_word(chars, pos, "target")?;
    // \s+ between target and the kind word.
    if pos >= chars.len() || !is_regex_space(chars[pos]) {
        return None;
    }
    pos = skip_spaces(chars, pos);
    pos = match_word(chars, pos, kind)?;
    pos = skip_spaces(chars, pos);
    if pos >= chars.len() || chars[pos] != ':' {
        return None;
    }
    pos += 1;
    let mut digits = None;
    if kind == "bpm" {
        pos = skip_spaces(chars, pos);
        let digit_start = pos;
        while pos < chars.len() && chars[pos].is_ascii_digit() {
            pos += 1;
        }
        if pos == digit_start {
            return None;
        }
        digits = Some(chars[digit_start..pos].iter().collect());
    }
    // [^\]]* \]
    while pos < chars.len() && chars[pos] != ']' {
        pos += 1;
    }
    if pos >= chars.len() {
        return None;
    }
    Some((pos + 1, digits))
}

fn replace_directives(query: &str, kind: &str) -> String {
    let chars: Vec<char> = query.chars().collect();
    let matches = find_directives(&chars, kind);
    if matches.is_empty() {
        return query.to_string();
    }
    let mut out = String::new();
    let mut pos = 0;
    for (start, end, _) in matches {
        out.extend(&chars[pos..start]);
        out.push(' ');
        pos = end;
    }
    out.extend(&chars[pos..]);
    out
}

fn directive_bpm(query: &str) -> Option<f32> {
    let chars: Vec<char> = query.chars().collect();
    find_directives(&chars, "bpm")
        .into_iter()
        .next()
        .and_then(|(_, _, digits)| digits)
        .and_then(|d| d.parse::<f32>().ok())
}

/// Kotlin TEXT_BPM regex `\b(\d{2,3})\s*bpm\b` (ignore case): all matches as
/// (start, end, value) char ranges.
fn find_text_bpm(chars: &[char]) -> Vec<(usize, usize, f32)> {
    let is_word = |c: char| c.is_ascii_alphanumeric() || c == '_';
    let mut matches = Vec::new();
    let mut i = 0;
    while i < chars.len() {
        if chars[i].is_ascii_digit() && (i == 0 || !is_word(chars[i - 1])) {
            let mut matched = None;
            for digit_len in [3usize, 2] {
                let digit_end = i + digit_len;
                if digit_end > chars.len()
                    || !chars[i..digit_end].iter().all(|c| c.is_ascii_digit())
                {
                    continue;
                }
                let mut pos = digit_end;
                while pos < chars.len() && is_regex_space(chars[pos]) {
                    pos += 1;
                }
                if pos + 3 <= chars.len()
                    && chars[pos].eq_ignore_ascii_case(&'b')
                    && chars[pos + 1].eq_ignore_ascii_case(&'p')
                    && chars[pos + 2].eq_ignore_ascii_case(&'m')
                    && (pos + 3 == chars.len() || !is_word(chars[pos + 3]))
                {
                    let value: String = chars[i..digit_end].iter().collect();
                    if let Ok(value) = value.parse::<f32>() {
                        matched = Some((i, pos + 3, value));
                        break;
                    }
                }
            }
            if let Some(m) = matched {
                i = m.1;
                matches.push(m);
                continue;
            }
        }
        i += 1;
    }
    matches
}

fn replace_text_bpm(query: &str) -> String {
    let chars: Vec<char> = query.chars().collect();
    let matches = find_text_bpm(&chars);
    if matches.is_empty() {
        return query.to_string();
    }
    let mut out = String::new();
    let mut pos = 0;
    for (start, end, _) in matches {
        out.extend(&chars[pos..start]);
        out.push(' ');
        pos = end;
    }
    out.extend(&chars[pos..]);
    out
}

const SCOPE_BOUNDARIES: [&str; 9] = [
    "but", "pero", "for", "para", "with", "con", "from", "by", "de",
];
const STRICT_CUES: [&str; 5] = ["only", "solo", "solamente", "exclusively", "exclusivamente"];

fn scope_tokens(normalized: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut current = String::new();
    for c in normalized.chars() {
        if is_letter(c) || is_nd(c) || c == '#' {
            current.push(c);
        } else {
            if !current.is_empty() {
                tokens.push(std::mem::take(&mut current));
            }
            if matches!(c, ',' | ';' | '.' | '!' | '?') {
                tokens.push(c.to_string());
            }
        }
    }
    if !current.is_empty() {
        tokens.push(current);
    }
    tokens
}

fn decade_range_of(token: &str) -> Option<(i32, i32)> {
    if let Some(&(_, start)) = SPELLED_DECADES.iter().find(|(name, _)| *name == token) {
        return Some((start, start + 9));
    }
    let chars: Vec<char> = token.chars().collect();
    if chars.len() == 3 && chars[0].is_ascii_digit() && chars[1].is_ascii_digit() && chars[2] == 's'
    {
        let short: i32 = token[..2].parse().ok()?;
        let start = if (0..=30).contains(&short) {
            2000 + short
        } else {
            1900 + short
        };
        return Some((start, start + 9));
    }
    let digit_len = if chars.len() == 5 && chars[4] == 's' {
        4
    } else if chars.len() == 4 {
        4
    } else {
        return None;
    };
    if !chars[..digit_len].iter().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let year: i32 = token[..4].parse().ok()?;
    if year > 1900 {
        if token.ends_with('s') {
            return Some((year, year + 9));
        }
        return Some((year, year));
    }
    None
}

fn artist_token_indices(tokens: &[String], index: &LibraryIndex) -> HashSet<usize> {
    let mut protected: HashSet<usize> = HashSet::new();
    let mut names: Vec<&String> = Vec::new();
    let mut seen_names: HashSet<&str> = HashSet::new();
    for song in &index.songs {
        for name in &song.artist_names {
            if seen_names.insert(name.as_str()) {
                names.push(name);
            }
        }
    }
    let token_set: HashSet<&str> = tokens.iter().map(|t| t.as_str()).collect();
    for name in names {
        if STOP_WORDS.contains(&name.as_str())
            || NEGATION_CUES.contains(&name.as_str())
            || STRICT_CUES.contains(&name.as_str())
            || utf16_len(name) < 2
        {
            continue;
        }
        let words = scope_tokens(name);
        if words.is_empty() || words.len() > tokens.len() {
            continue;
        }
        // A match needs every word present; reject on the first word cheaply.
        if !token_set.contains(words[0].as_str()) {
            continue;
        }
        for start in 0..=(tokens.len() - words.len()) {
            if words
                .iter()
                .enumerate()
                .all(|(i, w)| &tokens[start + i] == w)
            {
                for i in 0..words.len() {
                    protected.insert(start + i);
                }
            }
        }
    }
    protected
}

fn resolve_artists(text: &str, index: &LibraryIndex) -> Vec<String> {
    let mut remaining = text.to_string();
    let mut result: Vec<String> = Vec::new();
    let mut artists: Vec<String> = Vec::new();
    let mut seen_artists: HashSet<&str> = HashSet::new();
    for song in &index.songs {
        for name in &song.artist_names {
            if !STOP_WORDS.contains(&name.as_str())
                && utf16_len(name) >= 2
                && seen_artists.insert(name.as_str())
            {
                artists.push(name.clone());
            }
        }
    }
    // Longest first, stable over encounter order (Kotlin sortedByDescending
    // over a distinct sequence; encounter order replaces its HashSet order).
    artists.sort_by(|a, b| utf16_len(b).cmp(&utf16_len(a)));
    for artist in artists {
        // A phrase match contains the artist's first word verbatim; reject
        // the (usual) absent artists without a full phrase scan. The artist
        // name is already normalized, as is the text.
        let first_word: String = artist
            .chars()
            .skip_while(|c| !is_letter(*c) && !is_nd(*c) && *c != '#')
            .take_while(|c| is_letter(*c) || is_nd(*c) || *c == '#')
            .collect();
        if first_word.is_empty() || !remaining.contains(&first_word) {
            continue;
        }
        if contains_phrase(&remaining, &artist) {
            remaining = mask_phrase(&remaining, &artist);
            result.push(artist);
        }
    }
    result
}

fn inferred_families(content_stems: &HashSet<String>, concepts: &ConceptTable) -> Vec<u8> {
    let mut result: Vec<u8> = Vec::new();
    let mut stems: Vec<&String> = content_stems.iter().collect();
    stems.sort_by(|a, b| cmp_utf16(a, b));
    for stem in stems {
        if let Some(weights) = concepts.by_stem.get(stem) {
            for &(family, weight) in &weights.families {
                if weight >= 0.6 && !result.contains(&family) {
                    result.push(family);
                }
            }
        }
    }
    result
}

fn resolve_seed_artist(normalized_query: &str, index: &LibraryIndex) -> Option<usize> {
    let cue_end = SIMILARITY_PHRASES
        .iter()
        .filter_map(|cue| normalized_query.find(cue).map(|idx| idx + cue.len()))
        .max()?;
    let after = trim_kotlin(&normalized_query[cue_end..]);
    if after.is_empty() {
        return None;
    }
    if let Some(pos) = index
        .songs
        .iter()
        .position(|s| !s.normalized_artist.is_empty() && s.normalized_artist == after)
    {
        return Some(pos);
    }
    // Kotlin maxByOrNull: first song with the longest normalized artist.
    let mut best: Option<usize> = None;
    for (pos, song) in index.songs.iter().enumerate() {
        if song.normalized_artist.is_empty()
            || !(song.normalized_artist.contains(after) || after.contains(&song.normalized_artist))
        {
            continue;
        }
        match best {
            None => best = Some(pos),
            Some(current)
                if utf16_len(&song.normalized_artist)
                    > utf16_len(&index.songs[current].normalized_artist) =>
            {
                best = Some(pos)
            }
            _ => {}
        }
    }
    best
}

/// Kotlin `PlaylistIntentEngine.parse`.
pub fn parse_query(query: &str, index: &LibraryIndex, concept_table: &ConceptTable) -> ParsedQuery {
    let free_text = replace_directives(&replace_directives(query, "bpm"), "length");
    let text_bpm = find_text_bpm(&free_text.chars().collect::<Vec<_>>())
        .into_iter()
        .next()
        .map(|(_, _, value)| value);
    let target_bpm = text_bpm
        .or_else(|| directive_bpm(query))
        .filter(|bpm| (20.0..=400.0).contains(bpm));
    let clean_query = replace_text_bpm(&free_text);
    let normalized_query = trim_kotlin(&normalize(&clean_query)).to_string();
    if normalized_query.is_empty() {
        return ParsedQuery {
            normalized_query,
            target_bpm,
            requires_measured_bpm: text_bpm.is_some(),
            ..Default::default()
        };
    }

    let tokens = scope_tokens(&normalized_query);
    let artist_tokens = artist_token_indices(&tokens, index);
    let strict_selection = tokens
        .iter()
        .enumerate()
        .any(|(i, t)| STRICT_CUES.contains(&t.as_str()) && !artist_tokens.contains(&i));
    let mut year_range: Option<(i32, i32)> = None;
    let mut content_stems: HashSet<String> = HashSet::new();
    let mut excluded_year_ranges: Vec<(i32, i32)> = Vec::new();
    let mut positive_words: Vec<String> = Vec::new();
    let mut negative_words: Vec<String> = Vec::new();
    let mut negating = false;
    let mut negated_stems: HashSet<String> = HashSet::new();
    for (position, token) in tokens.iter().enumerate() {
        let in_artist = artist_tokens.contains(&position);
        if !in_artist
            && ((negating && SCOPE_BOUNDARIES.contains(&token.as_str()))
                || matches!(token.as_str(), ";" | "." | "!" | "?"))
        {
            negating = false;
            positive_words.push("__boundary__".to_string());
            negative_words.push("__boundary__".to_string());
        }
        if !in_artist && NEGATION_CUES.contains(&token.as_str()) {
            negating = true;
            positive_words.push("__boundary__".to_string());
            negative_words.push("__boundary__".to_string());
            continue;
        }
        if !in_artist && STRICT_CUES.contains(&token.as_str()) {
            continue;
        }
        let token_chars: Vec<char> = token.chars().collect();
        if token_chars.len() == 1 && !token_chars[0].is_alphanumeric() {
            continue;
        }
        if negating {
            negative_words.push(token.clone());
        } else {
            positive_words.push(token.clone());
        }
        let decade = if in_artist {
            None
        } else {
            decade_range_of(token)
        };
        if let Some(decade) = decade {
            if negating {
                excluded_year_ranges.push(decade);
            } else {
                year_range = Some(decade);
            }
            continue;
        }
        if STOP_WORDS.contains(&token.as_str()) || utf16_len(token) < 2 {
            continue;
        }
        let stemmed = stem(token);
        if negating {
            negated_stems.insert(stemmed);
        } else {
            content_stems.insert(stemmed);
        }
    }
    let positive_text = positive_words.join(" ");
    let negative_text = negative_words.join(" ");
    let seed = resolve_seed_artist(&positive_text, index);
    let required_artists = if seed.is_some() {
        Vec::new()
    } else {
        resolve_artists(&positive_text, index)
    };
    let excluded_artists = resolve_artists(&negative_text, index);
    let mut descriptor_text = positive_text.clone();
    for artist in &required_artists {
        descriptor_text = mask_phrase(&descriptor_text, artist);
    }
    let descriptor_stems: HashSet<String> = tokenize(&descriptor_text)
        .into_iter()
        .filter(|t| {
            !STOP_WORDS.contains(&t.as_str()) && t != "boundary" && decade_range_of(t).is_none()
        })
        .map(|t| stem(&t))
        .collect();
    let term_weights: HashMap<String, f64> = content_stems
        .iter()
        .map(|s| (s.clone(), index.term_weight(s)))
        .collect();
    let matched_genre_stems: HashSet<String> = descriptor_stems
        .intersection(&index.known_genre_stems)
        .cloned()
        .collect();
    let empty_concepts = ConceptTable::default();
    let concepts = if required_artists.is_empty() {
        concept_table
    } else {
        &empty_concepts
    };
    let curated_families = query_families(&descriptor_stems, &descriptor_text);
    let query_genre_families = if curated_families.is_empty() {
        inferred_families(&descriptor_stems, concepts)
    } else {
        curated_families
    };
    let mut mood_strengths: Vec<(usize, f64)> = Vec::new();
    for mood in 0..MOODS.len() {
        let strength = mood_match_strength(mood, &descriptor_stems, &descriptor_text);
        if strength > 0.0 {
            mood_strengths.push((mood, strength));
        }
    }
    let mut sorted_descriptor: Vec<&String> = descriptor_stems.iter().collect();
    sorted_descriptor.sort_by(|a, b| cmp_utf16(a, b));
    for stemmed in sorted_descriptor {
        if (0..MOODS.len()).any(|mood| mood_computed()[mood].trigger_stems.contains(stemmed)) {
            continue;
        }
        let Some(inferred) = concepts.by_stem.get(stemmed) else {
            continue;
        };
        for &(mood, weight) in &inferred.moods {
            if weight < 0.5 {
                continue;
            }
            let value = weight * 0.45;
            match mood_strengths.iter_mut().find(|(m, _)| *m == mood as usize) {
                Some(existing) => existing.1 = existing.1.max(value),
                None => mood_strengths.push((mood as usize, value)),
            }
        }
    }
    mood_strengths.sort_by_key(|(mood, _)| *mood);
    let moods: Vec<usize> = mood_strengths.iter().map(|(m, _)| *m).collect();
    let required_genres = query_genres(&descriptor_stems, &descriptor_text);
    let excluded_genres = query_genres(&negated_stems, &negative_text);
    let mut resolved_negative_stems: HashSet<String> = HashSet::new();
    for artist in &excluded_artists {
        resolved_negative_stems.extend(stem_tokens(artist));
    }
    for genre in &excluded_genres {
        for alias in &genre.query_aliases {
            resolved_negative_stems.extend(stem_tokens(alias));
        }
    }
    // Mask required genre aliases out of the descriptor, longest first;
    // equal lengths in UTF-16 order (Kotlin's HashSet order was arbitrary).
    let mut genre_aliases: Vec<&String> = required_genres
        .iter()
        .flat_map(|g| g.query_aliases.iter())
        .collect();
    genre_aliases.sort_by(|a, b| {
        utf16_len(b)
            .cmp(&utf16_len(a))
            .then_with(|| cmp_utf16(a, b))
    });
    let mut mood_constraint_text = descriptor_text.clone();
    for alias in genre_aliases {
        mood_constraint_text = mask_phrase(&mood_constraint_text, alias);
    }
    let mood_constraint_stems: HashSet<String> =
        stem_tokens(&mood_constraint_text).into_iter().collect();
    let required_moods: Vec<usize> = moods
        .iter()
        .copied()
        .filter(|&mood| {
            mood_match_strength(mood, &mood_constraint_stems, &mood_constraint_text) > 0.0
                || mood_strengths
                    .iter()
                    .find(|(m, _)| *m == mood)
                    .map(|(_, s)| *s)
                    .unwrap_or(1.0)
                    < 0.5
        })
        .collect();
    let required_genre_tags: Vec<String> = index
        .known_genres
        .iter()
        .filter(|tag| genre_resolve(tag).is_none() && contains_phrase(&descriptor_text, tag))
        .cloned()
        .collect();
    let mut slot_stems: HashSet<String> = HashSet::new();
    for &mood in &moods {
        slot_stems.extend(mood_computed()[mood].trigger_stems.iter().cloned());
        for phrase in MOODS[mood].phrases {
            slot_stems.extend(stem_tokens(phrase));
        }
    }
    for genre in &required_genres {
        for alias in &genre.query_aliases {
            slot_stems.extend(stem_tokens(alias));
        }
    }
    for tag in &required_genre_tags {
        slot_stems.extend(stem_tokens(tag));
    }
    let similar_to_artist = seed.map(|pos| index.songs[pos].normalized_artist.clone());
    let similar_seed_genre_stems: HashSet<String> = match &similar_to_artist {
        Some(artist) => index
            .songs
            .iter()
            .filter(|s| &s.normalized_artist == artist)
            .flat_map(|s| s.genre_stems.iter().cloned())
            .collect(),
        None => HashSet::new(),
    };
    let lexical_negated_stems: HashSet<String> = negated_stems
        .difference(&resolved_negative_stems)
        .cloned()
        .collect();
    let required_text_stems = if strict_selection {
        descriptor_stems.difference(&slot_stems).cloned().collect()
    } else {
        HashSet::new()
    };
    ParsedQuery {
        normalized_query,
        content_stems,
        term_weights,
        year_range,
        matched_genre_stems,
        moods,
        target_bpm,
        mood_strengths,
        negated_stems,
        lexical_negated_stems,
        similar_to_artist,
        similar_seed_genre_stems,
        query_genre_families,
        required_artists,
        excluded_artists,
        required_genres,
        excluded_genres,
        required_genre_tags,
        excluded_year_ranges,
        strict_selection,
        required_text_stems,
        required_moods,
        requires_measured_bpm: text_bpm.is_some(),
    }
}

// ---------------------------------------------------------------------------
// Offline mix ranker
// ---------------------------------------------------------------------------

#[derive(Clone, Debug)]
pub struct ContentSimilarityWeights {
    pub artist: f64,
    pub album: f64,
    pub genre: f64,
    pub genre_family: f64,
    pub year: f64,
    pub tempo: f64,
    pub vibe: f64,
    pub year_scale: f64,
    pub bpm_scale: f64,
}

impl Default for ContentSimilarityWeights {
    fn default() -> Self {
        Self {
            artist: 0.30,
            album: 0.20,
            genre: 0.35,
            genre_family: 0.22,
            year: 0.05,
            tempo: 0.15,
            vibe: 0.15,
            year_scale: 10.0,
            bpm_scale: 18.0,
        }
    }
}

impl ContentSimilarityWeights {
    pub fn is_valid(&self) -> bool {
        [
            self.artist,
            self.album,
            self.genre,
            self.genre_family,
            self.year,
            self.tempo,
            self.vibe,
        ]
        .iter()
        .all(|v| v.is_finite() && *v >= 0.0)
            && self.year_scale.is_finite()
            && self.year_scale > 0.0
            && self.bpm_scale.is_finite()
            && self.bpm_scale > 0.0
    }
}

#[derive(Clone, Debug)]
pub struct MixWeights {
    pub favorite: f64,
    pub familiarity: f64,
    pub listening_quality: f64,
    pub artist_taste: f64,
    pub genre_taste: f64,
    pub discovery: f64,
    pub playlist_affinity: f64,
    pub seed_similarity: f64,
    pub recently_played: f64,
    pub recently_generated: f64,
    pub jitter: f64,
    pub artist_repeat: f64,
    pub album_repeat: f64,
    pub genre_repeat: f64,
    pub transition: f64,
    pub pool_size: i32,
    pub max_tracks: i32,
    pub recency_half_life_hours: f64,
    pub max_seeds: i32,
    pub minimum_seed_similarity: f64,
    pub familiarity_saturation_plays: f64,
    pub quality_prior_sessions: f64,
    pub similarity: ContentSimilarityWeights,
}

impl Default for MixWeights {
    fn default() -> Self {
        Self {
            favorite: 9.0,
            familiarity: 5.0,
            listening_quality: 8.0,
            artist_taste: 7.0,
            genre_taste: 5.0,
            discovery: 3.0,
            playlist_affinity: 12.0,
            seed_similarity: 35.0,
            recently_played: 8.0,
            recently_generated: 16.0,
            jitter: 6.0,
            artist_repeat: 12.0,
            album_repeat: 9.0,
            genre_repeat: 2.0,
            transition: 5.0,
            pool_size: 400,
            max_tracks: 200,
            recency_half_life_hours: 18.0,
            max_seeds: 32,
            minimum_seed_similarity: 0.10,
            familiarity_saturation_plays: 20.0,
            quality_prior_sessions: 3.0,
            similarity: ContentSimilarityWeights::default(),
        }
    }
}

impl MixWeights {
    pub fn is_valid(&self) -> bool {
        (2..=5000).contains(&self.pool_size)
            && (1..=200).contains(&self.max_tracks)
            && self.recency_half_life_hours.is_finite()
            && self.recency_half_life_hours > 0.0
            && (1..=64).contains(&self.max_seeds)
            && (0.0..=1.0).contains(&self.minimum_seed_similarity)
            && self.familiarity_saturation_plays.is_finite()
            && self.familiarity_saturation_plays > 0.0
            && self.quality_prior_sessions.is_finite()
            && self.quality_prior_sessions > 0.0
            && [
                self.favorite,
                self.familiarity,
                self.listening_quality,
                self.artist_taste,
                self.genre_taste,
                self.discovery,
                self.playlist_affinity,
                self.seed_similarity,
                self.recently_played,
                self.recently_generated,
                self.jitter,
                self.artist_repeat,
                self.album_repeat,
                self.genre_repeat,
                self.transition,
            ]
            .iter()
            .all(|v| v.is_finite() && *v >= 0.0)
            && self.similarity.is_valid()
    }
}

#[derive(Clone, Debug, Default)]
pub struct MixContext {
    pub seed_ids: Vec<String>,
    pub playlists: Vec<Vec<String>>,
    pub recent_mix_ids: Vec<String>,
    pub now_ms: i64,
}

pub type BpmMap = HashMap<String, f32>;
pub type VibeMap = HashMap<String, [f32; 4]>;

/// The indexed fields content similarity reads (also the utility-op shape).
#[derive(Clone, Debug, Default)]
pub struct SimilarityFields {
    pub id: String,
    pub artist_key: String,
    pub album_key: String,
    pub genre_stems: HashSet<String>,
    pub genre_family: Option<u8>,
    pub year: i32,
}

impl From<&IndexedSong> for SimilarityFields {
    fn from(song: &IndexedSong) -> Self {
        Self {
            id: song.song.id.clone(),
            artist_key: song.artist_key.clone(),
            album_key: song.album_key.clone(),
            genre_stems: song.genre_stems.clone(),
            genre_family: song.genre_family,
            year: song.song.year,
        }
    }
}

/// Kotlin `OfflineMixRanker.similarity`.
pub fn similarity(
    a: &SimilarityFields,
    b: &SimilarityFields,
    bpm: &BpmMap,
    vibes: &VibeMap,
    w: &ContentSimilarityWeights,
) -> f64 {
    let mut score = 0.0;
    if !a.artist_key.is_empty() && a.artist_key == b.artist_key {
        score += w.artist;
    }
    if !a.album_key.is_empty() && a.album_key == b.album_key {
        score += w.album;
    }
    if a.genre_stems.iter().any(|s| b.genre_stems.contains(s)) {
        score += w.genre;
    } else if a.genre_family.is_some() && a.genre_family == b.genre_family {
        score += w.genre_family;
    }
    if a.year > 0 && b.year > 0 {
        score += w.year * (-((a.year - b.year).abs() as f64) / w.year_scale).exp();
    }
    let tempo_a = bpm
        .get(&a.id)
        .copied()
        .filter(|t| t.is_finite() && *t > 0.0);
    let tempo_b = bpm
        .get(&b.id)
        .copied()
        .filter(|t| t.is_finite() && *t > 0.0);
    if let (Some(tempo_a), Some(tempo_b)) = (tempo_a, tempo_b) {
        score += w.tempo * (-((tempo_a - tempo_b).abs() as f64) / w.bpm_scale).exp();
    }
    if let (Some(va), Some(vb)) = (vibes.get(&a.id), vibes.get(&b.id)) {
        let distance = ((va[0] - vb[0]).abs()
            + (va[1] - vb[1]).abs()
            + (va[2] - vb[2]).abs()
            + (va[3] - vb[3]).abs())
            / 4.0;
        if distance.is_finite() {
            score += w.vibe * (1.0f32 - distance).clamp(0.0, 1.0) as f64;
        }
    }
    score.min(1.0)
}

#[derive(Clone, Debug)]
pub struct Factors {
    pub relevance: f64,
    pub taste: f64,
    pub discovery: f64,
    pub playlist: f64,
    pub seed: f64,
    pub recency: f64,
    pub freshness: f64,
}

impl Factors {
    fn total(&self) -> f64 {
        self.relevance + self.taste + self.discovery + self.playlist + self.seed
            - self.recency
            - self.freshness
    }
}

fn familiarity(stats: Option<&Engagement>, w: &MixWeights) -> f64 {
    let plays = stats.map(|s| s.play_count.max(0)).unwrap_or(0);
    ((1.0 + plays as f64).ln() / (1.0 + w.familiarity_saturation_plays).ln()).min(1.0)
}

fn quality(song: &IndexedSong, stats: Option<&Engagement>, w: &MixWeights) -> Option<f64> {
    let stats = stats?;
    if stats.play_count <= 0 || stats.total_ms <= 0 || song.song.duration <= 0 {
        return None;
    }
    let fraction = (stats.total_ms as f64 / stats.play_count as f64 / song.song.duration as f64)
        .clamp(0.0, 1.0);
    Some(
        0.5 + (fraction - 0.5) * stats.play_count as f64
            / (stats.play_count as f64 + w.quality_prior_sessions),
    )
}

fn recency(stats: Option<&Engagement>, now: i64, w: &MixWeights) -> f64 {
    let Some(stats) = stats else { return 0.0 };
    let last = stats.last_played;
    if last <= 0 || last > now {
        return 0.0;
    }
    (-std::f64::consts::LN_2 * (now - last) as f64 / (w.recency_half_life_hours * 3_600_000.0))
        .exp()
}

#[derive(Clone)]
struct Ranked {
    song_idx: usize,
    score: f64,
    relevance_band: f64,
}

/// Kotlin ranker comparator: band, then score, then descending song id.
/// Total over distinct ids, so pool membership is order-independent.
fn compare_ranked(index: &LibraryIndex, a: &Ranked, b: &Ranked) -> Ordering {
    a.relevance_band
        .partial_cmp(&b.relevance_band)
        .unwrap_or(Ordering::Equal)
        .then_with(|| a.score.partial_cmp(&b.score).unwrap_or(Ordering::Equal))
        .then_with(|| {
            cmp_utf16(
                &index.songs[b.song_idx].song.id,
                &index.songs[a.song_idx].song.id,
            )
        })
}

/// Top-`capacity` set under compare_ranked, as a min-heap by that order.
struct TopK<'a> {
    index: &'a LibraryIndex,
    capacity: usize,
    heap: Vec<Ranked>,
}

impl<'a> TopK<'a> {
    fn new(index: &'a LibraryIndex, capacity: usize) -> Self {
        Self {
            index,
            capacity,
            heap: Vec::new(),
        }
    }
    fn offer(&mut self, item: Ranked) {
        if self.capacity == 0 {
            return;
        }
        if self.heap.len() < self.capacity {
            self.heap.push(item);
            self.sift_up(self.heap.len() - 1);
        } else if compare_ranked(self.index, &item, &self.heap[0]) == Ordering::Greater {
            self.heap[0] = item;
            self.sift_down(0);
        }
    }
    fn sift_up(&mut self, mut pos: usize) {
        while pos > 0 {
            let parent = (pos - 1) / 2;
            if compare_ranked(self.index, &self.heap[pos], &self.heap[parent]) == Ordering::Less {
                self.heap.swap(pos, parent);
                pos = parent;
            } else {
                break;
            }
        }
    }
    fn sift_down(&mut self, mut pos: usize) {
        loop {
            let left = pos * 2 + 1;
            let right = left + 1;
            let mut smallest = pos;
            if left < self.heap.len()
                && compare_ranked(self.index, &self.heap[left], &self.heap[smallest])
                    == Ordering::Less
            {
                smallest = left;
            }
            if right < self.heap.len()
                && compare_ranked(self.index, &self.heap[right], &self.heap[smallest])
                    == Ordering::Less
            {
                smallest = right;
            }
            if smallest == pos {
                break;
            }
            self.heap.swap(pos, smallest);
            pos = smallest;
        }
    }
}

/// Kotlin `OfflineMixRanker.rank`. Candidates are (index into
/// `index.songs`, relevance). `explain`, when given, collects factors in
/// candidate order for every accepted candidate.
#[allow(clippy::too_many_arguments)]
pub fn rank(
    candidates: &[(usize, f64)],
    index: &LibraryIndex,
    engagements: &HashMap<String, Engagement>,
    count: i32,
    rng: &mut XorWow,
    bpm: &BpmMap,
    vibes: &VibeMap,
    context: &MixContext,
    weights: &MixWeights,
    mut explain: Option<&mut Vec<(String, Factors)>>,
) -> Vec<String> {
    if count <= 0 || candidates.is_empty() {
        return Vec::new();
    }
    let target = count.min(weights.max_tracks) as usize;
    let seed_id_set: HashSet<&str> = context.seed_ids.iter().map(|s| s.as_str()).collect();
    let recent_mix_set: HashSet<&str> = context.recent_mix_ids.iter().map(|s| s.as_str()).collect();

    let mut artist_taste: HashMap<String, f64> = HashMap::new();
    let mut genre_taste: HashMap<String, f64> = HashMap::new();
    let mut support: HashMap<String, f64> = HashMap::new();
    for song in &index.songs {
        let stats = engagements.get(&song.song.id);
        let song_quality = quality(song, stats, weights);
        let positive = (if song.song.is_favorite { 1.0 } else { 0.0 })
            + familiarity(stats, weights) * song_quality.unwrap_or(0.5);
        support.insert(song.song.id.clone(), positive);
        if !song.artist_key.is_empty() {
            *artist_taste.entry(song.artist_key.clone()).or_insert(0.0) += positive;
        }
        if !song.normalized_genre.is_empty() {
            *genre_taste
                .entry(song.normalized_genre.clone())
                .or_insert(0.0) += positive;
        }
    }
    let max_artist = artist_taste
        .values()
        .copied()
        .fold(f64::NEG_INFINITY, f64::max)
        .max(1.0);
    let max_artist = if max_artist.is_finite() {
        max_artist
    } else {
        1.0
    };
    let max_genre = genre_taste
        .values()
        .copied()
        .fold(f64::NEG_INFINITY, f64::max)
        .max(1.0);
    let max_genre = if max_genre.is_finite() {
        max_genre
    } else {
        1.0
    };
    let seeds: Vec<usize> = index
        .songs
        .iter()
        .enumerate()
        .filter(|(_, s)| seed_id_set.contains(s.song.id.as_str()))
        .map(|(i, _)| i)
        .take(weights.max_seeds.max(0) as usize)
        .collect();
    let seed_fields: Vec<SimilarityFields> = seeds
        .iter()
        .map(|&i| SimilarityFields::from(&index.songs[i]))
        .collect();

    let mut playlist_scores: HashMap<String, f64> = HashMap::new();
    for playlist in &context.playlists {
        if playlist.len() < 2 {
            continue;
        }
        let seed_hits = playlist
            .iter()
            .filter(|id| seed_id_set.contains(id.as_str()))
            .count();
        let positive: f64 = playlist
            .iter()
            .map(|id| support.get(id).copied().unwrap_or(0.0))
            .sum();
        for id in playlist {
            let evidence = if !context.seed_ids.is_empty() {
                seed_hits as f64 / (playlist.len() as f64).sqrt()
            } else {
                ((positive - support.get(id).copied().unwrap_or(0.0)) / (playlist.len() - 1) as f64)
                    .max(0.0)
            };
            *playlist_scores.entry(id.clone()).or_insert(0.0) += evidence;
        }
    }

    let capacity = (target * 3).max(weights.pool_size.max(0) as usize);
    let mut pool = TopK::new(index, capacity);
    let mut best_per_artist: HashMap<String, Ranked> = HashMap::new();
    let mut seen: HashSet<String> = HashSet::new();
    for &(song_idx, relevance) in candidates {
        let song = &index.songs[song_idx];
        if !relevance.is_finite()
            || !seen.insert(song.song.id.clone())
            || seed_id_set.contains(song.song.id.as_str())
        {
            continue;
        }
        let stats = engagements.get(&song.song.id);
        let song_quality = quality(song, stats, weights);
        let fields = SimilarityFields::from(song);
        let factors = Factors {
            relevance,
            taste: (if song.song.is_favorite {
                weights.favorite
            } else {
                0.0
            }) + weights.familiarity * familiarity(stats, weights)
                + weights.listening_quality * song_quality.map(|q| (q - 0.5) * 2.0).unwrap_or(0.0)
                + weights.artist_taste * artist_taste.get(&song.artist_key).copied().unwrap_or(0.0)
                    / max_artist
                + weights.genre_taste
                    * genre_taste
                        .get(&song.normalized_genre)
                        .copied()
                        .unwrap_or(0.0)
                    / max_genre,
            discovery: weights.discovery
                / (1.0 + stats.map(|s| s.play_count.max(0)).unwrap_or(0) as f64).sqrt(),
            playlist: weights.playlist_affinity
                * playlist_scores
                    .get(&song.song.id)
                    .copied()
                    .unwrap_or(0.0)
                    .min(1.0),
            seed: weights.seed_similarity
                * seed_fields
                    .iter()
                    .map(|seed| similarity(&fields, seed, bpm, vibes, &weights.similarity))
                    .fold(0.0f64, f64::max),
            recency: weights.recently_played * recency(stats, context.now_ms, weights),
            freshness: if recent_mix_set.contains(song.song.id.as_str()) {
                weights.recently_generated
            } else {
                0.0
            },
        };
        if let Some(explain) = explain.as_deref_mut() {
            explain.push((song.song.id.clone(), factors.clone()));
        }
        let ranked = Ranked {
            song_idx,
            score: factors.total() + rng.next_double() * weights.jitter,
            relevance_band: (relevance / 10.0).floor(),
        };
        let artist = if song.artist_key.is_empty() {
            format!("id:{}", song.song.id)
        } else {
            song.artist_key.clone()
        };
        match best_per_artist.get(&artist) {
            None => {
                best_per_artist.insert(artist, ranked.clone());
            }
            Some(existing) => {
                if compare_ranked(index, &ranked, existing) == Ordering::Greater {
                    best_per_artist.insert(artist, ranked.clone());
                }
            }
        }
        pool.offer(ranked);
    }

    let mut artist_reserve = TopK::new(index, capacity / 2);
    for ranked in best_per_artist.into_values() {
        artist_reserve.offer(ranked);
    }
    let mut remaining: Vec<Ranked> = Vec::new();
    let mut remaining_ids: HashSet<String> = HashSet::new();
    for ranked in pool.heap.into_iter().chain(artist_reserve.heap) {
        if remaining_ids.insert(index.songs[ranked.song_idx].song.id.clone()) {
            remaining.push(ranked);
        }
    }

    let mut result: Vec<usize> = Vec::with_capacity(target);
    let mut artists: HashMap<String, i32> = HashMap::new();
    let mut albums: HashMap<String, i32> = HashMap::new();
    let mut genres: HashMap<String, i32> = HashMap::new();
    let mut recordings: HashSet<String> = seeds
        .iter()
        .map(|&i| index.songs[i].recording_key.clone())
        .collect();
    while result.len() < target && !remaining.is_empty() {
        let previous = result.last().copied();
        let Some(best_band) = remaining
            .iter()
            .filter(|item| !recordings.contains(&index.songs[item.song_idx].recording_key))
            .map(|item| item.relevance_band)
            .fold(None::<f64>, |acc, band| {
                Some(acc.map_or(band, |a: f64| a.max(band)))
            })
        else {
            break;
        };
        let alternative = previous.is_some_and(|prev| {
            remaining.iter().any(|item| {
                item.relevance_band == best_band
                    && index.songs[item.song_idx].artist_key != index.songs[prev].artist_key
                    && !recordings.contains(&index.songs[item.song_idx].recording_key)
            })
        });
        let mut best: Option<usize> = None;
        let mut best_score = f64::NEG_INFINITY;
        for (i, item) in remaining.iter().enumerate() {
            let song = &index.songs[item.song_idx];
            if recordings.contains(&song.recording_key) || item.relevance_band != best_band {
                continue;
            }
            if alternative {
                if let Some(prev) = previous {
                    let prev_artist = &index.songs[prev].artist_key;
                    if !prev_artist.is_empty() && &song.artist_key == prev_artist {
                        continue;
                    }
                }
            }
            let transition = previous.map_or(0.0, |prev| {
                similarity(
                    &SimilarityFields::from(song),
                    &SimilarityFields::from(&index.songs[prev]),
                    bpm,
                    vibes,
                    &weights.similarity,
                )
            });
            let score = item.score
                - weights.artist_repeat
                    * artists.get(&song.artist_key).copied().unwrap_or(0).min(3) as f64
                - weights.album_repeat
                    * albums.get(&song.album_key).copied().unwrap_or(0).min(3) as f64
                - weights.genre_repeat
                    * genres
                        .get(&song.normalized_genre)
                        .copied()
                        .unwrap_or(0)
                        .min(3) as f64
                + weights.transition * transition;
            let better = score > best_score
                || (score == best_score
                    && best.is_some_and(|b| {
                        cmp_utf16(&song.song.id, &index.songs[remaining[b].song_idx].song.id)
                            == Ordering::Less
                    }));
            if better {
                best = Some(i);
                best_score = score;
            }
        }
        let Some(best) = best else { break };
        let chosen = remaining.remove(best).song_idx;
        result.push(chosen);
        let song = &index.songs[chosen];
        recordings.insert(song.recording_key.clone());
        if !song.artist_key.is_empty() {
            *artists.entry(song.artist_key.clone()).or_insert(0) += 1;
        }
        if !song.album_key.is_empty() {
            *albums.entry(song.album_key.clone()).or_insert(0) += 1;
        }
        if !song.normalized_genre.is_empty() {
            *genres.entry(song.normalized_genre.clone()).or_insert(0) += 1;
        }
    }
    result
        .into_iter()
        .map(|i| index.songs[i].song.id.clone())
        .collect()
}

// ---------------------------------------------------------------------------
// Playlist intent generate / shortlist
// ---------------------------------------------------------------------------

pub struct Shortlist {
    pub candidates: Vec<(usize, f64)>,
    pub context: MixContext,
    pub target_size: i32,
}

fn valid_vibe(vibe: Option<&[f32; 4]>) -> Option<[f32; 4]> {
    vibe.copied()
        .filter(|v| v.iter().all(|f| (0.0..=1.0).contains(f)))
}

fn genre_energy_to_bpm(energy: f64) -> f64 {
    60.0 + energy * 120.0
}

fn vibe_distance(vibe: &[f32; 4], mood: usize) -> Option<f64> {
    let mut sum_squares = 0.0f64;
    let mut dimensions = 0;
    for (actual, target) in vibe.iter().zip(MOODS[mood].target.iter()) {
        if let Some(target) = target {
            let diff = (*actual - *target) as f64;
            sum_squares += diff * diff;
            dimensions += 1;
        }
    }
    if dimensions == 0 {
        None
    } else {
        Some(sum_squares.sqrt())
    }
}

fn satisfies_requirements(
    song: &IndexedSong,
    query: &ParsedQuery,
    play_count: i32,
    recently_added: &HashSet<String>,
    bpm: &BpmMap,
    vibes: &VibeMap,
) -> bool {
    if !query.required_artists.is_empty()
        && !song
            .artist_names
            .iter()
            .any(|a| query.required_artists.contains(a))
    {
        return false;
    }
    if !query.excluded_genres.is_empty() && song.genre_family.is_none() {
        return false;
    }
    if !query.excluded_artists.is_empty() && song.artist_names.is_empty() {
        return false;
    }
    if !query.excluded_year_ranges.is_empty() && song.song.year <= 0 {
        return false;
    }
    let genre_evidence = if query.strict_selection {
        &song.normalized_genre
    } else {
        &song.evidence_genre
    };
    if (!query.required_genres.is_empty() || !query.required_genre_tags.is_empty())
        && !query
            .required_genres
            .iter()
            .any(|genre| matches_genre(genre_evidence, genre))
        && !query
            .required_genre_tags
            .iter()
            .any(|tag| contains_phrase(&song.normalized_genre, tag))
    {
        return false;
    }
    if query.required_text_stems.iter().any(|stemmed| {
        !song.title_stems.contains(stemmed)
            && !song.album_stems.contains(stemmed)
            && (song.artist_names.is_empty() || !song.artist_stems.contains(stemmed))
    }) {
        return false;
    }
    if !query.query_genre_families.is_empty()
        && !song
            .genre_family
            .is_some_and(|f| query.query_genre_families.contains(&f))
    {
        return false;
    }
    let measured_bpm = bpm
        .get(&song.song.id)
        .copied()
        .filter(|b| b.is_finite() && (20.0..=400.0).contains(b));
    if let Some(target_bpm) = query.target_bpm {
        let tempo = measured_bpm.map(|b| b as f64).or_else(|| {
            if query.requires_measured_bpm {
                None
            } else {
                song.genre_energy.map(genre_energy_to_bpm)
            }
        });
        let tolerance = if measured_bpm.is_some() { 45.0 } else { 55.0 };
        match tempo {
            None => return false,
            Some(tempo) if (tempo - target_bpm as f64).abs() > tolerance => return false,
            _ => {}
        }
    }
    let vibe = valid_vibe(vibes.get(&song.song.id));
    for &mood in &query.required_moods {
        match MOODS[mood].kind {
            0 => {
                let supported = if let Some(vibe) = &vibe {
                    vibe_distance(vibe, mood).is_some_and(|d| d <= 0.7)
                } else if let Some(energy) = song.genre_energy {
                    energy >= MOODS[mood].min_energy && energy <= MOODS[mood].max_energy
                } else {
                    measured_bpm.is_some_and(|measured| {
                        MOODS[mood]
                            .preferred_bpm
                            .is_some_and(|preferred| (measured - preferred).abs() <= 45.0)
                    })
                };
                if !supported {
                    return false;
                }
            }
            1 => {
                if query.strict_selection && !song.song.is_favorite {
                    return false;
                }
            }
            2 => {
                if query.strict_selection && play_count != 0 {
                    return false;
                }
            }
            _ => {
                if query.strict_selection && !recently_added.contains(&song.song.id) {
                    return false;
                }
            }
        }
    }
    true
}

fn resolve_content_seeds(query: &str, index: &LibraryIndex) -> Vec<String> {
    let Some(cue) = SIMILARITY_PHRASES
        .iter()
        .filter_map(|cue| query.find(cue).map(|pos| pos + cue.len()))
        .max()
    else {
        return Vec::new();
    };
    let name = trim_kotlin(&query[cue..]);
    if name.is_empty() {
        return Vec::new();
    }
    let title_matches: Vec<String> = index
        .songs
        .iter()
        .filter(|s| s.normalized_title == name)
        .map(|s| s.song.id.clone())
        .collect();
    if !title_matches.is_empty() {
        return title_matches;
    }
    index
        .songs
        .iter()
        .filter(|s| s.normalized_album == name)
        .map(|s| s.song.id.clone())
        .collect()
}

fn bpm_affinity(
    bpm: f64,
    target: f64,
    max_bonus: f64,
    sigma: f64,
    mismatch_threshold: f64,
    mismatch_penalty: f64,
) -> f64 {
    let distance = (bpm - target).abs();
    let mut affinity = max_bonus * (-(distance / sigma) * (distance / sigma)).exp();
    if distance > mismatch_threshold {
        affinity += mismatch_penalty;
    }
    affinity
}

fn energy_score(song: &IndexedSong, parsed: &ParsedQuery, bpm: &BpmMap, vibes: &VibeMap) -> f64 {
    let mut score = 0.0;
    let measured_bpm = bpm
        .get(&song.song.id)
        .copied()
        .filter(|b| b.is_finite() && (20.0..=400.0).contains(b));
    let genre_energy = song.genre_energy;
    let vibe = valid_vibe(vibes.get(&song.song.id));
    if let Some(target_bpm) = parsed.effective_target_bpm() {
        if let Some(measured) = measured_bpm {
            score += bpm_affinity(measured as f64, target_bpm as f64, 30.0, 18.0, 45.0, -20.0);
        } else if let (Some(energy), Some(explicit_target)) = (genre_energy, parsed.target_bpm) {
            score += bpm_affinity(
                genre_energy_to_bpm(energy),
                explicit_target as f64,
                15.0,
                32.0,
                55.0,
                -12.0,
            );
        }
    }
    for &mood in &parsed.moods {
        if MOODS[mood].kind != 0 {
            continue;
        }
        if let Some(vibe) = &vibe {
            if let Some(distance) = vibe_distance(vibe, mood) {
                let mut affinity = 15.0 * (-(distance / 0.5) * (distance / 0.5)).exp();
                if distance > 0.7 {
                    affinity += -25.0;
                }
                score += affinity;
            }
        } else if let Some(energy) = genre_energy {
            if energy < MOODS[mood].min_energy || energy > MOODS[mood].max_energy {
                score += -25.0;
            } else if let Some(target) = MOODS[mood].target[0] {
                let ratio = (energy - target as f64).abs() / (32.0 / 120.0);
                score += 15.0 * (-ratio * ratio).exp();
            }
        }
    }
    score
}

fn score_song(
    song: &IndexedSong,
    parsed: &ParsedQuery,
    play_count: i32,
    recently_added: &HashSet<String>,
    bpm: &BpmMap,
    vibes: &VibeMap,
) -> f64 {
    let mut score = 0.0;
    if let Some((first, last)) = parsed.year_range {
        if (first..=last).contains(&song.song.year) {
            score += 25.0;
        }
    }
    if !parsed.matched_genre_stems.is_empty()
        && song
            .genre_stems
            .iter()
            .any(|s| parsed.matched_genre_stems.contains(s))
    {
        score += 30.0;
    }
    if !parsed.query_genre_families.is_empty()
        && song
            .genre_family
            .is_some_and(|f| parsed.query_genre_families.contains(&f))
    {
        score += 18.0;
    }
    // Content stems in UTF-16 order: deterministic summation (Kotlin summed
    // in HashSet order).
    let mut stems: Vec<&String> = parsed.content_stems.iter().collect();
    stems.sort_by(|a, b| cmp_utf16(a, b));
    for stemmed in stems {
        let weight = parsed.term_weights.get(stemmed).copied().unwrap_or(1.0);
        if song.artist_stems.contains(stemmed) {
            score += 15.0 * weight;
        }
        if song.title_stems.contains(stemmed) {
            score += 10.0 * weight;
        }
        if song.album_stems.contains(stemmed) {
            score += 5.0 * weight;
        }
    }
    if let Some(similar) = &parsed.similar_to_artist {
        if &song.normalized_artist == similar {
            score += -50.0;
        }
        if song
            .genre_stems
            .iter()
            .any(|s| parsed.similar_seed_genre_stems.contains(s))
        {
            score += 30.0;
        }
    } else if song
        .artist_names
        .iter()
        .any(|a| parsed.required_artists.contains(a))
    {
        score += 40.0;
    }
    let mut mood_bonus = 0.0;
    for &mood in &parsed.moods {
        let strength = parsed.mood_strength(mood);
        let kind_bonus = match MOODS[mood].kind {
            0 => {
                if song.genre_moods[mood] {
                    MOODS[mood].bonus
                } else {
                    0.0
                }
            }
            1 => {
                if song.song.is_favorite {
                    MOODS[mood].bonus
                } else {
                    0.0
                }
            }
            2 => {
                if play_count == 0 {
                    MOODS[mood].bonus
                } else {
                    0.0
                }
            }
            _ => {
                if recently_added.contains(&song.song.id) {
                    MOODS[mood].bonus
                } else {
                    0.0
                }
            }
        };
        mood_bonus += kind_bonus * strength;
        if kind_bonus > 0.0 {
            if mood == 0 && song.song.duration > 200_000 {
                score += 3.0;
            } else if mood == 1 && play_count > 5 {
                score += 5.0;
            }
        }
    }
    score += mood_bonus.min(45.0);
    score += energy_score(song, parsed, bpm, vibes);
    score
}

fn target_size(
    available: usize,
    min_length: i32,
    max_length: i32,
    rng: &mut XorWow,
    cap: i32,
) -> i32 {
    let low = min_length.min(max_length).clamp(0, cap);
    let high = min_length.max(max_length).clamp(low, cap);
    if available as i64 <= low as i64 {
        return available as i32;
    }
    let size = if low == high {
        low
    } else {
        rng.next_int_range(low, high + 1)
    };
    size.min(available as i32)
}

/// Kotlin `PlaylistIntentEngine.shortlist`. Consumes `rng` exactly as
/// `generate` does before ranking.
#[allow(clippy::too_many_arguments)]
pub fn shortlist(
    query: &str,
    min_length: i32,
    max_length: i32,
    index: &LibraryIndex,
    engagements: &HashMap<String, Engagement>,
    rng: &mut XorWow,
    bpm: &BpmMap,
    vibes: &VibeMap,
    context: &MixContext,
    weights: &MixWeights,
    concepts: &ConceptTable,
) -> Option<Shortlist> {
    if index.songs.is_empty() {
        return None;
    }
    let parsed = parse_query(query, index, concepts);
    let seed_ids: Vec<String> = if !context.seed_ids.is_empty() {
        context.seed_ids.clone()
    } else if let Some(similar) = &parsed.similar_to_artist {
        index
            .songs
            .iter()
            .filter(|s| &s.normalized_artist == similar)
            .map(|s| s.song.id.clone())
            .collect()
    } else {
        resolve_content_seeds(&parsed.normalized_query, index)
    };
    let seed_id_set: HashSet<&str> = seed_ids.iter().map(|s| s.as_str()).collect();
    let mut effective_context = context.clone();
    effective_context.seed_ids = seed_ids.clone();

    let recently_added: HashSet<String> = if parsed.moods.contains(&6) {
        let mut order: Vec<usize> = (0..index.songs.len()).collect();
        // Kotlin sortedByDescending is stable.
        order.sort_by(|&a, &b| {
            index.songs[b]
                .song
                .date_added
                .cmp(&index.songs[a].song.date_added)
        });
        order
            .into_iter()
            .take(20)
            .map(|i| index.songs[i].song.id.clone())
            .collect()
    } else {
        HashSet::new()
    };

    let mut eligible: Vec<(usize, f64)> = Vec::new();
    for (song_idx, song) in index.songs.iter().enumerate() {
        let play_count = engagements
            .get(&song.song.id)
            .map(|s| s.play_count)
            .unwrap_or(0);
        let year_ok = parsed
            .year_range
            .is_none_or(|(first, last)| (first..=last).contains(&song.song.year));
        let excluded_year = parsed
            .excluded_year_ranges
            .iter()
            .any(|(first, last)| (*first..=*last).contains(&song.song.year));
        if !satisfies_requirements(song, &parsed, play_count, &recently_added, bpm, vibes)
            || !year_ok
            || excluded_year
            || song
                .artist_names
                .iter()
                .any(|a| parsed.excluded_artists.contains(a))
            || parsed
                .excluded_genres
                .iter()
                .any(|genre| matches_genre(&song.evidence_genre, genre))
            || parsed.lexical_negated_stems.iter().any(|stemmed| {
                song.artist_stems.contains(stemmed)
                    || song.title_stems.contains(stemmed)
                    || song.album_stems.contains(stemmed)
                    || song.genre_stems.contains(stemmed)
            })
            || seed_id_set.contains(song.song.id.as_str())
        {
            continue;
        }
        let score = score_song(song, &parsed, play_count, &recently_added, bpm, vibes);
        eligible.push((song_idx, score));
    }

    let seed_songs: Vec<SimilarityFields> = index
        .songs
        .iter()
        .filter(|s| seed_id_set.contains(s.song.id.as_str()))
        .take(weights.max_seeds.max(0) as usize)
        .map(SimilarityFields::from)
        .collect();
    let playlist_neighbors: HashSet<String> = context
        .playlists
        .iter()
        .filter(|playlist| playlist.iter().any(|id| seed_id_set.contains(id.as_str())))
        .flat_map(|playlist| playlist.iter().cloned())
        .collect();
    let candidates: Vec<(usize, f64)> = if !seed_ids.is_empty() {
        eligible
            .into_iter()
            .filter(|&(song_idx, _)| {
                let song = &index.songs[song_idx];
                playlist_neighbors.contains(&song.song.id)
                    || seed_songs.iter().any(|seed| {
                        similarity(
                            &SimilarityFields::from(song),
                            seed,
                            bpm,
                            vibes,
                            &weights.similarity,
                        ) >= weights.minimum_seed_similarity
                    })
            })
            .collect()
    } else if parsed.has_selection_signal() || parsed.has_energy_signal() {
        eligible
            .into_iter()
            .filter(|&(_, score)| score.is_finite() && score > 0.0)
            .collect()
    } else {
        eligible
    };

    let target = target_size(
        candidates.len(),
        min_length,
        max_length,
        rng,
        weights.max_tracks,
    );
    Some(Shortlist {
        candidates,
        context: effective_context,
        target_size: target,
    })
}

/// Kotlin `PlaylistIntentEngine.generate`.
#[allow(clippy::too_many_arguments)]
pub fn generate(
    query: &str,
    min_length: i32,
    max_length: i32,
    index: &LibraryIndex,
    engagements: &HashMap<String, Engagement>,
    rng: &mut XorWow,
    bpm: &BpmMap,
    vibes: &VibeMap,
    context: &MixContext,
    weights: &MixWeights,
    concepts: &ConceptTable,
) -> Vec<String> {
    let Some(shortlist) = shortlist(
        query,
        min_length,
        max_length,
        index,
        engagements,
        rng,
        bpm,
        vibes,
        context,
        weights,
        concepts,
    ) else {
        return Vec::new();
    };
    rank(
        &shortlist.candidates,
        index,
        engagements,
        shortlist.target_size,
        rng,
        bpm,
        vibes,
        &shortlist.context,
        weights,
        None,
    )
}

// ---------------------------------------------------------------------------
// Mix suggestions
// ---------------------------------------------------------------------------

#[derive(Clone, Debug, PartialEq)]
pub enum Suggestion {
    Recent(String),
    Artist(String, bool),
    Genre(String),
    DecadeGenre(i32, String),
    Moment(u8),
}

impl Suggestion {
    pub fn key(&self) -> String {
        match self {
            Suggestion::Recent(text) => format!("recent:{}", normalize(text)),
            Suggestion::Artist(name, _) => format!("artist:{}", normalize(name)),
            Suggestion::Genre(name) => format!("genre:{}", normalize(name)),
            Suggestion::DecadeGenre(decade, genre) => {
                format!("decade:{decade}:{}", normalize(genre))
            }
            Suggestion::Moment(moment) => format!("moment:{}", MOMENT_NAMES[*moment as usize]),
        }
    }
    pub fn default_text(&self) -> String {
        match self {
            Suggestion::Recent(text) => text.clone(),
            Suggestion::Artist(name, _) => name.clone(),
            Suggestion::Genre(name) => name.clone(),
            Suggestion::DecadeGenre(decade, genre) => format!("{decade} {genre}"),
            Suggestion::Moment(moment) => MOMENT_NAMES[*moment as usize].to_string(),
        }
    }
}

pub const MOMENT_NAMES: [&str; 7] = [
    "MORNING",
    "STUDY",
    "WORKOUT",
    "FEEL_GOOD",
    "CHILL_EVENING",
    "LATE_NIGHT",
    "PARTY",
];

/// Kotlin `MixSuggestionEngine.momentsFor`. `day_of_week` is
/// `java.util.Calendar.DAY_OF_WEEK` (1 = Sunday .. 7 = Saturday).
pub fn moments_for(hour: i32, day_of_week: i32) -> Vec<u8> {
    let weekend = day_of_week == 7 || day_of_week == 1;
    let weekend_night = day_of_week == 6 || day_of_week == 7;
    match hour {
        5..=10 => vec![0, 2, if weekend { 3 } else { 1 }],
        11..=16 => {
            if weekend {
                vec![3, 2, 4]
            } else {
                vec![1, 3, 2]
            }
        }
        17..=20 => vec![2, 4, if weekend_night { 6 } else { 3 }],
        21..=23 => {
            if weekend_night {
                vec![6, 4, 5]
            } else {
                vec![4, 5, 1]
            }
        }
        _ => {
            if weekend {
                vec![5, 6, 4]
            } else {
                vec![5, 4, 1]
            }
        }
    }
}

/// Row sizes for Kotlin `MixSuggestionEngine.distribute` over 3 rows.
pub fn distribute_sizes(total: usize) -> Vec<usize> {
    let rows = 3usize.min(total);
    if rows == 0 {
        return Vec::new();
    }
    let base = total / rows;
    let extra = total % rows;
    (0..rows)
        .map(|row| base + if row < extra { 1 } else { 0 })
        .collect()
}

fn distribute<T: Clone>(items: &[T]) -> Vec<Vec<T>> {
    let mut rows = Vec::new();
    let mut start = 0;
    for size in distribute_sizes(items.len()) {
        rows.push(items[start..start + size].to_vec());
        start += size;
    }
    rows
}

const UNKNOWN_SUGGESTION_VALUES: [&str; 7] = [
    "",
    "unknown",
    "unknown artist",
    "<unknown>",
    "various artists",
    "other",
    "misc",
];

fn suggestion_primary_artist(song: &SongIn) -> Option<String> {
    let name = trim_kotlin(
        song.first_primary_name
            .as_deref()
            .unwrap_or(song.artist.as_str()),
    )
    .to_string();
    if UNKNOWN_SUGGESTION_VALUES.contains(&name.to_lowercase().as_str()) || utf16_len(&name) > 40 {
        None
    } else {
        Some(name)
    }
}

fn suggestion_genres_of(tag: Option<&str>) -> Vec<String> {
    let mut result: Vec<String> = Vec::new();
    for part in tag.unwrap_or("").split([';', ',', '/', '|']) {
        let trimmed = trim_kotlin(part);
        if trimmed.is_empty() {
            continue;
        }
        // Kotlin replaceFirstChar { it.titlecase() }.
        let mut chars = trimmed.chars();
        let first = chars.next().unwrap();
        let titled: String = first.to_uppercase().collect::<String>() + chars.as_str();
        if UNKNOWN_SUGGESTION_VALUES.contains(&titled.to_lowercase().as_str())
            || !(2..=30).contains(&utf16_len(&titled))
            || !titled.chars().any(|c| (c as u32) < 0x10000 && is_letter(c))
        {
            continue;
        }
        if !result
            .iter()
            .any(|existing| normalize(existing) == normalize(&titled))
        {
            result.push(titled);
        }
    }
    result
}

struct ArtistStat {
    name: String,
    songs: usize,
    score: f64,
    last_played_ms: i64,
}

struct GenreStat {
    name: String,
    songs: usize,
    score: f64,
    decades: Vec<(i32, usize)>,
}

fn artist_stats(
    songs: &[SongIn],
    plays: &HashMap<String, (i32, i64)>,
    now_ms: i64,
) -> Vec<ArtistStat> {
    // Groups by normalized primary artist, encounter order.
    let mut groups: Vec<(String, Vec<&SongIn>)> = Vec::new();
    for song in songs {
        let Some(primary) = suggestion_primary_artist(song) else {
            continue;
        };
        let key = normalize(&primary);
        match groups.iter_mut().find(|(k, _)| *k == key) {
            Some(group) => group.1.push(song),
            None => groups.push((key, vec![song])),
        }
    }
    groups
        .into_iter()
        .map(|(_, group)| {
            // Most common spelling; first encountered wins ties (Kotlin
            // groupingBy.eachCount is encounter-ordered, maxBy keeps first).
            let mut spellings: Vec<(String, usize)> = Vec::new();
            for song in &group {
                let name = suggestion_primary_artist(song).unwrap();
                match spellings.iter_mut().find(|(n, _)| *n == name) {
                    Some(existing) => existing.1 += 1,
                    None => spellings.push((name, 1)),
                }
            }
            let name = spellings
                .iter()
                .fold(None::<&(String, usize)>, |best, item| match best {
                    Some(current) if current.1 >= item.1 => best,
                    _ => Some(item),
                })
                .unwrap()
                .0
                .clone();
            let play_count: i32 = group
                .iter()
                .map(|s| plays.get(&s.id).map(|p| p.0).unwrap_or(0))
                .fold(0i32, |acc, v| acc.wrapping_add(v));
            let last_played = group
                .iter()
                .map(|s| plays.get(&s.id).map(|p| p.1).unwrap_or(0))
                .max()
                .unwrap_or(0);
            let favourites = group.iter().filter(|s| s.is_favorite).count();
            let recency = if last_played > 0 {
                1.0 / (1.0 + (now_ms - last_played).max(0) as f64 / 604_800_000.0)
            } else {
                0.0
            };
            ArtistStat {
                name,
                songs: group.len(),
                score: play_count as f64
                    + favourites as f64 * 3.0
                    + recency * 10.0
                    + group.len() as f64 * 0.1,
                last_played_ms: last_played,
            }
        })
        .collect()
}

fn genre_stats(songs: &[SongIn], plays: &HashMap<String, (i32, i64)>) -> Vec<GenreStat> {
    // Genre groups in first-appearance order. Kotlin used a HashMap here, so
    // its order was arbitrary; encounter order is the deterministic choice.
    let mut groups: Vec<(String, Vec<&SongIn>, Vec<(String, usize)>)> = Vec::new();
    for song in songs {
        for genre in suggestion_genres_of(song.genre.as_deref()) {
            let key = normalize(&genre);
            let group = match groups.iter_mut().find(|(k, _, _)| *k == key) {
                Some(group) => group,
                None => {
                    groups.push((key, Vec::new(), Vec::new()));
                    groups.last_mut().unwrap()
                }
            };
            group.1.push(song);
            match group.2.iter_mut().find(|(n, _)| *n == genre) {
                Some(existing) => existing.1 += 1,
                None => group.2.push((genre, 1)),
            }
        }
    }
    groups
        .into_iter()
        .map(|(_, group, spellings)| {
            // Spelling ties: first encountered (Kotlin's HashMap maxBy was
            // nondeterministic here).
            let name = spellings
                .iter()
                .fold(None::<&(String, usize)>, |best, item| match best {
                    Some(current) if current.1 >= item.1 => best,
                    _ => Some(item),
                })
                .unwrap()
                .0
                .clone();
            let play_count: i32 = group
                .iter()
                .map(|s| plays.get(&s.id).map(|p| p.0).unwrap_or(0))
                .fold(0i32, |acc, v| acc.wrapping_add(v));
            let mut decades: Vec<(i32, usize)> = Vec::new();
            for song in group.iter().filter(|s| (1950..=2099).contains(&s.year)) {
                let decade = song.year / 10 * 10;
                match decades.iter_mut().find(|(d, _)| *d == decade) {
                    Some(existing) => existing.1 += 1,
                    None => decades.push((decade, 1)),
                }
            }
            GenreStat {
                name,
                songs: group.len(),
                score: group.len() as f64 + play_count as f64 * 0.5,
                decades,
            }
        })
        .collect()
}

fn rotate<T: Clone>(ranked: &[T], keep_first: usize, pool: usize, rng: &mut XorWow) -> Vec<T> {
    let mut middle: Vec<T> = ranked
        .iter()
        .skip(keep_first)
        .take(pool.saturating_sub(keep_first))
        .cloned()
        .collect();
    rng.shuffle(&mut middle);
    let mut result: Vec<T> = ranked.iter().take(keep_first).cloned().collect();
    result.extend(middle);
    result.extend(ranked.iter().skip(pool).cloned());
    result
}

/// Candidate generation shared by the lambda-driven Kotlin wrapper and the
/// single-op probe path. Returns (primary candidates in row order, spares).
#[allow(clippy::too_many_arguments)]
pub fn suggest_candidates(
    songs: &[SongIn],
    plays: &HashMap<String, (i32, i64)>,
    recent_requests: &[String],
    now_ms: i64,
    year: i32,
    day_of_year: i32,
    hour: i32,
    day_of_week: i32,
) -> (Vec<Suggestion>, Vec<Suggestion>) {
    let mut rng = XorWow::new(year as i64 * 1000 + day_of_year as i64);
    let artist_min = if songs.len() < 300 { 3 } else { 6 };
    let genre_min = if songs.len() < 300 { 5 } else { 12 };
    let decade_min = if songs.len() < 300 { 4 } else { 8 };

    let artists: Vec<ArtistStat> = artist_stats(songs, plays, now_ms)
        .into_iter()
        .filter(|a| a.songs >= artist_min)
        .collect();
    let genres: Vec<GenreStat> = genre_stats(songs, plays)
        .into_iter()
        .filter(|g| g.songs >= genre_min)
        .collect();

    let mut recents: Vec<Suggestion> = Vec::new();
    for request in recent_requests {
        let trimmed = trim_kotlin(request);
        if trimmed.is_empty() {
            continue;
        }
        if recents.iter().any(|existing| match existing {
            Suggestion::Recent(text) => normalize(text) == normalize(trimmed),
            _ => false,
        }) {
            continue;
        }
        recents.push(Suggestion::Recent(trimmed.to_string()));
        if recents.len() >= 2 {
            break;
        }
    }
    let mut taken: HashSet<String> = recents
        .iter()
        .map(|s| match s {
            Suggestion::Recent(text) => normalize(text),
            _ => String::new(),
        })
        .collect();

    let mut sorted_artists: Vec<&ArtistStat> = artists.iter().collect();
    sorted_artists.sort_by(|a, b| b.score.partial_cmp(&a.score).unwrap_or(Ordering::Equal));
    let ranked_artists: Vec<&ArtistStat> = rotate(&sorted_artists, 1, 8, &mut rng)
        .into_iter()
        .filter(|a| !taken.contains(&normalize(&a.name)))
        .collect();
    let favourite_count = (4usize)
        .saturating_sub(recents.len())
        .min(ranked_artists.len());
    let favourite_artists = &ranked_artists[..favourite_count];
    for artist in favourite_artists {
        taken.insert(normalize(&artist.name));
    }
    let mut you = recents.clone();
    you.extend(
        favourite_artists
            .iter()
            .map(|a| Suggestion::Artist(a.name.clone(), false)),
    );

    let mut sorted_genres: Vec<&GenreStat> = genres.iter().collect();
    sorted_genres.sort_by(|a, b| b.score.partial_cmp(&a.score).unwrap_or(Ordering::Equal));
    let ranked_genres: Vec<&GenreStat> = rotate(&sorted_genres, 1, 6, &mut rng)
        .into_iter()
        .filter(|g| !taken.contains(&normalize(&g.name)))
        .collect();
    let decade_genres: Vec<Suggestion> = ranked_genres
        .iter()
        .filter_map(|genre| {
            // First decade with maximal count (encounter order).
            let best =
                genre
                    .decades
                    .iter()
                    .fold(None::<&(i32, usize)>, |best, item| match best {
                        Some(current) if current.1 >= item.1 => best,
                        _ => Some(item),
                    })?;
            if best.1 >= decade_min {
                Some(Suggestion::DecadeGenre(best.0, genre.name.clone()))
            } else {
                None
            }
        })
        .collect();
    let library_genre_count = if decade_genres.is_empty() { 4 } else { 3 }.min(ranked_genres.len());
    let mut library: Vec<Suggestion> = ranked_genres[..library_genre_count]
        .iter()
        .map(|g| Suggestion::Genre(g.name.clone()))
        .collect();
    if let Some(decade) = decade_genres.first() {
        let at = 1usize.min(library.len());
        library.insert(at, decade.clone());
    }

    let mut rediscover_pool: Vec<&ArtistStat> = artists
        .iter()
        .filter(|a| !taken.contains(&normalize(&a.name)) && a.songs >= artist_min * 2)
        .filter(|a| a.last_played_ms == 0 || now_ms - a.last_played_ms > 30 * 24 * 60 * 60 * 1000)
        .collect();
    rediscover_pool.sort_by(|a, b| b.songs.cmp(&a.songs));
    rediscover_pool.truncate(5);
    let mut rediscover_shuffled: Vec<&ArtistStat> = rediscover_pool.clone();
    rng.shuffle(&mut rediscover_shuffled);
    let rediscover = rediscover_shuffled.first().copied();

    let moments = moments_for(hour, day_of_week);
    let moment_count = if rediscover.is_some() { 3 } else { 4 }.min(moments.len());
    let mut now: Vec<Suggestion> = moments[..moment_count]
        .iter()
        .map(|&m| Suggestion::Moment(m))
        .collect();
    if let Some(artist) = rediscover {
        let at = 1usize.min(now.len());
        now.insert(at, Suggestion::Artist(artist.name.clone(), true));
    }

    let spare_artists: Vec<Suggestion> = ranked_artists[favourite_count..]
        .iter()
        .map(|a| Suggestion::Artist(a.name.clone(), false))
        .collect();
    let spare_genres: Vec<Suggestion> = ranked_genres[library_genre_count..]
        .iter()
        .map(|g| Suggestion::Genre(g.name.clone()))
        .collect();
    let mut spare_moments: Vec<Suggestion> = moments[moment_count..]
        .iter()
        .map(|&m| Suggestion::Moment(m))
        .collect();
    spare_moments.extend(
        (0..7u8)
            .filter(|m| !moments.contains(m))
            .map(Suggestion::Moment),
    );
    let spare_decades: Vec<Suggestion> = decade_genres.iter().skip(1).cloned().collect();
    let spare_lists = [spare_artists, spare_genres, spare_moments, spare_decades];
    let mut spare: Vec<Suggestion> = Vec::new();
    let max_len = spare_lists.iter().map(|l| l.len()).max().unwrap_or(0);
    for i in 0..max_len {
        for list in &spare_lists {
            if let Some(item) = list.get(i) {
                spare.push(item.clone());
            }
        }
    }

    let mut primary = you;
    primary.extend(library);
    primary.extend(now);
    (primary, spare)
}

fn choose_suggestions(
    primary: &[Suggestion],
    spare: &[Suggestion],
    text_of: &dyn Fn(&Suggestion) -> String,
    can_mix: &mut dyn FnMut(&Suggestion) -> bool,
) -> Vec<Vec<Suggestion>> {
    let mut chosen: Vec<Suggestion> = Vec::new();
    let mut chosen_keys: HashSet<String> = HashSet::new();
    let mut rejected: HashSet<String> = HashSet::new();
    let mut shown: HashSet<String> = HashSet::new();
    for candidate in primary.iter().chain(spare.iter()) {
        if chosen.len() >= 12 {
            break;
        }
        let key = candidate.key();
        if chosen_keys.contains(&key) || rejected.contains(&key) {
            continue;
        }
        let text = normalize(&text_of(candidate));
        if shown.contains(&text) {
            continue;
        }
        if can_mix(candidate) {
            chosen_keys.insert(key);
            shown.insert(text);
            chosen.push(candidate.clone());
        } else {
            rejected.insert(key);
        }
    }
    distribute(&chosen)
}

/// Suggestion rows with internal mix probes: one batched call replaces the
/// per-candidate `canMix` round trips. `moment_texts` are the localized
/// request texts in MixMoment order; `decade_labels`/`decade_template`
/// reproduce the decade-genre request text (`%1$s` decade, `%2$s` genre).
#[allow(clippy::too_many_arguments)]
pub fn suggest_with_probes(
    songs: Vec<SongIn>,
    plays: &HashMap<String, (i32, i64)>,
    recent_requests: &[String],
    now_ms: i64,
    year: i32,
    day_of_year: i32,
    hour: i32,
    day_of_week: i32,
    engagements: &HashMap<String, Engagement>,
    artist_genres: &HashMap<String, String>,
    concepts: &ConceptTable,
    moment_texts: &[String],
    decade_labels: &[String],
    decade_template: &str,
) -> Vec<Vec<Suggestion>> {
    let (primary, spare) = suggest_candidates(
        &songs,
        plays,
        recent_requests,
        now_ms,
        year,
        day_of_year,
        hour,
        day_of_week,
    );
    let text_of = |suggestion: &Suggestion| -> String {
        match suggestion {
            Suggestion::DecadeGenre(decade, genre) => {
                let idx = (decade - 1950) / 10;
                if idx >= 0 && (idx as usize) < decade_labels.len() {
                    format_decade_template(decade_template, &decade_labels[idx as usize], genre)
                } else {
                    genre.clone()
                }
            }
            Suggestion::Moment(moment) => moment_texts
                .get(*moment as usize)
                .cloned()
                .unwrap_or_else(|| MOMENT_NAMES[*moment as usize].to_string()),
            other => other.default_text(),
        }
    };
    if songs.is_empty() {
        // Kotlin MixProbe.canMix is false without an index, so nothing would
        // be suggested; the empty-library moments row comes from the
        // canMix={true} default. Production always has the probe, and an
        // empty library yields no rows here exactly as before.
        return Vec::new();
    }
    let index = LibraryIndex::build_owned(songs, artist_genres);
    let context = MixContext {
        now_ms,
        ..Default::default()
    };
    let weights = MixWeights::default();
    let mut can_mix = |suggestion: &Suggestion| -> bool {
        let query = text_of(suggestion);
        let mut rng = XorWow::new(1);
        !generate(
            &query,
            10,
            10,
            &index,
            engagements,
            &mut rng,
            &BpmMap::new(),
            &VibeMap::new(),
            &context,
            &weights,
            concepts,
        )
        .is_empty()
    };
    choose_suggestions(&primary, &spare, &text_of, &mut can_mix)
}

fn format_decade_template(template: &str, decade: &str, genre: &str) -> String {
    let mut out = String::new();
    let mut rest = template;
    loop {
        if let Some(pos) = rest.find('%') {
            out.push_str(&rest[..pos]);
            let tail = &rest[pos..];
            if let Some(stripped) = tail.strip_prefix("%1$s") {
                out.push_str(decade);
                rest = stripped;
            } else if let Some(stripped) = tail.strip_prefix("%2$s") {
                out.push_str(genre);
                rest = stripped;
            } else if let Some(stripped) = tail.strip_prefix("%%") {
                out.push('%');
                rest = stripped;
            } else {
                out.push('%');
                rest = &tail[1..];
            }
        } else {
            out.push_str(rest);
            break;
        }
    }
    out
}

// ---------------------------------------------------------------------------
// DailyMix / YourMix / smart playlists
// ---------------------------------------------------------------------------

fn normalize_genre_key(raw: Option<&str>) -> Option<String> {
    let normalized = trim_kotlin(raw?).to_lowercase();
    if normalized.is_empty() || normalized.contains("unknown") {
        None
    } else {
        Some(normalized)
    }
}

struct DailyRanked {
    idx: usize,
    final_score: f64,
    discovery_score: f64,
}

fn daily_recency_score(last_played: Option<i64>, now: i64) -> f64 {
    let Some(last) = last_played.filter(|&last| last > 0) else {
        return 0.6;
    };
    let days = ((now - last).max(0) / 86_400_000) as f64;
    if days < 1.0 {
        0.2
    } else if days < 3.0 {
        0.5
    } else if days < 7.0 {
        0.7
    } else if days < 14.0 {
        0.85
    } else {
        1.0
    }
}

fn daily_novelty_score(date_added: i64, now: i64) -> f64 {
    if date_added <= 0 {
        return 0.0;
    }
    let millis = if date_added < 10_000_000_000 {
        date_added * 1000
    } else {
        date_added
    };
    let days = ((now - millis).max(0) / 86_400_000) as f64;
    (1.0 - days / 60.0).clamp(0.0, 1.0)
}

fn compute_daily_ranked(
    songs: &[SongIn],
    engagements: &[(String, Engagement)],
    favorite_ids: &[String],
    rng: &mut JavaRandom,
    now: i64,
) -> Vec<DailyRanked> {
    let engagement_map: HashMap<&str, &Engagement> = engagements
        .iter()
        .map(|(id, stats)| (id.as_str(), stats))
        .collect();
    // Kotlin associateBy: last song with an id wins.
    let mut song_by_id: HashMap<&str, usize> = HashMap::new();
    for (idx, song) in songs.iter().enumerate() {
        song_by_id.insert(song.id.as_str(), idx);
    }
    let mut artist_affinity: HashMap<i64, f64> = HashMap::new();
    let mut genre_affinity: HashMap<String, f64> = HashMap::new();
    for (song_id, stats) in engagements {
        let Some(&idx) = song_by_id.get(song_id.as_str()) else {
            continue;
        };
        let song = &songs[idx];
        let weight = stats.play_count as f64 + stats.total_ms as f64 / 60_000.0;
        if weight <= 0.0 {
            continue;
        }
        *artist_affinity.entry(song.artist_id).or_insert(0.0) += weight;
        if let Some(genre_key) = normalize_genre_key(song.genre.as_deref()) {
            *genre_affinity.entry(genre_key).or_insert(0.0) += weight;
        }
    }
    let mut favorite_artist_weights: HashMap<i64, i32> = HashMap::new();
    for id in favorite_ids {
        if let Some(&idx) = song_by_id.get(id.as_str()) {
            *favorite_artist_weights
                .entry(songs[idx].artist_id)
                .or_insert(0) += 1;
        }
    }
    let max_play_count = engagements
        .iter()
        .map(|(_, s)| s.play_count)
        .max()
        .filter(|&v| v > 0)
        .unwrap_or(1);
    let max_duration = engagements
        .iter()
        .map(|(_, s)| s.total_ms)
        .max()
        .filter(|&v| v > 0)
        .unwrap_or(1);
    let max_artist_affinity = artist_affinity
        .values()
        .copied()
        .fold(f64::NEG_INFINITY, f64::max);
    let max_artist_affinity = if max_artist_affinity > 0.0 {
        max_artist_affinity
    } else {
        1.0
    };
    let max_genre_affinity = genre_affinity
        .values()
        .copied()
        .fold(f64::NEG_INFINITY, f64::max);
    let max_genre_affinity = if max_genre_affinity > 0.0 {
        max_genre_affinity
    } else {
        1.0
    };
    let max_favorite_artist = favorite_artist_weights
        .values()
        .copied()
        .max()
        .filter(|&v| v > 0)
        .unwrap_or(1);
    let favorite_set: HashSet<&str> = favorite_ids.iter().map(|s| s.as_str()).collect();

    let mut ranked: Vec<DailyRanked> = songs
        .iter()
        .enumerate()
        .map(|(idx, song)| {
            let stats = engagement_map.get(song.id.as_str()).copied();
            let play_count_score =
                stats.map(|s| s.play_count as f64).unwrap_or(0.0) / max_play_count as f64;
            let duration_score =
                stats.map(|s| s.total_ms as f64).unwrap_or(0.0) / max_duration as f64;
            let affinity_score = (play_count_score * 0.7 + duration_score * 0.3).clamp(0.0, 1.0);
            let genre_key = normalize_genre_key(song.genre.as_deref());
            let artist_preference = artist_affinity
                .get(&song.artist_id)
                .map(|v| v / max_artist_affinity)
                .unwrap_or(0.0);
            let genre_preference = genre_key
                .as_ref()
                .map(|key| genre_affinity.get(key).copied().unwrap_or(0.0) / max_genre_affinity)
                .unwrap_or(0.0);
            let favorite_artist_preference = favorite_artist_weights
                .get(&song.artist_id)
                .map(|v| *v as f64 / max_favorite_artist as f64)
                .unwrap_or(0.0);
            let preference_score = if genre_key.is_none() {
                artist_preference * 0.6 + favorite_artist_preference * 0.4
            } else {
                artist_preference * 0.45
                    + genre_preference * 0.35
                    + favorite_artist_preference * 0.20
            };
            let recency_score = daily_recency_score(stats.map(|s| s.last_played), now);
            let novelty_score = daily_novelty_score(song.date_added, now);
            let favorite_score = if favorite_set.contains(song.id.as_str()) {
                1.0
            } else {
                0.0
            };
            let baseline_score = if stats.is_none() { 0.1 } else { 0.0 };
            let noise = rng.next_double() * 0.25;
            let final_score = preference_score * 0.45
                + affinity_score * 0.25
                + recency_score * 0.15
                + favorite_score * 0.1
                + novelty_score * 0.05
                + baseline_score
                + noise;
            let discovery_score = (1.0 - affinity_score).clamp(0.0, 1.0) * 0.6
                + novelty_score * 0.25
                + preference_score * 0.15;
            DailyRanked {
                idx,
                final_score: if final_score.is_finite() {
                    final_score
                } else {
                    0.0
                },
                discovery_score: if discovery_score.is_finite() {
                    discovery_score
                } else {
                    0.0
                },
            }
        })
        .collect();
    ranked.sort_by(|a, b| {
        b.final_score
            .partial_cmp(&a.final_score)
            .unwrap_or(Ordering::Equal)
            .then_with(|| cmp_utf16(&songs[a.idx].id, &songs[b.idx].id))
    });
    ranked
}

#[derive(Default)]
struct DiversityState {
    artist_counts: HashMap<i64, i32>,
    genre_counts: HashMap<String, i32>,
    unknown_genre_count: i32,
}

fn max_known_genre_count(limit: i32, is_favorite: bool) -> i32 {
    let base = if limit <= 12 {
        2
    } else if limit <= 30 {
        3
    } else {
        4
    };
    base + if is_favorite { 1 } else { 0 }
}

fn max_unknown_genre_count(limit: i32, is_favorite: bool) -> i32 {
    let base = if limit <= 12 {
        1
    } else if limit <= 30 {
        2
    } else {
        3
    };
    base + if is_favorite { 1 } else { 0 }
}

fn pick_with_diversity(
    songs: &[SongIn],
    ranked: &[&DailyRanked],
    favorite_ids: &HashSet<&str>,
    limit: i32,
    state: &mut DiversityState,
) -> Vec<usize> {
    if limit <= 0 || ranked.is_empty() {
        return Vec::new();
    }
    let limit = limit as usize;
    let mut selected: Vec<usize> = Vec::new();
    for candidate in ranked {
        if selected.len() >= limit {
            break;
        }
        let song = &songs[candidate.idx];
        let is_favorite = favorite_ids.contains(song.id.as_str());
        let max_per_artist = if is_favorite { 3 } else { 2 };
        let current_count = state
            .artist_counts
            .get(&song.artist_id)
            .copied()
            .unwrap_or(0);
        if current_count >= max_per_artist {
            continue;
        }
        let genre_key = normalize_genre_key(song.genre.as_deref());
        let max_per_genre = match &genre_key {
            None => max_unknown_genre_count(limit as i32, is_favorite),
            Some(_) => max_known_genre_count(limit as i32, is_favorite),
        };
        match &genre_key {
            None => {
                if state.unknown_genre_count >= max_per_genre {
                    continue;
                }
            }
            Some(key) => {
                if state.genre_counts.get(key).copied().unwrap_or(0) >= max_per_genre {
                    continue;
                }
            }
        }
        selected.push(candidate.idx);
        state
            .artist_counts
            .insert(song.artist_id, current_count + 1);
        match genre_key {
            None => state.unknown_genre_count += 1,
            Some(key) => {
                *state.genre_counts.entry(key).or_insert(0) += 1;
            }
        }
    }
    if selected.len() < limit {
        let mut selected_ids: HashSet<String> =
            selected.iter().map(|&i| songs[i].id.clone()).collect();
        for candidate in ranked {
            if selected.len() >= limit {
                break;
            }
            if selected_ids.contains(&songs[candidate.idx].id) {
                continue;
            }
            selected.push(candidate.idx);
            selected_ids.insert(songs[candidate.idx].id.clone());
        }
    }
    selected.truncate(limit);
    selected
}

/// Kotlin `DailyMixManager.generateDailyMix` selection. Returns indices
/// into `songs`. `seed` is the per-day java.util.Random seed.
pub fn daily_mix(
    songs: &[SongIn],
    engagements: &[(String, Engagement)],
    favorite_ids: &[String],
    limit: i32,
    seed: i64,
    now: i64,
) -> Vec<usize> {
    if songs.is_empty() || limit <= 0 {
        return Vec::new();
    }
    let mut rng = JavaRandom::new(seed);
    let ranked = compute_daily_ranked(songs, engagements, favorite_ids, &mut rng, now);
    let favorite_set: HashSet<&str> = favorite_ids.iter().map(|s| s.as_str()).collect();
    let ranked_refs: Vec<&DailyRanked> = ranked.iter().collect();
    let mut state = DiversityState::default();
    let selected = pick_with_diversity(songs, &ranked_refs, &favorite_set, limit, &mut state);
    if selected.len() >= limit as usize || selected.len() == ranked.len() {
        return selected;
    }
    let remaining_ranked: Vec<&DailyRanked> = ranked
        .iter()
        .filter(|candidate| {
            !selected
                .iter()
                .any(|&i| songs[i].id == songs[candidate.idx].id)
        })
        .collect();
    let quota_fill = pick_with_diversity(
        songs,
        &remaining_ranked,
        &favorite_set,
        limit - selected.len() as i32,
        &mut state,
    );
    let mut combined: Vec<usize> = Vec::new();
    let mut combined_ids: HashSet<String> = HashSet::new();
    for idx in selected.into_iter().chain(quota_fill) {
        if combined_ids.insert(songs[idx].id.clone()) {
            combined.push(idx);
        }
    }
    if combined.len() < limit as usize {
        let mut remaining: Vec<usize> = (0..songs.len())
            .filter(|&i| !combined.iter().any(|&c| songs[c].id == songs[i].id))
            .collect();
        rng.shuffle(&mut remaining);
        for idx in remaining {
            combined.push(idx);
            if combined.len() >= limit as usize {
                break;
            }
        }
    }
    combined.truncate(limit as usize);
    combined
}

/// Kotlin `DailyMixManager.generateYourMix` selection.
pub fn your_mix(
    songs: &[SongIn],
    engagements: &[(String, Engagement)],
    favorite_ids: &[String],
    limit: i32,
    seed: i64,
    now: i64,
) -> Vec<usize> {
    if songs.is_empty() || limit <= 0 {
        return Vec::new();
    }
    let mut rng = JavaRandom::new(seed);
    let ranked = compute_daily_ranked(songs, engagements, favorite_ids, &mut rng, now);
    let favorite_set: HashSet<&str> = favorite_ids.iter().map(|s| s.as_str()).collect();
    let favorite_section_size = ((limit as f64 * 0.3) as i32).max(5).min(limit);
    let core_section_size = ((limit as f64 * 0.45) as i32).max(10).min(limit);
    let discovery_section_size = (limit - favorite_section_size - core_section_size).max(0);
    let mut state = DiversityState::default();

    let favorite_candidates: Vec<&DailyRanked> = ranked
        .iter()
        .filter(|c| favorite_set.contains(songs[c.idx].id.as_str()))
        .collect();
    let favorite_section = pick_with_diversity(
        songs,
        &favorite_candidates,
        &favorite_set,
        favorite_section_size,
        &mut state,
    );
    let mut already_selected: HashSet<String> = favorite_section
        .iter()
        .map(|&i| songs[i].id.clone())
        .collect();
    let core_candidates: Vec<&DailyRanked> = ranked
        .iter()
        .filter(|c| !already_selected.contains(&songs[c.idx].id))
        .collect();
    let core_section = pick_with_diversity(
        songs,
        &core_candidates,
        &favorite_set,
        core_section_size,
        &mut state,
    );
    already_selected.extend(core_section.iter().map(|&i| songs[i].id.clone()));
    let mut discovery_candidates: Vec<&DailyRanked> = ranked
        .iter()
        .filter(|c| !already_selected.contains(&songs[c.idx].id))
        .collect();
    discovery_candidates.sort_by(|a, b| {
        b.discovery_score
            .partial_cmp(&a.discovery_score)
            .unwrap_or(Ordering::Equal)
            .then_with(|| cmp_utf16(&songs[a.idx].id, &songs[b.idx].id))
    });
    let discovery_section = pick_with_diversity(
        songs,
        &discovery_candidates,
        &favorite_set,
        discovery_section_size,
        &mut state,
    );

    let mut ordered: Vec<usize> = Vec::new();
    for idx in favorite_section
        .into_iter()
        .chain(core_section)
        .chain(discovery_section)
    {
        if !ordered.contains(&idx) {
            ordered.push(idx);
        }
    }
    if ordered.len() < limit as usize {
        let remaining: Vec<&DailyRanked> = ranked
            .iter()
            .filter(|c| !ordered.iter().any(|&i| songs[i].id == songs[c.idx].id))
            .collect();
        let quota_fill = pick_with_diversity(
            songs,
            &remaining,
            &favorite_set,
            limit - ordered.len() as i32,
            &mut state,
        );
        for idx in quota_fill {
            if !ordered.contains(&idx) {
                ordered.push(idx);
            }
        }
    }
    if ordered.len() < limit as usize {
        let result_ids: HashSet<String> = ordered.iter().map(|&i| songs[i].id.clone()).collect();
        let mut filler: Vec<usize> = (0..songs.len())
            .filter(|&i| !result_ids.contains(&songs[i].id))
            .collect();
        rng.shuffle(&mut filler);
        for idx in filler {
            if !ordered.contains(&idx) {
                ordered.push(idx);
            }
            if ordered.len() >= limit as usize {
                break;
            }
        }
    }
    ordered.truncate(limit as usize);
    ordered
}

/// Kotlin `SmartPlaylistBuilder.buildSongIds`. Rule ordinals follow
/// SmartPlaylistRule: 0 top played, 1 recently played, 2 forgotten
/// favorites, 3 new gems.
pub fn smart_playlist(
    rule: u8,
    songs: &[SongIn],
    engagements: &[(String, Engagement)],
    favorite_ids: &[String],
    now: i64,
    limit: i32,
) -> Vec<String> {
    if songs.is_empty() {
        return Vec::new();
    }
    let mut song_by_id: HashMap<&str, usize> = HashMap::new();
    for (idx, song) in songs.iter().enumerate() {
        song_by_id.insert(song.id.as_str(), idx);
    }
    let engagement_map: HashMap<&str, &Engagement> = engagements
        .iter()
        .map(|(id, stats)| (id.as_str(), stats))
        .collect();
    let safe_limit = limit.max(1).min(songs.len() as i32) as usize;
    let picked: Vec<usize> = match rule {
        0 => {
            let mut entries: Vec<&(String, Engagement)> = engagements
                .iter()
                .filter(|(_, s)| s.play_count > 0 || s.total_ms > 0)
                .collect();
            entries.sort_by(|a, b| {
                b.1.play_count
                    .cmp(&a.1.play_count)
                    .then_with(|| b.1.total_ms.cmp(&a.1.total_ms))
                    .then_with(|| b.1.last_played.cmp(&a.1.last_played))
            });
            entries
                .into_iter()
                .filter_map(|(id, _)| song_by_id.get(id.as_str()).copied())
                .take(safe_limit)
                .collect()
        }
        1 => {
            let mut entries: Vec<&(String, Engagement)> = engagements
                .iter()
                .filter(|(_, s)| s.last_played > 0)
                .collect();
            entries.sort_by(|a, b| b.1.last_played.cmp(&a.1.last_played));
            entries
                .into_iter()
                .filter_map(|(id, _)| song_by_id.get(id.as_str()).copied())
                .take(safe_limit)
                .collect()
        }
        2 => {
            let stale_threshold = now - 30 * 86_400_000;
            let favorite_set: HashSet<&str> = favorite_ids.iter().map(|s| s.as_str()).collect();
            let mut candidates: Vec<usize> = (0..songs.len())
                .filter(|&i| favorite_set.contains(songs[i].id.as_str()))
                .collect();
            candidates.sort_by(|&a, &b| {
                let last_a = engagement_map
                    .get(songs[a].id.as_str())
                    .map(|s| s.last_played)
                    .unwrap_or(0);
                let last_b = engagement_map
                    .get(songs[b].id.as_str())
                    .map(|s| s.last_played)
                    .unwrap_or(0);
                last_a.cmp(&last_b).then_with(|| {
                    cmp_utf16(
                        &songs[a].title.to_lowercase(),
                        &songs[b].title.to_lowercase(),
                    )
                })
            });
            candidates
                .into_iter()
                .filter(|&i| {
                    engagement_map
                        .get(songs[i].id.as_str())
                        .map(|s| s.last_played)
                        .unwrap_or(0)
                        < stale_threshold
                })
                .take(safe_limit)
                .collect()
        }
        _ => {
            let mut candidates: Vec<usize> = (0..songs.len()).collect();
            candidates.sort_by(|&a, &b| {
                songs[b].date_added.cmp(&songs[a].date_added).then_with(|| {
                    let plays_a = engagement_map
                        .get(songs[a].id.as_str())
                        .map(|s| s.play_count)
                        .unwrap_or(0);
                    let plays_b = engagement_map
                        .get(songs[b].id.as_str())
                        .map(|s| s.play_count)
                        .unwrap_or(0);
                    plays_a.cmp(&plays_b)
                })
            });
            candidates
                .into_iter()
                .filter(|&i| {
                    engagement_map
                        .get(songs[i].id.as_str())
                        .map(|s| s.play_count)
                        .unwrap_or(0)
                        <= 2
                })
                .take(safe_limit)
                .collect()
        }
    };
    let mut result: Vec<String> = Vec::new();
    for idx in picked {
        if !result.contains(&songs[idx].id) {
            result.push(songs[idx].id.clone());
        }
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    fn song(id: &str, title: &str, artist: &str, genre: Option<&str>) -> SongIn {
        SongIn {
            id: id.to_string(),
            title: title.to_string(),
            artist: artist.to_string(),
            display_artist: artist.to_string(),
            primary_artist: artist.to_string(),
            first_primary_name: Some(artist.to_string()),
            artist_names: vec![artist.to_string()],
            album: "Album".to_string(),
            genre: genre.map(|g| g.to_string()),
            year: 1995,
            duration: 200_000,
            date_added: 1_700_000_000,
            is_favorite: false,
            artist_id: 1,
        }
    }

    fn library() -> Vec<SongIn> {
        let mut songs = Vec::new();
        for i in 0..40 {
            let mut s = song(
                &format!("metal{i}"),
                &format!("Heavy Song {i}"),
                &format!("Metal Band {}", i % 8),
                Some("Metal"),
            );
            s.artist_id = (i % 8) as i64;
            s.year = 1990 + (i % 10);
            songs.push(s);
        }
        for i in 0..40 {
            let mut s = song(
                &format!("jazz{i}"),
                &format!("Calm Song {i}"),
                &format!("Jazz Band {}", i % 8),
                Some("Jazz"),
            );
            s.artist_id = 100 + (i % 8) as i64;
            s.year = 1960 + (i % 10);
            songs.push(s);
        }
        songs
    }

    fn generate_ids(query: &str, songs: &[SongIn], seed: i64) -> Vec<String> {
        let index = LibraryIndex::build(songs, &HashMap::new());
        let mut rng = XorWow::new(seed);
        generate(
            query,
            10,
            20,
            &index,
            &HashMap::new(),
            &mut rng,
            &HashMap::new(),
            &HashMap::new(),
            &MixContext::default(),
            &MixWeights::default(),
            &ConceptTable::default(),
        )
    }

    #[test]
    fn xorwow_matches_kotlin_documented_sequence() {
        // kotlin.random.Random(42).nextInt(0, 100), documented golden values.
        let mut rng = XorWow::new(42);
        let values: Vec<i32> = (0..10).map(|_| rng.next_int_until(100)).collect();
        assert_eq!(values, vec![33, 40, 41, 2, 41, 32, 21, 40, 69, 87]);
        let mut rng = XorWow::new(0);
        let values: Vec<i32> = (0..10).map(|_| rng.next_int_until(100)).collect();
        assert_eq!(values, vec![14, 48, 57, 67, 82, 7, 61, 27, 14, 59]);
    }

    #[test]
    fn xorwow_state_round_trips() {
        let mut rng = XorWow::new(7);
        for _ in 0..5 {
            rng.next_int_until(1000);
        }
        let mut resumed = XorWow::from_state(rng.state());
        for _ in 0..10 {
            assert_eq!(rng.next_int_until(1000), resumed.next_int_until(1000));
        }
    }

    #[test]
    fn java_random_matches_jdk_sequence() {
        let mut rng = JavaRandom::new(42);
        assert_eq!(rng.next(32), -1170105035);
        assert_eq!(rng.next(32), 234785527);
    }

    #[test]
    fn normalize_folds_accents_and_broader_unicode() {
        assert_eq!(normalize("Melancólico Ñandú"), "melancolico nandu");
        assert_eq!(normalize("Beyoncé"), "beyonce");
        // Hangul syllables decompose algorithmically, then marks drop.
        assert_eq!(normalize("한"), "\u{1112}\u{1161}\u{11ab}");
        assert_eq!(tokenize("lo-fi hip hop!"), vec!["lo", "fi", "hip", "hop"]);
        assert_eq!(stem("relajantes"), stem("relajante"));
    }

    #[test]
    fn genre_resolve_query_and_matches() {
        assert_eq!(
            genre_resolve("alternative rock").map(|e| e.family),
            Some(0) // GUITAR
        );
        assert!(genre_resolve("not a genre at all xyz").is_none());
        let stems: HashSet<String> = stem_tokens("heavy metal").into_iter().collect();
        let entries = query_genres(&stems, "heavy metal");
        assert!(!entries.is_empty());
        let metal = entries
            .iter()
            .find(|e| e.song_aliases == vec!["metal".to_string()])
            .expect("metal entry");
        assert!(matches_genre("death metal", metal));
        assert!(!matches_genre("jazz", metal));
        assert!(contains_phrase("lo-fi hip hop", "hip hop"));
        assert!(!contains_phrase("trap", "rap"));
    }

    #[test]
    fn concept_and_artist_tables_parse() {
        let table = parse_concepts(
            [
                "# comment",
                "heavy|GUITAR:95|WORKOUT:60",
                "dreamy|CHILL_AMBIENT:70,GUITAR:25|CHILL:80",
                "broken line",
                "unknown|NOPE:50|NOPE:50",
            ]
            .into_iter(),
        );
        let heavy = table.by_stem.get("heavy").expect("heavy concept");
        assert_eq!(heavy.families, vec![(0, 0.95)]);
        assert_eq!(heavy.moods, vec![(1, 0.60)]);

        let pairs = parse_artist_genres(
            ["metallica|heavy metal;thrash metal", "nobody|notagenre"].into_iter(),
            None,
        );
        assert_eq!(pairs.len(), 1);
        assert_eq!(pairs[0].0, "metallica");
        assert_eq!(
            artist_genre_representative(&[
                "ambient".into(),
                "art rock".into(),
                "electronic".into()
            ]),
            None
        );
    }

    #[test]
    fn parse_slots_negation_decade_similarity() {
        let songs = library();
        let index = LibraryIndex::build(&songs, &HashMap::new());
        let parsed = parse_query("90s metal but no jazz", &index, &ConceptTable::default());
        assert_eq!(parsed.year_range, Some((1990, 1999)));
        assert!(!parsed.required_genres.is_empty());
        assert!(!parsed.excluded_genres.is_empty());

        let parsed = parse_query("like Metal Band 1", &index, &ConceptTable::default());
        assert_eq!(parsed.similar_to_artist.as_deref(), Some("metal band 1"));

        let parsed = parse_query("heavy", &index, &ConceptTable::default());
        assert!(parsed.query_genre_families.contains(&0)); // GUITAR
    }

    #[test]
    fn generate_is_deterministic_eligible_and_bounded() {
        let songs = library();
        let first = generate_ids("metal", &songs, 42);
        let second = generate_ids("metal", &songs, 42);
        assert_eq!(first, second);
        assert!((10..=20).contains(&first.len()));
        let unique: HashSet<&String> = first.iter().collect();
        assert_eq!(unique.len(), first.len(), "no duplicate ids");
        assert!(
            first.iter().all(|id| id.starts_with("metal")),
            "eligibility: only metal songs, got {first:?}"
        );

        let jazz = generate_ids("chill jazz", &songs, 42);
        assert!(jazz.iter().all(|id| id.starts_with("jazz")));
        assert!(generate_ids("metal", &[], 42).is_empty());
    }

    #[test]
    fn shortlist_plus_rank_equals_generate() {
        let songs = library();
        let index = LibraryIndex::build(&songs, &HashMap::new());
        let mut rng = XorWow::new(9);
        let shortlist = shortlist(
            "metal",
            10,
            20,
            &index,
            &HashMap::new(),
            &mut rng,
            &HashMap::new(),
            &HashMap::new(),
            &MixContext::default(),
            &MixWeights::default(),
            &ConceptTable::default(),
        )
        .expect("shortlist");
        let mut resumed = XorWow::from_state(rng.state());
        let ranked = rank(
            &shortlist.candidates,
            &index,
            &HashMap::new(),
            shortlist.target_size,
            &mut resumed,
            &HashMap::new(),
            &HashMap::new(),
            &shortlist.context,
            &MixWeights::default(),
            None,
        );
        assert_eq!(ranked, generate_ids("metal", &songs, 9));
    }

    #[test]
    fn rank_explain_reports_factors() {
        let songs = library();
        let index = LibraryIndex::build(&songs, &HashMap::new());
        let candidates: Vec<(usize, f64)> = (0..20).map(|i| (i, 50.0)).collect();
        let mut rng = XorWow::new(1);
        let mut factors = Vec::new();
        let ids = rank(
            &candidates,
            &index,
            &HashMap::new(),
            10,
            &mut rng,
            &HashMap::new(),
            &HashMap::new(),
            &MixContext::default(),
            &MixWeights::default(),
            Some(&mut factors),
        );
        assert_eq!(ids.len(), 10);
        assert_eq!(factors.len(), 20);
        assert!(factors.iter().all(|(_, f)| f.relevance == 50.0));
    }

    #[test]
    fn suggest_candidates_and_probes() {
        let songs = library();
        let (primary, _spare) = suggest_candidates(
            &songs,
            &HashMap::new(),
            &["metal".to_string()],
            1_700_000_000_000,
            2026,
            100,
            9,
            3,
        );
        assert!(!primary.is_empty());
        assert!(matches!(&primary[0], Suggestion::Recent(text) if text == "metal"));

        let moment_texts: Vec<String> = [
            "morning chill",
            "study chill",
            "workout metal",
            "happy pop",
            "chill evening jazz",
            "late night jazz",
            "party metal",
        ]
        .iter()
        .map(|s| s.to_string())
        .collect();
        let rows = suggest_with_probes(
            songs.clone(),
            &HashMap::new(),
            &[],
            1_700_000_000_000,
            2026,
            100,
            9,
            3,
            &HashMap::new(),
            &HashMap::new(),
            &ConceptTable::default(),
            &moment_texts,
            &["90s".to_string()],
            "%1$s %2$s",
        );
        assert!(!rows.is_empty());
        let sizes: Vec<usize> = rows.iter().map(|row| row.len()).collect();
        assert!(sizes.iter().max().unwrap() - sizes.iter().min().unwrap() <= 1);
        // Empty library: production probes can never mix, so no rows.
        assert!(suggest_with_probes(
            Vec::new(),
            &HashMap::new(),
            &[],
            0,
            2026,
            1,
            9,
            3,
            &HashMap::new(),
            &HashMap::new(),
            &ConceptTable::default(),
            &moment_texts,
            &[],
            "%1$s %2$s",
        )
        .is_empty());
        // Candidate mode with an empty library still offers moments (the
        // canMix={true} default path); only probe mode returns nothing.
        let (primary, _spare) =
            suggest_candidates(&[], &HashMap::new(), &[], 0, 2026, 1, 9, 3);
        assert_eq!(primary.len(), 3);
        assert!(primary.iter().all(|s| matches!(s, Suggestion::Moment(_))));
        assert_eq!(distribute_sizes(10), vec![4, 3, 3]);
        assert_eq!(moments_for(9, 3), vec![0, 2, 1]);
    }

    #[test]
    fn daily_and_your_mix_deterministic_with_caps() {
        let songs = library();
        let engagements: Vec<(String, Engagement)> = songs
            .iter()
            .take(20)
            .map(|s| {
                (
                    s.id.clone(),
                    Engagement {
                        play_count: 5,
                        total_ms: 600_000,
                        last_played: 1_699_000_000_000,
                    },
                )
            })
            .collect();
        let favorites: Vec<String> = songs.iter().take(5).map(|s| s.id.clone()).collect();
        let first = daily_mix(
            &songs,
            &engagements,
            &favorites,
            30,
            2026100,
            1_700_000_000_000,
        );
        let again = daily_mix(
            &songs,
            &engagements,
            &favorites,
            30,
            2026100,
            1_700_000_000_000,
        );
        assert_eq!(first, again);
        assert_eq!(first.len(), 30);
        let unique: HashSet<usize> = first.iter().copied().collect();
        assert_eq!(unique.len(), first.len());
        let other_day = daily_mix(
            &songs,
            &engagements,
            &favorites,
            30,
            2026101,
            1_700_000_000_000,
        );
        assert_ne!(first, other_day);

        let yours = your_mix(
            &songs,
            &engagements,
            &favorites,
            60,
            2026117,
            1_700_000_000_000,
        );
        assert_eq!(yours.len(), 60);
        let unique: HashSet<usize> = yours.iter().copied().collect();
        assert_eq!(unique.len(), yours.len());
        assert!(daily_mix(&songs, &engagements, &favorites, 0, 1, 0).is_empty());
    }

    #[test]
    fn smart_playlist_rules_and_boundaries() {
        let songs = library();
        let now = 1_700_000_000_000i64;
        let engagements: Vec<(String, Engagement)> = vec![
            (
                "metal0".into(),
                Engagement {
                    play_count: 10,
                    total_ms: 100,
                    last_played: now - 1000,
                },
            ),
            (
                "metal1".into(),
                Engagement {
                    play_count: 3,
                    total_ms: 999_999,
                    last_played: now - 500,
                },
            ),
            (
                "jazz0".into(),
                Engagement {
                    play_count: 0,
                    total_ms: 0,
                    last_played: 0,
                },
            ),
        ];
        assert_eq!(
            smart_playlist(0, &songs, &engagements, &[], now, 10),
            vec!["metal0", "metal1"]
        );
        assert_eq!(
            smart_playlist(1, &songs, &engagements, &[], now, 10),
            vec!["metal1", "metal0"]
        );
        // Forgotten favorites: strict < now - 30 days.
        let favorites = vec!["metal0".to_string(), "jazz0".to_string()];
        assert_eq!(
            smart_playlist(2, &songs, &engagements, &favorites, now, 10),
            vec!["jazz0"]
        );
        // New gems: play count <= 2, most recently added first.
        let gems = smart_playlist(3, &songs, &engagements, &[], now, 5);
        assert_eq!(gems.len(), 5);
        assert!(!gems.contains(&"metal0".to_string()));
        assert!(smart_playlist(0, &[], &engagements, &[], now, 10).is_empty());
    }

    /// Large-library smoke/perf check; run explicitly in release:
    /// `cargo test --release large_library -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn large_library_perf() {
        let genres = ["Metal", "Jazz", "Pop", "Hip Hop", "Classical", "Rock"];
        let mut songs = Vec::new();
        for i in 0..60_000 {
            let mut s = song(
                &format!("id{i}"),
                &format!("Song Number {i} Love"),
                &format!("Artist {}", i % 5_000),
                Some(genres[i % genres.len()]),
            );
            s.artist_id = (i % 5_000) as i64;
            s.year = 1950 + (i % 75) as i32;
            songs.push(s);
        }
        for n in [7_500usize, 15_000, 30_000, 60_000] {
            let slice = &songs[..n];
            let start = std::time::Instant::now();
            let index = LibraryIndex::build(slice, &HashMap::new());
            eprintln!("build {n}: {:?}", start.elapsed());
            let start = std::time::Instant::now();
            let parsed = parse_query("90s metal workout", &index, &ConceptTable::default());
            eprintln!(
                "parse {n}: {:?} stems={}",
                start.elapsed(),
                parsed.content_stems.len()
            );
            let start = std::time::Instant::now();
            let mut rng = XorWow::new(42);
            let shortlist = shortlist(
                "90s metal workout",
                10,
                20,
                &index,
                &HashMap::new(),
                &mut rng,
                &HashMap::new(),
                &HashMap::new(),
                &MixContext::default(),
                &MixWeights::default(),
                &ConceptTable::default(),
            );
            eprintln!(
                "shortlist {n}: {:?} candidates={}",
                start.elapsed(),
                shortlist.as_ref().map(|s| s.candidates.len()).unwrap_or(0)
            );
            if let Some(shortlist) = shortlist {
                let start = std::time::Instant::now();
                let ranked = rank(
                    &shortlist.candidates,
                    &index,
                    &HashMap::new(),
                    shortlist.target_size,
                    &mut rng,
                    &HashMap::new(),
                    &HashMap::new(),
                    &shortlist.context,
                    &MixWeights::default(),
                    None,
                );
                eprintln!("rank {n}: {:?} -> {}", start.elapsed(), ranked.len());
            }
        }
        let start = std::time::Instant::now();
        let ids = generate_ids("90s metal workout", &songs, 42);
        eprintln!("generate 60k: {:?} -> {} ids", start.elapsed(), ids.len());
        assert!(!ids.is_empty());

        let start = std::time::Instant::now();
        let rows = suggest_with_probes(
            songs.clone(),
            &HashMap::new(),
            &[],
            1_700_000_000_000,
            2026,
            100,
            9,
            3,
            &HashMap::new(),
            &HashMap::new(),
            &ConceptTable::default(),
            &std::array::from_fn::<String, 7, _>(|_| "chill".to_string()),
            &["90s".to_string()],
            "%1$s %2$s",
        );
        eprintln!(
            "suggest probes 60k: {:?} -> {} rows",
            start.elapsed(),
            rows.len()
        );

        let start = std::time::Instant::now();
        let daily = daily_mix(&songs, &[], &[], 30, 2026100, 1_700_000_000_000);
        eprintln!("daily 60k: {:?} -> {}", start.elapsed(), daily.len());
        assert_eq!(daily.len(), 30);
    }
}
