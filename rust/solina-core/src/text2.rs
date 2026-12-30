//! Bounded Rust text engine, part 2: script detection + romanization,
//! TTML -> enhanced-LRC conversion, and lyrics search match scoring.
//!
//! Faithful port of the Kotlin logic in:
//! - `utils/LyricsUtils.kt` (`MultiLangRomanizer`: script detection,
//!   `romanizeCyrillic` incl. ru/uk/sr/bg/be/ky/mk detection + maps,
//!   `romanizeKorean` Hangul decomposition, `romanizeHindi`,
//!   `romanizePunjabi`),
//! - `utils/TtmlLyricsParser.kt` (`parseToEnhancedLrc`),
//! - `data/repository/LyricsRepositoryImpl.kt` (`titleMatchScore`,
//!   `artistMatchScore`, `normalizeForMatch`, qualifier/variant handling).
//!
//! Deliberately NOT ported (dictionary-backed in Kotlin, no external
//! crates here): Japanese (Kuromoji) and Chinese (Pinyin4j) romanization.
//! [`detect_script`] still reports them and [`romanize_line`] returns
//! `None` for them, so the Kotlin side keeps its fallback. Arabic/Persian
//! is detected (script 7) but not romanized, matching Kotlin, which has
//! no Arabic romanizer either.
//!
//! Other documented approximations vs. Kotlin:
//! - `normalize_for_match` folds Latin diacritics with a built-in table
//!   instead of NFD + `\p{Mn}` stripping; Hangul/kana are not decomposed.
//! - The TTML parser is a small bounded XML reader, not a full DOM:
//!   namespaces are resolved for `ttm:agent`/`ttm:role` (an undeclared
//!   `ttm:` prefix is accepted leniently), entities are the five XML
//!   built-ins plus numeric references, and DOCTYPE/ENTITY declarations
//!   are refused up front exactly like Kotlin.
//! - Match scoring uses the AUTOMATIC thresholds and has no duration /
//!   synced / file-name inputs (not in this API); a Kotlin `null`
//!   (rejected candidate) is `-1` here. Romanized title/artist matching
//!   additionally covers Cyrillic/Hindi/Punjabi via [`romanize_line`]
//!   (Kotlin's `romanizeForMatch` only had ja/zh/ko; ja/zh fall back to
//!   the raw text here).
//!
//! No external crates. Nothing here unwraps/expects/panics on untrusted
//! input; every entry point caps its input size.

/// Input cap for [`romanize_line`] (bytes). Longer lines return `None`
/// so the caller can fall back to the Kotlin romanizer.
const MAX_ROMANIZE_BYTES: usize = 32 * 1024;
/// Input cap for [`ttml_to_lrc`] (bytes): 2 MiB.
const MAX_TTML_BYTES: usize = 2 * 1024 * 1024;
/// Paragraph cap, same as Kotlin's `MAX_TTML_PARAGRAPHS`.
const MAX_TTML_PARAGRAPHS: usize = 5_000;
/// XML nesting cap for the TTML reader (real TTML nests ~6 deep).
const MAX_XML_DEPTH: usize = 128;
/// Per-input character cap for [`lyrics_match_score`] (truncates).
const MAX_MATCH_CHARS: usize = 1_024;

// ---------------------------------------------------------------------------
// Script detection
// ---------------------------------------------------------------------------

/// Detects the dominant script that needs romanization, in the same
/// priority order as Kotlin's `romanizeLine` dispatch:
/// 0 = none/Latin, 1 = Japanese (kana), 2 = Korean, 3 = Hindi
/// (Devanagari), 4 = Punjabi (Gurmukhi), 5 = Cyrillic, 6 = Chinese
/// (Han), 7 = Arabic/Persian.
///
/// Priority is Japanese > Chinese > Korean > Hindi > Punjabi > Cyrillic
/// > Arabic, so a Japanese line mixing kanji and kana reports 1, while a
/// Han-only line reports 6 (Kotlin needs whole-lyrics kana context to
/// call Han Japanese; that context is not in this API).
pub fn detect_script(text: &str) -> u8 {
    let (mut kana, mut han, mut hangul, mut deva, mut gurm, mut cyr, mut arab) =
        (false, false, false, false, false, false, false);
    for c in text.chars() {
        match c {
            '\u{3040}'..='\u{309F}' | '\u{30A0}'..='\u{30FF}' => kana = true,
            '\u{4E00}'..='\u{9FFF}' => han = true,
            '\u{AC00}'..='\u{D7A3}' => hangul = true,
            '\u{0900}'..='\u{097F}' => deva = true,
            '\u{0A00}'..='\u{0A7F}' => gurm = true,
            '\u{0400}'..='\u{04FF}' => cyr = true,
            '\u{0600}'..='\u{06FF}'
            | '\u{0750}'..='\u{077F}'
            | '\u{08A0}'..='\u{08FF}'
            | '\u{FB50}'..='\u{FDFF}'
            | '\u{FE70}'..='\u{FEFF}' => arab = true,
            _ => {}
        }
    }
    if kana {
        1
    } else if han {
        6
    } else if hangul {
        2
    } else if deva {
        3
    } else if gurm {
        4
    } else if cyr {
        5
    } else if arab {
        7
    } else {
        0
    }
}

/// Kotlin `isScriptThatNeedsRomanization` (no Arabic: it never romanizes).
fn needs_romanization(text: &str) -> bool {
    matches!(detect_script(text), 1..=6)
}

// ---------------------------------------------------------------------------
// Romanization
// ---------------------------------------------------------------------------

/// Romanizes one lyric line, or returns `None` when its script needs no
/// romanization here (Latin, Japanese, Chinese, Arabic/Persian) or the
/// result would be empty. Cyrillic (with ru/uk/sr/bg/be/ky/mk language
/// detection), Korean, Hindi and Punjabi are ported from Kotlin,
/// including its quirks (no inherent vowel in Hindi/Punjabi, `ъ`/`ь`
/// handling in the word processor, first letter capitalized, trimmed).
pub fn romanize_line(text: &str) -> Option<String> {
    if text.len() > MAX_ROMANIZE_BYTES {
        return None;
    }
    let romanized = match detect_script(text) {
        2 => Some(romanize_korean(text)),
        3 => Some(romanize_indic(text, DEVANAGARI_MAP, false)),
        4 => Some(romanize_indic(text, GURMUKHI_MAP, true)),
        5 => romanize_cyrillic(text),
        _ => None,
    }?;
    // Kotlin: capitalizeFirstLetter().trim().takeIf { it.isNotEmpty() }
    let mut chars = romanized.chars();
    let capitalized = match chars.next() {
        Some(first) => first.to_uppercase().collect::<String>() + chars.as_str(),
        None => romanized,
    };
    let trimmed = capitalized.trim();
    if trimmed.is_empty() {
        None
    } else {
        Some(trimmed.to_string())
    }
}

fn map_get<'a>(map: &[(&str, &'a str)], key: &str) -> Option<&'a str> {
    map.binary_search_by(|(k, _)| (*k).cmp(key))
        .ok()
        .map(|i| map[i].1)
}

/// Korean: Hangul syllable decomposition (cho/jung/jong) with the
/// final-consonant context table, exactly as Kotlin's `romanizeKorean`.
/// The previous syllable's final is emitted when the next syllable (and
/// its initial) is known, so liaison/assimilation rules apply.
fn romanize_korean(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut prev_final: Option<usize> = None; // jong index 1..=27
    for c in text.chars() {
        if ('\u{AC00}'..='\u{D7A3}').contains(&c) {
            let idx = c as usize - 0xAC00;
            let cho = idx / (21 * 28);
            let jung = (idx % (21 * 28)) / 28;
            let jong = idx % 28;
            if let Some(prev) = prev_final.take() {
                out.push_str(jong_roman(prev, Some(cho)));
            }
            out.push_str(HANGUL_CHO[cho]);
            out.push_str(HANGUL_JUNG[jung]);
            prev_final = if jong == 0 { None } else { Some(jong) };
        } else {
            if let Some(prev) = prev_final.take() {
                out.push_str(jong_roman(prev, None));
            }
            out.push(c);
        }
    }
    if let Some(prev) = prev_final {
        out.push_str(jong_roman(prev, None));
    }
    out
}

fn jong_roman(jong: usize, next_cho: Option<usize>) -> &'static str {
    if let Some(cho) = next_cho {
        if let Ok(i) = HANGUL_JONG_CTX
            .binary_search_by(|(j, c, _)| (*j as usize, *c as usize).cmp(&(jong, cho)))
        {
            return HANGUL_JONG_CTX[i].2;
        }
    }
    HANGUL_JONG[jong]
}

/// Hindi/Punjabi: greedy two-char (conjunct/nukta) then one-char map
/// lookup, unmapped chars pass through. Punjabi additionally handles
/// addak (U+0A71), which geminates the following consonant.
fn romanize_indic(text: &str, map: &[(&str, &str)], punjabi: bool) -> String {
    let chars: Vec<char> = text.chars().collect();
    let mut out = String::with_capacity(text.len());
    let mut i = 0;
    while i < chars.len() {
        if punjabi && chars[i] == '\u{0A71}' {
            if i + 1 < chars.len() {
                let next: String = chars[i + 1..i + 2].iter().collect();
                if let Some(mapped) = map_get(map, &next) {
                    if let Some(first) = mapped.chars().next() {
                        out.push(first);
                    }
                }
            }
            i += 1;
            continue;
        }
        if i + 1 < chars.len() {
            let two: String = chars[i..i + 2].iter().collect();
            if let Some(mapped) = map_get(map, &two) {
                out.push_str(mapped);
                i += 2;
                continue;
            }
        }
        let one: String = chars[i..i + 1].iter().collect();
        match map_get(map, &one) {
            Some(mapped) => out.push_str(mapped),
            None => out.push(chars[i]),
        }
        i += 1;
    }
    out
}

// --- Cyrillic ---------------------------------------------------------------

#[derive(Clone, Copy, PartialEq, Eq)]
enum CyrillicLang {
    Russian,
    Ukrainian,
    Serbian,
    Bulgarian,
    Belarusian,
    Kyrgyz,
    Macedonian,
    General,
}

/// Kotlin language check: at least one letter from the language's set,
/// and every Cyrillic char in the text belongs to that set. Checked in
/// Kotlin's order (ru, uk, sr, bg, be, ky, mk), which makes Bulgarian
/// effectively unreachable (its letters are a subset of Russian's) —
/// kept faithful.
fn cyrillic_lang_is(text: &str, letters: &str) -> bool {
    let mut any = false;
    for c in text.chars() {
        if ('\u{0400}'..='\u{04FF}').contains(&c) {
            if letters.contains(c) {
                any = true;
            } else {
                return false;
            }
        }
    }
    any
}

fn romanize_cyrillic(text: &str) -> Option<String> {
    let cyrillic: Vec<char> = text
        .chars()
        .filter(|c| ('\u{0400}'..='\u{04FF}').contains(c))
        .collect();
    if cyrillic.is_empty() || (cyrillic.len() == 1 && (cyrillic[0] == 'е' || cyrillic[0] == 'Е'))
    {
        return None;
    }
    let lang = if cyrillic_lang_is(text, CYR_RUSSIAN_LETTERS) {
        CyrillicLang::Russian
    } else if cyrillic_lang_is(text, CYR_UKRAINIAN_LETTERS) {
        CyrillicLang::Ukrainian
    } else if cyrillic_lang_is(text, CYR_SERBIAN_LETTERS) {
        CyrillicLang::Serbian
    } else if cyrillic_lang_is(text, CYR_BULGARIAN_LETTERS) {
        CyrillicLang::Bulgarian
    } else if cyrillic_lang_is(text, CYR_BELARUSIAN_LETTERS) {
        CyrillicLang::Belarusian
    } else if cyrillic_lang_is(text, CYR_KYRGYZ_LETTERS) {
        CyrillicLang::Kyrgyz
    } else if cyrillic_lang_is(text, CYR_MACEDONIAN_LETTERS) {
        CyrillicLang::Macedonian
    } else {
        CyrillicLang::General
    };
    Some(match lang {
        CyrillicLang::Ukrainian => process_ukrainian(text),
        CyrillicLang::Belarusian => process_belarusian(text),
        _ => process_cyrillic_word_by_word(
            text,
            match lang {
                CyrillicLang::Russian => CYRILLIC_RUSSIAN_MAP,
                CyrillicLang::Serbian => CYRILLIC_SERBIAN_MAP,
                CyrillicLang::Bulgarian => CYRILLIC_BULGARIAN_MAP,
                CyrillicLang::Kyrgyz => CYRILLIC_KYRGYZ_MAP,
                CyrillicLang::Macedonian => CYRILLIC_MACEDONIAN_MAP,
                _ => &[],
            },
            lang == CyrillicLang::Russian,
        ),
    })
}

/// Kotlin word split: separators are single whitespace / `.,!?;` chars,
/// kept as their own tokens; everything else runs together as a word.
enum CyrToken {
    Sep(char),
    Word(Vec<char>),
}

fn cyrillic_tokens(text: &str) -> Vec<CyrToken> {
    let mut tokens = Vec::new();
    let mut word: Vec<char> = Vec::new();
    for c in text.chars() {
        if matches!(
            c,
            ' ' | '\t' | '\n' | '\u{0B}' | '\u{0C}' | '\r' | '.' | ',' | '!' | '?' | ';'
        ) {
            if !word.is_empty() {
                tokens.push(CyrToken::Word(std::mem::take(&mut word)));
            }
            tokens.push(CyrToken::Sep(c));
        } else {
            word.push(c);
        }
    }
    if !word.is_empty() {
        tokens.push(CyrToken::Word(word));
    }
    tokens
}

fn cyrillic_char(map: &[(&str, &str)], c: char) -> String {
    let key = c.to_string();
    map_get(map, &key)
        .or_else(|| map_get(CYRILLIC_GENERAL_MAP, &key))
        .map(str::to_string)
        .unwrap_or(key)
}

/// Port of `processCyrillicWordByWord` (Russian/Serbian/Bulgarian/
/// Kyrgyz/Macedonian/general). Note it intercepts `ъ` (dropped) and `ь`
/// (palatalizes the previous output) before any map lookup, so e.g. the
/// Bulgarian map's `ъ -> a` / `ь -> y` entries never fire — faithful.
fn process_cyrillic_word_by_word(
    text: &str,
    specific: &[(&str, &str)],
    is_russian: bool,
) -> String {
    let mut out = String::with_capacity(text.len());
    for token in cyrillic_tokens(text) {
        let word = match token {
            CyrToken::Sep(c) => {
                out.push(c);
                continue;
            }
            CyrToken::Word(w) => w,
        };
        let mut i = 0;
        while i < word.len() {
            let c = word[i];
            if c == 'ъ' || c == 'Ъ' {
                i += 1;
                continue;
            }
            if c == 'ь' || c == 'Ь' {
                // Palatalize what was just emitted (lowercase endings
                // only, as in Kotlin).
                for (suffix, replacement) in [
                    ("t", "tʲ"),
                    ("d", "dʲ"),
                    ("n", "ny"),
                    ("l", "ly"),
                    ("s", "sy"),
                    ("z", "zy"),
                    ("r", "ry"),
                    ("p", "py"),
                    ("b", "by"),
                    ("m", "my"),
                    ("v", "vy"),
                    ("f", "fy"),
                    ("k", "ky"),
                    ("g", "gy"),
                    ("kh", "khy"),
                ] {
                    if out.ends_with(suffix) {
                        out.truncate(out.len() - suffix.len());
                        out.push_str(replacement);
                        break;
                    }
                }
                i += 1;
                continue;
            }
            if is_russian && (c == 'е' || c == 'Е') {
                let prev = if i == 0 { None } else { Some(word[i - 1]) };
                let after_vowel_or_start = match prev {
                    None => true,
                    Some(p) => {
                        p.is_whitespace()
                            || "аеёиоуыэюяАЕЁИОУЫЭЮЯ".contains(p)
                            || matches!(p, 'ь' | 'ъ' | 'Ь' | 'Ъ')
                    }
                };
                out.push_str(match (after_vowel_or_start, c.is_uppercase()) {
                    (true, true) => "Ye",
                    (true, false) => "ye",
                    (false, true) => "E",
                    (false, false) => "e",
                });
                i += 1;
                continue;
            }
            if c == 'ё' || c == 'Ё' {
                out.push_str(if c.is_uppercase() { "Yo" } else { "yo" });
                i += 1;
                continue;
            }
            // Multi-char specific entries (Russian ого/его -> ovo/evo).
            let mut consumed = false;
            for len in [3usize, 2] {
                if i + len <= word.len() {
                    let key: String = word[i..i + len].iter().collect();
                    if let Some(mapped) = map_get(specific, &key) {
                        out.push_str(mapped);
                        i += len;
                        consumed = true;
                        break;
                    }
                }
            }
            if !consumed {
                out.push_str(&cyrillic_char(specific, c));
                i += 1;
            }
        }
    }
    out
}

/// Port of `processUkrainian`: `ю`/`я` after a consonant letter become
/// `iu`/`ia`; no `ъ`/`ь` interception (they go through the maps).
fn process_ukrainian(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for token in cyrillic_tokens(text) {
        let word = match token {
            CyrToken::Sep(c) => {
                out.push(c);
                continue;
            }
            CyrToken::Word(w) => w,
        };
        for (i, &c) in word.iter().enumerate() {
            let after_consonant = i > 0
                && word[i - 1].is_alphabetic()
                && !"АаЕеЄєИиІіЇїОоУуЮюЯяЫыЭэ".contains(word[i - 1]);
            if after_consonant && matches!(c, 'Ю' | 'ю' | 'Я' | 'я') {
                out.push_str(match c {
                    'Ю' => "Iu",
                    'ю' => "iu",
                    'Я' => "Ia",
                    _ => "ia",
                });
            } else {
                out.push_str(&cyrillic_char(CYRILLIC_UKRAINIAN_MAP, c));
            }
        }
    }
    out
}

/// Port of `processBelarusian`: word-initial `е`/`Е` become `ye`/`Ye`.
fn process_belarusian(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for token in cyrillic_tokens(text) {
        let word = match token {
            CyrToken::Sep(c) => {
                out.push(c);
                continue;
            }
            CyrToken::Word(w) => w,
        };
        for (i, &c) in word.iter().enumerate() {
            if (c == 'е' || c == 'Е') && (i == 0 || word[i - 1].is_whitespace()) {
                out.push_str(if c == 'е' { "ye" } else { "Ye" });
            } else {
                out.push_str(&cyrillic_char(CYRILLIC_BELARUSIAN_MAP, c));
            }
        }
    }
    out
}

// --- Romanization tables (generated from LyricsUtils.kt maps) --------------

static HANGUL_CHO: &[&str] = &[
    "g", "kk", "n", "d", "tt", "r", "m", "b", "pp", "s", "ss", "", "j", "jj", "ch", "k", "t", "p",
    "h",
];
static HANGUL_JUNG: &[&str] = &[
    "a", "ae", "ya", "yae", "eo", "e", "yeo", "ye", "o", "wa", "wae", "oe", "yo", "u", "wo", "we",
    "wi", "yu", "eu", "eui", "i",
];
static HANGUL_JONG: &[&str] = &[
    "", "k", "kk", "k", "n", "n", "n", "t", "l", "k", "m", "p", "t", "t", "p", "l", "m", "p", "p",
    "t", "t", "ng", "t", "t", "k", "t", "p", "t",
];
static HANGUL_JONG_CTX: &[(u8, u8, &str)] = &[
    (1, 2, "ngn"),
    (1, 5, "ngn"),
    (1, 6, "ngm"),
    (1, 11, "g"),
    (1, 18, "kh"),
    (2, 2, "ngn"),
    (2, 5, "ngn"),
    (2, 6, "ngm"),
    (2, 11, "kg"),
    (2, 18, "kh"),
    (3, 2, "ngn"),
    (3, 5, "ngn"),
    (3, 6, "ngm"),
    (3, 11, "ks"),
    (3, 18, "kch"),
    (4, 5, "ll"),
    (5, 2, "nn"),
    (5, 5, "nn"),
    (5, 6, "nm"),
    (5, 11, "nj"),
    (6, 5, "nn"),
    (6, 11, "nh"),
    (7, 2, "nn"),
    (7, 5, "nn"),
    (7, 6, "nm"),
    (7, 11, "d"),
    (7, 18, "th"),
    (8, 2, "ll"),
    (8, 5, "ll"),
    (8, 11, "r"),
    (9, 2, "ngn"),
    (9, 5, "ngn"),
    (9, 6, "ngm"),
    (9, 11, "lg"),
    (9, 18, "lkh"),
    (10, 2, "mn"),
    (10, 5, "mn"),
    (10, 6, "mm"),
    (10, 11, "lm"),
    (10, 18, "lmh"),
    (11, 2, "mn"),
    (11, 5, "mn"),
    (11, 6, "mm"),
    (11, 11, "lb"),
    (11, 18, "lph"),
    (12, 2, "nn"),
    (12, 5, "nn"),
    (12, 6, "nm"),
    (12, 11, "ls"),
    (12, 18, "lsh"),
    (13, 2, "nn"),
    (13, 5, "nn"),
    (13, 6, "nm"),
    (13, 11, "lt"),
    (13, 18, "lth"),
    (14, 2, "mn"),
    (14, 5, "mn"),
    (14, 6, "mm"),
    (14, 11, "lp"),
    (14, 18, "lph"),
    (15, 2, "ll"),
    (15, 5, "ll"),
    (15, 6, "lm"),
    (15, 11, "lh"),
    (15, 18, "lh"),
    (16, 5, "mn"),
    (17, 2, "mn"),
    (17, 5, "mn"),
    (17, 6, "mm"),
    (17, 11, "b"),
    (17, 18, "ph"),
    (18, 2, "mn"),
    (18, 5, "mn"),
    (18, 6, "mm"),
    (18, 11, "ps"),
    (18, 18, "psh"),
    (19, 2, "nn"),
    (19, 5, "nn"),
    (19, 6, "nm"),
    (19, 11, "s"),
    (19, 18, "sh"),
    (20, 2, "tn"),
    (20, 5, "tn"),
    (20, 6, "nm"),
    (20, 11, "ss"),
    (20, 18, "th"),
    (22, 2, "nn"),
    (22, 5, "nn"),
    (22, 6, "nm"),
    (22, 11, "j"),
    (22, 18, "ch"),
    (23, 2, "nn"),
    (23, 5, "nn"),
    (23, 6, "nm"),
    (23, 11, "ch"),
    (23, 18, "ch"),
    (24, 2, "ngn"),
    (24, 5, "ngn"),
    (24, 6, "ngm"),
    (24, 11, "k"),
    (24, 18, "kh"),
    (25, 2, "nn"),
    (25, 5, "nn"),
    (25, 6, "nm"),
    (25, 11, "t"),
    (25, 18, "th"),
    (26, 2, "mn"),
    (26, 5, "mn"),
    (26, 6, "mm"),
    (26, 11, "p"),
    (26, 18, "ph"),
    (27, 0, "k"),
    (27, 2, "nn"),
    (27, 5, "nn"),
    (27, 6, "mm"),
    (27, 11, "h"),
    (27, 18, "t"),
];
static DEVANAGARI_MAP: &[(&str, &str)] = &[
    ("ँ", "n"),
    ("ं", "n"),
    ("ः", "h"),
    ("अ", "a"),
    ("आ", "aa"),
    ("इ", "i"),
    ("ई", "ee"),
    ("उ", "u"),
    ("ऊ", "oo"),
    ("ऋ", "ri"),
    ("ए", "e"),
    ("ऐ", "ai"),
    ("ओ", "o"),
    ("औ", "au"),
    ("क", "k"),
    ("क़", "q"),
    ("क्ष", "ksh"),
    ("ख", "kh"),
    ("ख़", "kh"),
    ("ग", "g"),
    ("ग़", "g"),
    ("घ", "gh"),
    ("ङ", "ng"),
    ("च", "ch"),
    ("छ", "chh"),
    ("ज", "j"),
    ("ज़", "z"),
    ("ज्ञ", "gy"),
    ("झ", "jh"),
    ("ञ", "ny"),
    ("ट", "t"),
    ("ठ", "th"),
    ("ड", "d"),
    ("ड़", "r"),
    ("ढ", "dh"),
    ("ढ़", "rh"),
    ("ण", "n"),
    ("त", "t"),
    ("त्र", "tr"),
    ("थ", "th"),
    ("द", "d"),
    ("ध", "dh"),
    ("न", "n"),
    ("प", "p"),
    ("फ", "ph"),
    ("फ़", "f"),
    ("ब", "b"),
    ("भ", "bh"),
    ("म", "m"),
    ("य", "y"),
    ("य़", "y"),
    ("र", "r"),
    ("ल", "l"),
    ("व", "v"),
    ("श", "sh"),
    ("श्र", "shr"),
    ("ष", "sh"),
    ("स", "s"),
    ("ह", "h"),
    ("़", ""),
    ("ऽ", ""),
    ("ा", "aa"),
    ("ि", "i"),
    ("ी", "ee"),
    ("ु", "u"),
    ("ू", "oo"),
    ("ृ", "ri"),
    ("े", "e"),
    ("ै", "ai"),
    ("ो", "o"),
    ("ौ", "au"),
    ("्", ""),
    ("ॐ", "Om"),
    ("०", "0"),
    ("१", "1"),
    ("२", "2"),
    ("३", "3"),
    ("४", "4"),
    ("५", "5"),
    ("६", "6"),
    ("७", "7"),
    ("८", "8"),
    ("९", "9"),
];
static GURMUKHI_MAP: &[(&str, &str)] = &[
    ("ਂ", "n"),
    ("ਅ", "a"),
    ("ਕ", "k"),
    ("ਖ", "kh"),
    ("ਖ਼", "kh"),
    ("ਗ", "g"),
    ("ਗ਼", "g"),
    ("ਘ", "gh"),
    ("ਙ", "ng"),
    ("ਚ", "ch"),
    ("ਛ", "chh"),
    ("ਜ", "j"),
    ("ਜ਼", "z"),
    ("ਝ", "jh"),
    ("ਞ", "ny"),
    ("ਟ", "t"),
    ("ਠ", "th"),
    ("ਡ", "d"),
    ("ਢ", "dh"),
    ("ਣ", "n"),
    ("ਤ", "t"),
    ("ਥ", "th"),
    ("ਦ", "d"),
    ("ਧ", "dh"),
    ("ਨ", "n"),
    ("ਪ", "p"),
    ("ਫ", "ph"),
    ("ਫ਼", "f"),
    ("ਬ", "b"),
    ("ਭ", "bh"),
    ("ਮ", "m"),
    ("ਯ", "y"),
    ("ਰ", "r"),
    ("ਲ", "l"),
    ("ਲ਼", "l"),
    ("ਵ", "v"),
    ("ਸ", "s"),
    ("ਸ਼", "sh"),
    ("ਹ", "h"),
    ("਼", ""),
    ("ਾ", "aa"),
    ("ਿ", "i"),
    ("ੀ", "ee"),
    ("ੁ", "u"),
    ("ੂ", "oo"),
    ("ੇ", "e"),
    ("ੈ", "ai"),
    ("ੋ", "o"),
    ("ੌ", "au"),
    ("੍", ""),
    ("ੜ", "r"),
    ("੦", "0"),
    ("੧", "1"),
    ("੨", "2"),
    ("੩", "3"),
    ("੪", "4"),
    ("੫", "5"),
    ("੬", "6"),
    ("੭", "7"),
    ("੮", "8"),
    ("੯", "9"),
    ("ੰ", "n"),
    ("ੱ", ""),
    ("ੲ", "e"),
    ("ੳ", "o"),
    ("ੴ", "Ek Onkar"),
];
static CYRILLIC_GENERAL_MAP: &[(&str, &str)] = &[
    ("Ё", "Yo"),
    ("Ђ", "Đ"),
    ("Ѓ", "Ǵ"),
    ("Є", "Ye"),
    ("Ѕ", "Dz"),
    ("І", "I"),
    ("Ї", "Yi"),
    ("Ј", "Y"),
    ("Љ", "Ly"),
    ("Њ", "Ny"),
    ("Ћ", "Ć"),
    ("Ў", "Ŭ"),
    ("Џ", "Dž"),
    ("А", "A"),
    ("Б", "B"),
    ("В", "V"),
    ("Г", "G"),
    ("Д", "D"),
    ("Е", "E"),
    ("Ж", "Zh"),
    ("З", "Z"),
    ("И", "I"),
    ("Й", "Y"),
    ("К", "K"),
    ("Л", "L"),
    ("М", "M"),
    ("Н", "N"),
    ("О", "O"),
    ("П", "P"),
    ("Р", "R"),
    ("С", "S"),
    ("Т", "T"),
    ("У", "U"),
    ("Ф", "F"),
    ("Х", "Kh"),
    ("Ц", "Ts"),
    ("Ч", "Ch"),
    ("Ш", "Sh"),
    ("Щ", "Shch"),
    ("Ъ", "ʺ"),
    ("Ы", "Y"),
    ("Ь", "ʹ"),
    ("Э", "E"),
    ("Ю", "Yu"),
    ("Я", "Ya"),
    ("а", "a"),
    ("б", "b"),
    ("в", "v"),
    ("г", "g"),
    ("д", "d"),
    ("е", "e"),
    ("ж", "zh"),
    ("з", "z"),
    ("и", "i"),
    ("й", "y"),
    ("к", "k"),
    ("л", "l"),
    ("м", "m"),
    ("н", "n"),
    ("о", "o"),
    ("п", "p"),
    ("р", "r"),
    ("с", "s"),
    ("т", "t"),
    ("у", "u"),
    ("ф", "f"),
    ("х", "kh"),
    ("ц", "ts"),
    ("ч", "ch"),
    ("ш", "sh"),
    ("щ", "shch"),
    ("ъ", "ʺ"),
    ("ы", "y"),
    ("ь", "ʹ"),
    ("э", "e"),
    ("ю", "yu"),
    ("я", "ya"),
    ("ё", "yo"),
    ("ђ", "đ"),
    ("ѓ", "ǵ"),
    ("є", "ye"),
    ("ѕ", "dz"),
    ("і", "i"),
    ("ї", "yi"),
    ("ј", "y"),
    ("љ", "ly"),
    ("њ", "ny"),
    ("ћ", "ć"),
    ("ў", "ŭ"),
    ("џ", "dž"),
    ("Ґ", "G"),
    ("ґ", "g"),
];
static CYRILLIC_RUSSIAN_MAP: &[(&str, &str)] = &[
    ("Его", "Evo"),
    ("Ого", "Ovo"),
    ("его", "evo"),
    ("ого", "ovo"),
];
static CYRILLIC_UKRAINIAN_MAP: &[(&str, &str)] = &[
    ("Є", "Ye"),
    ("І", "I"),
    ("Ї", "Yi"),
    ("Г", "H"),
    ("г", "h"),
    ("є", "ye"),
    ("і", "i"),
    ("ї", "yi"),
    ("Ґ", "G"),
    ("ґ", "g"),
];
static CYRILLIC_SERBIAN_MAP: &[(&str, &str)] = &[
    ("Љ", "Lj"),
    ("Њ", "Nj"),
    ("Џ", "Dž"),
    ("Ж", "Ž"),
    ("Х", "H"),
    ("Ц", "C"),
    ("Ч", "Č"),
    ("Ш", "Š"),
    ("ж", "ž"),
    ("х", "h"),
    ("ц", "c"),
    ("ч", "č"),
    ("ш", "š"),
    ("љ", "lj"),
    ("њ", "nj"),
    ("џ", "dž"),
];
static CYRILLIC_BULGARIAN_MAP: &[(&str, &str)] = &[
    ("Ж", "Zh"),
    ("Ц", "Ts"),
    ("Ч", "Ch"),
    ("Ш", "Sh"),
    ("Щ", "Sht"),
    ("Ъ", "A"),
    ("Ь", "Y"),
    ("Ю", "Yu"),
    ("Я", "Ya"),
    ("ж", "zh"),
    ("ц", "ts"),
    ("ч", "ch"),
    ("ш", "sh"),
    ("щ", "sht"),
    ("ъ", "a"),
    ("ь", "y"),
    ("ю", "yu"),
    ("я", "ya"),
];
static CYRILLIC_BELARUSIAN_MAP: &[(&str, &str)] = &[("Ў", "W"), ("Г", "H"), ("г", "h"), ("ў", "w")];
static CYRILLIC_KYRGYZ_MAP: &[(&str, &str)] = &[("Ы", "Y"), ("ы", "y"), ("Ү", "Ü"), ("ү", "ü")];
static CYRILLIC_MACEDONIAN_MAP: &[(&str, &str)] = &[
    ("Ѓ", "Gj"),
    ("Ѕ", "Dz"),
    ("Ј", "J"),
    ("Љ", "Lj"),
    ("Њ", "Nj"),
    ("Ќ", "Kj"),
    ("Џ", "Dž"),
    ("Ж", "Zh"),
    ("И", "I"),
    ("Х", "H"),
    ("Ц", "C"),
    ("Ч", "Č"),
    ("Ш", "Sh"),
    ("ж", "zh"),
    ("и", "i"),
    ("х", "h"),
    ("ц", "c"),
    ("ч", "č"),
    ("ш", "sh"),
    ("ѓ", "gj"),
    ("ѕ", "dz"),
    ("ј", "j"),
    ("љ", "lj"),
    ("њ", "nj"),
    ("ќ", "kj"),
    ("џ", "dž"),
];
static CYR_RUSSIAN_LETTERS: &str =
    "АБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯабвгдеёжзийклмнопрстуфхцчшщъыьэюя";
static CYR_UKRAINIAN_LETTERS: &str =
    "АБВГҐДЕЄЖЗИІЇЙКЛМНОПРСТУФХЦЧШЩЬЮЯабвгґдеєжзиіїйклмнопрстуфхцчшщьюя";
static CYR_SERBIAN_LETTERS: &str = "АБВГДЂЕЖЗИЈКЛЉМНЊОПРСТЋУФХЦЧЏШабвгдђежзијклљмнњопрстћуфхцчџш";
static CYR_BULGARIAN_LETTERS: &str = "АБВГДЕЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЬЮЯабвгдежзийклмнопрстуфхцчшщъьюя";
static CYR_BELARUSIAN_LETTERS: &str =
    "АБВГДЕЁЖЗІЙКЛМНОПРСТУЎФХЦЧШЬЮЯЫЭабвгдеёжзійклмнопрстуўфхцчшьюяыэ";
static CYR_KYRGYZ_LETTERS: &str =
    "АБВГДЕЁЖЗИЙКЛМНҢОӨПРСТУҮФХЦЧШЩЪЫЬЭЮЯабвгдеёжзийклмнңоөпрстуүфхцчшщъыьэюя";
static CYR_MACEDONIAN_LETTERS: &str =
    "АБВГДЃЕЖЗЅИЈКЛЉМНЊОПРСТЌУФХЦЧЏШабвгдѓежзѕијклљмнњопрстќуфхцчџш";

// ---------------------------------------------------------------------------
// TTML -> enhanced LRC
// ---------------------------------------------------------------------------

const TTML_METADATA_NS: &str = "http://www.w3.org/ns/ttml#metadata";
const XML_NS: &str = "http://www.w3.org/XML/1998/namespace";
const GROUP_AGENT_VOICE: i32 = 1_000;

/// Converts a TTML document to enhanced LRC, porting
/// `TtmlLyricsParser.parseToEnhancedLrc`: each `<p>` becomes a
/// `[mm:ss.cc]` line (begin from the paragraph, else its first timed
/// span), timed `<span>`s become `<mm:ss.cc>word<mm:ss.cc>` word tags,
/// `ttm:role="x-bg"` spans become a following `[bg: ...]` line,
/// `x-translation` spans become a translation line at the same time
/// (or `[tr: ...]` when the main line is empty), `x-roman` spans are
/// dropped, and `ttm:agent` becomes a `vN:` voice prefix (Apple's
/// `v1`/`v2`/`v1000` keep their number, group agents sing as `v1000`,
/// other ids are numbered by first use skipping taken numbers).
/// Lines are sorted by start time.
///
/// Returns `None` for input over 2 MiB, blank input, any
/// DOCTYPE/ENTITY declaration, malformed XML, zero or more than 5,000
/// paragraphs, or a document with no timed, non-empty paragraph.
pub fn ttml_to_lrc(ttml: &str) -> Option<String> {
    if ttml.len() > MAX_TTML_BYTES {
        return None;
    }
    let normalized = normalize_ttml_document(ttml);
    if normalized.trim().is_empty() || has_document_type_declaration(normalized) {
        return None;
    }
    let root = XmlParser::new(normalized).parse_document()?;

    let mut paragraphs: Vec<(&XmlElement, Option<String>)> = Vec::new();
    collect_paragraphs(&root, None, &mut paragraphs);
    if paragraphs.is_empty() || paragraphs.len() > MAX_TTML_PARAGRAPHS {
        return None;
    }

    let mut voices = AgentVoices::new(&root);
    let mut lines: Vec<(i32, String)> = Vec::new();
    for (paragraph, parent_agent) in paragraphs {
        let Some(begin_ms) = paragraph_start_ms(paragraph) else {
            continue;
        };
        let mut extras = ParagraphExtras::default();
        let body = normalize_paragraph_body(&serialize_children(paragraph, Some(&mut extras)));
        let body = without_redundant_end_tags(&body);
        let background = without_redundant_end_tags(extras.background.replace('\n', " ").trim());
        // A paragraph sung only in the background keeps an empty main
        // line to carry it.
        if body.trim().is_empty() && background.is_empty() {
            continue;
        }
        let timestamp = format!("[{}]", format_lrc_timestamp(begin_ms));
        let voice_prefix = voices
            .voice_of(paragraph, parent_agent.as_deref())
            .map(|v| format!("v{v}:"))
            .unwrap_or_default();
        let mut line = format!("{timestamp}{voice_prefix}{body}");
        if !background.is_empty() {
            line.push_str("\n[bg:");
            line.push_str(&background);
            line.push(']');
        }
        let translation = extras.translation.trim();
        if !translation.is_empty() {
            line.push('\n');
            // LyricsUtils.translationLrcLine: an empty main line cannot
            // take a same-time translation line (it would read back as
            // another sung line), so it uses the `[tr: ...]` form.
            if body.trim().is_empty() {
                line.push_str("[tr:");
                line.push_str(translation);
                line.push(']');
            } else {
                line.push_str(&timestamp);
                line.push_str(translation);
            }
        }
        lines.push((begin_ms, line));
    }
    lines.sort_by_key(|(begin_ms, _)| *begin_ms); // stable, like Kotlin
    let joined = lines
        .into_iter()
        .map(|(_, line)| line)
        .collect::<Vec<_>>()
        .join("\n");
    if joined.trim().is_empty() {
        None
    } else {
        Some(joined)
    }
}

/// Kotlin `normalizeTtmlDocument`: strip leading whitespace/BOM/format
/// chars and the XML declaration.
fn normalize_ttml_document(raw: &str) -> &str {
    let stripped =
        raw.trim_start_matches(|c: char| c.is_whitespace() || c == '\u{FEFF}' || is_format_char(c));
    if stripped
        .get(..5)
        .is_some_and(|head| head.eq_ignore_ascii_case("<?xml"))
    {
        match stripped.find("?>") {
            Some(end) => stripped[end + 2..].trim_start(),
            None => stripped,
        }
    } else {
        stripped
    }
}

/// Kotlin refuses `<!DOCTYPE` / `<!ENTITY` up front (entity-expansion
/// hardening on every XML parser). Case-insensitive, whitespace allowed
/// between `<!` and the keyword, anywhere in the document.
fn has_document_type_declaration(text: &str) -> bool {
    let bytes = text.as_bytes();
    let mut i = 0;
    while i + 1 < bytes.len() {
        if bytes[i] == b'<' && bytes[i + 1] == b'!' {
            let mut j = i + 2;
            while j < bytes.len() && matches!(bytes[j], b' ' | b'\t' | b'\n' | b'\r') {
                j += 1;
            }
            for keyword in [&b"DOCTYPE"[..], &b"ENTITY"[..]] {
                if j + keyword.len() <= bytes.len()
                    && bytes[j..j + keyword.len()].eq_ignore_ascii_case(keyword)
                {
                    return true;
                }
            }
        }
        i += 1;
    }
    false
}

/// Approximation of Unicode category Cf (format characters).
fn is_format_char(c: char) -> bool {
    matches!(c,
        '\u{00AD}' | '\u{0600}'..='\u{0605}' | '\u{061C}' | '\u{06DD}' | '\u{070F}'
        | '\u{0890}'..='\u{0891}' | '\u{08E2}' | '\u{180E}' | '\u{200B}'..='\u{200F}'
        | '\u{202A}'..='\u{202E}' | '\u{2060}'..='\u{2064}' | '\u{2066}'..='\u{206F}'
        | '\u{FEFF}' | '\u{FFF9}'..='\u{FFFB}')
}

fn collect_paragraphs<'a>(
    element: &'a XmlElement,
    parent_agent: Option<String>,
    out: &mut Vec<(&'a XmlElement, Option<String>)>,
) {
    if element.local == "p" {
        out.push((element, parent_agent));
    }
    let agent = agent_id_of(element);
    for child in &element.children {
        if let XmlChild::Element(child) = child {
            collect_paragraphs(child, agent.clone(), out);
        }
    }
}

/// Paragraph `begin`, else the first descendant span with a parseable
/// `begin` (document order), as in Kotlin.
fn paragraph_start_ms(paragraph: &XmlElement) -> Option<i32> {
    if let Some(ms) = parse_time_expression(paragraph.attr("begin")) {
        return Some(ms);
    }
    fn first_span_begin(element: &XmlElement) -> Option<i32> {
        for child in &element.children {
            if let XmlChild::Element(child) = child {
                if child.local == "span" {
                    if let Some(ms) = parse_time_expression(child.attr("begin")) {
                        return Some(ms);
                    }
                }
                if let Some(ms) = first_span_begin(child) {
                    return Some(ms);
                }
            }
        }
        None
    }
    first_span_begin(paragraph)
}

#[derive(Default)]
struct ParagraphExtras {
    background: String,
    translation: String,
}

impl ParagraphExtras {
    fn append_background(&mut self, segment: &str) {
        append_segment(&mut self.background, segment);
    }
    fn append_translation(&mut self, segment: &str) {
        append_segment(&mut self.translation, segment);
    }
}

fn append_segment(builder: &mut String, segment: &str) {
    if segment.trim().is_empty() {
        return;
    }
    if !builder.is_empty() {
        builder.push(' ');
    }
    builder.push_str(segment);
}

/// `extras` is `None` inside a backing-vocal span: its own translation
/// and nested background parts are dropped rather than mixed in.
fn serialize_children(element: &XmlElement, mut extras: Option<&mut ParagraphExtras>) -> String {
    let mut out = String::new();
    for child in &element.children {
        match child {
            XmlChild::Text(text) => out.push_str(&sanitize_text_fragment(text)),
            XmlChild::Element(child) => {
                out.push_str(&serialize_element(child, extras.as_deref_mut()))
            }
        }
    }
    out
}

fn serialize_element(element: &XmlElement, extras: Option<&mut ParagraphExtras>) -> String {
    match element.local.as_str() {
        "br" => "\n".to_string(),
        "span" => match role_of(element).as_str() {
            "x-bg" => {
                let segment = serialize_timed_span(element, None);
                if let Some(extras) = extras {
                    extras.append_background(&segment);
                }
                String::new()
            }
            "x-translation" => {
                let segment = sanitize_text_fragment(&text_content(element));
                if let Some(extras) = extras {
                    extras.append_translation(segment.trim());
                }
                String::new()
            }
            // Romanization is generated when lyrics are parsed; inlined
            // it would repeat the line.
            "x-roman" => String::new(),
            _ => serialize_timed_span(element, extras),
        },
        _ => serialize_children(element, extras),
    }
}

fn serialize_timed_span(element: &XmlElement, extras: Option<&mut ParagraphExtras>) -> String {
    let content = normalize_inline_text(&serialize_children(element, extras));
    if content.trim().is_empty() {
        return String::new();
    }
    let Some(begin_ms) = parse_time_expression(element.attr("begin")) else {
        return content;
    };
    // The closing tag tells the highlight when this syllable stops.
    let end_tag = parse_time_expression(element.attr("end"))
        .filter(|end_ms| *end_ms > begin_ms)
        .map(|end_ms| format!("<{}>", format_lrc_timestamp(end_ms)))
        .unwrap_or_default();
    format!("<{}>{content}{end_tag}", format_lrc_timestamp(begin_ms))
}

fn text_content(element: &XmlElement) -> String {
    let mut out = String::new();
    for child in &element.children {
        match child {
            XmlChild::Text(text) => out.push_str(text),
            XmlChild::Element(child) => out.push_str(&text_content(child)),
        }
    }
    out
}

fn role_of(element: &XmlElement) -> String {
    element
        .attr_ns(TTML_METADATA_NS, "role")
        .filter(|v| !v.is_empty())
        .or_else(|| element.attr("ttm:role"))
        .unwrap_or("")
        .trim()
        .to_lowercase()
}

fn agent_id_of(element: &XmlElement) -> Option<String> {
    element
        .attr_ns(TTML_METADATA_NS, "agent")
        .filter(|v| !v.is_empty())
        .or_else(|| element.attr("ttm:agent"))
        .map(str::trim)
        .filter(|v| !v.is_empty())
        .map(str::to_string)
}

/// Maps `ttm:agent` ids to singer numbers (see [`ttml_to_lrc`]).
struct AgentVoices {
    group_agent_ids: Vec<String>,
    numbered_voices: Vec<i32>,
    ordinals: Vec<(String, i32)>,
    next_ordinal: i32,
}

impl AgentVoices {
    fn new(root: &XmlElement) -> Self {
        let mut group_agent_ids = Vec::new();
        let mut numbered_voices = vec![GROUP_AGENT_VOICE];
        fn walk(
            element: &XmlElement,
            group_agent_ids: &mut Vec<String>,
            numbered_voices: &mut Vec<i32>,
        ) {
            if element.local == "agent"
                && element.namespace_uri() == Some(TTML_METADATA_NS)
                && element
                    .attr("type")
                    .is_some_and(|t| t.eq_ignore_ascii_case("group"))
            {
                let id = element
                    .attr_ns(XML_NS, "id")
                    .filter(|v| !v.is_empty())
                    .or_else(|| element.attr("xml:id"))
                    .unwrap_or("");
                group_agent_ids.push(id.to_string());
            }
            if let Some(agent_id) = agent_id_of(element) {
                if let Some(voice) = numbered_voice_of(&agent_id) {
                    numbered_voices.push(voice);
                }
            }
            for child in &element.children {
                if let XmlChild::Element(child) = child {
                    walk(child, group_agent_ids, numbered_voices);
                }
            }
        }
        walk(root, &mut group_agent_ids, &mut numbered_voices);
        AgentVoices {
            group_agent_ids,
            numbered_voices,
            ordinals: Vec::new(),
            next_ordinal: 1,
        }
    }

    fn voice_of(&mut self, paragraph: &XmlElement, parent_agent: Option<&str>) -> Option<i32> {
        let agent_id = agent_id_of(paragraph).or_else(|| parent_agent.map(str::to_string))?;
        if let Some(voice) = numbered_voice_of(&agent_id) {
            return Some(voice);
        }
        if self.group_agent_ids.contains(&agent_id) {
            return Some(GROUP_AGENT_VOICE);
        }
        if let Some((_, voice)) = self.ordinals.iter().find(|(id, _)| *id == agent_id) {
            return Some(*voice);
        }
        while self.numbered_voices.contains(&self.next_ordinal) {
            self.next_ordinal += 1;
        }
        let voice = self.next_ordinal;
        self.next_ordinal += 1;
        self.ordinals.push((agent_id, voice));
        Some(voice)
    }
}

/// `vN` with 1-4 digits, case-insensitive, whole string.
fn numbered_voice_of(agent_id: &str) -> Option<i32> {
    let digits = agent_id
        .strip_prefix('v')
        .or_else(|| agent_id.strip_prefix('V'))?;
    if digits.is_empty() || digits.len() > 4 || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    digits.parse().ok()
}

/// Kotlin `sanitizeTextFragment`: normalize newlines, drop format and
/// ISO-control chars (except `\n`/`\t`), collapse whitespace runs to one
/// space; an all-whitespace fragment becomes `" "` unless it contains a
/// newline/tab, in which case it vanishes.
fn sanitize_text_fragment(raw: &str) -> String {
    if raw.is_empty() {
        return String::new();
    }
    let cleaned: String = raw
        .replace("\r\n", "\n")
        .replace('\r', "\n")
        .chars()
        .filter(|&c| {
            !is_format_char(c) && !((c as u32) < 0x20 || (0x7F..=0x9F).contains(&(c as u32)))
                || c == '\n'
                || c == '\t'
        })
        .collect();
    if cleaned.is_empty() {
        return String::new();
    }
    if cleaned.chars().all(|c| c.is_whitespace()) {
        return if cleaned.contains('\n') || cleaned.contains('\t') {
            String::new()
        } else {
            " ".to_string()
        };
    }
    collapse_regex_whitespace(&cleaned)
}

/// Kotlin regex `\s` is `[\t\n\x0B\f\r ]`; collapse runs to one space.
fn collapse_regex_whitespace(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut in_run = false;
    for c in text.chars() {
        if matches!(c, ' ' | '\t' | '\n' | '\u{0B}' | '\u{0C}' | '\r') {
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

/// Kotlin `normalizeInlineText`: collapse double spaces, tighten around
/// newlines, trim newlines (not spaces) from both ends.
fn normalize_inline_text(value: &str) -> String {
    let mut collapsed = String::with_capacity(value.len());
    let mut prev_space = false;
    for c in value.chars() {
        if c == ' ' {
            if !prev_space {
                collapsed.push(c);
            }
            prev_space = true;
        } else {
            collapsed.push(c);
            prev_space = false;
        }
    }
    // Regex ` *\n *` -> `\n`
    let mut tightened = String::with_capacity(collapsed.len());
    let chars: Vec<char> = collapsed.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        if chars[i] == '\n' {
            while tightened.ends_with(' ') {
                tightened.pop();
            }
            tightened.push('\n');
            i += 1;
            while i < chars.len() && chars[i] == ' ' {
                i += 1;
            }
        } else {
            tightened.push(chars[i]);
            i += 1;
        }
    }
    tightened.trim_matches('\n').to_string()
}

/// Kotlin `normalizeParagraphBody`: per line, collapse double spaces,
/// trim, drop empty lines, join with `\n`.
fn normalize_paragraph_body(value: &str) -> String {
    value
        .lines()
        .map(|line| {
            let mut collapsed = String::with_capacity(line.len());
            let mut prev_space = false;
            for c in line.chars() {
                if c == ' ' {
                    if !prev_space {
                        collapsed.push(c);
                    }
                    prev_space = true;
                } else {
                    collapsed.push(c);
                    prev_space = false;
                }
            }
            collapsed.trim().to_string()
        })
        .filter(|line| !line.is_empty())
        .collect::<Vec<_>>()
        .join("\n")
        .trim()
        .to_string()
}

/// Removes a closing word tag that the next syllable's opening tag
/// repeats: `<00:09.44> <00:09.44>bet` -> ` <00:09.44>bet`.
fn without_redundant_end_tags(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out = String::with_capacity(text.len());
    let mut i = 0;
    while i < text.len() {
        if let Some(tag_end) = lrc_word_tag_end(bytes, i) {
            let tag = &text[i..tag_end];
            let mut j = tag_end;
            while j < text.len() && matches!(bytes[j], b' ' | b'\t' | b'\n' | 0x0B | 0x0C | b'\r') {
                j += 1;
            }
            if text[j..].starts_with(tag) {
                // Drop the first tag, keep the whitespace between.
                out.push_str(&text[tag_end..j]);
                i = j;
                continue;
            }
        }
        let ch_len = text[i..].chars().next().map_or(1, char::len_utf8);
        out.push_str(&text[i..i + ch_len]);
        i += ch_len;
    }
    out
}

/// If `bytes[i..]` starts with `<mm:ss.cc>`, returns the end index.
fn lrc_word_tag_end(bytes: &[u8], i: usize) -> Option<usize> {
    let tag = bytes.get(i..i + 10)?;
    let digit = |b: u8| b.is_ascii_digit();
    if tag[0] == b'<'
        && digit(tag[1])
        && digit(tag[2])
        && tag[3] == b':'
        && digit(tag[4])
        && digit(tag[5])
        && tag[6] == b'.'
        && digit(tag[7])
        && digit(tag[8])
        && tag[9] == b'>'
    {
        Some(i + 10)
    } else {
        None
    }
}

/// Port of `parseTimeExpression`: `12.5s` / `12.5` seconds (rounded to
/// ms, ties-to-even like Kotlin), or `mm:ss[.fff]` / `hh:mm:ss[.fff]`
/// (fraction truncated/padded to ms). Note Kotlin strips only a
/// lowercase `s`, so `12S` is invalid — kept faithful. Non-finite or
/// overflowing values are `None`/clamped instead of throwing.
fn parse_time_expression(value: Option<&str>) -> Option<i32> {
    let normalized = value?.trim();
    if normalized.is_empty() {
        return None;
    }
    if normalized.ends_with(['s', 'S']) {
        let seconds: f64 = normalized.strip_suffix('s')?.parse().ok()?;
        return seconds_to_ms(seconds);
    }
    if let Ok(seconds) = normalized.parse::<f64>() {
        return seconds_to_ms(seconds);
    }
    let parts: Vec<&str> = normalized.split(':').collect();
    let ms: i64 = match parts.len() {
        2 => {
            let minutes: i64 = parts[0].parse().ok()?;
            let (seconds, millis) = parse_seconds_with_fraction(parts[1])?;
            minutes
                .checked_mul(60_000)?
                .checked_add(seconds.checked_mul(1_000)?)?
                .checked_add(millis)?
        }
        3 => {
            let hours: i64 = parts[0].parse().ok()?;
            let minutes: i64 = parts[1].parse().ok()?;
            let (seconds, millis) = parse_seconds_with_fraction(parts[2])?;
            hours
                .checked_mul(3_600_000)?
                .checked_add(minutes.checked_mul(60_000)?)?
                .checked_add(seconds.checked_mul(1_000)?)?
                .checked_add(millis)?
        }
        _ => return None,
    };
    Some(ms.clamp(i32::MIN as i64, i32::MAX as i64) as i32)
}

fn seconds_to_ms(seconds: f64) -> Option<i32> {
    if !seconds.is_finite() {
        return None;
    }
    let ms = (seconds * 1000.0).round_ties_even();
    Some(ms.clamp(i32::MIN as f64, i32::MAX as f64) as i32)
}

fn parse_seconds_with_fraction(value: &str) -> Option<(i64, i64)> {
    let (seconds_part, fraction) = match value.split_once('.') {
        Some((s, f)) => (s, f),
        None => (value, ""),
    };
    let seconds: i64 = seconds_part.parse().ok()?;
    if fraction.is_empty() {
        return Some((seconds, 0));
    }
    let digits: String = fraction.chars().take(3).collect();
    let millis: i64 = format!("{digits:0<3}").parse().ok()?;
    Some((seconds, millis))
}

/// `LyricsUtils.formatLrcTimestamp`: `mm:ss.cc`, negative clamped to 0,
/// minutes may exceed 99.
fn format_lrc_timestamp(time_ms: i32) -> String {
    let safe = time_ms.max(0);
    let total_seconds = safe / 1_000;
    let hundredths = (safe % 1_000) / 10;
    format!(
        "{:02}:{:02}.{:02}",
        total_seconds / 60,
        total_seconds % 60,
        hundredths
    )
}

// --- Minimal bounded XML reader ---------------------------------------------

struct XmlElement {
    /// Local name (after any prefix), lowercased like Kotlin's
    /// `localNameOf`.
    local: String,
    prefix: Option<String>,
    attrs: Vec<(String, String)>,
    children: Vec<XmlChild>,
    /// In-scope namespace bindings (prefix -> URI, "" = default).
    namespaces: Vec<(String, String)>,
}

enum XmlChild {
    Text(String),
    Element(XmlElement),
}

impl XmlElement {
    fn attr(&self, name: &str) -> Option<&str> {
        self.attrs
            .iter()
            .find(|(n, _)| n == name)
            .map(|(_, v)| v.as_str())
    }

    fn namespace_uri(&self) -> Option<&str> {
        self.resolve_prefix(self.prefix.as_deref().unwrap_or(""))
    }

    fn resolve_prefix(&self, prefix: &str) -> Option<&str> {
        if prefix == "xml" {
            return Some(XML_NS);
        }
        if let Some((_, uri)) = self.namespaces.iter().rev().find(|(p, _)| p == prefix) {
            return Some(uri);
        }
        // Lenient: an undeclared `ttm:` prefix still means TTML metadata
        // (a namespace-aware DOM would reject the document outright).
        if prefix == "ttm" {
            return Some(TTML_METADATA_NS);
        }
        None
    }

    /// Attribute by namespace URI + local name.
    fn attr_ns(&self, uri: &str, local: &str) -> Option<&str> {
        self.attrs.iter().find_map(|(name, value)| {
            let (prefix, attr_local) = match name.split_once(':') {
                Some((p, l)) => (p, l),
                None => ("", name.as_str()),
            };
            if attr_local == local && self.resolve_prefix(prefix) == Some(uri) {
                Some(value.as_str())
            } else {
                None
            }
        })
    }
}

struct XmlParser<'a> {
    text: &'a str,
    pos: usize,
}

impl<'a> XmlParser<'a> {
    fn new(text: &'a str) -> Self {
        XmlParser { text, pos: 0 }
    }

    fn rest(&self) -> &'a str {
        &self.text[self.pos..]
    }

    fn parse_document(&mut self) -> Option<XmlElement> {
        self.skip_misc()?;
        let root = self.parse_element(0, &[])?;
        self.skip_misc()?;
        if self.pos != self.text.len() {
            return None;
        }
        Some(root)
    }

    /// Whitespace, comments and processing instructions around the root.
    fn skip_misc(&mut self) -> Option<()> {
        loop {
            let rest = self.rest();
            if rest.starts_with(char::is_whitespace) {
                self.pos += rest.chars().next()?.len_utf8();
            } else if rest.starts_with("<!--") {
                self.skip_until("-->")?;
            } else if rest.starts_with("<?") {
                self.skip_until("?>")?;
            } else {
                return Some(());
            }
        }
    }

    fn skip_until(&mut self, terminator: &str) -> Option<()> {
        let end = self.rest().find(terminator)?;
        self.pos += end + terminator.len();
        Some(())
    }

    fn parse_element(
        &mut self,
        depth: usize,
        parent_namespaces: &[(String, String)],
    ) -> Option<XmlElement> {
        if depth > MAX_XML_DEPTH || !self.rest().starts_with('<') {
            return None;
        }
        self.pos += 1;
        let name = self.parse_name()?;
        let mut attrs: Vec<(String, String)> = Vec::new();
        let self_closing = loop {
            self.skip_whitespace();
            if self.rest().starts_with("/>") {
                self.pos += 2;
                break true;
            }
            if self.rest().starts_with('>') {
                self.pos += 1;
                break false;
            }
            if attrs.len() >= 128 {
                return None;
            }
            let attr_name = self.parse_name()?;
            if attrs.iter().any(|(n, _)| *n == attr_name) {
                return None; // duplicate attribute: malformed XML
            }
            self.skip_whitespace();
            if !self.rest().starts_with('=') {
                return None;
            }
            self.pos += 1;
            self.skip_whitespace();
            let value = self.parse_attr_value()?;
            attrs.push((attr_name, value));
        };

        let mut namespaces = parent_namespaces.to_vec();
        for (attr_name, value) in &attrs {
            if attr_name == "xmlns" {
                namespaces.push((String::new(), value.clone()));
            } else if let Some(prefix) = attr_name.strip_prefix("xmlns:") {
                namespaces.push((prefix.to_string(), value.clone()));
            }
        }
        let (prefix, local) = match name.split_once(':') {
            Some((p, l)) => (Some(p.to_string()), l.to_lowercase()),
            None => (None, name.to_lowercase()),
        };
        let mut element = XmlElement {
            local,
            prefix,
            attrs,
            children: Vec::new(),
            namespaces,
        };
        if self_closing {
            return Some(element);
        }
        loop {
            let rest = self.rest();
            if rest.is_empty() {
                return None; // unclosed element
            }
            if rest.starts_with("</") {
                self.pos += 2;
                let closing = self.parse_name()?;
                self.skip_whitespace();
                if closing != name || !self.rest().starts_with('>') {
                    return None;
                }
                self.pos += 1;
                return Some(element);
            } else if rest.starts_with("<!--") {
                self.skip_until("-->")?;
            } else if rest.starts_with("<![CDATA[") {
                self.pos += "<![CDATA[".len();
                let end = self.rest().find("]]>")?;
                let cdata = &self.rest()[..end];
                check_xml_chars(cdata)?;
                element.children.push(XmlChild::Text(cdata.to_string()));
                self.pos += end + 3;
            } else if rest.starts_with("<?") {
                self.skip_until("?>")?;
            } else if rest.starts_with('<') {
                let child = self.parse_element(depth + 1, &element.namespaces)?;
                element.children.push(XmlChild::Element(child));
            } else {
                let end = rest.find('<').unwrap_or(rest.len());
                let raw = &rest[..end];
                if raw.contains("]]>") {
                    return None;
                }
                check_xml_chars(raw)?;
                let decoded = decode_xml_entities(raw)?;
                // XML line-ending normalization.
                element.children.push(XmlChild::Text(
                    decoded.replace("\r\n", "\n").replace('\r', "\n"),
                ));
                self.pos += end;
            }
        }
    }

    fn skip_whitespace(&mut self) {
        while self.rest().starts_with([' ', '\t', '\n', '\r']) {
            self.pos += 1;
        }
    }

    fn parse_name(&mut self) -> Option<String> {
        let rest = self.rest();
        let mut end = 0;
        for c in rest.chars() {
            if c.is_alphanumeric() || matches!(c, '-' | '_' | '.' | ':') {
                end += c.len_utf8();
            } else {
                break;
            }
        }
        if end == 0 {
            return None;
        }
        let name = &rest[..end];
        // A name may not start with a digit, '-' or '.' in XML.
        if name.starts_with(|c: char| c.is_ascii_digit() || c == '-' || c == '.') {
            return None;
        }
        self.pos += end;
        Some(name.to_string())
    }

    fn parse_attr_value(&mut self) -> Option<String> {
        let quote = self.rest().chars().next()?;
        if quote != '"' && quote != '\'' {
            return None;
        }
        self.pos += 1;
        let end = self.rest().find(quote)?;
        let raw = &self.rest()[..end];
        if raw.contains('<') {
            return None;
        }
        check_xml_chars(raw)?;
        let decoded = decode_xml_entities(raw)?;
        self.pos += end + 1;
        // XML attribute-value normalization: literal tab/newline -> space.
        Some(
            decoded
                .chars()
                .map(|c| {
                    if matches!(c, '\t' | '\n' | '\r') {
                        ' '
                    } else {
                        c
                    }
                })
                .collect(),
        )
    }
}

/// XML 1.0 character range check (what a DOM parser would reject).
fn check_xml_chars(text: &str) -> Option<()> {
    for c in text.chars() {
        let ok = matches!(c, '\t' | '\n' | '\r')
            || ('\u{20}'..='\u{D7FF}').contains(&c)
            || ('\u{E000}'..='\u{FFFD}').contains(&c)
            || ('\u{10000}'..='\u{10FFFF}').contains(&c);
        if !ok {
            return None;
        }
    }
    Some(())
}

/// The five XML built-in entities plus decimal/hex character
/// references; anything else is malformed.
fn decode_xml_entities(raw: &str) -> Option<String> {
    if !raw.contains('&') {
        return Some(raw.to_string());
    }
    let mut out = String::with_capacity(raw.len());
    let mut rest = raw;
    while let Some(amp) = rest.find('&') {
        out.push_str(&rest[..amp]);
        let after = &rest[amp + 1..];
        let semi = after.find(';')?;
        if semi > 10 {
            return None;
        }
        let entity = &after[..semi];
        match entity {
            "amp" => out.push('&'),
            "lt" => out.push('<'),
            "gt" => out.push('>'),
            "quot" => out.push('"'),
            "apos" => out.push('\''),
            _ => {
                let code = if let Some(hex) = entity
                    .strip_prefix("#x")
                    .or_else(|| entity.strip_prefix("#X"))
                {
                    u32::from_str_radix(hex, 16).ok()?
                } else if let Some(dec) = entity.strip_prefix('#') {
                    dec.parse::<u32>().ok()?
                } else {
                    return None;
                };
                let c = char::from_u32(code)?;
                check_xml_chars(&c.to_string())?;
                out.push(c);
            }
        }
        rest = &after[semi + 1..];
    }
    out.push_str(rest);
    Some(out)
}

// ---------------------------------------------------------------------------
// Lyrics search match scoring
// ---------------------------------------------------------------------------

const TIMING_VARIANT_KEYWORDS: &[&str] = &[
    "remix",
    "mix",
    "mashup",
    "bootleg",
    "edit",
    "extended",
    "radio",
    "club",
    "vip",
    "dub",
    "live",
    "acoustic",
    "unplugged",
    "sped",
    "slowed",
    "nightcore",
    "instrumental",
    "karaoke",
    "cover",
    "demo",
    "version",
    "rework",
    "flip",
    "refix",
];
const TITLE_DROP_QUALIFIERS: &[&str] = &[
    "explicit",
    "clean",
    "mono",
    "stereo",
    "official audio",
    "official video",
];
const UNKNOWN_ARTISTS: &[&str] = &[
    "",
    "<unknown>",
    "unknown",
    "unknown artist",
    "various artists",
    "various",
];
const ARTIST_CONNECTOR_TOKENS: &[&str] =
    &["feat", "featuring", "ft", "and", "with", "x", "vs", "the"];

/// Scores a lyrics-search candidate against the query title/artist,
/// porting `titleMatchScore` + `artistMatchScore` (AUTOMATIC thresholds)
/// and the timing-variant compatibility gate from
/// `LyricsRepositoryImpl`. Title scores: exact 70, romanized-equal 65,
/// single-token equal 60, whole-phrase containment 58, single-token
/// non-Latin containment 55, token overlap (≥85% of query tokens and
/// ≥70% of candidate tokens) 45. Artist scores: exact 30,
/// romanized-equal 28, whole-phrase containment 22, token overlap
/// (≥50% of the smaller side) 12, unknown query artist 0. Maximum 100.
///
/// Returns `-1` where Kotlin returns `null` (candidate rejected):
/// blank/mismatched title, mismatched known artist, or incompatible
/// timing-variant descriptors (e.g. candidate is a remix, query is
/// not). Deterministic; each input is truncated to 1,024 chars.
pub fn lyrics_match_score(
    query_title: &str,
    query_artist: &str,
    cand_title: &str,
    cand_artist: &str,
) -> i32 {
    let query_title = truncate_chars(query_title, MAX_MATCH_CHARS);
    let query_artist = truncate_chars(query_artist, MAX_MATCH_CHARS);
    let cand_title = truncate_chars(cand_title, MAX_MATCH_CHARS);
    let cand_artist = truncate_chars(cand_artist, MAX_MATCH_CHARS);

    if !variant_descriptors_compatible(&query_title, &cand_title) {
        return -1;
    }
    let Some(title_score) = title_match_score(&query_title, &cand_title) else {
        return -1;
    };
    match artist_match_score(&query_artist, &cand_artist) {
        Some(artist_score) => title_score + artist_score,
        None => -1,
    }
}

fn truncate_chars(text: &str, max_chars: usize) -> String {
    text.chars().take(max_chars).collect()
}

fn title_match_score(query_title: &str, cand_title: &str) -> Option<i32> {
    let query_raw = raw_base_title_for_matching(query_title);
    let cand_raw = raw_base_title_for_matching(cand_title);
    let query_base = normalize_for_match(&query_raw);
    let cand_base = normalize_for_match(&cand_raw);
    if query_base.is_empty() || cand_base.is_empty() {
        return None;
    }
    if query_base == cand_base {
        return Some(70);
    }
    // Romanized match on the raw text (normalization would mangle the
    // script before it can be romanized).
    let romanizable = needs_romanization(&query_raw) || needs_romanization(&cand_raw);
    if romanizable {
        let query_roman = romanized_match_key(&query_raw);
        let cand_roman = romanized_match_key(&cand_raw);
        if !query_roman.is_empty() && query_roman == cand_roman {
            return Some(65);
        }
    }
    let query_tokens = match_tokens(&query_base);
    let cand_tokens = match_tokens(&cand_base);
    if query_tokens.is_empty() || cand_tokens.is_empty() {
        return None;
    }
    if query_tokens.len() == 1 || cand_tokens.len() == 1 {
        if query_tokens == cand_tokens {
            return Some(60);
        }
        // Fuzzy match for single-token CJK-style titles, which carry no
        // word separators.
        if romanizable {
            let q: String = query_base.chars().filter(|c| *c != ' ').collect();
            let c: String = cand_base.chars().filter(|c| *c != ' ').collect();
            if !q.is_empty() && !c.is_empty() && (q.contains(&c) || c.contains(&q)) {
                return Some(55);
            }
        }
        return None;
    }
    if contains_whole_phrase(&cand_base, &query_base)
        || contains_whole_phrase(&query_base, &cand_base)
    {
        return Some(58);
    }
    let overlap = query_tokens
        .iter()
        .filter(|t| cand_tokens.contains(t))
        .count();
    // AUTOMATIC coverage: >= 0.85 of query tokens, >= 0.70 of candidate
    // tokens (integer cross-multiplication, no float rounding).
    if overlap * 100 >= 85 * query_tokens.len() && overlap * 100 >= 70 * cand_tokens.len() {
        Some(45)
    } else {
        None
    }
}

fn artist_match_score(query_artist: &str, cand_artist: &str) -> Option<i32> {
    if is_unknown_artist(query_artist) {
        return Some(0);
    }
    let query_base = normalize_for_match(query_artist);
    let cand_base = normalize_for_match(cand_artist);
    if query_base.is_empty() || cand_base.is_empty() {
        return None;
    }
    if query_base == cand_base {
        return Some(30);
    }
    if contains_whole_phrase(&cand_base, &query_base)
        || contains_whole_phrase(&query_base, &cand_base)
    {
        return Some(22);
    }
    if needs_romanization(query_artist) || needs_romanization(cand_artist) {
        let query_roman = romanized_match_key(query_artist);
        let cand_roman = romanized_match_key(cand_artist);
        if !query_roman.is_empty() && query_roman == cand_roman {
            return Some(28);
        }
    }
    let query_tokens: Vec<String> = match_tokens(&query_base)
        .into_iter()
        .filter(|t| !ARTIST_CONNECTOR_TOKENS.contains(&t.as_str()))
        .collect();
    let cand_tokens: Vec<String> = match_tokens(&cand_base)
        .into_iter()
        .filter(|t| !ARTIST_CONNECTOR_TOKENS.contains(&t.as_str()))
        .collect();
    if query_tokens.is_empty() || cand_tokens.is_empty() {
        return None;
    }
    let overlap = query_tokens
        .iter()
        .filter(|t| cand_tokens.contains(t))
        .count();
    if overlap * 2 >= query_tokens.len().min(cand_tokens.len()) {
        Some(12)
    } else {
        None
    }
}

/// Timing-variant descriptors (remix/live/...) must agree exactly;
/// a plain query rejects a variant candidate and vice versa. (Kotlin
/// also reads variants from the song's file name; not in this API.)
fn variant_descriptors_compatible(query_title: &str, cand_title: &str) -> bool {
    timing_variant_tokens(query_title) == timing_variant_tokens(cand_title)
}

fn timing_variant_tokens(value: &str) -> Vec<String> {
    let normalized = normalize_for_match(value);
    if normalized.is_empty() {
        return Vec::new();
    }
    let tokens = match_tokens(&normalized);
    let mut variants: Vec<String> = tokens
        .iter()
        .filter(|t| TIMING_VARIANT_KEYWORDS.contains(&t.as_str()))
        .cloned()
        .collect();
    if contains_whole_phrase(&normalized, "mash up")
        || tokens.iter().any(|t| t == "versus" || t == "vs")
    {
        if !variants.iter().any(|v| v == "mashup") {
            variants.push("mashup".to_string());
        }
    }
    variants.sort();
    variants
}

/// Strips track numbers and droppable qualifiers but keeps the original
/// script and composition (Kotlin `rawBaseTitleForMatching`).
fn raw_base_title_for_matching(title: &str) -> String {
    let mut base = strip_track_number(title);
    base = replace_bracketed_qualifiers(&base);
    let mut parts: Vec<&str> = base
        .split([
            '-', '\u{2013}', '\u{2014}', ':', '\u{FF0D}', '\u{00B7}', '\u{30FB}',
        ])
        .collect();
    while parts.len() > 1 && should_drop_title_qualifier(parts[parts.len() - 1]) {
        parts.pop();
    }
    parts.join(" ")
}

/// Regex `^\s*\d{1,3}\s*[._-]\s+`.
fn strip_track_number(title: &str) -> String {
    let rest = title.trim_start();
    let digit_len = rest.bytes().take_while(|b| b.is_ascii_digit()).count();
    if digit_len == 0 || digit_len > 3 {
        return title.to_string();
    }
    let after_digits = rest[digit_len..].trim_start();
    let mut chars = after_digits.chars();
    match chars.next() {
        Some('.' | '_' | '-') => {
            let after_sep = chars.as_str();
            if after_sep.starts_with(char::is_whitespace) {
                after_sep.trim_start().to_string()
            } else {
                title.to_string()
            }
        }
        _ => title.to_string(),
    }
}

/// Bracketed groups (incl. CJK brackets): dropped when the qualifier is
/// droppable, otherwise kept as plain text. Non-nested, first closing
/// bracket of any kind ends the group, like the Kotlin regex.
fn replace_bracketed_qualifiers(text: &str) -> String {
    const OPEN: &str = "([{（［｛【『「〔〈《";
    const CLOSE: &str = ")]}）］｝】』」〕〉》";
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(open_idx) = rest.find(|c| OPEN.contains(c)) {
        let after_open = &rest[open_idx..];
        let open_len = after_open.chars().next().map_or(1, char::len_utf8);
        let inner_start = open_idx + open_len;
        match rest[inner_start..].find(|c| CLOSE.contains(c)) {
            Some(close_rel) => {
                let qualifier = &rest[inner_start..inner_start + close_rel];
                let close_len = rest[inner_start + close_rel..]
                    .chars()
                    .next()
                    .map_or(1, char::len_utf8);
                out.push_str(&rest[..open_idx]);
                if should_drop_title_qualifier(qualifier) {
                    out.push(' ');
                } else {
                    out.push(' ');
                    out.push_str(qualifier);
                    out.push(' ');
                }
                rest = &rest[inner_start + close_rel + close_len..];
            }
            None => break,
        }
    }
    out.push_str(rest);
    out
}

fn should_drop_title_qualifier(value: &str) -> bool {
    let normalized = normalize_for_match(value);
    if normalized.is_empty() {
        return true;
    }
    has_feature_qualifier(value)
        || !timing_variant_tokens(value).is_empty()
        || TITLE_DROP_QUALIFIERS.contains(&normalized.as_str())
}

/// Regex `\b(feat(?:uring)?|ft)\.?\b`, case-insensitive.
fn has_feature_qualifier(value: &str) -> bool {
    let lower: Vec<char> = value.chars().flat_map(char::to_lowercase).collect();
    let word_char = |c: char| c.is_alphanumeric() || c == '_';
    for (i, _) in lower.iter().enumerate() {
        if i > 0 && word_char(lower[i - 1]) {
            continue;
        }
        for keyword in ["featuring", "feat", "ft"] {
            let kw: Vec<char> = keyword.chars().collect();
            if lower[i..].starts_with(&kw) {
                let mut end = i + kw.len();
                if end < lower.len() && lower[end] == '.' {
                    end += 1;
                }
                if end >= lower.len() || !word_char(lower[end]) {
                    return true;
                }
            }
        }
    }
    false
}

fn romanized_match_key(raw: &str) -> String {
    // Kotlin romanizeForMatch covers ja/zh/ko; here ko/cyr/hi/pa are
    // available and ja/zh fall back to the raw text.
    let romanized = romanize_line(raw).unwrap_or_else(|| raw.to_string());
    normalize_for_match(&romanized)
}

fn is_unknown_artist(value: &str) -> bool {
    UNKNOWN_ARTISTS.contains(&normalize_for_match(value).as_str())
}

fn match_tokens(normalized: &str) -> Vec<String> {
    let mut tokens: Vec<String> = Vec::new();
    for token in normalized.split(' ') {
        if !token.is_empty() && !tokens.iter().any(|t| t == token) {
            tokens.push(token.to_string());
        }
    }
    tokens
}

fn contains_whole_phrase(haystack: &str, needle: &str) -> bool {
    if needle.is_empty() {
        return false;
    }
    haystack == needle
        || haystack
            .strip_prefix(needle)
            .is_some_and(|rest| rest.starts_with(' '))
        || haystack
            .strip_suffix(needle)
            .is_some_and(|rest| rest.ends_with(' '))
        || haystack.contains(&format!(" {needle} "))
}

/// Kotlin `normalizeForMatch`: lowercase, strip diacritics, `&` -> `and`,
/// drop apostrophes, every other non-letter/digit run becomes one space.
/// Diacritic stripping uses a Latin fold table + combining-mark removal
/// instead of NFD (see module docs).
fn normalize_for_match(value: &str) -> String {
    let mut folded = String::with_capacity(value.len());
    for c in value.chars() {
        if c == '&' {
            folded.push_str(" and ");
        } else if matches!(c, '\u{2019}' | '\'' | '`') {
            // dropped, no space
        } else {
            for lower in c.to_lowercase() {
                fold_diacritic(lower, &mut folded);
            }
        }
    }
    let mut out = String::with_capacity(folded.len());
    let mut prev_space = true; // also trims the leading edge
    for c in folded.chars() {
        if c.is_alphanumeric() {
            out.push(c);
            prev_space = false;
        } else if !prev_space {
            out.push(' ');
            prev_space = true;
        }
    }
    out.trim_end().to_string()
}

fn fold_diacritic(c: char, out: &mut String) {
    let folded: &str = match c {
        'à'..='å'
        | 'ā'
        | 'ă'
        | 'ą'
        | 'ǎ'
        | 'ȁ'
        | 'ȃ'
        | 'ạ'
        | 'ả'
        | 'ấ'
        | 'ầ'
        | 'ẩ'
        | 'ẫ'
        | 'ậ'
        | 'ắ'
        | 'ằ'
        | 'ẳ'
        | 'ẵ'
        | 'ặ' => "a",
        'æ' => "ae",
        'ç' | 'ć' | 'ĉ' | 'ċ' | 'č' => "c",
        'ď' | 'đ' | 'ð' => "d",
        'è'..='ë'
        | 'ē'
        | 'ĕ'
        | 'ė'
        | 'ę'
        | 'ě'
        | 'ȅ'
        | 'ȇ'
        | 'ẹ'
        | 'ẻ'
        | 'ẽ'
        | 'ế'
        | 'ề'
        | 'ể'
        | 'ễ'
        | 'ệ' => "e",
        'ĝ' | 'ğ' | 'ġ' | 'ģ' => "g",
        'ĥ' | 'ħ' => "h",
        'ì'..='ï' | 'ĩ' | 'ī' | 'ĭ' | 'į' | 'ı' | 'ǐ' | 'ȉ' | 'ȋ' | 'ị' | 'ỉ' => "i",
        'ĳ' => "ij",
        'ĵ' => "j",
        'ķ' => "k",
        'ĺ' | 'ļ' | 'ľ' | 'ŀ' | 'ł' => "l",
        'ñ' | 'ń' | 'ņ' | 'ň' | 'ŋ' => "n",
        'ò'..='ö'
        | 'ø'
        | 'ō'
        | 'ŏ'
        | 'ő'
        | 'ǒ'
        | 'ȍ'
        | 'ȏ'
        | 'ọ'
        | 'ỏ'
        | 'ố'
        | 'ồ'
        | 'ổ'
        | 'ỗ'
        | 'ộ'
        | 'ớ'
        | 'ờ'
        | 'ở'
        | 'ỡ'
        | 'ợ'
        | 'ơ' => "o",
        'œ' => "oe",
        'ŕ' | 'ŗ' | 'ř' => "r",
        'ś' | 'ŝ' | 'ş' | 'š' | 'ș' => "s",
        'ß' => "ss",
        'ţ' | 'ť' | 'ŧ' | 'ț' => "t",
        'ù'..='ü'
        | 'ũ'
        | 'ū'
        | 'ŭ'
        | 'ů'
        | 'ű'
        | 'ų'
        | 'ǔ'
        | 'ȕ'
        | 'ȗ'
        | 'ụ'
        | 'ủ'
        | 'ứ'
        | 'ừ'
        | 'ử'
        | 'ữ'
        | 'ự'
        | 'ư' => "u",
        'ý' | 'ÿ' | 'ŷ' => "y",
        'þ' => "th",
        'ź' | 'ż' | 'ž' => "z",
        // Combining marks (the `\p{Mn}` strip, approximated by range).
        '\u{0300}'..='\u{036F}'
        | '\u{1AB0}'..='\u{1AFF}'
        | '\u{1DC0}'..='\u{1DFF}'
        | '\u{20D0}'..='\u{20FF}'
        | '\u{FE20}'..='\u{FE2F}' => "",
        _ => {
            out.push(c);
            return;
        }
    };
    out.push_str(folded);
}

// ---------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detect_script_codes() {
        assert_eq!(detect_script(""), 0);
        assert_eq!(detect_script("Hello world 123"), 0);
        assert_eq!(detect_script("こんにちは"), 1); // hiragana
        assert_eq!(detect_script("カタカナ"), 1);
        assert_eq!(detect_script("今日は"), 1); // kanji + kana -> Japanese
        assert_eq!(detect_script("사랑해"), 2);
        assert_eq!(detect_script("नमस्ते"), 3);
        assert_eq!(detect_script("ਪੰਜਾਬੀ"), 4);
        assert_eq!(detect_script("Привет"), 5);
        assert_eq!(detect_script("你好世界"), 6); // Han only -> Chinese
        assert_eq!(detect_script("سلام دنیا"), 7); // Persian
        assert_eq!(detect_script("مرحبا بالعالم"), 7); // Arabic
        assert_eq!(detect_script("می‌خواهم بروم"), 7); // Persian with ZWNJ
    }

    #[test]
    fn romanize_none_for_latin_japanese_chinese_arabic() {
        assert_eq!(romanize_line("Hello world"), None);
        assert_eq!(romanize_line("こんにちは"), None);
        assert_eq!(romanize_line("你好"), None);
        assert_eq!(romanize_line("سلام دنیا"), None);
        assert_eq!(romanize_line(""), None);
        assert_eq!(romanize_line("   "), None);
    }

    #[test]
    fn romanize_russian() {
        assert_eq!(romanize_line("Привет").as_deref(), Some("Privet"));
        assert_eq!(romanize_line("хорошо").as_deref(), Some("Khorosho"));
        // The е rule fires before the specific map, so его -> yego (the
        // map's его -> evo entry is dead in Kotlin too); ого -> ovo fires.
        assert_eq!(romanize_line("его").as_deref(), Some("Yego"));
        assert_eq!(romanize_line("того").as_deref(), Some("Tovo"));
        assert_eq!(romanize_line("Елена").as_deref(), Some("Yelena"));
        // ь palatalizes: день -> dyenʲ? д=d е(after cons)=e н=n ь: n->ny.
        assert_eq!(romanize_line("день").as_deref(), Some("Deny"));
        // Single е is not romanized (Kotlin guard).
        assert_eq!(romanize_line("е"), None);
    }

    #[test]
    fn romanize_ukrainian_and_other_cyrillic() {
        // ї keeps it out of the Russian set; г -> h in Ukrainian.
        assert_eq!(romanize_line("Україна").as_deref(), Some("Ukrayina"));
        assert_eq!(romanize_line("Григорій").as_deref(), Some("Hrihoriy"));
        // Serbian љ -> lj.
        assert_eq!(romanize_line("Љубљана").as_deref(), Some("Ljubljana"));
        // Belarusian needs ў to escape the earlier sets; г -> h, ў -> w.
        assert_eq!(romanize_line("Ўзгорак").as_deref(), Some("Wzhorak"));
        // Kyrgyz ү -> ü.
        assert_eq!(romanize_line("Үй").as_deref(), Some("Üy"));
        // Macedonian ѓ -> gj.
        assert_eq!(romanize_line("Ѓорѓи").as_deref(), Some("Gjorgji"));
    }

    #[test]
    fn romanize_korean() {
        assert_eq!(romanize_line("사랑").as_deref(), Some("Sarang"));
        // Final ㄴ before ㄱ stays n; final ㄱ before vowel initial -> g.
        assert_eq!(romanize_line("한국어").as_deref(), Some("Hangugeo"));
        assert_eq!(romanize_line("안녕").as_deref(), Some("Annyeong"));
        // Non-Hangul passes through, final flushed before it.
        assert_eq!(romanize_line("사랑!").as_deref(), Some("Sarang!"));
    }

    #[test]
    fn romanize_hindi_and_punjabi() {
        // No inherent vowel, exactly like Kotlin: नमस्ते -> nmste.
        assert_eq!(romanize_line("नमस्ते").as_deref(), Some("Nmste"));
        assert_eq!(romanize_line("किताब").as_deref(), Some("Kitaab"));
        assert_eq!(romanize_line("क्षत्रिय").as_deref(), Some("Kshtriy"));
        assert_eq!(romanize_line("ਪੰਜਾਬੀ").as_deref(), Some("Pnjaabee"));
        // Addak geminates the next consonant: ਪੱਕਾ -> pkkaa.
        assert_eq!(romanize_line("ਪੱਕਾ").as_deref(), Some("Pkkaa"));
    }

    #[test]
    fn romanize_capitalizes_and_trims() {
        assert_eq!(romanize_line("привет мир").as_deref(), Some("Privet mir"));
        // Kotlin capitalizes before trimming, so a leading space keeps
        // the first letter lowercase.
        assert_eq!(romanize_line(" 사랑").as_deref(), Some("sarang"));
    }

    const TTML_FIXTURE: &str = r#"<?xml version="1.0" encoding="UTF-8"?>
<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
  <head><metadata>
    <ttm:agent type="group" xml:id="chorus"/>
    <ttm:agent type="person" xml:id="v2"/>
  </metadata></head>
  <body><div>
    <p begin="00:10.000" end="00:12.000" ttm:agent="v2"><span begin="00:10.000" end="00:10.500">Hello </span><span begin="00:10.500" end="00:11.000">world</span><span ttm:role="x-bg"><span begin="00:10.200" end="00:10.800">(oh yeah)</span></span><span ttm:role="x-translation">Hola mundo</span></p>
    <p begin="00:05.000" ttm:agent="chorus">First &amp; foremost</p>
    <p begin="00:15.000"><span ttm:role="x-bg">only bg</span><span ttm:role="x-translation">solo fondo</span></p>
  </div></body>
</tt>"#;

    #[test]
    fn ttml_word_spans_bg_translation_and_voices() {
        let lrc = ttml_to_lrc(TTML_FIXTURE).expect("fixture parses");
        assert_eq!(
            lrc,
            "[00:05.00]v1000:First & foremost\n\
             [00:10.00]v2:<00:10.00>Hello <00:10.50>world<00:11.00>\n\
             [bg:<00:10.20>(oh yeah)<00:10.80>]\n\
             [00:10.00]Hola mundo\n\
             [00:15.00]\n\
             [bg:only bg]\n\
             [tr:solo fondo]"
        );
    }

    #[test]
    fn ttml_begin_from_span_and_time_formats() {
        let doc = r#"<tt><body><div>
          <p><span begin="5.5s" end="6s">hey</span></p>
          <p begin="01:02.345">later</p>
          <p begin="1:00:00.000">hour</p>
          <p>no time at all</p>
          <p begin="00:20.000">   </p>
        </div></body></tt>"#;
        assert_eq!(
            ttml_to_lrc(doc).as_deref(),
            Some("[00:05.50]<00:05.50>hey<00:06.00>\n[01:02.34]later\n[60:00.00]hour")
        );
    }

    #[test]
    fn ttml_agent_ordinals_skip_numbered_voices() {
        let doc = r#"<tt xmlns:ttm="http://www.w3.org/ns/ttml#metadata"><body><div>
          <p begin="00:01.000" ttm:agent="alice">one</p>
          <p begin="00:02.000" ttm:agent="v1">two</p>
          <p begin="00:03.000" ttm:agent="bob">three</p>
          <p begin="00:04.000" ttm:agent="alice">four</p>
        </div></body></tt>"#;
        // alice/bob are numbered by first use, skipping v1 (and v1000).
        assert_eq!(
            ttml_to_lrc(doc).as_deref(),
            Some("[00:01.00]v2:one\n[00:02.00]v1:two\n[00:03.00]v3:three\n[00:04.00]v2:four")
        );
    }

    #[test]
    fn ttml_br_roman_dropped_and_cdata() {
        let doc = r#"<tt xmlns:ttm="http://www.w3.org/ns/ttml#metadata"><body><div>
          <p begin="00:01.000">line one<br/>line two<span ttm:role="x-roman">rain</span></p>
          <p begin="00:02.000"><![CDATA[a < b & c]]></p>
        </div></body></tt>"#;
        assert_eq!(
            ttml_to_lrc(doc).as_deref(),
            Some("[00:01.00]line one\nline two\n[00:02.00]a < b & c")
        );
    }

    #[test]
    fn ttml_malformed_and_bounds() {
        assert_eq!(ttml_to_lrc(""), None);
        assert_eq!(ttml_to_lrc("not xml at all"), None);
        assert_eq!(
            ttml_to_lrc("<tt><body><p begin=\"00:01.000\">unclosed"),
            None
        );
        assert_eq!(
            ttml_to_lrc("<tt><body><p begin=\"00:01.000\">x</div></body></tt>"),
            None
        );
        assert_eq!(
            ttml_to_lrc("<tt><body><div>no paragraphs</div></body></tt>"),
            None
        );
        // DOCTYPE / ENTITY declarations are refused up front.
        assert_eq!(
            ttml_to_lrc(
                "<!DOCTYPE tt [<!ENTITY x \"y\">]><tt><body><p begin=\"00:01.000\">&x;</p></body></tt>"
            ),
            None
        );
        // Unknown entity is malformed.
        assert_eq!(
            ttml_to_lrc("<tt><body><p begin=\"00:01.000\">&nope;</p></body></tt>"),
            None
        );
        // Over the 2 MiB cap.
        let big = format!(
            "<tt><body><p begin=\"00:01.000\">{}</p></body></tt>",
            "a".repeat(2 * 1024 * 1024)
        );
        assert_eq!(ttml_to_lrc(&big), None);
        // Over the paragraph cap.
        let many = format!(
            "<tt><body>{}</body></tt>",
            "<p begin=\"00:01.000\">x</p>".repeat(MAX_TTML_PARAGRAPHS + 1)
        );
        assert_eq!(ttml_to_lrc(&many), None);
    }

    #[test]
    fn match_exact_and_qualifiers() {
        assert_eq!(lyrics_match_score("Song", "Artist", "Song", "Artist"), 100);
        assert_eq!(
            lyrics_match_score("Song (Official Audio)", "Artist", "Song", "Artist"),
            100
        );
        assert_eq!(
            lyrics_match_score("01. Song", "Artist", "Song (feat. Someone)", "Artist"),
            100
        );
        assert_eq!(
            lyrics_match_score("Café del Mar", "Beyoncé", "Cafe del Mar", "Beyonce"),
            100
        );
        assert_eq!(
            lyrics_match_score("Song - Explicit", "Artist", "Song", "Artist"),
            100
        );
    }

    #[test]
    fn match_variant_gate() {
        assert_eq!(
            lyrics_match_score("Song", "Artist", "Song (Remix)", "Artist"),
            -1
        );
        assert_eq!(
            lyrics_match_score("Song (Remix)", "Artist", "Song", "Artist"),
            -1
        );
        assert_eq!(
            lyrics_match_score("Song (Remix)", "Artist", "Song (Remix)", "Artist"),
            100
        );
        assert_eq!(
            lyrics_match_score("Song", "Artist", "Song - Live", "Artist"),
            -1
        );
    }

    #[test]
    fn match_romanized_titles() {
        // Korean title vs its romanization: 65 + 30.
        assert_eq!(lyrics_match_score("사랑", "Artist", "Sarang", "Artist"), 95);
        // Cyrillic likewise (extension over Kotlin's ja/zh/ko-only key).
        assert_eq!(
            lyrics_match_score("Привет", "Artist", "Privet", "Artist"),
            95
        );
        // Single-token containment for separator-less scripts: 55 + 30.
        assert_eq!(lyrics_match_score("사랑해", "Artist", "사랑", "Artist"), 85);
    }

    #[test]
    fn match_phrase_overlap_and_artist_rules() {
        // Whole-phrase containment: 58 + 30.
        assert_eq!(
            lyrics_match_score("Love Me Do", "Artist", "Love Me Do Tonight", "Artist"),
            88
        );
        // Reordered tokens, full overlap, no phrase: 45 + 30.
        assert_eq!(
            lyrics_match_score(
                "one two three four five six seven",
                "Artist",
                "seven six five four three two one",
                "Artist"
            ),
            75
        );
        // Artist token overlap: 70 + 12.
        assert_eq!(
            lyrics_match_score("Song", "John Smith", "Song", "Smith John"),
            82
        );
        // Unknown query artist: title only.
        assert_eq!(
            lyrics_match_score("Song", "Unknown Artist", "Song", "Whoever"),
            70
        );
        // Known artist mismatch rejects the candidate.
        assert_eq!(lyrics_match_score("Song", "Artist", "Song", "Other"), -1);
        // Title mismatch rejects.
        assert_eq!(
            lyrics_match_score("Song One", "Artist", "Other Thing", "Artist"),
            -1
        );
        assert_eq!(lyrics_match_score("", "Artist", "Song", "Artist"), -1);
    }

    #[test]
    fn match_score_ordering() {
        let exact = lyrics_match_score("Song", "Artist", "Song", "Artist");
        let romanized = lyrics_match_score("사랑", "Artist", "Sarang", "Artist");
        let phrase = lyrics_match_score("Love Me Do", "Artist", "Love Me Do Tonight", "Artist");
        let overlap = lyrics_match_score(
            "one two three four five six seven",
            "Artist",
            "seven six five four three two one",
            "Artist",
        );
        let none = lyrics_match_score("Song One", "Artist", "Other Thing", "Artist");
        assert!(exact > romanized && romanized > phrase && phrase > overlap && overlap > none);
    }
}
