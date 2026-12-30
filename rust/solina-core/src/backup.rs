//! Backup validation / planning engine (no keys, passwords or secrets —
//! crypto stays in Kotlin `BackupCrypto`).
//!
//! Mirrors, from the Kotlin side:
//! - `BackupFormatDetector.detect` (PXPL magic routing),
//! - `ManifestValidator.validate` (exact codes, messages, severities)
//!   and its strict `sha256:` checksum verification,
//! - `BackupFileValidator.validateZipSafety` limits (256 MiB total
//!   decompressed, 100x compression ratio, path traversal, `.json`-only
//!   entries),
//! - `ModuleSchemaValidator` top-level shape rules (structural codes
//!   only: `INVALID_JSON`, `NOT_ARRAY`, `TOO_MANY_ENTRIES` — per-entry
//!   warning checks stay in Kotlin so old backups are never rejected
//!   more strictly here than there).
//!
//! Error strings from [`zip_safety_issues`] and
//! [`validate_module_payload`] are prefixed `"CODE: message"`; the
//! Kotlin wiring parses that prefix. No external crates; SHA-256 is
//! implemented below. The file also compiles standalone with
//! `rustc --test`. Malformed input yields `None`/issues, never a panic.

/// `BackupFileValidator.MAX_TOTAL_DECOMPRESSED_BYTES` (256 MiB).
pub const MAX_TOTAL_DECOMPRESSED_BYTES: u64 = 256 * 1024 * 1024;
/// `BackupFileValidator.MAX_ZIP_RATIO`.
pub const MAX_ZIP_RATIO: u64 = 100;
/// `ModuleSchemaValidator.MAX_ENTRIES_PER_MODULE`.
pub const MAX_ENTRIES_PER_MODULE: usize = 100_000;
/// Cap on a module payload accepted by [`validate_module_payload`].
pub const MAX_PAYLOAD_BYTES: usize = 64 * 1024 * 1024;
/// Cap on central-directory entries accepted by [`scan_zip_entries`].
pub const MAX_ZIP_ENTRIES: usize = 10_000;
/// Cap on a single ZIP entry name length.
pub const MAX_ZIP_NAME_BYTES: usize = 4_096;
/// JSON nesting depth cap for [`validate_module_payload`].
pub const MAX_JSON_DEPTH: usize = 128;

// ---------------------------------------------------------------------------
// Format detection (BackupFormatDetector)
// ---------------------------------------------------------------------------

/// Detect the backup container format from header bytes, exactly like
/// Kotlin `BackupFormatDetector.detect`:
///
/// - `0` unknown
/// - `1` PXPL_V4_ENCRYPTED (`PXPL` + `EC`)
/// - `2` PXPL_V3_ZIP (`PXPL` + `PK`)
/// - `3` PXPL_V2_GZIP (`PXPL` + gzip magic, `PXPL` + anything else, or a
///   bare `PXPL` shorter than 8 bytes)
/// - `4` LEGACY_GZIP (gzip magic without PXPL)
/// - `5` LEGACY_RAW (leading `{`)
///
/// Headers shorter than 4 bytes are always unknown, even `{`.
pub fn detect_format(header: &[u8]) -> u8 {
    if header.len() < 4 {
        return 0;
    }
    let has_pxpl_magic = &header[..4] == b"PXPL";
    if has_pxpl_magic {
        if header.len() < 8 {
            return 3;
        }
        let (a, b) = (header[4], header[5]);
        if a == b'P' && b == b'K' {
            return 2;
        }
        // Encrypted container marker: EC01 (see BackupCrypto).
        if a == b'E' && b == b'C' {
            return 1;
        }
        if a == 0x1F && b == 0x8B {
            return 3;
        }
        return 3;
    }
    if header[0] == 0x1F && header[1] == 0x8B {
        return 4;
    }
    if header[0] == b'{' {
        return 5;
    }
    0
}

// ---------------------------------------------------------------------------
// SHA-256 (self-contained, FIPS 180-4)
// ---------------------------------------------------------------------------

const SHA256_K: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

fn sha256_digest(data: &[u8]) -> [u8; 32] {
    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab,
        0x5be0cd19,
    ];
    // Padded message: data || 0x80 || zeros || 64-bit BE bit length.
    let bit_len = (data.len() as u64).wrapping_mul(8);
    let mut msg = Vec::with_capacity(data.len() + 72);
    msg.extend_from_slice(data);
    msg.push(0x80);
    while msg.len() % 64 != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bit_len.to_be_bytes());

    let mut w = [0u32; 64];
    for block in msg.chunks_exact(64) {
        for i in 0..16 {
            w[i] = u32::from_be_bytes([
                block[i * 4],
                block[i * 4 + 1],
                block[i * 4 + 2],
                block[i * 4 + 3],
            ]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }
        let (mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh) =
            (h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7]);
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let temp1 = hh
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(SHA256_K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let temp2 = s0.wrapping_add(maj);
            hh = g;
            g = f;
            f = e;
            e = d.wrapping_add(temp1);
            d = c;
            c = b;
            b = a;
            a = temp1.wrapping_add(temp2);
        }
        h[0] = h[0].wrapping_add(a);
        h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c);
        h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e);
        h[5] = h[5].wrapping_add(f);
        h[6] = h[6].wrapping_add(g);
        h[7] = h[7].wrapping_add(hh);
    }
    let mut out = [0u8; 32];
    for (i, word) in h.iter().enumerate() {
        out[i * 4..i * 4 + 4].copy_from_slice(&word.to_be_bytes());
    }
    out
}

/// Lowercase hex SHA-256 of `data` (same rendering as Kotlin's
/// `"%02x".format(it)` join in `ManifestValidator`).
pub fn sha256_hex(data: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let digest = sha256_digest(data);
    let mut out = String::with_capacity(64);
    for byte in digest {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0F) as usize] as char);
    }
    out
}

/// Strict checksum verification, mirroring
/// `ManifestValidator.verifyChecksum`: `expected` must carry the exact
/// lowercase `sha256:` prefix (a blank checksum or unknown algorithm is
/// a failure, never a skipped check); the hex part is compared
/// case-insensitively.
pub fn verify_checksum(payload: &[u8], expected: &str) -> bool {
    let expected_hash = match expected.strip_prefix("sha256:") {
        Some(rest) => rest,
        None => return false,
    };
    let actual = sha256_hex(payload);
    expected_hash.len() == actual.len() && expected_hash.eq_ignore_ascii_case(&actual)
}

// ---------------------------------------------------------------------------
// Manifest validation (ManifestValidator)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ManifestIssue {
    pub code: String,
    pub message: String,
    pub module: Option<String>,
    /// `true` = Kotlin `Severity.WARNING`, `false` = `Severity.ERROR`.
    pub warning: bool,
}

/// Validate manifest header fields with the exact codes, messages,
/// severities and ordering of Kotlin `ManifestValidator.validate`.
/// `now_ms` is passed in (Kotlin reads `System.currentTimeMillis()`);
/// `min_version` / `current_version` are
/// `BackupManifest.MIN_SUPPORTED_VERSION` / `CURRENT_SCHEMA_VERSION`
/// (1 / 4 at time of writing); `known_keys` are the `BackupSection`
/// keys. Note Kotlin returns `Invalid` even when only warnings exist —
/// severity handling is the caller's, via [`ManifestIssue::warning`].
pub fn validate_manifest(
    schema_version: i64,
    created_at_ms: i64,
    now_ms: i64,
    module_keys: &[String],
    known_keys: &[String],
    min_version: i64,
    current_version: i64,
) -> Vec<ManifestIssue> {
    let mut issues = Vec::new();
    if schema_version < min_version {
        issues.push(ManifestIssue {
            code: "SCHEMA_TOO_OLD".to_string(),
            message: format!("Backup schema version {schema_version} is not supported."),
            module: None,
            warning: false,
        });
    }
    if schema_version > current_version {
        issues.push(ManifestIssue {
            code: "SCHEMA_TOO_NEW".to_string(),
            message: format!(
                "Backup was created with a newer app version (schema v{schema_version}). Some data may not be restored."
            ),
            module: None,
            warning: true,
        });
    }
    if created_at_ms > now_ms.saturating_add(86_400_000) {
        issues.push(ManifestIssue {
            code: "TIMESTAMP_FUTURE".to_string(),
            message: "Backup has a timestamp in the future.".to_string(),
            module: None,
            warning: true,
        });
    }
    if created_at_ms < 1_700_000_000_000 {
        issues.push(ManifestIssue {
            code: "TIMESTAMP_OLD".to_string(),
            message: "Backup has an unusually old timestamp.".to_string(),
            module: None,
            warning: true,
        });
    }
    for key in module_keys {
        if !known_keys.iter().any(|known| known == key) {
            issues.push(ManifestIssue {
                code: "UNKNOWN_MODULE".to_string(),
                message: format!("Unknown module '{key}' in backup. It will be skipped."),
                module: Some(key.clone()),
                warning: true,
            });
        }
    }
    issues
}

// ---------------------------------------------------------------------------
// ZIP central-directory scan + safety (BackupFileValidator)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ZipEntryInfo {
    pub name: String,
    pub compressed_size: u64,
    pub uncompressed_size: u64,
}

fn read_u16_le(bytes: &[u8], pos: usize) -> Option<u16> {
    let end = pos.checked_add(2)?;
    if end > bytes.len() {
        return None;
    }
    Some(u16::from_le_bytes([bytes[pos], bytes[pos + 1]]))
}

fn read_u32_le(bytes: &[u8], pos: usize) -> Option<u32> {
    let end = pos.checked_add(4)?;
    if end > bytes.len() {
        return None;
    }
    Some(u32::from_le_bytes([
        bytes[pos],
        bytes[pos + 1],
        bytes[pos + 2],
        bytes[pos + 3],
    ]))
}

/// Parse the ZIP End-Of-Central-Directory record and the central
/// directory, returning entry names and sizes without decompressing.
///
/// Accepts either a bare ZIP or a PXPL-prefixed one (`PXPL` + ZIP, the
/// PXPL_V3_ZIP layout; central-directory offsets are relative to the
/// ZIP start). Bounded: at most [`MAX_ZIP_ENTRIES`] entries, names at
/// most [`MAX_ZIP_NAME_BYTES`] bytes. Malformed input, multi-disk
/// archives and ZIP64 (0xFFFF/0xFFFFFFFF sentinel fields) return `None`
/// — ZIP64 support is deferred; Kotlin's streaming reader remains the
/// fallback for such files.
pub fn scan_zip_entries(bytes: &[u8]) -> Option<Vec<ZipEntryInfo>> {
    const EOCD_SIG: u32 = 0x0605_4B50;
    const CENTRAL_SIG: u32 = 0x0201_4B50;
    if bytes.len() < 22 {
        return None;
    }
    // EOCD is in the last 22 + 65535 (max comment) bytes.
    let search_start = bytes.len().saturating_sub(22 + 65_535);
    let mut eocd: Option<usize> = None;
    let mut pos = bytes.len() - 22;
    loop {
        if read_u32_le(bytes, pos) == Some(EOCD_SIG) {
            let comment_len = read_u16_le(bytes, pos + 20)? as usize;
            if pos + 22 + comment_len == bytes.len() {
                eocd = Some(pos);
                break;
            }
        }
        if pos == search_start {
            break;
        }
        pos -= 1;
    }
    let eocd = eocd?;
    // Reject multi-disk archives.
    if read_u16_le(bytes, eocd + 4)? != 0 || read_u16_le(bytes, eocd + 6)? != 0 {
        return None;
    }
    let entries_this_disk = read_u16_le(bytes, eocd + 8)? as usize;
    let entries_total = read_u16_le(bytes, eocd + 10)? as usize;
    if entries_this_disk != entries_total || entries_total > MAX_ZIP_ENTRIES {
        return None;
    }
    let cd_size = read_u32_le(bytes, eocd + 12)? as usize;
    let cd_offset = read_u32_le(bytes, eocd + 16)? as usize;
    if cd_size == 0xFFFF_FFFF || cd_offset == 0xFFFF_FFFF {
        return None; // ZIP64 sentinel
    }
    // Locate the central directory, allowing a 4-byte PXPL prefix.
    let base = if cd_offset
        .checked_add(cd_size)
        .map(|end| end <= eocd)
        .unwrap_or(false)
        && (entries_total == 0 || read_u32_le(bytes, cd_offset) == Some(CENTRAL_SIG))
    {
        0
    } else if bytes.starts_with(b"PXPL")
        && cd_offset
            .checked_add(cd_size)
            .and_then(|end| end.checked_add(4))
            .map(|end| end <= eocd)
            .unwrap_or(false)
        && (entries_total == 0 || read_u32_le(bytes, cd_offset + 4) == Some(CENTRAL_SIG))
    {
        4
    } else {
        return None;
    };
    let cd_start = base + cd_offset;
    let cd_end = cd_start + cd_size;
    if cd_end > eocd {
        return None;
    }

    let mut entries = Vec::with_capacity(entries_total);
    let mut cursor = cd_start;
    for _ in 0..entries_total {
        if cursor + 46 > cd_end || read_u32_le(bytes, cursor)? != CENTRAL_SIG {
            return None;
        }
        let compressed = read_u32_le(bytes, cursor + 20)?;
        let uncompressed = read_u32_le(bytes, cursor + 24)?;
        if compressed == 0xFFFF_FFFF || uncompressed == 0xFFFF_FFFF {
            return None; // ZIP64 sentinel
        }
        let name_len = read_u16_le(bytes, cursor + 28)? as usize;
        let extra_len = read_u16_le(bytes, cursor + 30)? as usize;
        let comment_len = read_u16_le(bytes, cursor + 32)? as usize;
        if name_len > MAX_ZIP_NAME_BYTES {
            return None;
        }
        let name_start = cursor + 46;
        let name_end = name_start.checked_add(name_len)?;
        if name_end > cd_end {
            return None;
        }
        let name = String::from_utf8_lossy(&bytes[name_start..name_end]).into_owned();
        entries.push(ZipEntryInfo {
            name,
            compressed_size: compressed as u64,
            uncompressed_size: uncompressed as u64,
        });
        cursor = name_end
            .checked_add(extra_len)
            .and_then(|v| v.checked_add(comment_len))?;
        if cursor > cd_end {
            return None;
        }
    }
    Some(entries)
}

/// ZIP safety checks mirroring `BackupFileValidator.validateZipSafety`
/// limits. Each issue is `"CODE: message"`:
///
/// - `ZIP_PATH_TRAVERSAL` — name contains `..`, starts with `/` or `\`,
///   or carries a drive prefix (`C:` etc.),
/// - `ZIP_UNEXPECTED_ENTRY` — name does not end with `.json`
///   (Kotlin `Severity.WARNING`),
/// - `ZIP_TOO_LARGE` — total uncompressed size exceeds 256 MiB,
/// - `ZIP_BOMB` — total uncompressed exceeds 100x total compressed
///   (only when total compressed > 0).
///
/// Differences from Kotlin, by construction: sizes come from the
/// central directory instead of streaming decompression (so the ratio
/// denominator is the sum of entry compressed sizes, not the whole
/// file), and all issues are collected instead of returning on the
/// first error. Per-entry size limits (manifest 512 KiB / module
/// 16 MiB in `BackupReader`) are enforced by the reader, not here.
pub fn zip_safety_issues(entries: &[ZipEntryInfo]) -> Vec<String> {
    let mut issues = Vec::new();
    let mut total_uncompressed: u128 = 0;
    let mut total_compressed: u128 = 0;
    for entry in entries {
        let name = &entry.name;
        let drive_prefix = name.len() >= 2
            && name.as_bytes()[0].is_ascii_alphabetic()
            && name.as_bytes()[1] == b':';
        if name.contains("..") || name.starts_with('/') || name.starts_with('\\') || drive_prefix {
            issues.push(format!(
                "ZIP_PATH_TRAVERSAL: Suspicious zip entry path: {name}"
            ));
        }
        if !name.ends_with(".json") {
            issues.push(format!(
                "ZIP_UNEXPECTED_ENTRY: Unexpected file in backup: {name}"
            ));
        }
        total_uncompressed += entry.uncompressed_size as u128;
        total_compressed += entry.compressed_size as u128;
    }
    if total_uncompressed > MAX_TOTAL_DECOMPRESSED_BYTES as u128 {
        issues.push(format!(
            "ZIP_TOO_LARGE: Backup file expands beyond the {}MB safety limit.",
            MAX_TOTAL_DECOMPRESSED_BYTES / (1024 * 1024)
        ));
    }
    if total_compressed > 0 && total_uncompressed > total_compressed * (MAX_ZIP_RATIO as u128) {
        issues.push("ZIP_BOMB: Backup file has suspicious compression ratio.".to_string());
    }
    issues
}

// ---------------------------------------------------------------------------
// Module payload structural validation (ModuleSchemaValidator)
// ---------------------------------------------------------------------------

/// What the bounded JSON validator reports about the top-level value.
enum JsonTop {
    Array(usize),
    /// Object; `playlists_len` is the length of a top-level
    /// `"playlists"` array member when present (playlists module).
    Object(Option<usize>),
    Other,
}

struct JsonParser<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> JsonParser<'a> {
    fn peek(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    fn skip_ws(&mut self) {
        while matches!(self.peek(), Some(b' ' | b'\t' | b'\n' | b'\r')) {
            self.pos += 1;
        }
    }

    fn expect(&mut self, byte: u8) -> Result<(), ()> {
        if self.peek() == Some(byte) {
            self.pos += 1;
            Ok(())
        } else {
            Err(())
        }
    }

    /// Validate a string; when `capture` is set, also return its decoded
    /// contents (used only for object keys at the top level, so key
    /// length is capped by the caller checking the result).
    fn parse_string(&mut self, capture: bool) -> Result<Option<String>, ()> {
        self.expect(b'"')?;
        let mut out = if capture { Some(String::new()) } else { None };
        loop {
            let byte = self.peek().ok_or(())?;
            match byte {
                b'"' => {
                    self.pos += 1;
                    return Ok(out);
                }
                b'\\' => {
                    self.pos += 1;
                    let esc = self.peek().ok_or(())?;
                    self.pos += 1;
                    let decoded = match esc {
                        b'"' => '"',
                        b'\\' => '\\',
                        b'/' => '/',
                        b'b' => '\u{0008}',
                        b'f' => '\u{000C}',
                        b'n' => '\n',
                        b'r' => '\r',
                        b't' => '\t',
                        b'u' => {
                            let first = self.parse_hex4()?;
                            if (0xD800..0xDC00).contains(&first) {
                                // High surrogate: require a low one.
                                if self.peek() == Some(b'\\')
                                    && self.bytes.get(self.pos + 1) == Some(&b'u')
                                {
                                    self.pos += 2;
                                    let second = self.parse_hex4()?;
                                    if !(0xDC00..0xE000).contains(&second) {
                                        return Err(());
                                    }
                                    let c = 0x1_0000
                                        + (((first - 0xD800) as u32) << 10)
                                        + ((second - 0xDC00) as u32);
                                    char::from_u32(c).ok_or(())?
                                } else {
                                    return Err(());
                                }
                            } else if (0xDC00..0xE000).contains(&first) {
                                return Err(()); // lone low surrogate
                            } else {
                                char::from_u32(first as u32).ok_or(())?
                            }
                        }
                        _ => return Err(()),
                    };
                    if let Some(s) = out.as_mut() {
                        // Only short keys are ever compared; stop
                        // growing past a small bound.
                        if s.len() < 64 {
                            s.push(decoded);
                        }
                    }
                }
                0x00..=0x1F => return Err(()), // unescaped control char
                _ => {
                    // Consume one UTF-8 encoded char (input is &str, so
                    // sequences are already valid UTF-8).
                    let len = utf8_len(byte);
                    if self.pos + len > self.bytes.len() {
                        return Err(());
                    }
                    if let Some(s) = out.as_mut() {
                        if s.len() < 64 {
                            if let Ok(chunk) =
                                std::str::from_utf8(&self.bytes[self.pos..self.pos + len])
                            {
                                s.push_str(chunk);
                            }
                        }
                    }
                    self.pos += len;
                }
            }
        }
    }

    fn parse_hex4(&mut self) -> Result<u16, ()> {
        let mut value: u16 = 0;
        for _ in 0..4 {
            let byte = self.peek().ok_or(())?;
            let digit = match byte {
                b'0'..=b'9' => byte - b'0',
                b'a'..=b'f' => byte - b'a' + 10,
                b'A'..=b'F' => byte - b'A' + 10,
                _ => return Err(()),
            };
            value = (value << 4) | digit as u16;
            self.pos += 1;
        }
        Ok(value)
    }

    fn parse_number(&mut self) -> Result<(), ()> {
        if self.peek() == Some(b'-') {
            self.pos += 1;
        }
        match self.peek() {
            Some(b'0') => self.pos += 1,
            Some(b'1'..=b'9') => {
                while matches!(self.peek(), Some(b'0'..=b'9')) {
                    self.pos += 1;
                }
            }
            _ => return Err(()),
        }
        if self.peek() == Some(b'.') {
            self.pos += 1;
            if !matches!(self.peek(), Some(b'0'..=b'9')) {
                return Err(());
            }
            while matches!(self.peek(), Some(b'0'..=b'9')) {
                self.pos += 1;
            }
        }
        if matches!(self.peek(), Some(b'e' | b'E')) {
            self.pos += 1;
            if matches!(self.peek(), Some(b'+' | b'-')) {
                self.pos += 1;
            }
            if !matches!(self.peek(), Some(b'0'..=b'9')) {
                return Err(());
            }
            while matches!(self.peek(), Some(b'0'..=b'9')) {
                self.pos += 1;
            }
        }
        Ok(())
    }

    fn parse_literal(&mut self, literal: &[u8]) -> Result<(), ()> {
        if self.bytes.len() - self.pos >= literal.len()
            && &self.bytes[self.pos..self.pos + literal.len()] == literal
        {
            self.pos += literal.len();
            Ok(())
        } else {
            Err(())
        }
    }

    /// Validate any JSON value. Returns the element count when the
    /// value is an array (needed for top-level / playlists checks).
    fn parse_value(&mut self, depth: usize) -> Result<Option<usize>, ()> {
        if depth > MAX_JSON_DEPTH {
            return Err(());
        }
        self.skip_ws();
        match self.peek().ok_or(())? {
            b'{' => {
                self.pos += 1;
                self.skip_ws();
                if self.peek() == Some(b'}') {
                    self.pos += 1;
                    return Ok(None);
                }
                loop {
                    self.skip_ws();
                    self.parse_string(false)?;
                    self.skip_ws();
                    self.expect(b':')?;
                    self.parse_value(depth + 1)?;
                    self.skip_ws();
                    match self.peek() {
                        Some(b',') => self.pos += 1,
                        Some(b'}') => {
                            self.pos += 1;
                            return Ok(None);
                        }
                        _ => return Err(()),
                    }
                }
            }
            b'[' => {
                self.pos += 1;
                self.skip_ws();
                if self.peek() == Some(b']') {
                    self.pos += 1;
                    return Ok(Some(0));
                }
                let mut count = 0usize;
                loop {
                    self.parse_value(depth + 1)?;
                    count += 1;
                    self.skip_ws();
                    match self.peek() {
                        Some(b',') => self.pos += 1,
                        Some(b']') => {
                            self.pos += 1;
                            return Ok(Some(count));
                        }
                        _ => return Err(()),
                    }
                }
            }
            b'"' => {
                self.parse_string(false)?;
                Ok(None)
            }
            b't' => {
                self.parse_literal(b"true")?;
                Ok(None)
            }
            b'f' => {
                self.parse_literal(b"false")?;
                Ok(None)
            }
            b'n' => {
                self.parse_literal(b"null")?;
                Ok(None)
            }
            b'-' | b'0'..=b'9' => {
                self.parse_number()?;
                Ok(None)
            }
            _ => Err(()),
        }
    }

    /// Validate the whole payload and describe its top-level shape.
    fn parse_top(&mut self) -> Result<JsonTop, ()> {
        self.skip_ws();
        let top = match self.peek().ok_or(())? {
            b'[' => JsonTop::Array(self.parse_value(0)?.ok_or(())?),
            b'{' => {
                // Object: like parse_value, but capture the length of a
                // top-level "playlists" array member.
                self.pos += 1;
                self.skip_ws();
                let mut playlists_len = None;
                if self.peek() == Some(b'}') {
                    self.pos += 1;
                } else {
                    loop {
                        self.skip_ws();
                        let key = self.parse_string(true)?;
                        self.skip_ws();
                        self.expect(b':')?;
                        let value_array_len = self.parse_value(1)?;
                        if key.as_deref() == Some("playlists") {
                            playlists_len = value_array_len;
                        }
                        self.skip_ws();
                        match self.peek() {
                            Some(b',') => self.pos += 1,
                            Some(b'}') => {
                                self.pos += 1;
                                break;
                            }
                            _ => return Err(()),
                        }
                    }
                }
                JsonTop::Object(playlists_len)
            }
            _ => {
                self.parse_value(0)?;
                JsonTop::Other
            }
        };
        self.skip_ws();
        if self.pos != self.bytes.len() {
            return Err(()); // trailing content
        }
        Ok(top)
    }
}

fn utf8_len(first: u8) -> usize {
    if first < 0x80 {
        1
    } else if first >> 5 == 0b110 {
        2
    } else if first >> 4 == 0b1110 {
        3
    } else {
        4
    }
}

/// Structural validation of one module payload, mirroring
/// `ModuleSchemaValidator.validate` top-level shape rules exactly.
/// Each issue is `"CODE: message"` with one of:
///
/// - `INVALID_JSON` — payload is not valid JSON (bounded validator,
///   depth cap [`MAX_JSON_DEPTH`]), or exceeds [`MAX_PAYLOAD_BYTES`],
/// - `NOT_ARRAY` — module must be a JSON array but is not,
/// - `TOO_MANY_ENTRIES` — top-level array (or the playlists module's
///   `"playlists"` array) has more than [`MAX_ENTRIES_PER_MODULE`]
///   entries.
///
/// Shape per module key, as in Kotlin: `playlists` accepts an object
/// (current format) or a legacy array; `quick_fill` and `equalizer`
/// are exempt from the array check (preference entries, silently
/// accepted in any shape); every other known module — including
/// `global_settings`, which goes through preference-entry validation
/// but is *not* exempt from the array check — must be a JSON array.
/// Unknown keys get JSON-validity checking only (Kotlin cannot receive
/// them; the manifest validator reports them separately). Per-entry
/// warning checks from Kotlin are intentionally not reproduced.
pub fn validate_module_payload(module_key: &str, payload: &str) -> Vec<String> {
    if payload.len() > MAX_PAYLOAD_BYTES {
        return vec![format!(
            "INVALID_JSON: Module '{module_key}' payload exceeds the {}MB safety limit.",
            MAX_PAYLOAD_BYTES / (1024 * 1024)
        )];
    }
    let mut parser = JsonParser {
        bytes: payload.as_bytes(),
        pos: 0,
    };
    let top = match parser.parse_top() {
        Ok(top) => top,
        Err(()) => {
            return vec![format!(
                "INVALID_JSON: Module '{module_key}' contains invalid JSON."
            )];
        }
    };

    match module_key {
        "playlists" => match top {
            JsonTop::Array(count) => too_many_if(module_key, count, "entries"),
            JsonTop::Object(playlists_len) => match playlists_len {
                Some(count) if count > MAX_ENTRIES_PER_MODULE => vec![format!(
                    "TOO_MANY_ENTRIES: Module 'playlists' has {count} playlists (max {MAX_ENTRIES_PER_MODULE})."
                )],
                _ => Vec::new(),
            },
            JsonTop::Other => vec![
                "NOT_ARRAY: Module 'playlists' should be a JSON object or legacy array."
                    .to_string(),
            ],
        },
        // Exempt from the array check in Kotlin.
        "quick_fill" | "equalizer" => Vec::new(),
        "global_settings"
        | "favorites"
        | "lyrics"
        | "search_history"
        | "transitions"
        | "engagement_stats"
        | "playback_history"
        | "artist_images"
        | "audio_bookmarks" => match top {
            JsonTop::Array(count) => too_many_if(module_key, count, "entries"),
            _ => vec![format!(
                "NOT_ARRAY: Module '{module_key}' should be a JSON array."
            )],
        },
        _ => Vec::new(),
    }
}

fn too_many_if(module_key: &str, count: usize, noun: &str) -> Vec<String> {
    if count > MAX_ENTRIES_PER_MODULE {
        vec![format!(
            "TOO_MANY_ENTRIES: Module '{module_key}' has {count} {noun} (max {MAX_ENTRIES_PER_MODULE})."
        )]
    } else {
        Vec::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn known_keys() -> Vec<String> {
        [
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
        ]
        .iter()
        .map(|s| s.to_string())
        .collect()
    }

    // -- format detection ---------------------------------------------------

    #[test]
    fn detect_format_all() {
        assert_eq!(detect_format(b"PXPLEC01...."), 1);
        assert_eq!(detect_format(b"PXPLPK\x03\x04...."), 2);
        assert_eq!(detect_format(b"PXPL\x1f\x8b...."), 3);
        assert_eq!(detect_format(b"PXPL????"), 3); // unknown suffix -> V2
        assert_eq!(detect_format(b"PXPL"), 3); // short PXPL -> V2
        assert_eq!(detect_format(b"PXPLEC"), 3); // <8 bytes -> V2, like Kotlin
        assert_eq!(detect_format(b"\x1f\x8b\x08\0...."), 4);
        assert_eq!(detect_format(b"{\"schema\":4}"), 5);
        assert_eq!(detect_format(b"NOPE...."), 0);
        assert_eq!(detect_format(b""), 0);
        assert_eq!(detect_format(b"{"), 0); // <4 bytes, like Kotlin
        assert_eq!(detect_format(b"PX"), 0);
    }

    // -- SHA-256 / checksum -------------------------------------------------

    #[test]
    fn sha256_vectors() {
        assert_eq!(
            sha256_hex(b""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        // 56-byte FIPS vector (padding spills into a second block).
        assert_eq!(
            sha256_hex(b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
        );
        // 1,000,000 x 'a'.
        let million = vec![b'a'; 1_000_000];
        assert_eq!(
            sha256_hex(&million),
            "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0"
        );
    }

    #[test]
    fn checksum_strict_prefix_case_insensitive_hex() {
        let payload = b"[]";
        let hex = sha256_hex(payload);
        assert!(verify_checksum(payload, &format!("sha256:{hex}")));
        assert!(verify_checksum(
            payload,
            &format!("sha256:{}", hex.to_uppercase())
        ));
        assert!(!verify_checksum(payload, &hex)); // missing prefix
        assert!(!verify_checksum(payload, &format!("SHA256:{hex}"))); // prefix is strict
        assert!(!verify_checksum(payload, "sha256:"));
        assert!(!verify_checksum(payload, ""));
        assert!(!verify_checksum(b"[1]", &format!("sha256:{hex}")));
        assert!(!verify_checksum(payload, &format!("sha256:{hex}00")));
    }

    // -- manifest -----------------------------------------------------------

    #[test]
    fn manifest_valid() {
        let issues = validate_manifest(
            4,
            1_760_000_000_000,
            1_760_000_100_000,
            &["playlists".to_string(), "favorites".to_string()],
            &known_keys(),
            1,
            4,
        );
        assert!(issues.is_empty());
    }

    #[test]
    fn manifest_too_old_is_error() {
        let issues = validate_manifest(
            0,
            1_760_000_000_000,
            1_760_000_000_000,
            &[],
            &known_keys(),
            1,
            4,
        );
        assert_eq!(issues.len(), 1);
        assert_eq!(issues[0].code, "SCHEMA_TOO_OLD");
        assert_eq!(
            issues[0].message,
            "Backup schema version 0 is not supported."
        );
        assert!(!issues[0].warning);
        assert_eq!(issues[0].module, None);
    }

    #[test]
    fn manifest_too_new_future_old_unknown_are_warnings() {
        let now = 1_760_000_000_000;
        let issues = validate_manifest(
            9,
            now + 86_400_001,
            now,
            &["playlists".to_string(), "mystery".to_string()],
            &known_keys(),
            1,
            4,
        );
        let codes: Vec<&str> = issues.iter().map(|i| i.code.as_str()).collect();
        assert_eq!(
            codes,
            ["SCHEMA_TOO_NEW", "TIMESTAMP_FUTURE", "UNKNOWN_MODULE"]
        );
        assert!(issues.iter().all(|i| i.warning));
        assert_eq!(
            issues[0].message,
            "Backup was created with a newer app version (schema v9). Some data may not be restored."
        );
        assert_eq!(issues[2].module.as_deref(), Some("mystery"));
        assert_eq!(
            issues[2].message,
            "Unknown module 'mystery' in backup. It will be skipped."
        );

        // Exactly +24h is not future (Kotlin uses strict >).
        let issues = validate_manifest(4, now + 86_400_000, now, &[], &known_keys(), 1, 4);
        assert!(issues.is_empty());

        let issues = validate_manifest(4, 1_600_000_000_000, now, &[], &known_keys(), 1, 4);
        assert_eq!(issues.len(), 1);
        assert_eq!(issues[0].code, "TIMESTAMP_OLD");
        assert!(issues[0].warning);
    }

    // -- ZIP scan / safety --------------------------------------------------

    fn zip_file(entries: &[(&str, u32, u32)], pxpl_prefix: bool) -> Vec<u8> {
        // Local headers (stored, empty data) + central directory + EOCD.
        let mut out = Vec::new();
        if pxpl_prefix {
            out.extend_from_slice(b"PXPL");
        }
        let zip_start = out.len();
        let mut central = Vec::new();
        for (name, compressed, uncompressed) in entries {
            let local_offset = (out.len() - zip_start) as u32;
            out.extend_from_slice(&0x0403_4B50u32.to_le_bytes());
            out.extend_from_slice(&[0u8; 22]);
            out.extend_from_slice(&(name.len() as u16).to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(name.as_bytes());

            central.extend_from_slice(&0x0201_4B50u32.to_le_bytes());
            central.extend_from_slice(&[0u8; 16]);
            central.extend_from_slice(&compressed.to_le_bytes());
            central.extend_from_slice(&uncompressed.to_le_bytes());
            central.extend_from_slice(&(name.len() as u16).to_le_bytes());
            central.extend_from_slice(&[0u8; 12]);
            central.extend_from_slice(&local_offset.to_le_bytes());
            central.extend_from_slice(name.as_bytes());
        }
        let cd_offset = (out.len() - zip_start) as u32;
        let cd_size = central.len() as u32;
        out.extend_from_slice(&central);
        out.extend_from_slice(&0x0605_4B50u32.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&(entries.len() as u16).to_le_bytes());
        out.extend_from_slice(&(entries.len() as u16).to_le_bytes());
        out.extend_from_slice(&cd_size.to_le_bytes());
        out.extend_from_slice(&cd_offset.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out
    }

    #[test]
    fn zip_scan_bare_and_pxpl() {
        let entries = [
            ("manifest.json", 100u32, 200u32),
            ("playlists.json", 50, 500),
        ];
        for prefix in [false, true] {
            let scanned = scan_zip_entries(&zip_file(&entries, prefix)).expect("zip scans");
            assert_eq!(scanned.len(), 2);
            assert_eq!(scanned[0].name, "manifest.json");
            assert_eq!(scanned[0].compressed_size, 100);
            assert_eq!(scanned[0].uncompressed_size, 200);
            assert_eq!(scanned[1].name, "playlists.json");
            assert!(zip_safety_issues(&scanned).is_empty());
        }
        // Empty archive.
        assert_eq!(scan_zip_entries(&zip_file(&[], false)), Some(Vec::new()));
    }

    #[test]
    fn zip_scan_malformed() {
        assert_eq!(scan_zip_entries(b""), None);
        assert_eq!(scan_zip_entries(b"PK\x03\x04 not a zip"), None);
        let good = zip_file(&[("a.json", 1, 1)], false);
        for len in 0..good.len() {
            // Truncations must not panic; most return None.
            let _ = scan_zip_entries(&good[..len]);
        }
        let mut corrupt = good.clone();
        let n = corrupt.len();
        corrupt[n - 6] = 0xFF; // break CD offset
        corrupt[n - 5] = 0xFF;
        assert_eq!(scan_zip_entries(&corrupt), None);
    }

    #[test]
    fn zip_safety_traversal_unexpected_and_caps() {
        let entry = |name: &str, c: u64, u: u64| ZipEntryInfo {
            name: name.to_string(),
            compressed_size: c,
            uncompressed_size: u,
        };
        let issues = zip_safety_issues(&[
            entry("../evil.json", 10, 10),
            entry("/abs.json", 10, 10),
            entry("\\win.json", 10, 10),
            entry("C:\\evil.json", 10, 10),
            entry("notes.txt", 10, 10),
            entry("ok.json", 10, 10),
        ]);
        let codes: Vec<&str> = issues
            .iter()
            .map(|i| i.split(':').next().unwrap_or(""))
            .collect();
        assert_eq!(
            codes,
            [
                "ZIP_PATH_TRAVERSAL",
                "ZIP_PATH_TRAVERSAL",
                "ZIP_PATH_TRAVERSAL",
                "ZIP_PATH_TRAVERSAL",
                "ZIP_UNEXPECTED_ENTRY",
            ]
        );
        assert!(issues[0].contains("../evil.json"));
        assert!(issues[4].contains("notes.txt"));

        // Total uncompressed cap (256 MiB), ratio kept sane.
        let big = 200 * 1024 * 1024u64;
        let issues = zip_safety_issues(&[entry("a.json", big, big), entry("b.json", big, big)]);
        assert_eq!(issues.len(), 1);
        assert!(issues[0].starts_with("ZIP_TOO_LARGE: "));

        // Ratio cap: 101x.
        let issues = zip_safety_issues(&[entry("a.json", 100, 10_100)]);
        assert_eq!(issues.len(), 1);
        assert!(issues[0].starts_with("ZIP_BOMB: "));
        // Exactly 100x is allowed (Kotlin strict >); zero compressed
        // never triggers the ratio check.
        assert!(zip_safety_issues(&[entry("a.json", 100, 10_000)]).is_empty());
        assert!(zip_safety_issues(&[entry("a.json", 0, 10_000)]).is_empty());
    }

    // -- module payload -----------------------------------------------------

    #[test]
    fn module_payload_shapes() {
        // Array modules.
        assert!(validate_module_payload("favorites", "[]").is_empty());
        assert!(validate_module_payload("favorites", "[{\"songId\":1}]").is_empty());
        assert!(
            validate_module_payload("global_settings", "[{\"key\":\"a\",\"type\":\"int\"}]")
                .is_empty()
        );
        let issues = validate_module_payload("favorites", "{}");
        assert_eq!(issues.len(), 1);
        assert!(issues[0].starts_with("NOT_ARRAY: "));
        assert!(issues[0].contains("favorites"));
        // global_settings is NOT exempt from the array check.
        let issues = validate_module_payload("global_settings", "{}");
        assert!(issues[0].starts_with("NOT_ARRAY: "));

        // quick_fill / equalizer exempt (any shape, like Kotlin).
        assert!(validate_module_payload("quick_fill", "{}").is_empty());
        assert!(validate_module_payload("equalizer", "[]").is_empty());
        assert!(validate_module_payload("equalizer", "42").is_empty());

        // Playlists: object or legacy array.
        assert!(validate_module_payload("playlists", "{\"playlists\":[]}").is_empty());
        assert!(validate_module_payload("playlists", "[]").is_empty());
        assert!(validate_module_payload("playlists", "{}").is_empty());
        let issues = validate_module_payload("playlists", "42");
        assert!(issues[0].starts_with("NOT_ARRAY: "));

        // Unknown key: JSON validity only.
        assert!(validate_module_payload("mystery", "{}").is_empty());
    }

    #[test]
    fn module_payload_invalid_json() {
        for payload in [
            "",
            "{",
            "[1,]",
            "{\"a\":}",
            "{'a':1}",
            "[01]",
            "[1.]",
            "[1e]",
            "\"unterminated",
            "[\"bad\\x\"]",
            "[\"\\ud800\"]", // lone high surrogate
            "[\"\\udc00\"]", // lone low surrogate
            "[] trailing",
            "nul",
            "[\"line\nbreak\"]", // raw control char in string
        ] {
            let issues = validate_module_payload("favorites", payload);
            assert_eq!(issues.len(), 1, "payload: {payload:?}");
            assert!(
                issues[0].starts_with("INVALID_JSON: "),
                "payload: {payload:?} -> {issues:?}"
            );
        }
        // Valid escapes / numbers / nesting.
        assert!(validate_module_payload(
            "lyrics",
            "[{\"content\":\"a\\nb \\ud83d\\ude00 \\u0633\\u0644\\u0627\\u0645\"}]"
        )
        .is_empty());
        assert!(validate_module_payload("favorites", "[-0.5e+10, 0, 123]").is_empty());
    }

    #[test]
    fn module_payload_depth_cap() {
        let deep_ok = format!("{}1{}", "[".repeat(50), "]".repeat(50));
        assert!(validate_module_payload("favorites", &deep_ok).is_empty());
        let too_deep = format!("{}1{}", "[".repeat(200), "]".repeat(200));
        let issues = validate_module_payload("favorites", &too_deep);
        assert_eq!(issues.len(), 1);
        assert!(issues[0].starts_with("INVALID_JSON: "));
    }

    #[test]
    fn module_payload_too_many_entries() {
        let many = format!("[{}]", vec!["0"; MAX_ENTRIES_PER_MODULE + 1].join(","));
        let issues = validate_module_payload("favorites", &many);
        assert_eq!(issues.len(), 1);
        assert!(issues[0].starts_with("TOO_MANY_ENTRIES: "));
        assert!(issues[0].contains("favorites"));

        let at_cap = format!("[{}]", vec!["0"; MAX_ENTRIES_PER_MODULE].join(","));
        assert!(validate_module_payload("favorites", &at_cap).is_empty());

        let playlists = format!(
            "{{\"playlists\":[{}]}}",
            vec!["{}"; MAX_ENTRIES_PER_MODULE + 1].join(",")
        );
        let issues = validate_module_payload("playlists", &playlists);
        assert_eq!(issues.len(), 1);
        assert!(issues[0].starts_with("TOO_MANY_ENTRIES: "));
        assert!(issues[0].contains("playlists"));
    }
}
