//! Natural sort keys and search normalization, ported from
//! `app/src/main/java/app/solina/player/utils/NaturalSort.kt`.
//!
//! The encoded key is deliberately plain ASCII so SQLite and Rust compare it
//! in exactly the same way. Digit runs sort by numeric value, Latin letters
//! sort A-Z, and Persian/Arabic letters sort by the Persian alphabet rather
//! than by Unicode code point. Leading brackets, quotes, and other symbols
//! are ignored, so "[Intro]" belongs with the I titles instead of in a
//! punctuation block at the top of the library.
//!
//! Stored database keys must stay identical to the Kotlin output, so the
//! encoding, the folded-char map, the Persian alphabet rank, the unknown
//! placeholder set, and the normalize pipeline (NFD decomposition ->
//! non-spacing-mark strip -> digit folding -> char folding -> lowercaseChar
//! -> trim non-letter/digit -> collapse ASCII whitespace) are reproduced
//! exactly, including quirks:
//! - Decomposition happens *before* folding, so e.g. U+06C0 (ۀ) decomposes to
//!   U+06D5 + hamza and never reaches the folded-char map entry for ۀ.
//! - Java regex `\s` is ASCII-only, so only ASCII whitespace collapses;
//!   a non-breaking space inside a title survives normalization (and then
//!   acts as a separator in `sort_key` / `search_text`).
//! - Kotlin iterates UTF-16 code units: astral-plane letters are surrogate
//!   pairs there, `isLetter` is false for them, and they act as word
//!   separators in `sort_key`. That is reproduced here.
//! - `lowercaseChar` is a single-char mapping (U+0130 İ stays İ); full
//!   string lowercase is only used in `is_unknown`, as in Kotlin.
//!
//! Limits (no external crates, so no full Unicode tables):
//! - Canonical (NFD) decomposition is table-driven for Latin (incl. Latin
//!   Extended Additional), Greek, Cyrillic, Hebrew, Arabic, letterlike
//!   symbols (Å/K/Ω signs) and Hebrew/Arabic presentation forms, plus
//!   algorithmic Hangul syllable decomposition. Precomposed characters in
//!   other scripts (e.g. Indic nukta forms) are not decomposed and sort as
//!   "other script" letters by code point; the same text written in
//!   decomposed form still normalizes identically, because the
//!   non-spacing-mark strip table covers the whole BMP.
//! - Character classes (`isLetter`, `isLetterOrDigit`, `\p{L}`, `\p{N}`) are
//!   approximated with Rust's `char::is_alphabetic` / `is_alphanumeric` /
//!   `is_numeric`. Java whitespace is reproduced exactly.
//! - Tables were generated from Unicode 15.0 NFD data; the folded-char map,
//!   Persian alphabet, and unknown set were extracted from the Kotlin source.

/// Returned for blank and placeholder values; callers also bucket these
/// values last.
pub const UNKNOWN_KEY: &str = "\u{ffff}";

const PERSIAN_ALPHABET: &str = "ابپتثجچحخدذرزژسشصضطظعغفقکگلمنوهی";

fn persian_rank(c: char) -> Option<usize> {
    PERSIAN_ALPHABET.chars().position(|p| p == c)
}

/// Arabic/Persian variant folding, exactly the Kotlin `foldedChars` map.
/// Applied after decomposition, so entries whose key decomposes canonically
/// (آ أ إ ؤ ئ ۀ ۂ ۓ) are unreachable, exactly as in Kotlin; they are kept
/// for parity with the source.
fn folded_char(c: char) -> char {
    match c {
        '\u{622}' => '\u{627}', // آ -> ا
        '\u{623}' => '\u{627}', // أ -> ا
        '\u{625}' => '\u{627}', // إ -> ا
        '\u{671}' => '\u{627}', // ٱ -> ا
        '\u{624}' => '\u{648}', // ؤ -> و
        '\u{626}' => '\u{6cc}', // ئ -> ی
        '\u{629}' => '\u{647}', // ة -> ه
        '\u{6c0}' => '\u{647}', // ۀ -> ه
        '\u{6be}' => '\u{647}', // ھ -> ه
        '\u{64a}' => '\u{6cc}', // ي -> ی
        '\u{649}' => '\u{6cc}', // ى -> ی
        '\u{6d2}' => '\u{6cc}', // ے -> ی
        '\u{643}' => '\u{6a9}', // ك -> ک
        '\u{6aa}' => '\u{6a9}', // ڪ -> ک
        '\u{6ab}' => '\u{6af}', // ګ -> گ
        '\u{6ac}' => '\u{6af}', // ڬ -> گ
        '\u{6ae}' => '\u{6af}', // ڮ -> گ
        '\u{6b3}' => '\u{6af}', // ڳ -> گ
        '\u{6b1}' => '\u{6af}', // ڱ -> گ
        '\u{6b2}' => '\u{6af}', // ڲ -> گ
        '\u{6ba}' => '\u{646}', // ں -> ن
        '\u{6bb}' => '\u{646}', // ڻ -> ن
        '\u{6c2}' => '\u{647}', // ۂ -> ه
        '\u{6c3}' => '\u{647}', // ۃ -> ه
        '\u{6c4}' => '\u{648}', // ۄ -> و
        '\u{6c5}' => '\u{648}', // ۅ -> و
        '\u{6c6}' => '\u{648}', // ۆ -> و
        '\u{6c7}' => '\u{648}', // ۇ -> و
        '\u{6c8}' => '\u{648}', // ۈ -> و
        '\u{6c9}' => '\u{648}', // ۉ -> و
        '\u{6ca}' => '\u{648}', // ۊ -> و
        '\u{6cb}' => '\u{648}', // ۋ -> و
        '\u{6cd}' => '\u{6cc}', // ۍ -> ی
        '\u{6ce}' => '\u{6cc}', // ێ -> ی
        '\u{6d0}' => '\u{6cc}', // ې -> ی
        '\u{6d1}' => '\u{6cc}', // ۑ -> ی
        '\u{6d3}' => '\u{6cc}', // ۓ -> ی
        '\u{695}' => '\u{631}', // ڕ -> ر
        '\u{691}' => '\u{631}', // ڑ -> ر
        '\u{693}' => '\u{631}', // ړ -> ر
        '\u{696}' => '\u{698}', // ږ -> ژ
        '\u{692}' => '\u{632}', // ڒ -> ز
        '\u{699}' => '\u{632}', // ڙ -> ز
        '\u{697}' => '\u{698}', // ڗ -> ژ
        '\u{69a}' => '\u{634}', // ښ -> ش
        '\u{69c}' => '\u{634}', // ڜ -> ش
        '\u{69d}' => '\u{635}', // ڝ -> ص
        '\u{69e}' => '\u{635}', // ڞ -> ص
        '\u{69f}' => '\u{637}', // ڟ -> ط
        '\u{6a0}' => '\u{639}', // ڠ -> ع
        '\u{6a6}' => '\u{642}', // ڦ -> ق
        '\u{6a7}' => '\u{642}', // ڧ -> ق
        '\u{6a8}' => '\u{642}', // ڨ -> ق
        _ => c,
    }
}

fn is_unknown_normalized(normalized: &str) -> bool {
    matches!(
        normalized,
"" | "<unknown>" | "unknown" | "unknown artist" | "unknown album" | "unknown title" | "\u{646}\u{627}\u{645}\u{634}\u{62e}\u{635}" | "\u{62e}\u{648}\u{627}\u{646}\u{646}\u{62f}\u{647}\u{654} \u{646}\u{627}\u{645}\u{634}\u{62e}\u{635}" | "\u{62e}\u{648}\u{627}\u{646}\u{646}\u{62f}\u{647} \u{646}\u{627}\u{645}\u{634}\u{62e}\u{635}" | "\u{622}\u{644}\u{628}\u{648}\u{645} \u{646}\u{627}\u{645}\u{634}\u{62e}\u{635}"
    )
}

/// True for blank and placeholder values ("<unknown>", "نامشخص", ...).
pub fn is_unknown(value: Option<&str>) -> bool {
    let normalized = match value {
        None => String::new(),
        Some(v) => {
            let trimmed = v.trim_matches(java_is_whitespace);
            // Kotlin: lowercase(Locale.ROOT), ZWNJ -> space, Regex("\\s+") -> " ".
            // No final trim: a leading ZWNJ becomes a leading space and the
            // value is then not a placeholder. Reproduced exactly.
            let lowered: String = trimmed
                .chars()
                .flat_map(|c| c.to_lowercase())
                .map(|c| if c == '\u{200c}' { ' ' } else { c })
                .collect();
            collapse_ascii_whitespace(&lowered)
        }
    };
    is_unknown_normalized(&normalized)
}

/// Encodes `value` for ascending natural order. Unknown placeholders receive
/// [`UNKNOWN_KEY`].
pub fn sort_key(value: Option<&str>) -> String {
    if is_unknown(value) {
        return UNKNOWN_KEY.to_string();
    }
    let normalized = normalize(value.unwrap_or(""));
    if normalized.trim_matches(java_is_whitespace).is_empty() {
        return UNKNOWN_KEY.to_string();
    }

    let chars: Vec<char> = normalized.chars().collect();
    let mut result = String::with_capacity(normalized.len() * 3);
    let mut index = 0usize;
    let mut pending_space = false;
    while index < chars.len() {
        let c = chars[index];
        if java_is_whitespace(c) {
            pending_space = !result.is_empty();
            index += 1;
        } else if c.is_ascii_digit() {
            if pending_space {
                result.push(' ');
            }
            pending_space = false;
            let start = index;
            while index < chars.len() && chars[index].is_ascii_digit() {
                index += 1;
            }
            let run: String = chars[start..index].iter().collect();
            let digits = run.trim_start_matches('0');
            let digits = if digits.is_empty() { "0" } else { digits };
            // Length first makes 2 < 10 < 1001 without a fixed padding width.
            result.push('0');
            result.push_str(&format!("{:02}", digits.len()));
            result.push_str(digits);
        } else if c.is_ascii_lowercase() {
            if pending_space {
                result.push(' ');
            }
            pending_space = false;
            result.push('1');
            result.push(c);
            index += 1;
        } else if let Some(rank) = persian_rank(c) {
            if pending_space {
                result.push(' ');
            }
            pending_space = false;
            result.push('2');
            result.push_str(&format!("{rank:02}"));
            index += 1;
        } else if (c as u32) <= 0xffff && c.is_alphabetic() {
            if pending_space {
                result.push(' ');
            }
            pending_space = false;
            // Other scripts keep a stable code-point order after Latin and
            // Persian. (Astral letters fall through to the separator branch,
            // matching Kotlin's UTF-16 code-unit iteration.)
            result.push('3');
            result.push_str(&format!("{:06x}", c as u32));
            index += 1;
        } else {
            // Internal punctuation behaves like a word separator. Leading
            // punctuation never reaches here because normalize() trims it.
            pending_space = !result.is_empty();
            index += 1;
        }
    }
    if result.trim_matches(java_is_whitespace).is_empty() {
        UNKNOWN_KEY.to_string()
    } else {
        result
    }
}

/// Key for an effective album artist, falling back to the track artist when
/// untagged.
pub fn album_artist_key(album_artist: Option<&str>, artist: Option<&str>) -> String {
    let effective = match album_artist {
        Some(v) => {
            let trimmed = v.trim_matches(java_is_whitespace);
            if !trimmed.is_empty() && !is_unknown(Some(trimmed)) {
                Some(trimmed)
            } else {
                artist
            }
        }
        None => artist,
    };
    sort_key(effective)
}

/// Folder order is by folder name first, then by the full parent path for
/// equal names.
pub fn folder_key(parent_path: Option<&str>) -> String {
    let parent = parent_path
        .map(|p| p.trim_matches(java_is_whitespace))
        .unwrap_or("");
    if parent.is_empty() {
        return UNKNOWN_KEY.to_string();
    }
    let folder_name = last_path_segment(parent);
    let folder_name = if folder_name.is_empty() {
        parent
    } else {
        folder_name
    };
    format!(
        "{}\u{1}{}",
        sort_key(Some(folder_name)),
        sort_key(Some(parent))
    )
}

/// File-name order ignores the directory and compares the final path segment
/// naturally.
pub fn file_name_key(file_path: Option<&str>) -> String {
    let path = file_path
        .map(|p| p.trim_matches(java_is_whitespace))
        .unwrap_or("");
    if path.is_empty() {
        return UNKNOWN_KEY.to_string();
    }
    let file_name = last_path_segment(path);
    let file_name = if file_name.is_empty() {
        path
    } else {
        file_name
    };
    sort_key(Some(file_name))
}

/// Kotlin: `trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')`.
fn last_path_segment(path: &str) -> &str {
    let trimmed = path.trim_end_matches(['/', '\\']);
    let after_slash = match trimmed.rfind('/') {
        Some(i) => &trimmed[i + 1..],
        None => trimmed,
    };
    match after_slash.rfind('\\') {
        Some(i) => &after_slash[i + 1..],
        None => after_slash,
    }
}

/// Human-readable normalized text for search matching. Unlike [`sort_key`],
/// this keeps the actual letters, while folding case, accents,
/// Arabic/Persian variants, digits, and punctuation.
pub fn search_text(value: Option<&str>) -> String {
    match value {
        None => String::new(),
        Some(v) if v.trim_matches(java_is_whitespace).is_empty() => String::new(),
        Some(v) => {
            // Kotlin: normalize(v).replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            //           .trim().replace(Regex("\\s+"), " ")
            let normalized = normalize(v);
            let mut replaced = String::with_capacity(normalized.len());
            let mut in_separator_run = false;
            for c in normalized.chars() {
                if c.is_alphabetic() || c.is_numeric() {
                    replaced.push(c);
                    in_separator_run = false;
                } else if !in_separator_run {
                    replaced.push(' ');
                    in_separator_run = true;
                }
            }
            let trimmed = replaced.trim_matches(java_is_whitespace);
            collapse_ascii_whitespace(trimmed)
        }
    }
}

/// Relevance ranking for search: query and candidates are normalized with
/// [`search_text`], then scored by tier — exact 1000, prefix, word-prefix,
/// substring, all-query-words-are-word-prefixes, subsequence fuzzy. Only
/// scores > 0 are returned, sorted by score descending with ties broken by
/// candidate index, so the result is deterministic.
///
/// Caps (bounded work for JNI callers): at most 20,000 candidates are
/// considered, the normalized query is truncated to 128 chars and each
/// normalized candidate to 512 chars. An empty normalized query matches
/// nothing.
pub fn search_rank(query: &str, candidates: &[String]) -> Vec<(usize, i32)> {
    const MAX_CANDIDATES: usize = 20_000;
    const MAX_QUERY_CHARS: usize = 128;
    const MAX_CANDIDATE_CHARS: usize = 512;

    let query: String = search_text(Some(query))
        .chars()
        .take(MAX_QUERY_CHARS)
        .collect();
    let query = query.trim_end_matches(' ');
    if query.is_empty() {
        return Vec::new();
    }
    let query_chars: Vec<char> = query.chars().collect();

    let mut scored: Vec<(usize, i32)> = Vec::new();
    for (index, candidate) in candidates.iter().take(MAX_CANDIDATES).enumerate() {
        let text: String = search_text(Some(candidate))
            .chars()
            .take(MAX_CANDIDATE_CHARS)
            .collect();
        let text = text.trim_end_matches(' ');
        if text.is_empty() {
            continue;
        }
        let score = relevance(query, &query_chars, text);
        if score > 0 {
            scored.push((index, score));
        }
    }
    scored.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
    scored
}

fn relevance(query: &str, query_chars: &[char], candidate: &str) -> i32 {
    if candidate == query {
        return 1000;
    }
    let candidate_len = candidate.chars().count() as i32;
    let query_len = query_chars.len() as i32;
    if let Some(rest) = candidate.strip_prefix(query) {
        // Prefix: shorter remainder ranks higher, within the 851..=900 tier.
        let extra = rest.chars().count() as i32;
        return 900 - extra.min(49);
    }
    // Word-prefix / substring share one scan for the earliest occurrence.
    let mut earliest: Option<i32> = None;
    let mut word_prefix_at: Option<i32> = None;
    for (byte_pos, _) in candidate.match_indices(query) {
        let char_pos = candidate[..byte_pos].chars().count() as i32;
        if earliest.is_none() {
            earliest = Some(char_pos);
        }
        if byte_pos > 0 && candidate[..byte_pos].ends_with(' ') {
            word_prefix_at = Some(char_pos);
            break;
        }
    }
    if let Some(pos) = word_prefix_at {
        return 800 - pos.min(49);
    }
    if let Some(pos) = earliest {
        return 700 - pos.min(49);
    }
    // Every query word is a prefix of some candidate word (word order may
    // differ, e.g. "رضا علی" for query "علی رضا").
    let query_words: Vec<&str> = query.split(' ').filter(|w| !w.is_empty()).collect();
    if query_words.len() > 1 {
        let candidate_words: Vec<&str> = candidate.split(' ').collect();
        if query_words
            .iter()
            .all(|qw| candidate_words.iter().any(|cw| cw.starts_with(qw)))
        {
            return 600;
        }
    }
    // Subsequence fuzzy: all query chars (spaces ignored) appear in order.
    let needle: Vec<char> = query_chars.iter().copied().filter(|c| *c != ' ').collect();
    if needle.is_empty() {
        return 0;
    }
    let mut matched = 0usize;
    for c in candidate.chars() {
        if matched < needle.len() && c == needle[matched] {
            matched += 1;
        }
    }
    if matched == needle.len() {
        // Denser match ranks higher; stays below every tier above.
        let density = (needle.len() as i32 * 200) / candidate_len.max(query_len).max(1);
        return 100 + density.min(199);
    }
    0
}

/// Kotlin `normalize`: NFD decomposition, ZWNJ/ZWJ/tatweel -> space,
/// non-spacing marks stripped, Persian/Arabic digits -> ASCII, folded chars,
/// `lowercaseChar`, then trim non-letter/digit, collapse ASCII whitespace,
/// trim.
fn normalize(value: &str) -> String {
    let mut result = String::with_capacity(value.len());
    let mut decomposed: Vec<char> = Vec::new();
    for raw in value.chars() {
        decomposed.clear();
        decompose(raw, &mut decomposed);
        for &c in &decomposed {
            match c {
                '\u{200c}' | '\u{200d}' | '\u{640}' => result.push(' '),
                c if is_non_spacing_mark(c) => {}
                '\u{6f0}'..='\u{6f9}' => {
                    result.push(char::from_digit(c as u32 - 0x6f0, 10).unwrap_or('0'))
                }
                '\u{660}'..='\u{669}' => {
                    result.push(char::from_digit(c as u32 - 0x660, 10).unwrap_or('0'))
                }
                c => result.push(lowercase_char(folded_char(c))),
            }
        }
    }
    let trimmed = result.trim_matches(|c: char| !c.is_alphanumeric());
    let collapsed = collapse_ascii_whitespace(trimmed);
    collapsed.trim_matches(java_is_whitespace).to_string()
}

/// Java `Character.isWhitespace`, which Kotlin's `Char.isWhitespace`,
/// `String.trim()` and `isBlank()` use. (Notably excludes U+00A0 and
/// U+2007, includes U+001C..U+001F.)
fn java_is_whitespace(c: char) -> bool {
    matches!(
        c,
        '\u{9}'..='\u{d}'
            | '\u{1c}'..='\u{1f}'
            | ' '
            | '\u{1680}'
            | '\u{2000}'..='\u{2006}'
            | '\u{2008}'..='\u{200a}'
            | '\u{2028}'
            | '\u{2029}'
            | '\u{205f}'
            | '\u{3000}'
    )
}

/// Java regex `\s` is ASCII-only: `[ \t\n\x0B\f\r]`.
fn collapse_ascii_whitespace(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    let mut in_run = false;
    for c in value.chars() {
        if matches!(c, ' ' | '\t' | '\n' | '\u{b}' | '\u{c}' | '\r') {
            if !in_run {
                out.push(' ');
                in_run = true;
            }
        } else {
            out.push(c);
            in_run = false;
        }
    }
    out
}

/// Kotlin `Char.lowercaseChar()`: single-char lowercase mapping; characters
/// whose lowercase is multi-char (U+0130) are returned unchanged.
fn lowercase_char(c: char) -> char {
    let mut lowered = c.to_lowercase();
    match (lowered.next(), lowered.next()) {
        (Some(single), None) => single,
        _ => c,
    }
}

/// Canonical (NFD) decomposition into `out`. Hangul syllables decompose
/// algorithmically; other covered scripts use [`DECOMPOSED_BASE`], which maps
/// a precomposed character to its decomposition with non-spacing marks
/// already removed (the only part that survives `normalize`'s mark strip —
/// every covered decomposition reduces to exactly one base character).
/// Characters outside the table are returned unchanged; see module docs for
/// the covered ranges.
fn decompose(c: char, out: &mut Vec<char>) {
    let code = c as u32;
    // Hangul syllable decomposition (Unicode Standard, SBase/LCount/...).
    if (0xac00..=0xd7a3).contains(&code) {
        let s_index = code - 0xac00;
        let l = 0x1100 + s_index / 588;
        let v = 0x1161 + (s_index % 588) / 28;
        let t = s_index % 28;
        if let Some(l) = char::from_u32(l) {
            out.push(l);
        }
        if let Some(v) = char::from_u32(v) {
            out.push(v);
        }
        if t > 0 {
            if let Some(t) = char::from_u32(0x11a7 + t) {
                out.push(t);
            }
        }
        return;
    }
    match DECOMPOSED_BASE.binary_search_by(|(from, _)| from.cmp(&c)) {
        Ok(i) => out.push(DECOMPOSED_BASE[i].1),
        Err(_) => out.push(c),
    }
}

/// BMP non-spacing marks (Unicode category Mn), as inclusive ranges.
/// Astral marks are not stripped, matching Kotlin's UTF-16 iteration where
/// surrogate code units have type SURROGATE, not NON_SPACING_MARK.
fn is_non_spacing_mark(c: char) -> bool {
    let code = c as u32;
    if code > 0xffff {
        return false;
    }
    NON_SPACING_MARK_RANGES
        .binary_search_by(|(lo, hi)| {
            if code < *lo {
                std::cmp::Ordering::Greater
            } else if code > *hi {
                std::cmp::Ordering::Less
            } else {
                std::cmp::Ordering::Equal
            }
        })
        .is_ok()
}

/// Precomposed char -> base char after NFD + non-spacing-mark strip
/// (Unicode 15.0; Latin, Greek, Cyrillic, Hebrew, Arabic, letterlike
/// symbols, Hebrew/Arabic presentation forms). Sorted for binary search.
static DECOMPOSED_BASE: &[(char, char)] = &[
    ('\u{c0}', '\u{41}'),
    ('\u{c1}', '\u{41}'),
    ('\u{c2}', '\u{41}'),
    ('\u{c3}', '\u{41}'),
    ('\u{c4}', '\u{41}'),
    ('\u{c5}', '\u{41}'),
    ('\u{c7}', '\u{43}'),
    ('\u{c8}', '\u{45}'),
    ('\u{c9}', '\u{45}'),
    ('\u{ca}', '\u{45}'),
    ('\u{cb}', '\u{45}'),
    ('\u{cc}', '\u{49}'),
    ('\u{cd}', '\u{49}'),
    ('\u{ce}', '\u{49}'),
    ('\u{cf}', '\u{49}'),
    ('\u{d1}', '\u{4e}'),
    ('\u{d2}', '\u{4f}'),
    ('\u{d3}', '\u{4f}'),
    ('\u{d4}', '\u{4f}'),
    ('\u{d5}', '\u{4f}'),
    ('\u{d6}', '\u{4f}'),
    ('\u{d9}', '\u{55}'),
    ('\u{da}', '\u{55}'),
    ('\u{db}', '\u{55}'),
    ('\u{dc}', '\u{55}'),
    ('\u{dd}', '\u{59}'),
    ('\u{e0}', '\u{61}'),
    ('\u{e1}', '\u{61}'),
    ('\u{e2}', '\u{61}'),
    ('\u{e3}', '\u{61}'),
    ('\u{e4}', '\u{61}'),
    ('\u{e5}', '\u{61}'),
    ('\u{e7}', '\u{63}'),
    ('\u{e8}', '\u{65}'),
    ('\u{e9}', '\u{65}'),
    ('\u{ea}', '\u{65}'),
    ('\u{eb}', '\u{65}'),
    ('\u{ec}', '\u{69}'),
    ('\u{ed}', '\u{69}'),
    ('\u{ee}', '\u{69}'),
    ('\u{ef}', '\u{69}'),
    ('\u{f1}', '\u{6e}'),
    ('\u{f2}', '\u{6f}'),
    ('\u{f3}', '\u{6f}'),
    ('\u{f4}', '\u{6f}'),
    ('\u{f5}', '\u{6f}'),
    ('\u{f6}', '\u{6f}'),
    ('\u{f9}', '\u{75}'),
    ('\u{fa}', '\u{75}'),
    ('\u{fb}', '\u{75}'),
    ('\u{fc}', '\u{75}'),
    ('\u{fd}', '\u{79}'),
    ('\u{ff}', '\u{79}'),
    ('\u{100}', '\u{41}'),
    ('\u{101}', '\u{61}'),
    ('\u{102}', '\u{41}'),
    ('\u{103}', '\u{61}'),
    ('\u{104}', '\u{41}'),
    ('\u{105}', '\u{61}'),
    ('\u{106}', '\u{43}'),
    ('\u{107}', '\u{63}'),
    ('\u{108}', '\u{43}'),
    ('\u{109}', '\u{63}'),
    ('\u{10a}', '\u{43}'),
    ('\u{10b}', '\u{63}'),
    ('\u{10c}', '\u{43}'),
    ('\u{10d}', '\u{63}'),
    ('\u{10e}', '\u{44}'),
    ('\u{10f}', '\u{64}'),
    ('\u{112}', '\u{45}'),
    ('\u{113}', '\u{65}'),
    ('\u{114}', '\u{45}'),
    ('\u{115}', '\u{65}'),
    ('\u{116}', '\u{45}'),
    ('\u{117}', '\u{65}'),
    ('\u{118}', '\u{45}'),
    ('\u{119}', '\u{65}'),
    ('\u{11a}', '\u{45}'),
    ('\u{11b}', '\u{65}'),
    ('\u{11c}', '\u{47}'),
    ('\u{11d}', '\u{67}'),
    ('\u{11e}', '\u{47}'),
    ('\u{11f}', '\u{67}'),
    ('\u{120}', '\u{47}'),
    ('\u{121}', '\u{67}'),
    ('\u{122}', '\u{47}'),
    ('\u{123}', '\u{67}'),
    ('\u{124}', '\u{48}'),
    ('\u{125}', '\u{68}'),
    ('\u{128}', '\u{49}'),
    ('\u{129}', '\u{69}'),
    ('\u{12a}', '\u{49}'),
    ('\u{12b}', '\u{69}'),
    ('\u{12c}', '\u{49}'),
    ('\u{12d}', '\u{69}'),
    ('\u{12e}', '\u{49}'),
    ('\u{12f}', '\u{69}'),
    ('\u{130}', '\u{49}'),
    ('\u{134}', '\u{4a}'),
    ('\u{135}', '\u{6a}'),
    ('\u{136}', '\u{4b}'),
    ('\u{137}', '\u{6b}'),
    ('\u{139}', '\u{4c}'),
    ('\u{13a}', '\u{6c}'),
    ('\u{13b}', '\u{4c}'),
    ('\u{13c}', '\u{6c}'),
    ('\u{13d}', '\u{4c}'),
    ('\u{13e}', '\u{6c}'),
    ('\u{143}', '\u{4e}'),
    ('\u{144}', '\u{6e}'),
    ('\u{145}', '\u{4e}'),
    ('\u{146}', '\u{6e}'),
    ('\u{147}', '\u{4e}'),
    ('\u{148}', '\u{6e}'),
    ('\u{14c}', '\u{4f}'),
    ('\u{14d}', '\u{6f}'),
    ('\u{14e}', '\u{4f}'),
    ('\u{14f}', '\u{6f}'),
    ('\u{150}', '\u{4f}'),
    ('\u{151}', '\u{6f}'),
    ('\u{154}', '\u{52}'),
    ('\u{155}', '\u{72}'),
    ('\u{156}', '\u{52}'),
    ('\u{157}', '\u{72}'),
    ('\u{158}', '\u{52}'),
    ('\u{159}', '\u{72}'),
    ('\u{15a}', '\u{53}'),
    ('\u{15b}', '\u{73}'),
    ('\u{15c}', '\u{53}'),
    ('\u{15d}', '\u{73}'),
    ('\u{15e}', '\u{53}'),
    ('\u{15f}', '\u{73}'),
    ('\u{160}', '\u{53}'),
    ('\u{161}', '\u{73}'),
    ('\u{162}', '\u{54}'),
    ('\u{163}', '\u{74}'),
    ('\u{164}', '\u{54}'),
    ('\u{165}', '\u{74}'),
    ('\u{168}', '\u{55}'),
    ('\u{169}', '\u{75}'),
    ('\u{16a}', '\u{55}'),
    ('\u{16b}', '\u{75}'),
    ('\u{16c}', '\u{55}'),
    ('\u{16d}', '\u{75}'),
    ('\u{16e}', '\u{55}'),
    ('\u{16f}', '\u{75}'),
    ('\u{170}', '\u{55}'),
    ('\u{171}', '\u{75}'),
    ('\u{172}', '\u{55}'),
    ('\u{173}', '\u{75}'),
    ('\u{174}', '\u{57}'),
    ('\u{175}', '\u{77}'),
    ('\u{176}', '\u{59}'),
    ('\u{177}', '\u{79}'),
    ('\u{178}', '\u{59}'),
    ('\u{179}', '\u{5a}'),
    ('\u{17a}', '\u{7a}'),
    ('\u{17b}', '\u{5a}'),
    ('\u{17c}', '\u{7a}'),
    ('\u{17d}', '\u{5a}'),
    ('\u{17e}', '\u{7a}'),
    ('\u{1a0}', '\u{4f}'),
    ('\u{1a1}', '\u{6f}'),
    ('\u{1af}', '\u{55}'),
    ('\u{1b0}', '\u{75}'),
    ('\u{1cd}', '\u{41}'),
    ('\u{1ce}', '\u{61}'),
    ('\u{1cf}', '\u{49}'),
    ('\u{1d0}', '\u{69}'),
    ('\u{1d1}', '\u{4f}'),
    ('\u{1d2}', '\u{6f}'),
    ('\u{1d3}', '\u{55}'),
    ('\u{1d4}', '\u{75}'),
    ('\u{1d5}', '\u{55}'),
    ('\u{1d6}', '\u{75}'),
    ('\u{1d7}', '\u{55}'),
    ('\u{1d8}', '\u{75}'),
    ('\u{1d9}', '\u{55}'),
    ('\u{1da}', '\u{75}'),
    ('\u{1db}', '\u{55}'),
    ('\u{1dc}', '\u{75}'),
    ('\u{1de}', '\u{41}'),
    ('\u{1df}', '\u{61}'),
    ('\u{1e0}', '\u{41}'),
    ('\u{1e1}', '\u{61}'),
    ('\u{1e2}', '\u{c6}'),
    ('\u{1e3}', '\u{e6}'),
    ('\u{1e6}', '\u{47}'),
    ('\u{1e7}', '\u{67}'),
    ('\u{1e8}', '\u{4b}'),
    ('\u{1e9}', '\u{6b}'),
    ('\u{1ea}', '\u{4f}'),
    ('\u{1eb}', '\u{6f}'),
    ('\u{1ec}', '\u{4f}'),
    ('\u{1ed}', '\u{6f}'),
    ('\u{1ee}', '\u{1b7}'),
    ('\u{1ef}', '\u{292}'),
    ('\u{1f0}', '\u{6a}'),
    ('\u{1f4}', '\u{47}'),
    ('\u{1f5}', '\u{67}'),
    ('\u{1f8}', '\u{4e}'),
    ('\u{1f9}', '\u{6e}'),
    ('\u{1fa}', '\u{41}'),
    ('\u{1fb}', '\u{61}'),
    ('\u{1fc}', '\u{c6}'),
    ('\u{1fd}', '\u{e6}'),
    ('\u{1fe}', '\u{d8}'),
    ('\u{1ff}', '\u{f8}'),
    ('\u{200}', '\u{41}'),
    ('\u{201}', '\u{61}'),
    ('\u{202}', '\u{41}'),
    ('\u{203}', '\u{61}'),
    ('\u{204}', '\u{45}'),
    ('\u{205}', '\u{65}'),
    ('\u{206}', '\u{45}'),
    ('\u{207}', '\u{65}'),
    ('\u{208}', '\u{49}'),
    ('\u{209}', '\u{69}'),
    ('\u{20a}', '\u{49}'),
    ('\u{20b}', '\u{69}'),
    ('\u{20c}', '\u{4f}'),
    ('\u{20d}', '\u{6f}'),
    ('\u{20e}', '\u{4f}'),
    ('\u{20f}', '\u{6f}'),
    ('\u{210}', '\u{52}'),
    ('\u{211}', '\u{72}'),
    ('\u{212}', '\u{52}'),
    ('\u{213}', '\u{72}'),
    ('\u{214}', '\u{55}'),
    ('\u{215}', '\u{75}'),
    ('\u{216}', '\u{55}'),
    ('\u{217}', '\u{75}'),
    ('\u{218}', '\u{53}'),
    ('\u{219}', '\u{73}'),
    ('\u{21a}', '\u{54}'),
    ('\u{21b}', '\u{74}'),
    ('\u{21e}', '\u{48}'),
    ('\u{21f}', '\u{68}'),
    ('\u{226}', '\u{41}'),
    ('\u{227}', '\u{61}'),
    ('\u{228}', '\u{45}'),
    ('\u{229}', '\u{65}'),
    ('\u{22a}', '\u{4f}'),
    ('\u{22b}', '\u{6f}'),
    ('\u{22c}', '\u{4f}'),
    ('\u{22d}', '\u{6f}'),
    ('\u{22e}', '\u{4f}'),
    ('\u{22f}', '\u{6f}'),
    ('\u{230}', '\u{4f}'),
    ('\u{231}', '\u{6f}'),
    ('\u{232}', '\u{59}'),
    ('\u{233}', '\u{79}'),
    ('\u{374}', '\u{2b9}'),
    ('\u{37e}', '\u{3b}'),
    ('\u{385}', '\u{a8}'),
    ('\u{386}', '\u{391}'),
    ('\u{387}', '\u{b7}'),
    ('\u{388}', '\u{395}'),
    ('\u{389}', '\u{397}'),
    ('\u{38a}', '\u{399}'),
    ('\u{38c}', '\u{39f}'),
    ('\u{38e}', '\u{3a5}'),
    ('\u{38f}', '\u{3a9}'),
    ('\u{390}', '\u{3b9}'),
    ('\u{3aa}', '\u{399}'),
    ('\u{3ab}', '\u{3a5}'),
    ('\u{3ac}', '\u{3b1}'),
    ('\u{3ad}', '\u{3b5}'),
    ('\u{3ae}', '\u{3b7}'),
    ('\u{3af}', '\u{3b9}'),
    ('\u{3b0}', '\u{3c5}'),
    ('\u{3ca}', '\u{3b9}'),
    ('\u{3cb}', '\u{3c5}'),
    ('\u{3cc}', '\u{3bf}'),
    ('\u{3cd}', '\u{3c5}'),
    ('\u{3ce}', '\u{3c9}'),
    ('\u{3d3}', '\u{3d2}'),
    ('\u{3d4}', '\u{3d2}'),
    ('\u{400}', '\u{415}'),
    ('\u{401}', '\u{415}'),
    ('\u{403}', '\u{413}'),
    ('\u{407}', '\u{406}'),
    ('\u{40c}', '\u{41a}'),
    ('\u{40d}', '\u{418}'),
    ('\u{40e}', '\u{423}'),
    ('\u{419}', '\u{418}'),
    ('\u{439}', '\u{438}'),
    ('\u{450}', '\u{435}'),
    ('\u{451}', '\u{435}'),
    ('\u{453}', '\u{433}'),
    ('\u{457}', '\u{456}'),
    ('\u{45c}', '\u{43a}'),
    ('\u{45d}', '\u{438}'),
    ('\u{45e}', '\u{443}'),
    ('\u{476}', '\u{474}'),
    ('\u{477}', '\u{475}'),
    ('\u{4c1}', '\u{416}'),
    ('\u{4c2}', '\u{436}'),
    ('\u{4d0}', '\u{410}'),
    ('\u{4d1}', '\u{430}'),
    ('\u{4d2}', '\u{410}'),
    ('\u{4d3}', '\u{430}'),
    ('\u{4d6}', '\u{415}'),
    ('\u{4d7}', '\u{435}'),
    ('\u{4da}', '\u{4d8}'),
    ('\u{4db}', '\u{4d9}'),
    ('\u{4dc}', '\u{416}'),
    ('\u{4dd}', '\u{436}'),
    ('\u{4de}', '\u{417}'),
    ('\u{4df}', '\u{437}'),
    ('\u{4e2}', '\u{418}'),
    ('\u{4e3}', '\u{438}'),
    ('\u{4e4}', '\u{418}'),
    ('\u{4e5}', '\u{438}'),
    ('\u{4e6}', '\u{41e}'),
    ('\u{4e7}', '\u{43e}'),
    ('\u{4ea}', '\u{4e8}'),
    ('\u{4eb}', '\u{4e9}'),
    ('\u{4ec}', '\u{42d}'),
    ('\u{4ed}', '\u{44d}'),
    ('\u{4ee}', '\u{423}'),
    ('\u{4ef}', '\u{443}'),
    ('\u{4f0}', '\u{423}'),
    ('\u{4f1}', '\u{443}'),
    ('\u{4f2}', '\u{423}'),
    ('\u{4f3}', '\u{443}'),
    ('\u{4f4}', '\u{427}'),
    ('\u{4f5}', '\u{447}'),
    ('\u{4f8}', '\u{42b}'),
    ('\u{4f9}', '\u{44b}'),
    ('\u{622}', '\u{627}'),
    ('\u{623}', '\u{627}'),
    ('\u{624}', '\u{648}'),
    ('\u{625}', '\u{627}'),
    ('\u{626}', '\u{64a}'),
    ('\u{6c0}', '\u{6d5}'),
    ('\u{6c2}', '\u{6c1}'),
    ('\u{6d3}', '\u{6d2}'),
    ('\u{1e00}', '\u{41}'),
    ('\u{1e01}', '\u{61}'),
    ('\u{1e02}', '\u{42}'),
    ('\u{1e03}', '\u{62}'),
    ('\u{1e04}', '\u{42}'),
    ('\u{1e05}', '\u{62}'),
    ('\u{1e06}', '\u{42}'),
    ('\u{1e07}', '\u{62}'),
    ('\u{1e08}', '\u{43}'),
    ('\u{1e09}', '\u{63}'),
    ('\u{1e0a}', '\u{44}'),
    ('\u{1e0b}', '\u{64}'),
    ('\u{1e0c}', '\u{44}'),
    ('\u{1e0d}', '\u{64}'),
    ('\u{1e0e}', '\u{44}'),
    ('\u{1e0f}', '\u{64}'),
    ('\u{1e10}', '\u{44}'),
    ('\u{1e11}', '\u{64}'),
    ('\u{1e12}', '\u{44}'),
    ('\u{1e13}', '\u{64}'),
    ('\u{1e14}', '\u{45}'),
    ('\u{1e15}', '\u{65}'),
    ('\u{1e16}', '\u{45}'),
    ('\u{1e17}', '\u{65}'),
    ('\u{1e18}', '\u{45}'),
    ('\u{1e19}', '\u{65}'),
    ('\u{1e1a}', '\u{45}'),
    ('\u{1e1b}', '\u{65}'),
    ('\u{1e1c}', '\u{45}'),
    ('\u{1e1d}', '\u{65}'),
    ('\u{1e1e}', '\u{46}'),
    ('\u{1e1f}', '\u{66}'),
    ('\u{1e20}', '\u{47}'),
    ('\u{1e21}', '\u{67}'),
    ('\u{1e22}', '\u{48}'),
    ('\u{1e23}', '\u{68}'),
    ('\u{1e24}', '\u{48}'),
    ('\u{1e25}', '\u{68}'),
    ('\u{1e26}', '\u{48}'),
    ('\u{1e27}', '\u{68}'),
    ('\u{1e28}', '\u{48}'),
    ('\u{1e29}', '\u{68}'),
    ('\u{1e2a}', '\u{48}'),
    ('\u{1e2b}', '\u{68}'),
    ('\u{1e2c}', '\u{49}'),
    ('\u{1e2d}', '\u{69}'),
    ('\u{1e2e}', '\u{49}'),
    ('\u{1e2f}', '\u{69}'),
    ('\u{1e30}', '\u{4b}'),
    ('\u{1e31}', '\u{6b}'),
    ('\u{1e32}', '\u{4b}'),
    ('\u{1e33}', '\u{6b}'),
    ('\u{1e34}', '\u{4b}'),
    ('\u{1e35}', '\u{6b}'),
    ('\u{1e36}', '\u{4c}'),
    ('\u{1e37}', '\u{6c}'),
    ('\u{1e38}', '\u{4c}'),
    ('\u{1e39}', '\u{6c}'),
    ('\u{1e3a}', '\u{4c}'),
    ('\u{1e3b}', '\u{6c}'),
    ('\u{1e3c}', '\u{4c}'),
    ('\u{1e3d}', '\u{6c}'),
    ('\u{1e3e}', '\u{4d}'),
    ('\u{1e3f}', '\u{6d}'),
    ('\u{1e40}', '\u{4d}'),
    ('\u{1e41}', '\u{6d}'),
    ('\u{1e42}', '\u{4d}'),
    ('\u{1e43}', '\u{6d}'),
    ('\u{1e44}', '\u{4e}'),
    ('\u{1e45}', '\u{6e}'),
    ('\u{1e46}', '\u{4e}'),
    ('\u{1e47}', '\u{6e}'),
    ('\u{1e48}', '\u{4e}'),
    ('\u{1e49}', '\u{6e}'),
    ('\u{1e4a}', '\u{4e}'),
    ('\u{1e4b}', '\u{6e}'),
    ('\u{1e4c}', '\u{4f}'),
    ('\u{1e4d}', '\u{6f}'),
    ('\u{1e4e}', '\u{4f}'),
    ('\u{1e4f}', '\u{6f}'),
    ('\u{1e50}', '\u{4f}'),
    ('\u{1e51}', '\u{6f}'),
    ('\u{1e52}', '\u{4f}'),
    ('\u{1e53}', '\u{6f}'),
    ('\u{1e54}', '\u{50}'),
    ('\u{1e55}', '\u{70}'),
    ('\u{1e56}', '\u{50}'),
    ('\u{1e57}', '\u{70}'),
    ('\u{1e58}', '\u{52}'),
    ('\u{1e59}', '\u{72}'),
    ('\u{1e5a}', '\u{52}'),
    ('\u{1e5b}', '\u{72}'),
    ('\u{1e5c}', '\u{52}'),
    ('\u{1e5d}', '\u{72}'),
    ('\u{1e5e}', '\u{52}'),
    ('\u{1e5f}', '\u{72}'),
    ('\u{1e60}', '\u{53}'),
    ('\u{1e61}', '\u{73}'),
    ('\u{1e62}', '\u{53}'),
    ('\u{1e63}', '\u{73}'),
    ('\u{1e64}', '\u{53}'),
    ('\u{1e65}', '\u{73}'),
    ('\u{1e66}', '\u{53}'),
    ('\u{1e67}', '\u{73}'),
    ('\u{1e68}', '\u{53}'),
    ('\u{1e69}', '\u{73}'),
    ('\u{1e6a}', '\u{54}'),
    ('\u{1e6b}', '\u{74}'),
    ('\u{1e6c}', '\u{54}'),
    ('\u{1e6d}', '\u{74}'),
    ('\u{1e6e}', '\u{54}'),
    ('\u{1e6f}', '\u{74}'),
    ('\u{1e70}', '\u{54}'),
    ('\u{1e71}', '\u{74}'),
    ('\u{1e72}', '\u{55}'),
    ('\u{1e73}', '\u{75}'),
    ('\u{1e74}', '\u{55}'),
    ('\u{1e75}', '\u{75}'),
    ('\u{1e76}', '\u{55}'),
    ('\u{1e77}', '\u{75}'),
    ('\u{1e78}', '\u{55}'),
    ('\u{1e79}', '\u{75}'),
    ('\u{1e7a}', '\u{55}'),
    ('\u{1e7b}', '\u{75}'),
    ('\u{1e7c}', '\u{56}'),
    ('\u{1e7d}', '\u{76}'),
    ('\u{1e7e}', '\u{56}'),
    ('\u{1e7f}', '\u{76}'),
    ('\u{1e80}', '\u{57}'),
    ('\u{1e81}', '\u{77}'),
    ('\u{1e82}', '\u{57}'),
    ('\u{1e83}', '\u{77}'),
    ('\u{1e84}', '\u{57}'),
    ('\u{1e85}', '\u{77}'),
    ('\u{1e86}', '\u{57}'),
    ('\u{1e87}', '\u{77}'),
    ('\u{1e88}', '\u{57}'),
    ('\u{1e89}', '\u{77}'),
    ('\u{1e8a}', '\u{58}'),
    ('\u{1e8b}', '\u{78}'),
    ('\u{1e8c}', '\u{58}'),
    ('\u{1e8d}', '\u{78}'),
    ('\u{1e8e}', '\u{59}'),
    ('\u{1e8f}', '\u{79}'),
    ('\u{1e90}', '\u{5a}'),
    ('\u{1e91}', '\u{7a}'),
    ('\u{1e92}', '\u{5a}'),
    ('\u{1e93}', '\u{7a}'),
    ('\u{1e94}', '\u{5a}'),
    ('\u{1e95}', '\u{7a}'),
    ('\u{1e96}', '\u{68}'),
    ('\u{1e97}', '\u{74}'),
    ('\u{1e98}', '\u{77}'),
    ('\u{1e99}', '\u{79}'),
    ('\u{1e9b}', '\u{17f}'),
    ('\u{1ea0}', '\u{41}'),
    ('\u{1ea1}', '\u{61}'),
    ('\u{1ea2}', '\u{41}'),
    ('\u{1ea3}', '\u{61}'),
    ('\u{1ea4}', '\u{41}'),
    ('\u{1ea5}', '\u{61}'),
    ('\u{1ea6}', '\u{41}'),
    ('\u{1ea7}', '\u{61}'),
    ('\u{1ea8}', '\u{41}'),
    ('\u{1ea9}', '\u{61}'),
    ('\u{1eaa}', '\u{41}'),
    ('\u{1eab}', '\u{61}'),
    ('\u{1eac}', '\u{41}'),
    ('\u{1ead}', '\u{61}'),
    ('\u{1eae}', '\u{41}'),
    ('\u{1eaf}', '\u{61}'),
    ('\u{1eb0}', '\u{41}'),
    ('\u{1eb1}', '\u{61}'),
    ('\u{1eb2}', '\u{41}'),
    ('\u{1eb3}', '\u{61}'),
    ('\u{1eb4}', '\u{41}'),
    ('\u{1eb5}', '\u{61}'),
    ('\u{1eb6}', '\u{41}'),
    ('\u{1eb7}', '\u{61}'),
    ('\u{1eb8}', '\u{45}'),
    ('\u{1eb9}', '\u{65}'),
    ('\u{1eba}', '\u{45}'),
    ('\u{1ebb}', '\u{65}'),
    ('\u{1ebc}', '\u{45}'),
    ('\u{1ebd}', '\u{65}'),
    ('\u{1ebe}', '\u{45}'),
    ('\u{1ebf}', '\u{65}'),
    ('\u{1ec0}', '\u{45}'),
    ('\u{1ec1}', '\u{65}'),
    ('\u{1ec2}', '\u{45}'),
    ('\u{1ec3}', '\u{65}'),
    ('\u{1ec4}', '\u{45}'),
    ('\u{1ec5}', '\u{65}'),
    ('\u{1ec6}', '\u{45}'),
    ('\u{1ec7}', '\u{65}'),
    ('\u{1ec8}', '\u{49}'),
    ('\u{1ec9}', '\u{69}'),
    ('\u{1eca}', '\u{49}'),
    ('\u{1ecb}', '\u{69}'),
    ('\u{1ecc}', '\u{4f}'),
    ('\u{1ecd}', '\u{6f}'),
    ('\u{1ece}', '\u{4f}'),
    ('\u{1ecf}', '\u{6f}'),
    ('\u{1ed0}', '\u{4f}'),
    ('\u{1ed1}', '\u{6f}'),
    ('\u{1ed2}', '\u{4f}'),
    ('\u{1ed3}', '\u{6f}'),
    ('\u{1ed4}', '\u{4f}'),
    ('\u{1ed5}', '\u{6f}'),
    ('\u{1ed6}', '\u{4f}'),
    ('\u{1ed7}', '\u{6f}'),
    ('\u{1ed8}', '\u{4f}'),
    ('\u{1ed9}', '\u{6f}'),
    ('\u{1eda}', '\u{4f}'),
    ('\u{1edb}', '\u{6f}'),
    ('\u{1edc}', '\u{4f}'),
    ('\u{1edd}', '\u{6f}'),
    ('\u{1ede}', '\u{4f}'),
    ('\u{1edf}', '\u{6f}'),
    ('\u{1ee0}', '\u{4f}'),
    ('\u{1ee1}', '\u{6f}'),
    ('\u{1ee2}', '\u{4f}'),
    ('\u{1ee3}', '\u{6f}'),
    ('\u{1ee4}', '\u{55}'),
    ('\u{1ee5}', '\u{75}'),
    ('\u{1ee6}', '\u{55}'),
    ('\u{1ee7}', '\u{75}'),
    ('\u{1ee8}', '\u{55}'),
    ('\u{1ee9}', '\u{75}'),
    ('\u{1eea}', '\u{55}'),
    ('\u{1eeb}', '\u{75}'),
    ('\u{1eec}', '\u{55}'),
    ('\u{1eed}', '\u{75}'),
    ('\u{1eee}', '\u{55}'),
    ('\u{1eef}', '\u{75}'),
    ('\u{1ef0}', '\u{55}'),
    ('\u{1ef1}', '\u{75}'),
    ('\u{1ef2}', '\u{59}'),
    ('\u{1ef3}', '\u{79}'),
    ('\u{1ef4}', '\u{59}'),
    ('\u{1ef5}', '\u{79}'),
    ('\u{1ef6}', '\u{59}'),
    ('\u{1ef7}', '\u{79}'),
    ('\u{1ef8}', '\u{59}'),
    ('\u{1ef9}', '\u{79}'),
    ('\u{1f00}', '\u{3b1}'),
    ('\u{1f01}', '\u{3b1}'),
    ('\u{1f02}', '\u{3b1}'),
    ('\u{1f03}', '\u{3b1}'),
    ('\u{1f04}', '\u{3b1}'),
    ('\u{1f05}', '\u{3b1}'),
    ('\u{1f06}', '\u{3b1}'),
    ('\u{1f07}', '\u{3b1}'),
    ('\u{1f08}', '\u{391}'),
    ('\u{1f09}', '\u{391}'),
    ('\u{1f0a}', '\u{391}'),
    ('\u{1f0b}', '\u{391}'),
    ('\u{1f0c}', '\u{391}'),
    ('\u{1f0d}', '\u{391}'),
    ('\u{1f0e}', '\u{391}'),
    ('\u{1f0f}', '\u{391}'),
    ('\u{1f10}', '\u{3b5}'),
    ('\u{1f11}', '\u{3b5}'),
    ('\u{1f12}', '\u{3b5}'),
    ('\u{1f13}', '\u{3b5}'),
    ('\u{1f14}', '\u{3b5}'),
    ('\u{1f15}', '\u{3b5}'),
    ('\u{1f18}', '\u{395}'),
    ('\u{1f19}', '\u{395}'),
    ('\u{1f1a}', '\u{395}'),
    ('\u{1f1b}', '\u{395}'),
    ('\u{1f1c}', '\u{395}'),
    ('\u{1f1d}', '\u{395}'),
    ('\u{1f20}', '\u{3b7}'),
    ('\u{1f21}', '\u{3b7}'),
    ('\u{1f22}', '\u{3b7}'),
    ('\u{1f23}', '\u{3b7}'),
    ('\u{1f24}', '\u{3b7}'),
    ('\u{1f25}', '\u{3b7}'),
    ('\u{1f26}', '\u{3b7}'),
    ('\u{1f27}', '\u{3b7}'),
    ('\u{1f28}', '\u{397}'),
    ('\u{1f29}', '\u{397}'),
    ('\u{1f2a}', '\u{397}'),
    ('\u{1f2b}', '\u{397}'),
    ('\u{1f2c}', '\u{397}'),
    ('\u{1f2d}', '\u{397}'),
    ('\u{1f2e}', '\u{397}'),
    ('\u{1f2f}', '\u{397}'),
    ('\u{1f30}', '\u{3b9}'),
    ('\u{1f31}', '\u{3b9}'),
    ('\u{1f32}', '\u{3b9}'),
    ('\u{1f33}', '\u{3b9}'),
    ('\u{1f34}', '\u{3b9}'),
    ('\u{1f35}', '\u{3b9}'),
    ('\u{1f36}', '\u{3b9}'),
    ('\u{1f37}', '\u{3b9}'),
    ('\u{1f38}', '\u{399}'),
    ('\u{1f39}', '\u{399}'),
    ('\u{1f3a}', '\u{399}'),
    ('\u{1f3b}', '\u{399}'),
    ('\u{1f3c}', '\u{399}'),
    ('\u{1f3d}', '\u{399}'),
    ('\u{1f3e}', '\u{399}'),
    ('\u{1f3f}', '\u{399}'),
    ('\u{1f40}', '\u{3bf}'),
    ('\u{1f41}', '\u{3bf}'),
    ('\u{1f42}', '\u{3bf}'),
    ('\u{1f43}', '\u{3bf}'),
    ('\u{1f44}', '\u{3bf}'),
    ('\u{1f45}', '\u{3bf}'),
    ('\u{1f48}', '\u{39f}'),
    ('\u{1f49}', '\u{39f}'),
    ('\u{1f4a}', '\u{39f}'),
    ('\u{1f4b}', '\u{39f}'),
    ('\u{1f4c}', '\u{39f}'),
    ('\u{1f4d}', '\u{39f}'),
    ('\u{1f50}', '\u{3c5}'),
    ('\u{1f51}', '\u{3c5}'),
    ('\u{1f52}', '\u{3c5}'),
    ('\u{1f53}', '\u{3c5}'),
    ('\u{1f54}', '\u{3c5}'),
    ('\u{1f55}', '\u{3c5}'),
    ('\u{1f56}', '\u{3c5}'),
    ('\u{1f57}', '\u{3c5}'),
    ('\u{1f59}', '\u{3a5}'),
    ('\u{1f5b}', '\u{3a5}'),
    ('\u{1f5d}', '\u{3a5}'),
    ('\u{1f5f}', '\u{3a5}'),
    ('\u{1f60}', '\u{3c9}'),
    ('\u{1f61}', '\u{3c9}'),
    ('\u{1f62}', '\u{3c9}'),
    ('\u{1f63}', '\u{3c9}'),
    ('\u{1f64}', '\u{3c9}'),
    ('\u{1f65}', '\u{3c9}'),
    ('\u{1f66}', '\u{3c9}'),
    ('\u{1f67}', '\u{3c9}'),
    ('\u{1f68}', '\u{3a9}'),
    ('\u{1f69}', '\u{3a9}'),
    ('\u{1f6a}', '\u{3a9}'),
    ('\u{1f6b}', '\u{3a9}'),
    ('\u{1f6c}', '\u{3a9}'),
    ('\u{1f6d}', '\u{3a9}'),
    ('\u{1f6e}', '\u{3a9}'),
    ('\u{1f6f}', '\u{3a9}'),
    ('\u{1f70}', '\u{3b1}'),
    ('\u{1f71}', '\u{3b1}'),
    ('\u{1f72}', '\u{3b5}'),
    ('\u{1f73}', '\u{3b5}'),
    ('\u{1f74}', '\u{3b7}'),
    ('\u{1f75}', '\u{3b7}'),
    ('\u{1f76}', '\u{3b9}'),
    ('\u{1f77}', '\u{3b9}'),
    ('\u{1f78}', '\u{3bf}'),
    ('\u{1f79}', '\u{3bf}'),
    ('\u{1f7a}', '\u{3c5}'),
    ('\u{1f7b}', '\u{3c5}'),
    ('\u{1f7c}', '\u{3c9}'),
    ('\u{1f7d}', '\u{3c9}'),
    ('\u{1f80}', '\u{3b1}'),
    ('\u{1f81}', '\u{3b1}'),
    ('\u{1f82}', '\u{3b1}'),
    ('\u{1f83}', '\u{3b1}'),
    ('\u{1f84}', '\u{3b1}'),
    ('\u{1f85}', '\u{3b1}'),
    ('\u{1f86}', '\u{3b1}'),
    ('\u{1f87}', '\u{3b1}'),
    ('\u{1f88}', '\u{391}'),
    ('\u{1f89}', '\u{391}'),
    ('\u{1f8a}', '\u{391}'),
    ('\u{1f8b}', '\u{391}'),
    ('\u{1f8c}', '\u{391}'),
    ('\u{1f8d}', '\u{391}'),
    ('\u{1f8e}', '\u{391}'),
    ('\u{1f8f}', '\u{391}'),
    ('\u{1f90}', '\u{3b7}'),
    ('\u{1f91}', '\u{3b7}'),
    ('\u{1f92}', '\u{3b7}'),
    ('\u{1f93}', '\u{3b7}'),
    ('\u{1f94}', '\u{3b7}'),
    ('\u{1f95}', '\u{3b7}'),
    ('\u{1f96}', '\u{3b7}'),
    ('\u{1f97}', '\u{3b7}'),
    ('\u{1f98}', '\u{397}'),
    ('\u{1f99}', '\u{397}'),
    ('\u{1f9a}', '\u{397}'),
    ('\u{1f9b}', '\u{397}'),
    ('\u{1f9c}', '\u{397}'),
    ('\u{1f9d}', '\u{397}'),
    ('\u{1f9e}', '\u{397}'),
    ('\u{1f9f}', '\u{397}'),
    ('\u{1fa0}', '\u{3c9}'),
    ('\u{1fa1}', '\u{3c9}'),
    ('\u{1fa2}', '\u{3c9}'),
    ('\u{1fa3}', '\u{3c9}'),
    ('\u{1fa4}', '\u{3c9}'),
    ('\u{1fa5}', '\u{3c9}'),
    ('\u{1fa6}', '\u{3c9}'),
    ('\u{1fa7}', '\u{3c9}'),
    ('\u{1fa8}', '\u{3a9}'),
    ('\u{1fa9}', '\u{3a9}'),
    ('\u{1faa}', '\u{3a9}'),
    ('\u{1fab}', '\u{3a9}'),
    ('\u{1fac}', '\u{3a9}'),
    ('\u{1fad}', '\u{3a9}'),
    ('\u{1fae}', '\u{3a9}'),
    ('\u{1faf}', '\u{3a9}'),
    ('\u{1fb0}', '\u{3b1}'),
    ('\u{1fb1}', '\u{3b1}'),
    ('\u{1fb2}', '\u{3b1}'),
    ('\u{1fb3}', '\u{3b1}'),
    ('\u{1fb4}', '\u{3b1}'),
    ('\u{1fb6}', '\u{3b1}'),
    ('\u{1fb7}', '\u{3b1}'),
    ('\u{1fb8}', '\u{391}'),
    ('\u{1fb9}', '\u{391}'),
    ('\u{1fba}', '\u{391}'),
    ('\u{1fbb}', '\u{391}'),
    ('\u{1fbc}', '\u{391}'),
    ('\u{1fbe}', '\u{3b9}'),
    ('\u{1fc1}', '\u{a8}'),
    ('\u{1fc2}', '\u{3b7}'),
    ('\u{1fc3}', '\u{3b7}'),
    ('\u{1fc4}', '\u{3b7}'),
    ('\u{1fc6}', '\u{3b7}'),
    ('\u{1fc7}', '\u{3b7}'),
    ('\u{1fc8}', '\u{395}'),
    ('\u{1fc9}', '\u{395}'),
    ('\u{1fca}', '\u{397}'),
    ('\u{1fcb}', '\u{397}'),
    ('\u{1fcc}', '\u{397}'),
    ('\u{1fcd}', '\u{1fbf}'),
    ('\u{1fce}', '\u{1fbf}'),
    ('\u{1fcf}', '\u{1fbf}'),
    ('\u{1fd0}', '\u{3b9}'),
    ('\u{1fd1}', '\u{3b9}'),
    ('\u{1fd2}', '\u{3b9}'),
    ('\u{1fd3}', '\u{3b9}'),
    ('\u{1fd6}', '\u{3b9}'),
    ('\u{1fd7}', '\u{3b9}'),
    ('\u{1fd8}', '\u{399}'),
    ('\u{1fd9}', '\u{399}'),
    ('\u{1fda}', '\u{399}'),
    ('\u{1fdb}', '\u{399}'),
    ('\u{1fdd}', '\u{1ffe}'),
    ('\u{1fde}', '\u{1ffe}'),
    ('\u{1fdf}', '\u{1ffe}'),
    ('\u{1fe0}', '\u{3c5}'),
    ('\u{1fe1}', '\u{3c5}'),
    ('\u{1fe2}', '\u{3c5}'),
    ('\u{1fe3}', '\u{3c5}'),
    ('\u{1fe4}', '\u{3c1}'),
    ('\u{1fe5}', '\u{3c1}'),
    ('\u{1fe6}', '\u{3c5}'),
    ('\u{1fe7}', '\u{3c5}'),
    ('\u{1fe8}', '\u{3a5}'),
    ('\u{1fe9}', '\u{3a5}'),
    ('\u{1fea}', '\u{3a5}'),
    ('\u{1feb}', '\u{3a5}'),
    ('\u{1fec}', '\u{3a1}'),
    ('\u{1fed}', '\u{a8}'),
    ('\u{1fee}', '\u{a8}'),
    ('\u{1fef}', '\u{60}'),
    ('\u{1ff2}', '\u{3c9}'),
    ('\u{1ff3}', '\u{3c9}'),
    ('\u{1ff4}', '\u{3c9}'),
    ('\u{1ff6}', '\u{3c9}'),
    ('\u{1ff7}', '\u{3c9}'),
    ('\u{1ff8}', '\u{39f}'),
    ('\u{1ff9}', '\u{39f}'),
    ('\u{1ffa}', '\u{3a9}'),
    ('\u{1ffb}', '\u{3a9}'),
    ('\u{1ffc}', '\u{3a9}'),
    ('\u{1ffd}', '\u{b4}'),
    ('\u{2126}', '\u{3a9}'),
    ('\u{212a}', '\u{4b}'),
    ('\u{212b}', '\u{41}'),
    ('\u{fb1d}', '\u{5d9}'),
    ('\u{fb1f}', '\u{5f2}'),
    ('\u{fb2a}', '\u{5e9}'),
    ('\u{fb2b}', '\u{5e9}'),
    ('\u{fb2c}', '\u{5e9}'),
    ('\u{fb2d}', '\u{5e9}'),
    ('\u{fb2e}', '\u{5d0}'),
    ('\u{fb2f}', '\u{5d0}'),
    ('\u{fb30}', '\u{5d0}'),
    ('\u{fb31}', '\u{5d1}'),
    ('\u{fb32}', '\u{5d2}'),
    ('\u{fb33}', '\u{5d3}'),
    ('\u{fb34}', '\u{5d4}'),
    ('\u{fb35}', '\u{5d5}'),
    ('\u{fb36}', '\u{5d6}'),
    ('\u{fb38}', '\u{5d8}'),
    ('\u{fb39}', '\u{5d9}'),
    ('\u{fb3a}', '\u{5da}'),
    ('\u{fb3b}', '\u{5db}'),
    ('\u{fb3c}', '\u{5dc}'),
    ('\u{fb3e}', '\u{5de}'),
    ('\u{fb40}', '\u{5e0}'),
    ('\u{fb41}', '\u{5e1}'),
    ('\u{fb43}', '\u{5e3}'),
    ('\u{fb44}', '\u{5e4}'),
    ('\u{fb46}', '\u{5e6}'),
    ('\u{fb47}', '\u{5e7}'),
    ('\u{fb48}', '\u{5e8}'),
    ('\u{fb49}', '\u{5e9}'),
    ('\u{fb4a}', '\u{5ea}'),
    ('\u{fb4b}', '\u{5d5}'),
    ('\u{fb4c}', '\u{5d1}'),
    ('\u{fb4d}', '\u{5db}'),
    ('\u{fb4e}', '\u{5e4}'),
];

/// Inclusive BMP ranges of Unicode category Mn (non-spacing marks).
static NON_SPACING_MARK_RANGES: &[(u32, u32)] = &[
    (0x300, 0x36f),
    (0x483, 0x487),
    (0x591, 0x5bd),
    (0x5bf, 0x5bf),
    (0x5c1, 0x5c2),
    (0x5c4, 0x5c5),
    (0x5c7, 0x5c7),
    (0x610, 0x61a),
    (0x64b, 0x65f),
    (0x670, 0x670),
    (0x6d6, 0x6dc),
    (0x6df, 0x6e4),
    (0x6e7, 0x6e8),
    (0x6ea, 0x6ed),
    (0x711, 0x711),
    (0x730, 0x74a),
    (0x7a6, 0x7b0),
    (0x7eb, 0x7f3),
    (0x7fd, 0x7fd),
    (0x816, 0x819),
    (0x81b, 0x823),
    (0x825, 0x827),
    (0x829, 0x82d),
    (0x859, 0x85b),
    (0x898, 0x89f),
    (0x8ca, 0x8e1),
    (0x8e3, 0x902),
    (0x93a, 0x93a),
    (0x93c, 0x93c),
    (0x941, 0x948),
    (0x94d, 0x94d),
    (0x951, 0x957),
    (0x962, 0x963),
    (0x981, 0x981),
    (0x9bc, 0x9bc),
    (0x9c1, 0x9c4),
    (0x9cd, 0x9cd),
    (0x9e2, 0x9e3),
    (0x9fe, 0x9fe),
    (0xa01, 0xa02),
    (0xa3c, 0xa3c),
    (0xa41, 0xa42),
    (0xa47, 0xa48),
    (0xa4b, 0xa4d),
    (0xa51, 0xa51),
    (0xa70, 0xa71),
    (0xa75, 0xa75),
    (0xa81, 0xa82),
    (0xabc, 0xabc),
    (0xac1, 0xac5),
    (0xac7, 0xac8),
    (0xacd, 0xacd),
    (0xae2, 0xae3),
    (0xafa, 0xaff),
    (0xb01, 0xb01),
    (0xb3c, 0xb3c),
    (0xb3f, 0xb3f),
    (0xb41, 0xb44),
    (0xb4d, 0xb4d),
    (0xb55, 0xb56),
    (0xb62, 0xb63),
    (0xb82, 0xb82),
    (0xbc0, 0xbc0),
    (0xbcd, 0xbcd),
    (0xc00, 0xc00),
    (0xc04, 0xc04),
    (0xc3c, 0xc3c),
    (0xc3e, 0xc40),
    (0xc46, 0xc48),
    (0xc4a, 0xc4d),
    (0xc55, 0xc56),
    (0xc62, 0xc63),
    (0xc81, 0xc81),
    (0xcbc, 0xcbc),
    (0xcbf, 0xcbf),
    (0xcc6, 0xcc6),
    (0xccc, 0xccd),
    (0xce2, 0xce3),
    (0xd00, 0xd01),
    (0xd3b, 0xd3c),
    (0xd41, 0xd44),
    (0xd4d, 0xd4d),
    (0xd62, 0xd63),
    (0xd81, 0xd81),
    (0xdca, 0xdca),
    (0xdd2, 0xdd4),
    (0xdd6, 0xdd6),
    (0xe31, 0xe31),
    (0xe34, 0xe3a),
    (0xe47, 0xe4e),
    (0xeb1, 0xeb1),
    (0xeb4, 0xebc),
    (0xec8, 0xece),
    (0xf18, 0xf19),
    (0xf35, 0xf35),
    (0xf37, 0xf37),
    (0xf39, 0xf39),
    (0xf71, 0xf7e),
    (0xf80, 0xf84),
    (0xf86, 0xf87),
    (0xf8d, 0xf97),
    (0xf99, 0xfbc),
    (0xfc6, 0xfc6),
    (0x102d, 0x1030),
    (0x1032, 0x1037),
    (0x1039, 0x103a),
    (0x103d, 0x103e),
    (0x1058, 0x1059),
    (0x105e, 0x1060),
    (0x1071, 0x1074),
    (0x1082, 0x1082),
    (0x1085, 0x1086),
    (0x108d, 0x108d),
    (0x109d, 0x109d),
    (0x135d, 0x135f),
    (0x1712, 0x1714),
    (0x1732, 0x1733),
    (0x1752, 0x1753),
    (0x1772, 0x1773),
    (0x17b4, 0x17b5),
    (0x17b7, 0x17bd),
    (0x17c6, 0x17c6),
    (0x17c9, 0x17d3),
    (0x17dd, 0x17dd),
    (0x180b, 0x180d),
    (0x180f, 0x180f),
    (0x1885, 0x1886),
    (0x18a9, 0x18a9),
    (0x1920, 0x1922),
    (0x1927, 0x1928),
    (0x1932, 0x1932),
    (0x1939, 0x193b),
    (0x1a17, 0x1a18),
    (0x1a1b, 0x1a1b),
    (0x1a56, 0x1a56),
    (0x1a58, 0x1a5e),
    (0x1a60, 0x1a60),
    (0x1a62, 0x1a62),
    (0x1a65, 0x1a6c),
    (0x1a73, 0x1a7c),
    (0x1a7f, 0x1a7f),
    (0x1ab0, 0x1abd),
    (0x1abf, 0x1ace),
    (0x1b00, 0x1b03),
    (0x1b34, 0x1b34),
    (0x1b36, 0x1b3a),
    (0x1b3c, 0x1b3c),
    (0x1b42, 0x1b42),
    (0x1b6b, 0x1b73),
    (0x1b80, 0x1b81),
    (0x1ba2, 0x1ba5),
    (0x1ba8, 0x1ba9),
    (0x1bab, 0x1bad),
    (0x1be6, 0x1be6),
    (0x1be8, 0x1be9),
    (0x1bed, 0x1bed),
    (0x1bef, 0x1bf1),
    (0x1c2c, 0x1c33),
    (0x1c36, 0x1c37),
    (0x1cd0, 0x1cd2),
    (0x1cd4, 0x1ce0),
    (0x1ce2, 0x1ce8),
    (0x1ced, 0x1ced),
    (0x1cf4, 0x1cf4),
    (0x1cf8, 0x1cf9),
    (0x1dc0, 0x1dff),
    (0x20d0, 0x20dc),
    (0x20e1, 0x20e1),
    (0x20e5, 0x20f0),
    (0x2cef, 0x2cf1),
    (0x2d7f, 0x2d7f),
    (0x2de0, 0x2dff),
    (0x302a, 0x302d),
    (0x3099, 0x309a),
    (0xa66f, 0xa66f),
    (0xa674, 0xa67d),
    (0xa69e, 0xa69f),
    (0xa6f0, 0xa6f1),
    (0xa802, 0xa802),
    (0xa806, 0xa806),
    (0xa80b, 0xa80b),
    (0xa825, 0xa826),
    (0xa82c, 0xa82c),
    (0xa8c4, 0xa8c5),
    (0xa8e0, 0xa8f1),
    (0xa8ff, 0xa8ff),
    (0xa926, 0xa92d),
    (0xa947, 0xa951),
    (0xa980, 0xa982),
    (0xa9b3, 0xa9b3),
    (0xa9b6, 0xa9b9),
    (0xa9bc, 0xa9bd),
    (0xa9e5, 0xa9e5),
    (0xaa29, 0xaa2e),
    (0xaa31, 0xaa32),
    (0xaa35, 0xaa36),
    (0xaa43, 0xaa43),
    (0xaa4c, 0xaa4c),
    (0xaa7c, 0xaa7c),
    (0xaab0, 0xaab0),
    (0xaab2, 0xaab4),
    (0xaab7, 0xaab8),
    (0xaabe, 0xaabf),
    (0xaac1, 0xaac1),
    (0xaaec, 0xaaed),
    (0xaaf6, 0xaaf6),
    (0xabe5, 0xabe5),
    (0xabe8, 0xabe8),
    (0xabed, 0xabed),
    (0xfb1e, 0xfb1e),
    (0xfe00, 0xfe0f),
    (0xfe20, 0xfe2f),
];

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn persian_alphabet_ordering() {
        // Every letter of the Persian alphabet sorts in alphabet order,
        // not code-point order (پ چ گ ژ would be misplaced by code point).
        let mut letters: Vec<String> = PERSIAN_ALPHABET
            .chars()
            .rev()
            .map(|c| c.to_string())
            .collect();
        letters.sort_by_key(|s| sort_key(Some(s)));
        let joined: String = letters.concat();
        assert_eq!(joined, PERSIAN_ALPHABET);
        assert_eq!(sort_key(Some("ا")), "200");
        assert_eq!(sort_key(Some("ب")), "201");
        assert_eq!(sort_key(Some("پ")), "202");
        assert_eq!(sort_key(Some("ی")), "231");
        // Whole words compare letter by letter.
        assert!(sort_key(Some("بابا")) < sort_key(Some("پاپا")));
        assert!(sort_key(Some("چای")) < sort_key(Some("حاجی")));
        assert!(sort_key(Some("گل")) < sort_key(Some("لاله")));
    }

    #[test]
    fn arabic_variants_fold_to_persian() {
        // Arabic ي / ك fold to Persian ی / ک.
        assert_eq!(sort_key(Some("علي")), sort_key(Some("علی")));
        assert_eq!(sort_key(Some("كتاب")), sort_key(Some("کتاب")));
        assert_eq!(sort_key(Some("ي")), "231");
        assert_eq!(sort_key(Some("ك")), "224");
        assert_eq!(search_text(Some("علي كريم")), "علی کریم");
        // ة -> ه, ى -> ی, ؤ/ئ decompose then fold.
        assert_eq!(search_text(Some("مدرسة")), "مدرسه");
        assert_eq!(search_text(Some("موسى")), "موسی");
        assert_eq!(search_text(Some("مؤمن")), "مومن");
        assert_eq!(search_text(Some("سئوال")), "سیوال");
        // آ decomposes to ا.
        assert_eq!(sort_key(Some("آب")), sort_key(Some("اب")));
        // Arabic vowel marks (harakat) are stripped.
        assert_eq!(search_text(Some("کِتاب")), "کتاب");
        assert_eq!(search_text(Some("مُحَمَّد")), "محمد");
    }

    #[test]
    fn natural_digit_ordering() {
        assert_eq!(sort_key(Some("2")), "0012");
        assert_eq!(sort_key(Some("10")), "00210");
        assert!(sort_key(Some("2")) < sort_key(Some("10")));
        assert!(sort_key(Some("Track 2")) < sort_key(Some("Track 10")));
        assert!(sort_key(Some("Track 10")) < sort_key(Some("Track 100")));
        // Leading zeros do not change the value.
        assert_eq!(sort_key(Some("007")), sort_key(Some("7")));
        assert_eq!(sort_key(Some("0")), "0010");
        // Digits sort before Latin, Latin before Persian.
        assert!(sort_key(Some("2pac")) < sort_key(Some("abc")));
        assert!(sort_key(Some("zebra")) < sort_key(Some("اب")));
    }

    #[test]
    fn persian_and_arabic_digits() {
        assert_eq!(sort_key(Some("۲")), sort_key(Some("2")));
        assert_eq!(sort_key(Some("۱۰")), sort_key(Some("10")));
        assert!(sort_key(Some("قسمت ۲")) < sort_key(Some("قسمت ۱۰")));
        assert_eq!(sort_key(Some("٢")), sort_key(Some("2"))); // Arabic-Indic
        assert_eq!(search_text(Some("قسمت ۱۲")), "قسمت 12");
    }

    #[test]
    fn leading_brackets_and_punctuation_ignored() {
        assert_eq!(sort_key(Some("[Intro]")), sort_key(Some("Intro")));
        assert_eq!(sort_key(Some("\"Hello\"")), sort_key(Some("hello")));
        assert_eq!(sort_key(Some("...Zebra")), sort_key(Some("zebra")));
        assert_eq!(sort_key(Some("(بابا)")), sort_key(Some("بابا")));
        // Internal punctuation behaves like a word separator.
        assert_eq!(sort_key(Some("a-b")), sort_key(Some("a b")));
        assert_eq!(sort_key(Some("a  b")), sort_key(Some("a b")));
        // Case-insensitive.
        assert_eq!(sort_key(Some("AbC")), sort_key(Some("aBc")));
    }

    #[test]
    fn unknown_placeholders() {
        for value in [
            None,
            Some(""),
            Some("   "),
            Some("<unknown>"),
            Some("Unknown"),
            Some("UNKNOWN ARTIST"),
            Some("unknown  album"),
            Some("نامشخص"),
            Some("خواننده نامشخص"),
            Some("خواننده\u{200c}نامشخص"),
            Some("آلبوم نامشخص"),
        ] {
            assert!(is_unknown(value), "{value:?}");
            assert_eq!(sort_key(value), UNKNOWN_KEY, "{value:?}");
        }
        assert!(!is_unknown(Some("علی")));
        assert!(!is_unknown(Some("unknowns")));
        // Unknown sorts after everything real.
        assert!(sort_key(Some("zzzz")) < sort_key(None));
        assert!(sort_key(Some("ییی")) < sort_key(Some("<unknown>")));
        // Punctuation-only titles have no key either.
        assert_eq!(sort_key(Some("!!!")), UNKNOWN_KEY);
    }

    #[test]
    fn latin_accents_fold() {
        assert_eq!(sort_key(Some("Café")), sort_key(Some("cafe")));
        assert_eq!(sort_key(Some("naïve")), sort_key(Some("naive")));
        assert_eq!(search_text(Some("Crème brûlée")), "creme brulee");
        assert_eq!(search_text(Some("Ångström")), "angstrom");
        assert_eq!(search_text(Some("Łódź")), "łodz"); // ł has no decomposition
        assert_eq!(search_text(Some("Café  del-Mar!")), "cafe del mar");
        // Greek tonos and Cyrillic accents decompose too.
        assert_eq!(search_text(Some("Αθήνα")), "αθηνα");
        assert_eq!(search_text(Some("Йошкар")), "иошкар");
    }

    #[test]
    fn zwnj_and_tatweel_become_spaces() {
        assert_eq!(search_text(Some("می\u{200c}خواهم")), "می خواهم");
        assert_eq!(
            sort_key(Some("می\u{200c}خواهم")),
            sort_key(Some("می خواهم"))
        );
        assert_eq!(search_text(Some("کت\u{640}\u{640}اب")), "کت اب");
    }

    #[test]
    fn mixed_scripts_and_other_letters() {
        // Latin prefix, then Persian, in one title.
        assert!(sort_key(Some("Live اجرای زنده")) < sort_key(Some("Live ب")));
        assert_eq!(
            sort_key(Some("A1")),
            format!("{}{}", sort_key(Some("a")), sort_key(Some("1")))
        );
        // Other scripts: stable code-point order after Persian.
        assert!(sort_key(Some("ی")) < sort_key(Some("α")));
        assert_eq!(sort_key(Some("α")), "30003b1");
        assert!(sort_key(Some("α")) < sort_key(Some("ω")));
    }

    #[test]
    fn album_artist_folder_and_file_keys() {
        assert_eq!(
            album_artist_key(Some("داریوش"), Some("ابی")),
            sort_key(Some("داریوش"))
        );
        assert_eq!(album_artist_key(None, Some("ابی")), sort_key(Some("ابی")));
        assert_eq!(
            album_artist_key(Some("<unknown>"), Some("ابی")),
            sort_key(Some("ابی"))
        );
        assert_eq!(
            album_artist_key(Some("  "), Some("ابی")),
            sort_key(Some("ابی"))
        );
        assert_eq!(album_artist_key(None, None), UNKNOWN_KEY);

        // Folder name first, full path breaks ties.
        assert!(folder_key(Some("/music/ب")) < folder_key(Some("/music/پ")));
        assert!(folder_key(Some("/a/Album 2")) < folder_key(Some("/a/Album 10")));
        assert!(folder_key(Some("/a/Same")) < folder_key(Some("/b/Same")));
        assert_eq!(folder_key(None), UNKNOWN_KEY);
        assert_eq!(folder_key(Some("  ")), UNKNOWN_KEY);
        assert_eq!(
            folder_key(Some("/music/Album/")),
            folder_key(Some("/music/Album"))
        );

        assert_eq!(
            file_name_key(Some("/music/x/Track 2.mp3")),
            sort_key(Some("Track 2.mp3"))
        );
        assert!(file_name_key(Some("/z/Track 2.mp3")) < file_name_key(Some("/a/Track 10.mp3")));
        assert_eq!(
            file_name_key(Some("C:\\music\\آهنگ ۱.mp3")),
            sort_key(Some("آهنگ ۱.mp3"))
        );
        assert_eq!(file_name_key(None), UNKNOWN_KEY);
    }

    #[test]
    fn search_rank_tiers() {
        let candidates: Vec<String> = [
            "xhello",      // substring
            "hello world", // prefix, longer remainder
            "say hello",   // word-prefix
            "hello",       // exact
            "hellos",      // prefix, short remainder
            "h e l l o",   // subsequence fuzzy
            "goodbye",     // no match
        ]
        .iter()
        .map(|s| s.to_string())
        .collect();
        let ranked = search_rank("hello", &candidates);
        let order: Vec<usize> = ranked.iter().map(|(i, _)| *i).collect();
        assert_eq!(order, vec![3, 4, 1, 2, 0, 5]);
        assert_eq!(ranked[0].1, 1000);
        assert!(ranked.iter().all(|(_, s)| *s > 0));
        // Deterministic tie-break by index.
        let ties: Vec<String> = vec!["hello aa".into(), "hello b".into(), "hello aa".into()];
        let ranked = search_rank("hello", &ties);
        assert_eq!(
            ranked.iter().map(|(i, _)| *i).collect::<Vec<_>>(),
            vec![1, 0, 2]
        );
        // Empty / punctuation-only query matches nothing.
        assert!(search_rank("", &candidates).is_empty());
        assert!(search_rank("!!!", &candidates).is_empty());
        assert!(search_rank("hello", &[]).is_empty());
    }

    #[test]
    fn search_rank_persian() {
        let candidates: Vec<String> = ["علی رضایی", "رضا علی", "علی", "محمد علی زاده", "حسن"]
            .iter()
            .map(|s| s.to_string())
            .collect();
        // Arabic ي in the query folds to Persian ی.
        let ranked = search_rank("علي", &candidates);
        let order: Vec<usize> = ranked.iter().map(|(i, _)| *i).collect();
        assert_eq!(order, vec![2, 0, 1, 3]);
        // Multi-word query matches reordered words.
        let ranked = search_rank("علی رضا", &candidates);
        let order: Vec<usize> = ranked.iter().map(|(i, _)| *i).collect();
        assert_eq!(order[0], 0); // prefix phrase
        assert!(order.contains(&1)); // reordered words still found
                                     // Accent/case-insensitive Latin.
        let ranked = search_rank("CAFE", &["Café del Mar".to_string()]);
        assert_eq!(ranked.len(), 1);
    }

    #[test]
    fn search_rank_caps() {
        // Candidates past 20,000 are not considered.
        let mut candidates: Vec<String> = (0..20_000).map(|_| "zzz".to_string()).collect();
        candidates.push("hello".to_string());
        assert!(search_rank("hello", &candidates).is_empty());
        // Over-long query/candidate do not panic.
        let long_query = "a".repeat(10_000);
        let long_candidate = vec!["a".repeat(10_000)];
        let ranked = search_rank(&long_query, &long_candidate);
        assert_eq!(ranked.len(), 1);
    }
}
