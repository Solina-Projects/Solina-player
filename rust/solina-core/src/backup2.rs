//! Bounded Rust port of the detailed backup-module validation logic.
//!
//! Sources ported (pure logic only, no I/O, no secrets/keys, no crates):
//! - `data/backup/validation/ModuleSchemaValidator.kt` (detailed per-module
//!   checks; error codes/messages mirror the Kotlin ones)
//! - `data/backup/validation/ContentSanitizer.kt`
//! - `data/backup/restore/RestorePlanner.kt` (as present it has no ordering
//!   or dependency rules: available = manifest keys that map to a known
//!   `BackupSection`, selected defaults to all available)
//! - `data/backup/format/LegacyPayloadAdapter.kt` (v1/v2 module extraction)
//!
//! Leniency rule: never reject a payload the Kotlin/Gson code accepts.
//! Gson coerces primitives (`123` -> `"123"`, `"123"` -> `123`, `true` -> 1
//! for numeric reads), so this port coerces the same way. Where Kotlin would
//! throw on a wrong-typed field (e.g. `content` being an object), this port
//! reports an `INVALID_FIELD_TYPE` error instead of crashing. Unknown module
//! keys are accepted (future modules), mirroring the planner dropping them
//! rather than failing.
//!
//! Bounds: payload <= 64 MiB, JSON nesting depth <= 64, errors capped.

/// Maximum payload size accepted by the bounded JSON parser (64 MiB).
pub const MAX_PAYLOAD_BYTES: usize = 64 * 1024 * 1024;
/// Maximum JSON nesting depth.
pub const MAX_JSON_DEPTH: usize = 64;
/// `ModuleSchemaValidator.MAX_STRING_LENGTH` (lyrics content cap).
pub const MAX_STRING_LENGTH: usize = 50_000;
/// `ModuleSchemaValidator.MAX_ENTRIES_PER_MODULE`.
pub const MAX_ENTRIES_PER_MODULE: usize = 100_000;
/// `ContentSanitizer.DEFAULT_MAX_LENGTH`.
pub const SANITIZE_DEFAULT_MAX_LENGTH: usize = 10_000;
/// Cap on returned validation errors so a hostile payload cannot force an
/// unbounded error list (Kotlin would build one warning per bad entry).
const MAX_ERRORS: usize = 10_000;

const VALID_PREF_TYPES: [&str; 7] = [
    "string",
    "int",
    "long",
    "boolean",
    "float",
    "double",
    "string_set",
];

/// Known `BackupSection` keys in enum declaration order.
const SECTION_KEYS: [&str; 12] = [
    "playlists",
    "global_settings",
    "favorites",
    "lyrics",
    "search_history",
    "transitions",
    "engagement_stats",
    "playback_history",
    "quick_fill",
    "artist_images",
    "equalizer",
    "audio_bookmarks",
];

/// `PlaylistsModuleHandler.PLAYLIST_KEYS` (legacy v1 preference split).
const PLAYLIST_PREF_KEYS: [&str; 3] = [
    "user_playlists_json_v1",
    "playlist_song_order_modes",
    "playlists_sort_option",
];

// ---------------------------------------------------------------------------
// Bounded JSON value + parser (Gson-lenient where cheap: single quotes,
// unquoted keys/values, trailing commas, `=`/`;` separators, comments)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq)]
enum Json {
    Null,
    Bool(bool),
    /// Raw lexeme preserved so legacy re-serialization round-trips numbers.
    Num(String),
    Str(String),
    Arr(Vec<Json>),
    Obj(Vec<(String, Json)>),
}

impl Json {
    fn get(&self, key: &str) -> Option<&Json> {
        match self {
            // Gson keeps the last duplicate key.
            Json::Obj(entries) => entries.iter().rev().find(|(k, _)| k == key).map(|(_, v)| v),
            _ => None,
        }
    }

    fn is_primitive(&self) -> bool {
        matches!(self, Json::Bool(_) | Json::Num(_) | Json::Str(_))
    }

    /// Gson `JsonPrimitive.getAsString()`: numbers/booleans coerce to text.
    fn coerced_string(&self) -> Option<String> {
        match self {
            Json::Str(s) => Some(s.clone()),
            Json::Num(raw) => Some(raw.clone()),
            Json::Bool(b) => Some(b.to_string()),
            _ => None,
        }
    }

    fn num_to_i64(raw: &str) -> i64 {
        if let Ok(v) = raw.parse::<i64>() {
            return v;
        }
        match raw.parse::<f64>() {
            // `as` truncates toward zero and saturates, like Number.toLong
            // for in-range values; NaN becomes 0.
            Ok(v) if v.is_finite() => v as i64,
            Ok(v) if v > 0.0 => i64::MAX,
            Ok(_) => i64::MIN,
            Err(_) => 0,
        }
    }

    /// Gson `getAsLong()` coercion; `None` when Kotlin would throw.
    fn coerced_i64(&self) -> Option<i64> {
        match self {
            Json::Num(raw) => Some(Self::num_to_i64(raw)),
            // Long.parseLong: no trimming, optional sign.
            Json::Str(s) => s.parse::<i64>().ok(),
            Json::Bool(b) => Some(if *b { 1 } else { 0 }),
            _ => None,
        }
    }

    fn write_to(&self, out: &mut String) {
        match self {
            Json::Null => out.push_str("null"),
            Json::Bool(b) => out.push_str(if *b { "true" } else { "false" }),
            Json::Num(raw) => out.push_str(raw),
            Json::Str(s) => write_json_string(s, out),
            Json::Arr(items) => {
                out.push('[');
                for (i, item) in items.iter().enumerate() {
                    if i > 0 {
                        out.push(',');
                    }
                    item.write_to(out);
                }
                out.push(']');
            }
            Json::Obj(entries) => {
                out.push('{');
                for (i, (k, v)) in entries.iter().enumerate() {
                    if i > 0 {
                        out.push(',');
                    }
                    write_json_string(k, out);
                    out.push(':');
                    v.write_to(out);
                }
                out.push('}');
            }
        }
    }

    fn to_json_string(&self) -> String {
        let mut out = String::new();
        self.write_to(&mut out);
        out
    }
}

fn write_json_string(s: &str, out: &mut String) {
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\u{08}' => out.push_str("\\b"),
            '\u{0c}' => out.push_str("\\f"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
}

struct Parser<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> Parser<'a> {
    fn new(input: &'a str) -> Self {
        Parser {
            bytes: input.as_bytes(),
            pos: 0,
        }
    }

    fn peek(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    fn skip_ws_and_comments(&mut self) {
        loop {
            while matches!(self.peek(), Some(b' ' | b'\t' | b'\n' | b'\r')) {
                self.pos += 1;
            }
            if self.bytes[self.pos..].starts_with(b"//") {
                while let Some(b) = self.peek() {
                    self.pos += 1;
                    if b == b'\n' {
                        break;
                    }
                }
            } else if self.bytes[self.pos..].starts_with(b"/*") {
                self.pos += 2;
                while self.pos < self.bytes.len() && !self.bytes[self.pos..].starts_with(b"*/") {
                    self.pos += 1;
                }
                self.pos = (self.pos + 2).min(self.bytes.len());
            } else {
                return;
            }
        }
    }

    fn parse_document(&mut self) -> Option<Json> {
        let value = self.parse_value(0)?;
        self.skip_ws_and_comments();
        // Gson: "Did not consume entire document" is an error.
        if self.pos != self.bytes.len() {
            return None;
        }
        Some(value)
    }

    fn parse_value(&mut self, depth: usize) -> Option<Json> {
        if depth > MAX_JSON_DEPTH {
            return None;
        }
        self.skip_ws_and_comments();
        match self.peek()? {
            b'{' => self.parse_object(depth),
            b'[' => self.parse_array(depth),
            b'"' | b'\'' => self.parse_string().map(Json::Str),
            _ => self.parse_literal(),
        }
    }

    fn parse_array(&mut self, depth: usize) -> Option<Json> {
        self.pos += 1; // [
        let mut items = Vec::new();
        self.skip_ws_and_comments();
        if self.peek() == Some(b']') {
            self.pos += 1;
            return Some(Json::Arr(items));
        }
        loop {
            items.push(self.parse_value(depth + 1)?);
            self.skip_ws_and_comments();
            match self.peek()? {
                b',' | b';' => {
                    self.pos += 1;
                    self.skip_ws_and_comments();
                    if self.peek() == Some(b']') {
                        self.pos += 1; // trailing comma (lenient)
                        return Some(Json::Arr(items));
                    }
                }
                b']' => {
                    self.pos += 1;
                    return Some(Json::Arr(items));
                }
                _ => return None,
            }
        }
    }

    fn parse_object(&mut self, depth: usize) -> Option<Json> {
        self.pos += 1; // {
        let mut entries = Vec::new();
        self.skip_ws_and_comments();
        if self.peek() == Some(b'}') {
            self.pos += 1;
            return Some(Json::Obj(entries));
        }
        loop {
            self.skip_ws_and_comments();
            let key = match self.peek()? {
                b'"' | b'\'' => self.parse_string()?,
                _ => self.parse_unquoted_key()?,
            };
            self.skip_ws_and_comments();
            match self.peek()? {
                b':' => self.pos += 1,
                b'=' => {
                    self.pos += 1;
                    if self.peek() == Some(b'>') {
                        self.pos += 1;
                    }
                }
                _ => return None,
            }
            let value = self.parse_value(depth + 1)?;
            entries.push((key, value));
            self.skip_ws_and_comments();
            match self.peek()? {
                b',' | b';' => {
                    self.pos += 1;
                    self.skip_ws_and_comments();
                    if self.peek() == Some(b'}') {
                        self.pos += 1; // trailing comma (lenient)
                        return Some(Json::Obj(entries));
                    }
                }
                b'}' => {
                    self.pos += 1;
                    return Some(Json::Obj(entries));
                }
                _ => return None,
            }
        }
    }

    fn parse_unquoted_key(&mut self) -> Option<String> {
        let start = self.pos;
        while let Some(b) = self.peek() {
            if b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'$' | b'.') {
                self.pos += 1;
            } else {
                break;
            }
        }
        if self.pos == start {
            return None;
        }
        // Keys above are ASCII-only, so this slice is on char boundaries.
        Some(String::from_utf8_lossy(&self.bytes[start..self.pos]).into_owned())
    }

    fn parse_string(&mut self) -> Option<String> {
        let quote = self.peek()?;
        self.pos += 1;
        let mut out = String::new();
        loop {
            let b = self.peek()?;
            match b {
                _ if b == quote => {
                    self.pos += 1;
                    return Some(out);
                }
                b'\\' => {
                    self.pos += 1;
                    let esc = self.peek()?;
                    self.pos += 1;
                    match esc {
                        b'"' => out.push('"'),
                        b'\'' => out.push('\''),
                        b'\\' => out.push('\\'),
                        b'/' => out.push('/'),
                        b'b' => out.push('\u{08}'),
                        b'f' => out.push('\u{0c}'),
                        b'n' => out.push('\n'),
                        b'r' => out.push('\r'),
                        b't' => out.push('\t'),
                        b'u' => out.push(self.parse_unicode_escape()?),
                        // Lenient: unknown escape yields the char itself.
                        _ => {
                            // Rewind one byte and take the full UTF-8 char.
                            self.pos -= 1;
                            out.push(self.next_char()?);
                        }
                    }
                }
                _ => out.push(self.next_char()?),
            }
        }
    }

    fn next_char(&mut self) -> Option<char> {
        // Input is a &str, so bytes at pos always start a valid UTF-8 char;
        // decode just that char (validating the whole tail would be O(n^2)).
        let first = self.peek()?;
        let len = if first < 0x80 {
            1
        } else if first >= 0xF0 {
            4
        } else if first >= 0xE0 {
            3
        } else {
            2
        };
        let end = (self.pos + len).min(self.bytes.len());
        let c = std::str::from_utf8(&self.bytes[self.pos..end])
            .ok()?
            .chars()
            .next()?;
        self.pos += c.len_utf8();
        Some(c)
    }

    fn parse_hex4(&mut self) -> Option<u32> {
        let mut value: u32 = 0;
        for _ in 0..4 {
            let b = self.peek()?;
            self.pos += 1;
            value = value * 16 + (b as char).to_digit(16)?;
        }
        Some(value)
    }

    fn parse_unicode_escape(&mut self) -> Option<char> {
        let first = self.parse_hex4()?;
        if (0xD800..0xDC00).contains(&first) {
            // High surrogate: combine with a following \uDC00-\uDFFF if present.
            if self.bytes[self.pos..].starts_with(b"\\u") {
                let saved = self.pos;
                self.pos += 2;
                if let Some(second) = self.parse_hex4() {
                    if (0xDC00..0xE000).contains(&second) {
                        let c = 0x10000 + ((first - 0xD800) << 10) + (second - 0xDC00);
                        return char::from_u32(c).or(Some('\u{FFFD}'));
                    }
                }
                self.pos = saved;
            }
            return Some('\u{FFFD}'); // lone surrogate (Gson keeps it; we cannot)
        }
        if (0xDC00..0xE000).contains(&first) {
            return Some('\u{FFFD}');
        }
        char::from_u32(first).or(Some('\u{FFFD}'))
    }

    fn parse_literal(&mut self) -> Option<Json> {
        let start = self.pos;
        while let Some(b) = self.peek() {
            if matches!(b, b',' | b';' | b'}' | b']' | b' ' | b'\t' | b'\n' | b'\r') {
                break;
            }
            self.pos += 1;
        }
        if self.pos == start {
            return None;
        }
        let raw = std::str::from_utf8(&self.bytes[start..self.pos]).ok()?;
        match raw {
            "true" => Some(Json::Bool(true)),
            "false" => Some(Json::Bool(false)),
            "null" => Some(Json::Null),
            _ => {
                if is_number_lexeme(raw) {
                    Some(Json::Num(raw.to_string()))
                } else if raw
                    .chars()
                    .all(|c| c.is_alphanumeric() || matches!(c, '_' | '-' | '$' | '.'))
                {
                    // Gson lenient unquoted string value.
                    Some(Json::Str(raw.to_string()))
                } else {
                    None
                }
            }
        }
    }
}

fn is_number_lexeme(raw: &str) -> bool {
    // Accept the JSON number grammar plus Gson-lenient leading `+`/`.5`/`5.`.
    let bytes = raw.as_bytes();
    let mut i = 0;
    if i < bytes.len() && (bytes[i] == b'-' || bytes[i] == b'+') {
        i += 1;
    }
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

fn parse_json(payload: &str) -> Option<Json> {
    if payload.len() > MAX_PAYLOAD_BYTES {
        return None;
    }
    Parser::new(payload).parse_document()
}

// ---------------------------------------------------------------------------
// ContentSanitizer port
// ---------------------------------------------------------------------------

/// Port of `ContentSanitizer.sanitizeString(input, DEFAULT_MAX_LENGTH)`:
/// trim, truncate to 10_000 chars, strip control chars except `\t`, `\n`,
/// `\r`. (Kotlin truncates by UTF-16 units; this truncates by chars, which
/// can only keep slightly more of astral-plane text, never less.)
pub fn sanitize_content(value: &str) -> String {
    sanitize_string(value, SANITIZE_DEFAULT_MAX_LENGTH)
}

fn sanitize_string(input: &str, max_length: usize) -> String {
    input
        .trim()
        .chars()
        .take(max_length)
        .filter(|c| !is_stripped_control(*c))
        .collect()
}

fn is_stripped_control(c: char) -> bool {
    // Regex [\x00-\x08\x0B\x0C\x0E-\x1F\x7F]
    matches!(c, '\u{00}'..='\u{08}' | '\u{0B}' | '\u{0C}' | '\u{0E}'..='\u{1F}' | '\u{7F}')
}

/// Port of `ContentSanitizer.sanitizeUrl(url, 2000)`.
pub fn sanitize_url(url: &str) -> String {
    let sanitized = sanitize_string(url, 2000);
    if !sanitized.is_empty()
        && !sanitized.starts_with("https://")
        && !sanitized.starts_with("http://")
    {
        return String::new();
    }
    sanitized
}

/// Port of `ContentSanitizer.isValidModuleKey`: `^[a-z_]+$`, length <= 50.
pub fn is_valid_module_key(key: &str) -> bool {
    !key.is_empty()
        && key.chars().count() <= 50
        && key.chars().all(|c| c.is_ascii_lowercase() || c == '_')
}

// ---------------------------------------------------------------------------
// RestorePlanner port
// ---------------------------------------------------------------------------

/// Restore order for `selected` modules out of the available `module_keys`.
///
/// As present, `RestorePlanner` applies no ordering/dependency rules: it
/// keeps manifest keys that map to a known section (unknown keys dropped,
/// duplicates removed) and selects all of them by default. This port returns
/// the selected-and-available known keys in `BackupSection` enum declaration
/// order; an empty `selected` means "all available", matching the planner's
/// default selection.
pub fn restore_plan(module_keys: &[String], selected: &[String]) -> Vec<String> {
    SECTION_KEYS
        .iter()
        .filter(|key| module_keys.iter().any(|k| k == *key))
        .filter(|key| selected.is_empty() || selected.iter().any(|k| k == *key))
        .map(|key| key.to_string())
        .collect()
}

// ---------------------------------------------------------------------------
// LegacyPayloadAdapter port
// ---------------------------------------------------------------------------

/// Extract `(module_key, module_json)` pairs from a legacy v1/v2 payload,
/// in the adapter's insertion order. Malformed input yields an empty vec.
///
/// Mirrors `LegacyPayloadAdapter.adapt`'s module map (manifest/checksums are
/// not part of this port): only non-empty arrays whose module key is listed
/// in `availableSections` are extracted; v1 splits the combined
/// `preferences` array into playlists vs global settings by preference key.
/// Artist images / quick-fill / equalizer / bookmarks do not exist in the
/// legacy format and are never extracted, exactly as in Kotlin.
pub fn legacy_modules(payload: &str) -> Vec<(String, String)> {
    let mut modules: Vec<(String, String)> = Vec::new();
    let root = match parse_json(payload) {
        Some(root @ Json::Obj(_)) => root,
        _ => return modules,
    };

    let format_version = match root.get("formatVersion") {
        None | Some(Json::Null) => 1,
        Some(v) => match v.coerced_i64() {
            Some(n) => n,
            None => return modules, // Kotlin `asInt` would throw
        },
    };
    let available: Vec<String> = match root.get("availableSections") {
        None | Some(Json::Null) => Vec::new(),
        Some(Json::Arr(items)) => items.iter().filter_map(|i| i.coerced_string()).collect(),
        Some(_) => return modules, // Kotlin `getAsJsonArray` would throw
    };
    let is_available = |key: &str| available.iter().any(|k| k == key);

    let push_array = |modules: &mut Vec<(String, String)>, key: &str, array: &Json| {
        if let Json::Arr(items) = array {
            if !items.is_empty() && is_available(key) {
                modules.push((key.to_string(), array.to_json_string()));
            }
        }
    };

    if format_version == 1 {
        if let Some(Json::Arr(preferences)) = root.get("preferences") {
            if !preferences.is_empty() {
                let mut playlist_entries = Vec::new();
                let mut global_entries = Vec::new();
                for element in preferences {
                    // Kotlin casts each element to JsonObject (throws on
                    // non-objects); here non-objects are skipped instead.
                    if !matches!(element, Json::Obj(_)) {
                        continue;
                    }
                    let key = element
                        .get("key")
                        .and_then(|k| k.coerced_string())
                        .unwrap_or_default();
                    if PLAYLIST_PREF_KEYS.contains(&key.as_str()) {
                        playlist_entries.push(element.clone());
                    } else {
                        global_entries.push(element.clone());
                    }
                }
                push_array(&mut modules, "playlists", &Json::Arr(playlist_entries));
                push_array(&mut modules, "global_settings", &Json::Arr(global_entries));
            }
        }
    } else {
        if let Some(array) = root.get("playlists") {
            push_array(&mut modules, "playlists", array);
        }
        if let Some(array) = root.get("globalSettings") {
            push_array(&mut modules, "global_settings", array);
        }
    }

    for (json_field, module_key) in [
        ("favorites", "favorites"),
        ("lyrics", "lyrics"),
        ("searchHistory", "search_history"),
        ("transitions", "transitions"),
        ("engagementStats", "engagement_stats"),
        ("playbackHistory", "playback_history"),
    ] {
        if let Some(array) = root.get(json_field) {
            push_array(&mut modules, module_key, array);
        }
    }

    modules
}

// ---------------------------------------------------------------------------
// ModuleSchemaValidator detailed port
// ---------------------------------------------------------------------------

struct Errors(Vec<String>);

impl Errors {
    fn push(&mut self, code: &str, message: String) {
        if self.0.len() < MAX_ERRORS {
            self.0.push(format!("{code}: {message}"));
        }
    }
}

/// Kotlin `String.length` (UTF-16 code units), for exact cap parity.
fn utf16_len(s: &str) -> usize {
    s.encode_utf16().count()
}

/// Port of `readStringField`: first key holding a primitive, coerced.
fn read_string_field(obj: &Json, keys: &[&str]) -> Option<String> {
    keys.iter()
        .filter_map(|key| obj.get(key))
        .filter(|v| v.is_primitive())
        .find_map(|v| v.coerced_string())
}

struct NumericField {
    present: bool,
    value: Option<i64>,
}

/// Port of `readNumericField`: first key holding a primitive wins; numbers
/// truncate to `Long`, strings must parse as `Long`, booleans are present
/// but non-numeric (`value = None`).
fn read_numeric_field(obj: &Json, keys: &[&str]) -> NumericField {
    for key in keys {
        if let Some(v) = obj.get(key) {
            if v.is_primitive() {
                let value = match v {
                    Json::Num(raw) => Some(Json::num_to_i64(raw)),
                    Json::Str(s) => s.parse::<i64>().ok(),
                    _ => None,
                };
                return NumericField {
                    present: true,
                    value,
                };
            }
        }
    }
    NumericField {
        present: false,
        value: None,
    }
}

/// Direct `obj.get(key)?.asString` read: missing/null -> `None` (lenient;
/// Kotlin throws on explicit null), primitive -> coerced text, object/array
/// -> `Err(())` where Kotlin would throw.
fn direct_string_field(obj: &Json, key: &str) -> Result<Option<String>, ()> {
    match obj.get(key) {
        None | Some(Json::Null) => Ok(None),
        Some(v) if v.is_primitive() => Ok(v.coerced_string()),
        Some(_) => Err(()),
    }
}

/// Detailed per-module validation mirroring `ModuleSchemaValidator.validate`.
/// Returns `"CODE: message"` strings; empty means valid. Severity is not
/// encoded: Kotlin treats any error (warning included) as `Invalid`.
pub fn validate_module_detailed(module_key: &str, payload: &str) -> Vec<String> {
    let mut errors = Errors(Vec::new());
    if payload.len() > MAX_PAYLOAD_BYTES {
        errors.push(
            "PAYLOAD_TOO_LARGE",
            format!(
                "Module '{module_key}' payload is {} bytes (max {MAX_PAYLOAD_BYTES}).",
                payload.len()
            ),
        );
        return errors.0;
    }
    let json = match parse_json(payload) {
        Some(json) => json,
        None => {
            errors.push(
                "INVALID_JSON",
                format!("Module '{module_key}' contains invalid JSON."),
            );
            return errors.0;
        }
    };

    match module_key {
        "playlists" => validate_playlists(&json, &mut errors),
        // Kotlin skips the array requirement for these two; preference-entry
        // validation silently accepts any non-array payload.
        "quick_fill" | "equalizer" => validate_preference_entries(&json, module_key, &mut errors),
        "favorites" | "lyrics" | "search_history" | "engagement_stats" | "playback_history"
        | "artist_images" | "transitions" | "global_settings" | "audio_bookmarks" => {
            let array = match &json {
                Json::Arr(items) => items,
                _ => {
                    errors.push(
                        "NOT_ARRAY",
                        format!("Module '{module_key}' should be a JSON array."),
                    );
                    return errors.0;
                }
            };
            if array.len() > MAX_ENTRIES_PER_MODULE {
                errors.push(
                    "TOO_MANY_ENTRIES",
                    format!(
                        "Module '{module_key}' has {} entries (max {MAX_ENTRIES_PER_MODULE}).",
                        array.len()
                    ),
                );
                return errors.0;
            }
            match module_key {
                "favorites" => validate_favorites(array, &mut errors),
                "lyrics" => validate_lyrics(array, &mut errors),
                "search_history" => validate_search_history(array, &mut errors),
                "engagement_stats" => validate_engagement_stats(array, &mut errors),
                "playback_history" => validate_playback_history(array, &mut errors),
                "artist_images" => validate_artist_images(array, &mut errors),
                "transitions" => validate_transitions(array, &mut errors),
                "audio_bookmarks" => validate_audio_bookmarks(array, &mut errors),
                _ => validate_preference_entries(&json, module_key, &mut errors),
            }
        }
        // Unknown/future module: Kotlin cannot be called with one; accept.
        _ => {}
    }
    errors.0
}

fn validate_playlists(json: &Json, errors: &mut Errors) {
    match json {
        // Legacy array form: preference entries, no entry cap (as Kotlin).
        Json::Arr(_) => validate_preference_entries(json, "playlists", errors),
        Json::Obj(_) => {
            if let Some(playlists) = json.get("playlists") {
                match playlists {
                    Json::Arr(items) => {
                        if items.len() > MAX_ENTRIES_PER_MODULE {
                            errors.push(
                                "TOO_MANY_ENTRIES",
                                format!(
                                    "Module 'playlists' has {} playlists (max {MAX_ENTRIES_PER_MODULE}).",
                                    items.len()
                                ),
                            );
                            return;
                        }
                        for (index, element) in items.iter().enumerate() {
                            if !matches!(element, Json::Obj(_)) {
                                errors.push(
                                    "INVALID_PLAYLIST_ENTRY",
                                    format!("Playlists[{index}] is not a JSON object."),
                                );
                                continue;
                            }
                            for (field, code) in [
                                ("id", "MISSING_PLAYLIST_ID"),
                                ("name", "MISSING_PLAYLIST_NAME"),
                            ] {
                                match direct_string_field(element, field) {
                                    Ok(value) => {
                                        if value.map(|v| v.trim().is_empty()).unwrap_or(true) {
                                            errors.push(
                                                code,
                                                format!("Playlists[{index}] is missing {field}."),
                                            );
                                        }
                                    }
                                    Err(()) => errors.push(
                                        "INVALID_FIELD_TYPE",
                                        format!("Playlists[{index}]: {field} is not a string."),
                                    ),
                                }
                            }
                        }
                    }
                    Json::Null => {} // lenient; Kotlin's cast would throw
                    _ => errors.push(
                        "INVALID_PLAYLISTS_PAYLOAD",
                        "Module 'playlists' playlists field should be a JSON array.".to_string(),
                    ),
                }
            }
            match direct_string_field(json, "playlistsSortOption") {
                Ok(Some(sort_option)) => {
                    if utf16_len(&sort_option) > 200 {
                        errors.push(
                            "INVALID_SORT_OPTION",
                            "playlistsSortOption looks invalid (too long).".to_string(),
                        );
                    }
                }
                Ok(None) => {}
                Err(()) => errors.push(
                    "INVALID_FIELD_TYPE",
                    "playlistsSortOption is not a string.".to_string(),
                ),
            }
        }
        _ => errors.push(
            "INVALID_PLAYLISTS_PAYLOAD",
            "Module 'playlists' should be a JSON object or legacy array.".to_string(),
        ),
    }
}

fn validate_favorites(array: &[Json], errors: &mut Errors) {
    for (i, element) in array.iter().enumerate() {
        if !matches!(element, Json::Obj(_)) {
            continue; // Kotlin skips non-object entries here
        }
        let song_id = read_numeric_field(element, &["songId", "song_id"]);
        if !song_id.present || song_id.value.map(|v| v <= 0).unwrap_or(true) {
            errors.push("INVALID_SONG_ID", format!("Favorites[{i}]: invalid songId"));
        }
    }
}

fn validate_lyrics(array: &[Json], errors: &mut Errors) {
    for (i, element) in array.iter().enumerate() {
        if !matches!(element, Json::Obj(_)) {
            continue;
        }
        match direct_string_field(element, "content") {
            Ok(content) => {
                if utf16_len(&content.unwrap_or_default()) > MAX_STRING_LENGTH {
                    errors.push(
                        "LYRICS_TOO_LONG",
                        format!("Lyrics[{i}]: content exceeds max length"),
                    );
                }
            }
            Err(()) => errors.push(
                "INVALID_FIELD_TYPE",
                format!("Lyrics[{i}]: content is not a string"),
            ),
        }
    }
}

fn validate_search_history(array: &[Json], errors: &mut Errors) {
    for (i, element) in array.iter().enumerate() {
        if !matches!(element, Json::Obj(_)) {
            continue;
        }
        match direct_string_field(element, "query") {
            Ok(query) => {
                if utf16_len(&query.unwrap_or_default()) > 500 {
                    errors.push(
                        "QUERY_TOO_LONG",
                        format!("SearchHistory[{i}]: query exceeds 500 chars"),
                    );
                }
            }
            Err(()) => errors.push(
                "INVALID_FIELD_TYPE",
                format!("SearchHistory[{i}]: query is not a string"),
            ),
        }
    }
}

fn validate_engagement_stats(array: &[Json], errors: &mut Errors) {
    let mut seen_song_ids: std::collections::HashSet<String> = std::collections::HashSet::new();
    for (i, element) in array.iter().enumerate() {
        if !matches!(element, Json::Obj(_)) {
            errors.push(
                "INVALID_ENGAGEMENT_ENTRY",
                format!("EngagementStats[{i}]: entry is not a JSON object"),
            );
            continue;
        }
        let song_id =
            read_string_field(element, &["songId", "song_id"]).map(|s| s.trim().to_string());
        match song_id {
            None => errors.push(
                "MISSING_SONG_ID",
                format!("EngagementStats[{i}]: missing songId"),
            ),
            Some(ref id) if id.is_empty() => errors.push(
                "MISSING_SONG_ID",
                format!("EngagementStats[{i}]: missing songId"),
            ),
            Some(id) => {
                if !seen_song_ids.insert(id.clone()) {
                    errors.push(
                        "DUPLICATE_SONG_ID",
                        format!("EngagementStats[{i}]: duplicate songId '{id}'"),
                    );
                }
            }
        }

        check_non_negative(
            errors,
            i,
            "EngagementStats",
            read_numeric_field(element, &["play_count", "playCount", "score", "plays"]),
            "INVALID_PLAY_COUNT",
            "play count is not numeric",
            "NEGATIVE_PLAY_COUNT",
            "negative play count",
        );
        check_non_negative(
            errors,
            i,
            "EngagementStats",
            read_numeric_field(
                element,
                &[
                    "total_play_duration_ms",
                    "totalPlayDurationMs",
                    "totalDuration",
                    "total_duration",
                    "durationMs",
                    "duration_ms",
                ],
            ),
            "INVALID_TOTAL_DURATION",
            "total duration is not numeric",
            "NEGATIVE_TOTAL_DURATION",
            "negative total duration",
        );
        check_non_negative(
            errors,
            i,
            "EngagementStats",
            read_numeric_field(
                element,
                &[
                    "last_played_timestamp",
                    "lastPlayedTimestamp",
                    "lastPlayedAt",
                    "last_played_at",
                    "timestamp",
                ],
            ),
            "INVALID_LAST_PLAYED_TIMESTAMP",
            "last played timestamp is not numeric",
            "NEGATIVE_LAST_PLAYED_TIMESTAMP",
            "negative last played timestamp",
        );
    }
}

#[allow(clippy::too_many_arguments)]
fn check_non_negative(
    errors: &mut Errors,
    index: usize,
    label: &str,
    field: NumericField,
    invalid_code: &str,
    invalid_message: &str,
    negative_code: &str,
    negative_message: &str,
) {
    if field.present && field.value.is_none() {
        errors.push(invalid_code, format!("{label}[{index}]: {invalid_message}"));
    } else if field.value.unwrap_or(0) < 0 {
        errors.push(
            negative_code,
            format!("{label}[{index}]: {negative_message}"),
        );
    }
}

fn validate_playback_history(array: &[Json], errors: &mut Errors) {
    for (i, element) in array.iter().enumerate() {
        if !matches!(element, Json::Obj(_)) {
            continue;
        }
        // Kotlin: obj.get("durationMs")?.asLong ?: 0 (throws on bad types).
        match element.get("durationMs") {
            None | Some(Json::Null) => {}
            Some(v) => match v.coerced_i64() {
                Some(duration_ms) => {
                    if duration_ms < 0 {
                        errors.push(
                            "NEGATIVE_DURATION",
                            format!("PlaybackHistory[{i}]: negative duration"),
                        );
                    }
                }
                None => errors.push(
                    "INVALID_FIELD_TYPE",
                    format!("PlaybackHistory[{i}]: durationMs is not numeric"),
                ),
            },
        }
    }
}

fn validate_artist_images(array: &[Json], errors: &mut Errors) {
    for (i, element) in array.iter().enumerate() {
        if !matches!(element, Json::Obj(_)) {
            continue;
        }
        match direct_string_field(element, "imageUrl") {
            Ok(image_url) => {
                let image_url = image_url.unwrap_or_default();
                if !image_url.is_empty() && !image_url.starts_with("https://") {
                    errors.push(
                        "INSECURE_URL",
                        format!("ArtistImages[{i}]: URL is not HTTPS"),
                    );
                }
                if utf16_len(&image_url) > 2000 {
                    errors.push(
                        "URL_TOO_LONG",
                        format!("ArtistImages[{i}]: URL exceeds 2000 chars"),
                    );
                }
            }
            Err(()) => errors.push(
                "INVALID_FIELD_TYPE",
                format!("ArtistImages[{i}]: imageUrl is not a string"),
            ),
        }
    }
}

fn validate_transitions(array: &[Json], errors: &mut Errors) {
    for (i, element) in array.iter().enumerate() {
        if !matches!(element, Json::Obj(_)) {
            continue;
        }
        match element.get("settings") {
            None | Some(Json::Null) => {}
            Some(settings @ Json::Obj(_)) => match settings.get("durationMs") {
                None | Some(Json::Null) => {}
                Some(v) => match v.coerced_i64() {
                    Some(duration_ms) => {
                        if !(0..=30_000).contains(&duration_ms) {
                            errors.push(
                                "INVALID_TRANSITION_DURATION",
                                format!("Transitions[{i}]: duration out of range"),
                            );
                        }
                    }
                    None => errors.push(
                        "INVALID_FIELD_TYPE",
                        format!("Transitions[{i}]: durationMs is not numeric"),
                    ),
                },
            },
            Some(_) => errors.push(
                "INVALID_FIELD_TYPE",
                format!("Transitions[{i}]: settings is not a JSON object"),
            ),
        }
    }
}

fn validate_audio_bookmarks(array: &[Json], errors: &mut Errors) {
    for (i, element) in array.iter().enumerate() {
        if !matches!(element, Json::Obj(_)) {
            continue;
        }
        let song_id = read_string_field(element, &["songId", "song_id"]);
        if song_id.map(|s| s.trim().is_empty()).unwrap_or(true) {
            errors.push(
                "MISSING_SONG_ID",
                format!("AudioBookmarks[{i}]: missing songId"),
            );
        }
        let timestamp = read_numeric_field(element, &["timestampMs", "timestamp_ms"]);
        if timestamp.present && timestamp.value.map(|v| v < 0).unwrap_or(true) {
            errors.push(
                "INVALID_TIMESTAMP",
                format!("AudioBookmarks[{i}]: invalid timestampMs"),
            );
        }
    }
}

fn validate_preference_entries(json: &Json, module_key: &str, errors: &mut Errors) {
    let array = match json {
        Json::Arr(items) => items,
        _ => return, // Kotlin returns silently for non-arrays here
    };
    for (i, element) in array.iter().enumerate() {
        if !matches!(element, Json::Obj(_)) {
            continue;
        }
        match direct_string_field(element, "key") {
            Ok(key) => {
                if key.map(|k| k.trim().is_empty()).unwrap_or(true) {
                    errors.push("MISSING_PREF_KEY", format!("Preference[{i}]: missing key"));
                }
            }
            Err(()) => errors.push(
                "INVALID_FIELD_TYPE",
                format!("Preference[{i}]: key is not a string"),
            ),
        }
        match direct_string_field(element, "type") {
            Ok(pref_type) => {
                let valid = pref_type
                    .as_deref()
                    .map(|t| VALID_PREF_TYPES.contains(&t))
                    .unwrap_or(false);
                if !valid {
                    errors.push(
                        "INVALID_PREF_TYPE",
                        format!(
                            "Preference[{i}]: invalid type '{}'",
                            pref_type.as_deref().unwrap_or("null")
                        ),
                    );
                }
            }
            Err(()) => errors.push(
                "INVALID_FIELD_TYPE",
                format!("Preference[{i}]: type is not a string"),
            ),
        }
        let _ = module_key; // Kotlin carries it on the error object, not the text
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn codes(errors: &[String]) -> Vec<&str> {
        errors
            .iter()
            .map(|e| e.split(':').next().unwrap_or(""))
            .collect()
    }

    #[test]
    fn valid_old_style_payloads_accepted_for_each_module() {
        let cases: &[(&str, &str)] = &[
            // Legacy playlists: preference-entry array form.
            (
                "playlists",
                r#"[{"key":"user_playlists_json_v1","type":"string","stringValue":"[]"}]"#,
            ),
            // Current playlists: object form.
            (
                "playlists",
                r#"{"playlists":[{"id":"p1","name":"Mix"}],"playlistsSortOption":"name"}"#,
            ),
            (
                "global_settings",
                r#"[{"key":"theme","type":"string","stringValue":"dark"},{"key":"count","type":"int","intValue":5},{"key":"enabled","type":"boolean","booleanValue":true}]"#,
            ),
            ("favorites", r#"[{"songId":123,"addedAt":1700000000000}]"#),
            (
                "favorites",
                r#"[{"song_id":"123","added_at":1700000000000}]"#,
            ),
            (
                "lyrics",
                r#"[{"songId":"1","content":"la la","source":"manual"}]"#,
            ),
            ("search_history", r#"[{"query":"rock","timestamp":1}]"#),
            (
                "transitions",
                r#"[{"fromSongId":"1","toSongId":"2","settings":{"durationMs":3000}}]"#,
            ),
            (
                "engagement_stats",
                r#"[{"songId":"123","playCount":4,"totalDuration":9000,"lastPlayedTimestamp":1700000000000}]"#,
            ),
            (
                "playback_history",
                r#"[{"songId":"123","timestamp":1700000000000,"durationMs":500}]"#,
            ),
            ("quick_fill", r#"[{"key":"genre_rock","type":"string"}]"#),
            ("quick_fill", r#"{"anything":true}"#), // Kotlin accepts non-array here
            (
                "artist_images",
                r#"[{"artistName":"Test","imageUrl":"https://cdn.example.com/img.jpg"}]"#,
            ),
            ("equalizer", r#"[{"key":"preset","type":"string_set"}]"#),
            ("equalizer", r#"{"preset":"rock"}"#), // Kotlin accepts non-array here
            (
                "audio_bookmarks",
                r#"[{"songId":"42","timestampMs":12000,"label":"chorus"}]"#,
            ),
            ("favorites", "[]"),
            ("unknown_future_module", r#"{"whatever":[1,2,3]}"#),
        ];
        for (module, payload) in cases {
            let errors = validate_module_detailed(module, payload);
            assert!(errors.is_empty(), "{module} {payload} -> {errors:?}");
        }
    }

    #[test]
    fn invalid_json_and_shape_caught() {
        assert_eq!(
            codes(&validate_module_detailed("favorites", "not valid json{")),
            ["INVALID_JSON"]
        );
        assert_eq!(
            codes(&validate_module_detailed("favorites", r#"{"key":"value"}"#)),
            ["NOT_ARRAY"]
        );
        assert_eq!(
            codes(&validate_module_detailed(
                "global_settings",
                r#"{"key":"x"}"#
            )),
            ["NOT_ARRAY"]
        );
        assert_eq!(
            codes(&validate_module_detailed("playlists", "42")),
            ["INVALID_PLAYLISTS_PAYLOAD"]
        );
        // Depth cap.
        let deep = "[".repeat(200) + &"]".repeat(200);
        assert_eq!(
            codes(&validate_module_detailed("favorites", &deep)),
            ["INVALID_JSON"]
        );
    }

    #[test]
    fn entry_cap_caught() {
        let payload = format!(
            "[{}]",
            vec!["{\"songId\":1}"; MAX_ENTRIES_PER_MODULE + 1].join(",")
        );
        assert_eq!(
            codes(&validate_module_detailed("favorites", &payload)),
            ["TOO_MANY_ENTRIES"]
        );
    }

    #[test]
    fn invalid_field_types_and_values_caught() {
        let cases: &[(&str, &str, &str)] = &[
            ("favorites", r#"[{"songId":0}]"#, "INVALID_SONG_ID"),
            ("favorites", r#"[{"songId":"oops"}]"#, "INVALID_SONG_ID"),
            ("favorites", r#"[{}]"#, "INVALID_SONG_ID"),
            (
                "lyrics",
                r#"[{"content":{"nested":1}}]"#,
                "INVALID_FIELD_TYPE",
            ),
            ("search_history", r#"[{"query":[1]}]"#, "INVALID_FIELD_TYPE"),
            (
                "engagement_stats",
                r#"[{"playCount":"oops","totalDuration":-5,"lastPlayedTimestamp":"bad"}]"#,
                "MISSING_SONG_ID",
            ),
            (
                "engagement_stats",
                r#"[{"songId":"1","playCount":-1}]"#,
                "NEGATIVE_PLAY_COUNT",
            ),
            (
                "engagement_stats",
                r#"[{"songId":"1"},{"songId":"1"}]"#,
                "DUPLICATE_SONG_ID",
            ),
            ("engagement_stats", r#"[42]"#, "INVALID_ENGAGEMENT_ENTRY"),
            (
                "playback_history",
                r#"[{"durationMs":-500}]"#,
                "NEGATIVE_DURATION",
            ),
            (
                "playback_history",
                r#"[{"durationMs":"soon"}]"#,
                "INVALID_FIELD_TYPE",
            ),
            (
                "artist_images",
                r#"[{"imageUrl":"http://insecure.com/img.jpg"}]"#,
                "INSECURE_URL",
            ),
            (
                "transitions",
                r#"[{"settings":{"durationMs":50000}}]"#,
                "INVALID_TRANSITION_DURATION",
            ),
            (
                "transitions",
                r#"[{"settings":"fast"}]"#,
                "INVALID_FIELD_TYPE",
            ),
            (
                "global_settings",
                r#"[{"key":"theme","type":"invalid_type"}]"#,
                "INVALID_PREF_TYPE",
            ),
            (
                "global_settings",
                r#"[{"type":"string"}]"#,
                "MISSING_PREF_KEY",
            ),
            (
                "audio_bookmarks",
                r#"[{"timestampMs":5}]"#,
                "MISSING_SONG_ID",
            ),
            (
                "audio_bookmarks",
                r#"[{"songId":"1","timestampMs":-1}]"#,
                "INVALID_TIMESTAMP",
            ),
            (
                "playlists",
                r#"{"playlists":[{"name":"Mix"}]}"#,
                "MISSING_PLAYLIST_ID",
            ),
            (
                "playlists",
                r#"{"playlists":[{"id":"p1"}]}"#,
                "MISSING_PLAYLIST_NAME",
            ),
            (
                "playlists",
                r#"{"playlists":[42]}"#,
                "INVALID_PLAYLIST_ENTRY",
            ),
        ];
        for (module, payload, expected) in cases {
            let errors = validate_module_detailed(module, payload);
            assert!(
                codes(&errors).contains(expected),
                "{module} {payload} -> {errors:?}, expected {expected}"
            );
        }
    }

    #[test]
    fn string_length_caps_caught() {
        let lyrics = format!(r#"[{{"content":"{}"}}]"#, "a".repeat(MAX_STRING_LENGTH + 1));
        assert_eq!(
            codes(&validate_module_detailed("lyrics", &lyrics)),
            ["LYRICS_TOO_LONG"]
        );
        let query = format!(r#"[{{"query":"{}"}}]"#, "a".repeat(501));
        assert_eq!(
            codes(&validate_module_detailed("search_history", &query)),
            ["QUERY_TOO_LONG"]
        );
        let url = format!(
            r#"[{{"imageUrl":"https://example.com/{}"}}]"#,
            "a".repeat(2000)
        );
        assert_eq!(
            codes(&validate_module_detailed("artist_images", &url)),
            ["URL_TOO_LONG"]
        );
        // A long preference value is NOT capped by Kotlin (playlists JSON).
        let pref = format!(
            r#"[{{"key":"user_playlists_json_v1","type":"string","stringValue":"{}"}}]"#,
            "a".repeat(MAX_STRING_LENGTH + 1)
        );
        assert!(validate_module_detailed("playlists", &pref).is_empty());
    }

    #[test]
    fn gson_coercions_accepted() {
        // Numeric/boolean primitives coerce to strings; numeric strings to longs.
        assert!(validate_module_detailed("lyrics", r#"[{"content":123}]"#).is_empty());
        assert!(
            validate_module_detailed("playback_history", r#"[{"durationMs":"500"}]"#).is_empty()
        );
        assert!(validate_module_detailed(
            "engagement_stats",
            r#"[{"songId":123,"playCount":"3"}]"#
        )
        .is_empty());
        // Non-object entries are skipped where Kotlin skips them.
        assert!(validate_module_detailed("favorites", "[42,null]").is_empty());
    }

    #[test]
    fn sanitizer_ports_content_sanitizer() {
        assert_eq!(sanitize_content("  hello  "), "hello");
        assert_eq!(sanitize_content(&"a".repeat(20_000)).len(), 10_000);
        let cleaned = sanitize_content("Hello\tWorld\n\u{0}\u{1}\u{2}Test\u{7f}");
        assert_eq!(cleaned, "Hello\tWorld\nTest");
        assert_eq!(
            sanitize_url("https://cdn.example.com/image.jpg"),
            "https://cdn.example.com/image.jpg"
        );
        assert_eq!(
            sanitize_url("http://example.com/image.jpg"),
            "http://example.com/image.jpg"
        );
        assert_eq!(sanitize_url("ftp://files.example.com/image.jpg"), "");
        assert_eq!(
            sanitize_url(&format!("https://example.com/{}", "a".repeat(3000))).len(),
            2000
        );
        assert!(is_valid_module_key("global_settings"));
        assert!(!is_valid_module_key(""));
        assert!(!is_valid_module_key("../path_traversal"));
        assert!(!is_valid_module_key("UPPERCASE"));
        assert!(!is_valid_module_key("has-dashes"));
    }

    #[test]
    fn restore_plan_orders_and_filters() {
        let available: Vec<String> = ["favorites", "playlists", "bogus", "lyrics", "favorites"]
            .iter()
            .map(|s| s.to_string())
            .collect();
        // Empty selection = planner default: all available, enum order.
        assert_eq!(
            restore_plan(&available, &[]),
            ["playlists", "favorites", "lyrics"]
        );
        let selected: Vec<String> = ["lyrics", "favorites", "audio_bookmarks", "bogus"]
            .iter()
            .map(|s| s.to_string())
            .collect();
        assert_eq!(restore_plan(&available, &selected), ["favorites", "lyrics"]);
        assert!(restore_plan(&[], &selected).is_empty());
    }

    #[test]
    fn legacy_v2_extraction() {
        let json = r#"{
            "formatVersion": 2,
            "exportedAtEpochMs": 1700000000000,
            "availableSections": ["playlists", "global_settings", "favorites"],
            "playlists": [{"key":"user_playlists_json_v1","type":"string","stringValue":"[]"}],
            "globalSettings": [{"key":"app_theme","type":"string","stringValue":"dark"}],
            "favorites": [{"songId":123,"addedAt":1700000000000}],
            "lyrics": [{"songId":"1","content":"x"}]
        }"#;
        let modules = legacy_modules(json);
        let keys: Vec<&str> = modules.iter().map(|(k, _)| k.as_str()).collect();
        // lyrics present but not in availableSections -> skipped.
        assert_eq!(keys, ["playlists", "global_settings", "favorites"]);
        assert_eq!(modules[2].1, r#"[{"songId":123,"addedAt":1700000000000}]"#);
        // Extracted payloads validate cleanly.
        for (key, payload) in &modules {
            assert!(validate_module_detailed(key, payload).is_empty(), "{key}");
        }
    }

    #[test]
    fn legacy_v1_preferences_split() {
        let json = r#"{
            "formatVersion": 1,
            "exportedAtEpochMs": 1600000000000,
            "availableSections": ["playlists", "global_settings", "search_history"],
            "preferences": [
                {"key":"user_playlists_json_v1","type":"string","stringValue":"[]"},
                {"key":"app_theme","type":"string","stringValue":"dark"},
                {"key":"crossfade_duration","type":"int","intValue":6000}
            ],
            "searchHistory": [{"query":"rock"}],
            "favorites": []
        }"#;
        let modules = legacy_modules(json);
        let keys: Vec<&str> = modules.iter().map(|(k, _)| k.as_str()).collect();
        assert_eq!(keys, ["playlists", "global_settings", "search_history"]);
        assert!(modules[0].1.contains("user_playlists_json_v1"));
        assert!(!modules[1].1.contains("user_playlists_json_v1"));
        assert!(modules[1].1.contains("app_theme"));
    }

    #[test]
    fn legacy_malformed_and_empty() {
        assert!(legacy_modules("not json{").is_empty());
        assert!(legacy_modules("[1,2,3]").is_empty());
        assert!(legacy_modules(
            r#"{"formatVersion":2,"exportedAtEpochMs":1,"availableSections":[]}"#
        )
        .is_empty());
        // Missing formatVersion defaults to v1, as in Kotlin.
        let modules =
            legacy_modules(r#"{"availableSections":["favorites"],"favorites":[{"songId":1}]}"#);
        assert_eq!(modules.len(), 1);
        assert_eq!(modules[0].0, "favorites");
    }
}
