//! Bounded hand-rolled JSON value + parser shared by the backup and cloud
//! (Navidrome/Jellyfin) engines. No serde, no dependencies.
//!
//! The parser is Gson-lenient where cheap (single quotes, unquoted
//! keys/values, trailing commas, `=`/`;` separators, comments) so it never
//! rejects a payload the previous Kotlin parsers accepted, except for the
//! documented bounds: payload <= 64 MiB, nesting depth <= 64, and trailing
//! content after the document (org.json ignored trailing garbage after the
//! root object; here that fails closed instead of succeeding).
//!
//! Duplicate object keys are preserved in order; `Json::get` returns the
//! last value, matching both Gson and org.json.

/// Maximum payload size accepted by the bounded JSON parser (64 MiB).
pub const MAX_PAYLOAD_BYTES: usize = 64 * 1024 * 1024;
/// Maximum JSON nesting depth.
pub const MAX_JSON_DEPTH: usize = 64;

// ---------------------------------------------------------------------------
// Bounded JSON value + parser (Gson-lenient where cheap: single quotes,
// unquoted keys/values, trailing commas, `=`/`;` separators, comments)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq)]
pub(crate) enum Json {
    Null,
    Bool(bool),
    /// Raw lexeme preserved so legacy re-serialization round-trips numbers.
    Num(String),
    Str(String),
    Arr(Vec<Json>),
    Obj(Vec<(String, Json)>),
}

impl Json {
    pub(crate) fn get(&self, key: &str) -> Option<&Json> {
        match self {
            // Gson keeps the last duplicate key.
            Json::Obj(entries) => entries.iter().rev().find(|(k, _)| k == key).map(|(_, v)| v),
            _ => None,
        }
    }

    pub(crate) fn is_primitive(&self) -> bool {
        matches!(self, Json::Bool(_) | Json::Num(_) | Json::Str(_))
    }

    /// Gson `JsonPrimitive.getAsString()`: numbers/booleans coerce to text.
    pub(crate) fn coerced_string(&self) -> Option<String> {
        match self {
            Json::Str(s) => Some(s.clone()),
            Json::Num(raw) => Some(raw.clone()),
            Json::Bool(b) => Some(b.to_string()),
            _ => None,
        }
    }

    pub(crate) fn num_to_i64(raw: &str) -> i64 {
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
    pub(crate) fn coerced_i64(&self) -> Option<i64> {
        match self {
            Json::Num(raw) => Some(Self::num_to_i64(raw)),
            // Long.parseLong: no trimming, optional sign.
            Json::Str(s) => s.parse::<i64>().ok(),
            Json::Bool(b) => Some(if *b { 1 } else { 0 }),
            _ => None,
        }
    }

    pub(crate) fn write_to(&self, out: &mut String) {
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

    pub(crate) fn to_json_string(&self) -> String {
        let mut out = String::new();
        self.write_to(&mut out);
        out
    }
}

pub(crate) fn write_json_string(s: &str, out: &mut String) {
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

pub(crate) struct Parser<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> Parser<'a> {
    pub(crate) fn new(input: &'a str) -> Self {
        Parser {
            bytes: input.as_bytes(),
            pos: 0,
        }
    }

    pub(crate) fn peek(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    pub(crate) fn skip_ws_and_comments(&mut self) {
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

    pub(crate) fn parse_document(&mut self) -> Option<Json> {
        let value = self.parse_value(0)?;
        self.skip_ws_and_comments();
        // Gson: "Did not consume entire document" is an error.
        if self.pos != self.bytes.len() {
            return None;
        }
        Some(value)
    }

    pub(crate) fn parse_value(&mut self, depth: usize) -> Option<Json> {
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

    pub(crate) fn parse_array(&mut self, depth: usize) -> Option<Json> {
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

    pub(crate) fn parse_object(&mut self, depth: usize) -> Option<Json> {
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

    pub(crate) fn parse_unquoted_key(&mut self) -> Option<String> {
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

    pub(crate) fn parse_string(&mut self) -> Option<String> {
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

    pub(crate) fn next_char(&mut self) -> Option<char> {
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

    pub(crate) fn parse_hex4(&mut self) -> Option<u32> {
        let mut value: u32 = 0;
        for _ in 0..4 {
            let b = self.peek()?;
            self.pos += 1;
            value = value * 16 + (b as char).to_digit(16)?;
        }
        Some(value)
    }

    pub(crate) fn parse_unicode_escape(&mut self) -> Option<char> {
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

    pub(crate) fn parse_literal(&mut self) -> Option<Json> {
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

pub(crate) fn is_number_lexeme(raw: &str) -> bool {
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

pub(crate) fn parse_json(payload: &str) -> Option<Json> {
    if payload.len() > MAX_PAYLOAD_BYTES {
        return None;
    }
    Parser::new(payload).parse_document()
}
