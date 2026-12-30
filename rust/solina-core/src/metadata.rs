//! Parse-side audio metadata engine (read-only).
//!
//! Mirrors the container detection of `SongMetadataEditor.kt`
//! (`detectContainerFormat` / `detectOggContainer`) and the field set it
//! reads/writes (title, artist, album, album artist, composer, genre,
//! lyrics, track, disc, plus year/DATE). The write side stays in Kotlin
//! (TagLib / jaudiotagger / VorbisJava); this module only parses.
//!
//! Safety contract: every length coming from the input is checked before
//! use, all loops are bounded, and malformed input yields `None` or
//! partial fields — never a panic or out-of-bounds read. No external
//! crates; the file also compiles standalone with `rustc --test`.

/// Hard cap on input size accepted by [`parse_tags`] (64 MiB).
pub const MAX_INPUT_BYTES: usize = 64 * 1024 * 1024;
/// Cap applied to the lyrics field (512 KiB, truncated on a char boundary).
pub const MAX_LYRICS_BYTES: usize = 512 * 1024;
/// Cap applied to every other text field (64 KiB, truncated on a char
/// boundary). The Kotlin editor validates much smaller limits on write;
/// this is only a parse-side memory bound.
pub const MAX_FIELD_BYTES: usize = 64 * 1024;
/// Ogg: maximum size of one reassembled packet we will buffer.
const MAX_OGG_PACKET_BYTES: usize = 2 * 1024 * 1024;
/// Ogg: stop examining packets after this many (comment is packet #2).
const MAX_OGG_PACKETS: usize = 16;
/// FLAC: maximum metadata blocks walked.
const MAX_FLAC_BLOCKS: usize = 128;
/// Vorbis comment: maximum entries examined.
const MAX_COMMENT_ENTRIES: usize = 10_000;
/// MP4: maximum atoms visited / nesting depth.
const MAX_MP4_ATOMS: usize = 10_000;
const MAX_MP4_DEPTH: usize = 8;
/// WAV: maximum RIFF chunks walked.
const MAX_WAV_CHUNKS: usize = 1_024;

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct TagFields {
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album: Option<String>,
    pub album_artist: Option<String>,
    pub genre: Option<String>,
    pub year: Option<String>,
    pub track: Option<String>,
    pub disc: Option<String>,
    pub composer: Option<String>,
    pub lyrics: Option<String>,
}

impl TagFields {
    pub fn is_empty(&self) -> bool {
        self.title.is_none()
            && self.artist.is_none()
            && self.album.is_none()
            && self.album_artist.is_none()
            && self.genre.is_none()
            && self.year.is_none()
            && self.track.is_none()
            && self.disc.is_none()
            && self.composer.is_none()
            && self.lyrics.is_none()
    }
}

/// Container kinds. Kotlin has an extra generic `OGG` (OggS magic but the
/// first packet is neither OpusHead nor Vorbis, or the header was too
/// short to tell); that maps to [`Container::Unknown`] here, although
/// [`parse_tags`] still scans such input for a comment packet.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Container {
    Mp3,
    Flac,
    OggVorbis,
    OggOpus,
    Mp4,
    Wav,
    Unknown,
}

fn starts_with(bytes: &[u8], magic: &[u8]) -> bool {
    bytes.len() >= magic.len() && &bytes[..magic.len()] == magic
}

fn matches_at(bytes: &[u8], offset: usize, magic: &[u8]) -> bool {
    match offset.checked_add(magic.len()) {
        Some(end) => end <= bytes.len() && &bytes[offset..end] == magic,
        None => false,
    }
}

/// Detect the container from magic bytes, in the same order as
/// `SongMetadataEditor.detectContainerFormat`. `header` may be just the
/// first bytes of the file (Kotlin reads 512); Ogg sub-typing needs the
/// first packet to start inside `header`.
pub fn detect_container(header: &[u8]) -> Container {
    if header.len() < 4 {
        return Container::Unknown;
    }
    if starts_with(header, b"ID3") {
        return Container::Mp3;
    }
    if header[0] == 0xFF && (header[1] & 0xE0) == 0xE0 {
        return Container::Mp3;
    }
    if matches_at(header, 4, b"ftyp") {
        return Container::Mp4;
    }
    if starts_with(header, b"fLaC") {
        return Container::Flac;
    }
    if starts_with(header, b"OggS") {
        return detect_ogg(header);
    }
    if starts_with(header, b"RIFF") && matches_at(header, 8, b"WAVE") {
        return Container::Wav;
    }
    Container::Unknown
}

fn detect_ogg(header: &[u8]) -> Container {
    // Same layout math as Kotlin detectOggContainer.
    if header.len() < 28 {
        return Container::Unknown;
    }
    let segment_count = header[26] as usize;
    let body_offset = 27 + segment_count;
    if body_offset >= header.len() {
        return Container::Unknown;
    }
    if matches_at(header, body_offset, b"OpusHead") {
        Container::OggOpus
    } else if header[body_offset] == 0x01 && matches_at(header, body_offset + 1, b"vorbis") {
        Container::OggVorbis
    } else {
        Container::Unknown
    }
}

/// Parse tags from a whole file (or a prefix of one).
///
/// Returns `None` when the input exceeds [`MAX_INPUT_BYTES`], the
/// container is unrecognised, or the tag header itself is malformed.
/// A recognised container with no readable tags yields
/// `Some(TagFields::default())`; truncated/malformed tag bodies yield
/// whatever fields were read before the damage.
pub fn parse_tags(bytes: &[u8]) -> Option<TagFields> {
    if bytes.len() > MAX_INPUT_BYTES {
        return None;
    }
    match detect_container(bytes) {
        Container::Mp3 => {
            if starts_with(bytes, b"ID3") {
                parse_id3(bytes)
            } else {
                // Bare MPEG frame sync: no ID3v2 tag present.
                Some(TagFields::default())
            }
        }
        Container::Flac => Some(parse_flac(bytes)),
        Container::OggVorbis | Container::OggOpus => Some(parse_ogg(bytes)),
        Container::Mp4 => Some(parse_mp4(bytes)),
        Container::Wav => Some(parse_wav(bytes)),
        Container::Unknown => {
            // Generic Ogg (Kotlin's DetectedContainer.OGG): still scan
            // for a Vorbis/Opus comment packet.
            if starts_with(bytes, b"OggS") {
                Some(parse_ogg(bytes))
            } else {
                None
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Shared field handling
// ---------------------------------------------------------------------------

fn truncate_to(s: &mut String, cap: usize) {
    if s.len() > cap {
        let mut end = cap;
        while end > 0 && !s.is_char_boundary(end) {
            end -= 1;
        }
        s.truncate(end);
    }
}

/// Store `value` into `slot` if the slot is empty and the value is
/// non-blank after trimming NULs/whitespace. First occurrence wins.
fn set_field(slot: &mut Option<String>, value: &str, cap: usize) {
    if slot.is_some() {
        return;
    }
    let trimmed = value.trim_matches(|c: char| c == '\0' || c.is_whitespace());
    if trimmed.is_empty() {
        return;
    }
    let mut owned = trimmed.to_string();
    truncate_to(&mut owned, cap);
    if !owned.is_empty() {
        *slot = Some(owned);
    }
}

fn set_text(slot: &mut Option<String>, value: &str) {
    set_field(slot, value, MAX_FIELD_BYTES);
}

/// Normalise a year/date value: keep a leading 4-digit year when present
/// ("2024-05-01" -> "2024"), otherwise keep the raw value.
fn set_year(fields: &mut TagFields, value: &str) {
    let trimmed = value.trim();
    let digits: String = trimmed.chars().take_while(|c| c.is_ascii_digit()).collect();
    if digits.len() >= 4 {
        set_text(&mut fields.year, &digits[..4]);
    } else {
        set_text(&mut fields.year, trimmed);
    }
}

/// Normalise an ID3 genre: "(17)Rock" -> "Rock", "(RX)" -> dropped,
/// a bare "(17)" is kept as-is (ID3v1 genre table lookup is deferred).
fn set_genre(fields: &mut TagFields, value: &str) {
    let trimmed = value.trim();
    if let Some(rest) = trimmed.strip_prefix('(') {
        if let Some(close) = rest.find(')') {
            let tail = rest[close + 1..].trim();
            if !tail.is_empty() {
                set_text(&mut fields.genre, tail);
                return;
            }
            let code = &rest[..close];
            if code.chars().all(|c| c.is_ascii_digit()) && !code.is_empty() {
                set_text(&mut fields.genre, trimmed);
            }
            return;
        }
    }
    set_text(&mut fields.genre, trimmed);
}

// ---------------------------------------------------------------------------
// Text decoding
// ---------------------------------------------------------------------------

fn decode_iso8859_1(bytes: &[u8]) -> String {
    bytes.iter().map(|&b| b as char).collect()
}

fn decode_utf16(bytes: &[u8], big_endian: bool) -> String {
    let mut units: Vec<u16> = Vec::with_capacity(bytes.len() / 2);
    let mut i = 0;
    while i + 1 < bytes.len() {
        let unit = if big_endian {
            u16::from_be_bytes([bytes[i], bytes[i + 1]])
        } else {
            u16::from_le_bytes([bytes[i], bytes[i + 1]])
        };
        units.push(unit);
        i += 2;
    }
    // Lossy: unpaired surrogates become U+FFFD instead of failing.
    String::from_utf16_lossy(&units)
}

/// ID3 text encoding byte: 0=ISO-8859-1, 1=UTF-16 with BOM,
/// 2=UTF-16BE, 3=UTF-8. Unknown values fall back to ISO-8859-1.
fn decode_id3_text(encoding: u8, bytes: &[u8]) -> String {
    match encoding {
        1 => {
            if bytes.len() >= 2 && bytes[0] == 0xFF && bytes[1] == 0xFE {
                decode_utf16(&bytes[2..], false)
            } else if bytes.len() >= 2 && bytes[0] == 0xFE && bytes[1] == 0xFF {
                decode_utf16(&bytes[2..], true)
            } else {
                // BOM is required by spec; assume big-endian without it.
                decode_utf16(bytes, true)
            }
        }
        2 => decode_utf16(bytes, true),
        3 => String::from_utf8_lossy(bytes).into_owned(),
        _ => decode_iso8859_1(bytes),
    }
}

/// Join NUL-separated multi-values (ID3v2.4) with ", ", dropping empties.
fn join_multi(value: &str) -> String {
    let parts: Vec<&str> = value
        .split('\0')
        .map(|p| p.trim())
        .filter(|p| !p.is_empty())
        .collect();
    parts.join(", ")
}

/// Find the end of a terminated descriptor inside a frame payload.
/// Returns (descriptor_bytes, rest_offset). Terminator is 1 byte for
/// encodings 0/3 and an aligned 2-byte zero for encodings 1/2.
fn split_descriptor(encoding: u8, bytes: &[u8]) -> Option<(&[u8], usize)> {
    if encoding == 1 || encoding == 2 {
        let mut i = 0;
        while i + 1 < bytes.len() {
            if bytes[i] == 0 && bytes[i + 1] == 0 {
                return Some((&bytes[..i], i + 2));
            }
            i += 2;
        }
        None
    } else {
        bytes
            .iter()
            .position(|&b| b == 0)
            .map(|pos| (&bytes[..pos], pos + 1))
    }
}

// ---------------------------------------------------------------------------
// ID3v2.2 / 2.3 / 2.4
// ---------------------------------------------------------------------------

fn synchsafe(b: &[u8]) -> Option<usize> {
    if b.len() < 4 || b.iter().any(|&x| x & 0x80 != 0) {
        return None;
    }
    Some(
        ((b[0] as usize) << 21)
            | ((b[1] as usize) << 14)
            | ((b[2] as usize) << 7)
            | (b[3] as usize),
    )
}

fn parse_id3(bytes: &[u8]) -> Option<TagFields> {
    if bytes.len() < 10 || !starts_with(bytes, b"ID3") {
        return None;
    }
    let major = bytes[3];
    if !(2..=4).contains(&major) {
        return None;
    }
    let flags = bytes[5];
    let tag_size = synchsafe(&bytes[6..10])?;
    let tag_end = 10usize.saturating_add(tag_size).min(bytes.len());
    let mut body: &[u8] = &bytes[10..tag_end];

    // Unsynchronisation: 0xFF 0x00 -> 0xFF inside the tag body.
    let owned: Vec<u8>;
    if flags & 0x80 != 0 {
        let mut out = Vec::with_capacity(body.len());
        let mut i = 0;
        while i < body.len() {
            out.push(body[i]);
            if body[i] == 0xFF && i + 1 < body.len() && body[i + 1] == 0x00 {
                i += 1;
            }
            i += 1;
        }
        owned = out;
        body = &owned;
    }

    // Extended header.
    if flags & 0x40 != 0 {
        if major == 3 && body.len() >= 4 {
            let ext = u32::from_be_bytes([body[0], body[1], body[2], body[3]]) as usize;
            let skip = 4usize.saturating_add(ext);
            if skip > body.len() {
                return Some(TagFields::default());
            }
            body = &body[skip..];
        } else if major == 4 && body.len() >= 4 {
            match synchsafe(&body[..4]) {
                Some(ext) if ext >= 6 && ext <= body.len() => body = &body[ext..],
                _ => return Some(TagFields::default()),
            }
        }
    }

    let mut fields = TagFields::default();
    let mut pos = 0usize;
    loop {
        if major == 2 {
            // 3-char ID + 3-byte size, no flags.
            if body.len() - pos < 6 {
                break;
            }
            let id = &body[pos..pos + 3];
            if id.iter().all(|&b| b == 0) || !id.iter().all(|b| b.is_ascii_alphanumeric()) {
                break;
            }
            let size = ((body[pos + 3] as usize) << 16)
                | ((body[pos + 4] as usize) << 8)
                | (body[pos + 5] as usize);
            let start = pos + 6;
            let end = match start.checked_add(size) {
                Some(e) if e <= body.len() => e,
                _ => break,
            };
            apply_id3_frame(&mut fields, id, &body[start..end]);
            pos = end;
        } else {
            // 4-char ID + 4-byte size + 2 flag bytes.
            if body.len() - pos < 10 {
                break;
            }
            let id = &body[pos..pos + 4];
            if id.iter().all(|&b| b == 0) || !id.iter().all(|b| b.is_ascii_alphanumeric()) {
                break;
            }
            let size = if major == 4 {
                match synchsafe(&body[pos + 4..pos + 8]) {
                    Some(s) => s,
                    None => break,
                }
            } else {
                u32::from_be_bytes([body[pos + 4], body[pos + 5], body[pos + 6], body[pos + 7]])
                    as usize
            };
            let start = pos + 10;
            let end = match start.checked_add(size) {
                Some(e) if e <= body.len() => e,
                _ => break,
            };
            apply_id3_frame(&mut fields, id, &body[start..end]);
            pos = end;
        }
    }
    Some(fields)
}

fn apply_id3_frame(fields: &mut TagFields, id: &[u8], payload: &[u8]) {
    // Lyrics: USLT (v2.3/2.4) / ULT (v2.2):
    // encoding(1) + language(3) + descriptor + text.
    if id == b"USLT" || id == b"ULT" {
        if payload.len() < 4 {
            return;
        }
        let encoding = payload[0];
        if let Some((_, rest)) = split_descriptor(encoding, &payload[4..]) {
            let text = decode_id3_text(encoding, &payload[4 + rest..]);
            set_field(&mut fields.lyrics, &text, MAX_LYRICS_BYTES);
        }
        return;
    }
    // User-defined text: TXXX / TXX: encoding + descriptor + value.
    if id == b"TXXX" || id == b"TXX" {
        if payload.is_empty() {
            return;
        }
        let encoding = payload[0];
        if let Some((desc, rest)) = split_descriptor(encoding, &payload[1..]) {
            let desc = decode_id3_text(encoding, desc).to_ascii_uppercase();
            let value = join_multi(&decode_id3_text(encoding, &payload[1 + rest..]));
            match desc.trim() {
                "ALBUMARTIST" | "ALBUM ARTIST" | "ALBUM_ARTIST" => {
                    set_text(&mut fields.album_artist, &value)
                }
                "LYRICS" | "UNSYNCEDLYRICS" => {
                    set_field(&mut fields.lyrics, &value, MAX_LYRICS_BYTES)
                }
                _ => {}
            }
        }
        return;
    }
    if id.first() != Some(&b'T') || payload.is_empty() {
        return;
    }
    let encoding = payload[0];
    let value = join_multi(&decode_id3_text(encoding, &payload[1..]));
    match id {
        b"TIT2" | b"TT2" => set_text(&mut fields.title, &value),
        b"TPE1" | b"TP1" => set_text(&mut fields.artist, &value),
        b"TALB" | b"TAL" => set_text(&mut fields.album, &value),
        b"TPE2" | b"TP2" => set_text(&mut fields.album_artist, &value),
        b"TCON" | b"TCO" => set_genre(fields, &value),
        b"TYER" | b"TYE" | b"TDRC" | b"TDOR" => set_year(fields, &value),
        b"TRCK" | b"TRK" => set_text(&mut fields.track, &value),
        b"TPOS" | b"TPA" => set_text(&mut fields.disc, &value),
        b"TCOM" | b"TCM" => set_text(&mut fields.composer, &value),
        _ => {}
    }
}

// ---------------------------------------------------------------------------
// Vorbis comment (shared by FLAC and Ogg)
// ---------------------------------------------------------------------------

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

/// Parse a Vorbis comment body (vendor string + count + KEY=value list),
/// as found in a FLAC block type 4 or after the `\x03vorbis` / `OpusTags`
/// packet header. Partial results are kept on truncation.
fn parse_vorbis_comment(bytes: &[u8], fields: &mut TagFields) {
    let mut pos = 0usize;
    let vendor_len = match read_u32_le(bytes, pos) {
        Some(v) => v as usize,
        None => return,
    };
    pos += 4;
    if vendor_len > bytes.len().saturating_sub(pos) {
        return;
    }
    pos += vendor_len;
    let count = match read_u32_le(bytes, pos) {
        Some(v) => (v as usize).min(MAX_COMMENT_ENTRIES),
        None => return,
    };
    pos += 4;
    for _ in 0..count {
        let len = match read_u32_le(bytes, pos) {
            Some(v) => v as usize,
            None => return,
        };
        pos += 4;
        // A single entry larger than the lyrics cap plus key overhead
        // cannot contribute a usable field; stop rather than scan on.
        if len > MAX_LYRICS_BYTES + 1024 || len > bytes.len().saturating_sub(pos) {
            return;
        }
        let entry = &bytes[pos..pos + len];
        pos += len;
        let text = String::from_utf8_lossy(entry);
        if let Some(eq) = text.find('=') {
            let key = text[..eq].trim().to_ascii_uppercase();
            let value = &text[eq + 1..];
            match key.as_str() {
                "TITLE" => set_text(&mut fields.title, value),
                "ARTIST" => set_text(&mut fields.artist, value),
                "ALBUM" => set_text(&mut fields.album, value),
                "ALBUMARTIST" | "ALBUM ARTIST" | "ALBUM_ARTIST" => {
                    set_text(&mut fields.album_artist, value)
                }
                "GENRE" => set_genre(fields, value),
                "DATE" | "YEAR" => set_year(fields, value),
                "TRACKNUMBER" | "TRACK" => set_text(&mut fields.track, value),
                "DISCNUMBER" | "DISC" => set_text(&mut fields.disc, value),
                "COMPOSER" => set_text(&mut fields.composer, value),
                "LYRICS" | "UNSYNCEDLYRICS" => {
                    set_field(&mut fields.lyrics, value, MAX_LYRICS_BYTES)
                }
                _ => {}
            }
        }
    }
}

// ---------------------------------------------------------------------------
// FLAC
// ---------------------------------------------------------------------------

fn parse_flac(bytes: &[u8]) -> TagFields {
    let mut fields = TagFields::default();
    let mut pos = 4usize; // skip "fLaC"
    for _ in 0..MAX_FLAC_BLOCKS {
        if pos + 4 > bytes.len() {
            break;
        }
        let header = bytes[pos];
        let last = header & 0x80 != 0;
        let block_type = header & 0x7F;
        let len = ((bytes[pos + 1] as usize) << 16)
            | ((bytes[pos + 2] as usize) << 8)
            | (bytes[pos + 3] as usize);
        let start = pos + 4;
        let end = start.saturating_add(len).min(bytes.len());
        if block_type == 4 {
            parse_vorbis_comment(&bytes[start..end], &mut fields);
        }
        if last || end >= bytes.len() {
            break;
        }
        pos = end;
    }
    fields
}

// ---------------------------------------------------------------------------
// Ogg Vorbis / Opus (bounded page + packet reassembly)
// ---------------------------------------------------------------------------

fn parse_ogg(bytes: &[u8]) -> TagFields {
    let mut fields = TagFields::default();
    let mut pos = 0usize;
    let mut packet: Vec<u8> = Vec::new();
    let mut packet_overflow = false;
    let mut packets_seen = 0usize;

    while pos + 27 <= bytes.len() && packets_seen < MAX_OGG_PACKETS {
        if !matches_at(bytes, pos, b"OggS") || bytes[pos + 4] != 0 {
            break;
        }
        let segment_count = bytes[pos + 26] as usize;
        let table_start = pos + 27;
        let body_start = match table_start.checked_add(segment_count) {
            Some(v) if v <= bytes.len() => v,
            _ => break,
        };
        let mut cursor = body_start;
        let mut truncated = false;
        for i in 0..segment_count {
            let seg_len = bytes[table_start + i] as usize;
            let seg_end = match cursor.checked_add(seg_len) {
                Some(v) if v <= bytes.len() => v,
                _ => {
                    truncated = true;
                    break;
                }
            };
            if !packet_overflow {
                if packet.len() + seg_len > MAX_OGG_PACKET_BYTES {
                    packet_overflow = true;
                    packet.clear();
                } else {
                    packet.extend_from_slice(&bytes[cursor..seg_end]);
                }
            }
            cursor = seg_end;
            if seg_len < 255 {
                // Packet complete.
                packets_seen += 1;
                if !packet_overflow && apply_ogg_packet(&packet, &mut fields) {
                    return fields;
                }
                packet.clear();
                packet_overflow = false;
                if packets_seen >= MAX_OGG_PACKETS {
                    break;
                }
            }
        }
        if truncated || cursor == pos {
            break;
        }
        pos = cursor;
    }
    fields
}

/// Returns true when `packet` was a comment packet (parsing can stop).
fn apply_ogg_packet(packet: &[u8], fields: &mut TagFields) -> bool {
    if starts_with(packet, b"\x03vorbis") {
        parse_vorbis_comment(&packet[7..], fields);
        true
    } else if starts_with(packet, b"OpusTags") {
        parse_vorbis_comment(&packet[8..], fields);
        true
    } else {
        false
    }
}

// ---------------------------------------------------------------------------
// MP4 / M4A iTunes atoms
// ---------------------------------------------------------------------------

fn parse_mp4(bytes: &[u8]) -> TagFields {
    let mut fields = TagFields::default();
    let mut budget = MAX_MP4_ATOMS;
    walk_mp4(bytes, 0, bytes.len(), 0, &mut budget, &mut fields);
    fields
}

fn read_u32_be(bytes: &[u8], pos: usize) -> Option<u32> {
    let end = pos.checked_add(4)?;
    if end > bytes.len() {
        return None;
    }
    Some(u32::from_be_bytes([
        bytes[pos],
        bytes[pos + 1],
        bytes[pos + 2],
        bytes[pos + 3],
    ]))
}

/// Walk atoms in `bytes[start..end]`. Container atoms (moov/udta/meta/
/// ilst) are descended into; inside `ilst`, each child is a metadata item
/// whose `data` sub-atom carries the value.
fn walk_mp4(
    bytes: &[u8],
    start: usize,
    end: usize,
    depth: usize,
    budget: &mut usize,
    fields: &mut TagFields,
) {
    if depth > MAX_MP4_DEPTH {
        return;
    }
    let mut pos = start;
    while pos + 8 <= end && *budget > 0 {
        *budget -= 1;
        let size32 = match read_u32_be(bytes, pos) {
            Some(v) => v,
            None => return,
        };
        let atom_type = &bytes[pos + 4..pos + 8];
        let (header_len, atom_len) = if size32 == 1 {
            // 64-bit largesize.
            if pos + 16 > end {
                return;
            }
            let mut raw = [0u8; 8];
            raw.copy_from_slice(&bytes[pos + 8..pos + 16]);
            let large = u64::from_be_bytes(raw);
            if large < 16 || large > (end - pos) as u64 {
                // Clamp a truncated final atom to what is present.
                (16usize, end - pos)
            } else {
                (16usize, large as usize)
            }
        } else if size32 == 0 {
            // Extends to end of parent.
            (8usize, end - pos)
        } else if (size32 as usize) < 8 {
            return;
        } else {
            (8usize, (size32 as usize).min(end - pos))
        };
        let body_start = pos + header_len;
        let body_end = pos + atom_len;
        if body_start > body_end {
            return;
        }
        match atom_type {
            b"moov" | b"udta" => walk_mp4(bytes, body_start, body_end, depth + 1, budget, fields),
            b"meta" => {
                // 4 bytes of version/flags before child atoms.
                if body_start + 4 <= body_end {
                    walk_mp4(bytes, body_start + 4, body_end, depth + 1, budget, fields);
                }
            }
            b"ilst" => walk_ilst(bytes, body_start, body_end, budget, fields),
            _ => {}
        }
        if atom_len == 0 {
            return;
        }
        pos += atom_len;
    }
}

fn walk_ilst(bytes: &[u8], start: usize, end: usize, budget: &mut usize, fields: &mut TagFields) {
    let mut pos = start;
    while pos + 8 <= end && *budget > 0 {
        *budget -= 1;
        let size32 = match read_u32_be(bytes, pos) {
            Some(v) => v,
            None => return,
        };
        if size32 < 8 {
            return;
        }
        let item_type: [u8; 4] = [
            bytes[pos + 4],
            bytes[pos + 5],
            bytes[pos + 6],
            bytes[pos + 7],
        ];
        let item_len = (size32 as usize).min(end - pos);
        let item_end = pos + item_len;
        // Find the 'data' sub-atom inside this item.
        let mut sub = pos + 8;
        while sub + 8 <= item_end && *budget > 0 {
            *budget -= 1;
            let sub_size = match read_u32_be(bytes, sub) {
                Some(v) => v,
                None => break,
            };
            if sub_size < 8 {
                break;
            }
            let sub_len = (sub_size as usize).min(item_end - sub);
            if &bytes[sub + 4..sub + 8] == b"data" && sub + 16 <= sub + sub_len {
                apply_mp4_data(fields, &item_type, &bytes[sub + 8..sub + sub_len]);
            }
            sub += sub_len;
        }
        pos += item_len;
    }
}

/// `payload` is the data atom body: type flags (4) + locale (4) + value.
/// Type 1 = UTF-8, 2 = UTF-16, 0 = binary (trkn/disk/gnre).
fn apply_mp4_data(fields: &mut TagFields, item_type: &[u8; 4], payload: &[u8]) {
    if payload.len() < 8 {
        return;
    }
    let data_type =
        u32::from_be_bytes([payload[0], payload[1], payload[2], payload[3]]) & 0x00FF_FFFF;
    let value = &payload[8..];
    // Binary pair atoms: reserved(2) + number(2) + total(2) [+ reserved].
    if item_type == b"trkn" || item_type == b"disk" {
        if value.len() >= 6 {
            let number = u16::from_be_bytes([value[2], value[3]]);
            let total = u16::from_be_bytes([value[4], value[5]]);
            if number > 0 {
                let text = if total > 0 {
                    format!("{number}/{total}")
                } else {
                    format!("{number}")
                };
                if item_type == b"trkn" {
                    set_text(&mut fields.track, &text);
                } else {
                    set_text(&mut fields.disc, &text);
                }
            }
        }
        return;
    }
    if item_type == b"gnre" {
        // Numeric ID3v1 genre index (1-based); table lookup deferred,
        // expose the raw index like a bare ID3 "(17)" genre.
        if value.len() >= 2 {
            let idx = u16::from_be_bytes([value[0], value[1]]);
            if idx > 0 {
                set_text(&mut fields.genre, &format!("({})", idx - 1));
            }
        }
        return;
    }
    let text = match data_type {
        1 => String::from_utf8_lossy(value).into_owned(),
        2 => {
            if value.len() >= 2 && value[0] == 0xFF && value[1] == 0xFE {
                decode_utf16(&value[2..], false)
            } else if value.len() >= 2 && value[0] == 0xFE && value[1] == 0xFF {
                decode_utf16(&value[2..], true)
            } else {
                decode_utf16(value, true)
            }
        }
        _ => return,
    };
    match item_type {
        b"\xa9nam" => set_text(&mut fields.title, &text),
        b"\xa9ART" | b"aART" if item_type == b"\xa9ART" => set_text(&mut fields.artist, &text),
        b"aART" => set_text(&mut fields.album_artist, &text),
        b"\xa9alb" => set_text(&mut fields.album, &text),
        b"\xa9gen" => set_genre(fields, &text),
        b"\xa9day" => set_year(fields, &text),
        b"\xa9wrt" => set_text(&mut fields.composer, &text),
        b"\xa9lyr" => set_field(&mut fields.lyrics, &text, MAX_LYRICS_BYTES),
        _ => {}
    }
}

// ---------------------------------------------------------------------------
// WAV (RIFF LIST INFO + embedded ID3 chunk; bonus, write side is Kotlin)
// ---------------------------------------------------------------------------

fn parse_wav(bytes: &[u8]) -> TagFields {
    let mut fields = TagFields::default();
    let mut pos = 12usize; // RIFF header + WAVE
    for _ in 0..MAX_WAV_CHUNKS {
        if pos + 8 > bytes.len() {
            break;
        }
        let chunk_type = &bytes[pos..pos + 4];
        let size = match read_u32_le(bytes, pos + 4) {
            Some(v) => v as usize,
            None => break,
        };
        let start = pos + 8;
        let end = start.saturating_add(size).min(bytes.len());
        if chunk_type == b"id3 " || chunk_type == b"ID3 " {
            if let Some(id3) = parse_id3(&bytes[start..end]) {
                merge_fields(&mut fields, id3);
            }
        } else if chunk_type == b"LIST" && end - start >= 4 && &bytes[start..start + 4] == b"INFO" {
            parse_wav_info(&bytes[start + 4..end], &mut fields);
        }
        // Chunks are word-aligned.
        let advance = 8usize.saturating_add(size).saturating_add(size & 1);
        if advance == 0 || pos.saturating_add(advance) <= pos {
            break;
        }
        pos = pos.saturating_add(advance);
        if pos > bytes.len() {
            break;
        }
    }
    fields
}

fn parse_wav_info(bytes: &[u8], fields: &mut TagFields) {
    let mut pos = 0usize;
    for _ in 0..MAX_WAV_CHUNKS {
        if pos + 8 > bytes.len() {
            break;
        }
        let chunk_type = &bytes[pos..pos + 4];
        let size = match read_u32_le(bytes, pos + 4) {
            Some(v) => v as usize,
            None => break,
        };
        let start = pos + 8;
        let end = start.saturating_add(size).min(bytes.len());
        let text = decode_iso8859_1(&bytes[start..end]);
        match chunk_type {
            b"INAM" => set_text(&mut fields.title, &text),
            b"IART" => set_text(&mut fields.artist, &text),
            b"IPRD" => set_text(&mut fields.album, &text),
            b"IGNR" => set_genre(fields, &text),
            b"ICRD" => set_year(fields, &text),
            b"ITRK" => set_text(&mut fields.track, &text),
            _ => {}
        }
        let advance = 8usize.saturating_add(size).saturating_add(size & 1);
        if advance == 0 {
            break;
        }
        pos = pos.saturating_add(advance);
        if pos > bytes.len() {
            break;
        }
    }
}

fn merge_fields(dst: &mut TagFields, src: TagFields) {
    if let Some(v) = src.title {
        set_text(&mut dst.title, &v);
    }
    if let Some(v) = src.artist {
        set_text(&mut dst.artist, &v);
    }
    if let Some(v) = src.album {
        set_text(&mut dst.album, &v);
    }
    if let Some(v) = src.album_artist {
        set_text(&mut dst.album_artist, &v);
    }
    if let Some(v) = src.genre {
        set_text(&mut dst.genre, &v);
    }
    if let Some(v) = src.year {
        set_text(&mut dst.year, &v);
    }
    if let Some(v) = src.track {
        set_text(&mut dst.track, &v);
    }
    if let Some(v) = src.disc {
        set_text(&mut dst.disc, &v);
    }
    if let Some(v) = src.composer {
        set_text(&mut dst.composer, &v);
    }
    if let Some(v) = src.lyrics {
        set_field(&mut dst.lyrics, &v, MAX_LYRICS_BYTES);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // -- fixture builders ---------------------------------------------------

    fn synchsafe_bytes(n: usize) -> [u8; 4] {
        [
            ((n >> 21) & 0x7F) as u8,
            ((n >> 14) & 0x7F) as u8,
            ((n >> 7) & 0x7F) as u8,
            (n & 0x7F) as u8,
        ]
    }

    fn id3_frame(major: u8, id: &[u8; 4], payload: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(id);
        if major == 4 {
            out.extend_from_slice(&synchsafe_bytes(payload.len()));
        } else {
            out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
        }
        out.extend_from_slice(&[0, 0]);
        out.extend_from_slice(payload);
        out
    }

    fn text_payload(encoding: u8, text: &str) -> Vec<u8> {
        let mut out = vec![encoding];
        match encoding {
            1 => {
                out.extend_from_slice(&[0xFF, 0xFE]);
                for unit in text.encode_utf16() {
                    out.extend_from_slice(&unit.to_le_bytes());
                }
            }
            3 => out.extend_from_slice(text.as_bytes()),
            _ => out.extend(text.chars().map(|c| c as u8)),
        }
        out
    }

    fn id3_tag(major: u8, frames: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(b"ID3");
        out.extend_from_slice(&[major, 0, 0]);
        out.extend_from_slice(&synchsafe_bytes(frames.len()));
        out.extend_from_slice(frames);
        out.extend_from_slice(&[0xFF, 0xFB, 0x90, 0x00]); // fake audio
        out
    }

    fn vorbis_comment(entries: &[(&str, &str)]) -> Vec<u8> {
        let mut out = Vec::new();
        let vendor = b"solina-test";
        out.extend_from_slice(&(vendor.len() as u32).to_le_bytes());
        out.extend_from_slice(vendor);
        out.extend_from_slice(&(entries.len() as u32).to_le_bytes());
        for (k, v) in entries {
            let entry = format!("{k}={v}");
            out.extend_from_slice(&(entry.len() as u32).to_le_bytes());
            out.extend_from_slice(entry.as_bytes());
        }
        out
    }

    fn flac_file(entries: &[(&str, &str)]) -> Vec<u8> {
        let comment = vorbis_comment(entries);
        let mut out = Vec::new();
        out.extend_from_slice(b"fLaC");
        // STREAMINFO block (type 0, not last, 34 bytes).
        out.push(0x00);
        out.extend_from_slice(&[0, 0, 34]);
        out.extend_from_slice(&[0u8; 34]);
        // Vorbis comment block (type 4, last).
        out.push(0x84);
        let len = comment.len();
        out.extend_from_slice(&[
            ((len >> 16) & 0xFF) as u8,
            ((len >> 8) & 0xFF) as u8,
            (len & 0xFF) as u8,
        ]);
        out.extend_from_slice(&comment);
        out.extend_from_slice(&[0xFF, 0xF8, 0, 0]);
        out
    }

    fn ogg_page(serial: u32, seq: u32, packets: &[&[u8]]) -> Vec<u8> {
        // One segment per packet (fixtures keep packets < 255 bytes,
        // except where a test builds its own page).
        let mut out = Vec::new();
        out.extend_from_slice(b"OggS");
        out.push(0); // version
        out.push(0); // header type
        out.extend_from_slice(&[0u8; 8]); // granule
        out.extend_from_slice(&serial.to_le_bytes());
        out.extend_from_slice(&seq.to_le_bytes());
        out.extend_from_slice(&[0u8; 4]); // CRC (not verified)
        out.push(packets.len() as u8);
        for p in packets {
            assert!(p.len() < 255);
            out.push(p.len() as u8);
        }
        for p in packets {
            out.extend_from_slice(p);
        }
        out
    }

    fn atom(kind: &[u8; 4], body: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&((body.len() + 8) as u32).to_be_bytes());
        out.extend_from_slice(kind);
        out.extend_from_slice(body);
        out
    }

    fn mp4_data_text(text: &str) -> Vec<u8> {
        let mut body = Vec::new();
        body.extend_from_slice(&1u32.to_be_bytes()); // UTF-8
        body.extend_from_slice(&0u32.to_be_bytes()); // locale
        body.extend_from_slice(text.as_bytes());
        atom(b"data", &body)
    }

    fn mp4_file() -> Vec<u8> {
        let mut ilst_body = Vec::new();
        ilst_body.extend(atom(b"\xa9nam", &mp4_data_text("عنوان فارسی")));
        ilst_body.extend(atom(b"\xa9ART", &mp4_data_text("Artist")));
        ilst_body.extend(atom(b"aART", &mp4_data_text("Album Artist")));
        ilst_body.extend(atom(b"\xa9alb", &mp4_data_text("Album")));
        ilst_body.extend(atom(b"\xa9day", &mp4_data_text("2024-05-01")));
        ilst_body.extend(atom(b"\xa9wrt", &mp4_data_text("Composer")));
        ilst_body.extend(atom(b"\xa9lyr", &mp4_data_text("la la")));
        // trkn: data type 0, reserved, 3 of 12.
        let mut trkn = Vec::new();
        trkn.extend_from_slice(&0u32.to_be_bytes());
        trkn.extend_from_slice(&0u32.to_be_bytes());
        trkn.extend_from_slice(&[0, 0, 0, 3, 0, 12, 0, 0]);
        ilst_body.extend(atom(b"trkn", &atom(b"data", &trkn)));
        let ilst = atom(b"ilst", &ilst_body);
        let mut meta_body = vec![0u8; 4];
        meta_body.extend(ilst);
        let meta = atom(b"meta", &meta_body);
        let udta = atom(b"udta", &meta);
        let moov = atom(b"moov", &udta);
        let mut out = Vec::new();
        out.extend(atom(b"ftyp", b"M4A \0\0\0\0M4A mp42"));
        out.extend(moov);
        out
    }

    // -- detection ----------------------------------------------------------

    #[test]
    fn detect_all_containers() {
        assert_eq!(detect_container(b"ID3\x03\x00"), Container::Mp3);
        assert_eq!(detect_container(&[0xFF, 0xFB, 0x90, 0x00]), Container::Mp3);
        assert_eq!(detect_container(b"fLaC...."), Container::Flac);
        assert_eq!(detect_container(&mp4_file()), Container::Mp4);
        assert_eq!(detect_container(b"RIFF\x24\0\0\0WAVEfmt "), Container::Wav);
        assert_eq!(detect_container(b""), Container::Unknown);
        assert_eq!(detect_container(b"ID"), Container::Unknown);
        assert_eq!(detect_container(b"NOPE...."), Container::Unknown);

        let vorbis = ogg_page(1, 0, &[b"\x01vorbis...."]);
        assert_eq!(detect_container(&vorbis), Container::OggVorbis);
        let opus = ogg_page(1, 0, &[b"OpusHead...."]);
        assert_eq!(detect_container(&opus), Container::OggOpus);
        // OggS magic but unrecognised first packet -> Unknown (Kotlin OGG).
        let generic = ogg_page(1, 0, &[b"\x7fFLAC...."]);
        assert_eq!(detect_container(&generic), Container::Unknown);
        assert_eq!(detect_container(b"OggS"), Container::Unknown);
    }

    // -- ID3 ----------------------------------------------------------------

    #[test]
    fn id3v23_utf8_persian_and_utf16() {
        let mut frames = Vec::new();
        frames.extend(id3_frame(3, b"TIT2", &text_payload(3, "ترانهٔ فارسی")));
        frames.extend(id3_frame(3, b"TPE1", &text_payload(1, "خواننده")));
        frames.extend(id3_frame(3, b"TALB", &text_payload(0, "Album")));
        frames.extend(id3_frame(3, b"TPE2", &text_payload(3, "Album Artist")));
        frames.extend(id3_frame(3, b"TCON", &text_payload(0, "(17)Rock")));
        frames.extend(id3_frame(3, b"TYER", &text_payload(0, "1999")));
        frames.extend(id3_frame(3, b"TRCK", &text_payload(0, "3/12")));
        frames.extend(id3_frame(3, b"TPOS", &text_payload(0, "1/2")));
        frames.extend(id3_frame(3, b"TCOM", &text_payload(3, "Composer")));
        let fields = parse_tags(&id3_tag(3, &frames)).expect("id3v2.3 parses");
        assert_eq!(fields.title.as_deref(), Some("ترانهٔ فارسی"));
        assert_eq!(fields.artist.as_deref(), Some("خواننده"));
        assert_eq!(fields.album.as_deref(), Some("Album"));
        assert_eq!(fields.album_artist.as_deref(), Some("Album Artist"));
        assert_eq!(fields.genre.as_deref(), Some("Rock"));
        assert_eq!(fields.year.as_deref(), Some("1999"));
        assert_eq!(fields.track.as_deref(), Some("3/12"));
        assert_eq!(fields.disc.as_deref(), Some("1/2"));
        assert_eq!(fields.composer.as_deref(), Some("Composer"));
    }

    #[test]
    fn id3v24_synchsafe_frame_and_uslt() {
        // Long title forces a frame size whose synchsafe and plain
        // encodings differ (>127 bytes).
        let long_title = "عنوان ".repeat(40);
        let mut frames = Vec::new();
        frames.extend(id3_frame(4, b"TIT2", &text_payload(3, long_title.trim())));
        frames.extend(id3_frame(4, b"TDRC", &text_payload(3, "2024-05-01T10:00")));
        let mut uslt = vec![3u8];
        uslt.extend_from_slice(b"fas");
        uslt.push(0); // empty descriptor
        uslt.extend_from_slice("متن ترانه".as_bytes());
        frames.extend(id3_frame(4, b"USLT", &uslt));
        let fields = parse_tags(&id3_tag(4, &frames)).expect("id3v2.4 parses");
        assert_eq!(fields.title.as_deref(), Some(long_title.trim()));
        assert_eq!(fields.year.as_deref(), Some("2024"));
        assert_eq!(fields.lyrics.as_deref(), Some("متن ترانه"));
    }

    #[test]
    fn id3v22_short_frames() {
        let mut frames = Vec::new();
        let payload = text_payload(0, "Old Title");
        frames.extend_from_slice(b"TT2");
        frames.extend_from_slice(&[
            ((payload.len() >> 16) & 0xFF) as u8,
            ((payload.len() >> 8) & 0xFF) as u8,
            (payload.len() & 0xFF) as u8,
        ]);
        frames.extend_from_slice(&payload);
        let fields = parse_tags(&id3_tag(2, &frames)).expect("id3v2.2 parses");
        assert_eq!(fields.title.as_deref(), Some("Old Title"));
    }

    #[test]
    fn id3_lyrics_capped() {
        let big = "a".repeat(MAX_LYRICS_BYTES + 10_000);
        let mut uslt = vec![3u8];
        uslt.extend_from_slice(b"eng");
        uslt.push(0);
        uslt.extend_from_slice(big.as_bytes());
        let frames = id3_frame(3, b"USLT", &uslt);
        let fields = parse_tags(&id3_tag(3, &frames)).expect("parses");
        assert_eq!(fields.lyrics.map(|l| l.len()), Some(MAX_LYRICS_BYTES));
    }

    #[test]
    fn id3_malformed_headers() {
        assert_eq!(parse_tags(b"ID3"), None);
        // Unsupported major version.
        assert_eq!(parse_tags(&id3_tag(5, b"")), None);
        // Non-synchsafe tag size.
        let mut bad = id3_tag(3, b"");
        bad[6] = 0x80;
        assert_eq!(parse_tags(&bad), None);
        // Bare frame sync: recognised, no tags.
        let fields = parse_tags(&[0xFF, 0xFB, 0x90, 0x00, 1, 2, 3]).expect("mp3");
        assert!(fields.is_empty());
        assert_eq!(parse_tags(b"not audio at all"), None);
    }

    // -- FLAC / Ogg ---------------------------------------------------------

    #[test]
    fn flac_vorbis_comment() {
        let file = flac_file(&[
            ("TITLE", "ترانه"),
            ("artist", "خواننده"),
            ("ALBUMARTIST", "AA"),
            ("DATE", "2020-01-02"),
            ("TRACKNUMBER", "5"),
            ("LYRICS", "la"),
            ("UNKNOWNKEY", "ignored"),
        ]);
        let fields = parse_tags(&file).expect("flac parses");
        assert_eq!(fields.title.as_deref(), Some("ترانه"));
        assert_eq!(fields.artist.as_deref(), Some("خواننده"));
        assert_eq!(fields.album_artist.as_deref(), Some("AA"));
        assert_eq!(fields.year.as_deref(), Some("2020"));
        assert_eq!(fields.track.as_deref(), Some("5"));
        assert_eq!(fields.lyrics.as_deref(), Some("la"));
    }

    #[test]
    fn ogg_vorbis_and_opus_comments() {
        let comment = vorbis_comment(&[("TITLE", "Ogg Song"), ("ARTIST", "Singer")]);
        let mut packet = b"\x03vorbis".to_vec();
        packet.extend_from_slice(&comment);
        // Comment packet is large; split it across two pages using
        // 255-byte segments to exercise reassembly.
        let mut file = ogg_page(7, 0, &[b"\x01vorbis...."]);
        let mut page = Vec::new();
        page.extend_from_slice(b"OggS");
        page.extend_from_slice(&[0, 0]);
        page.extend_from_slice(&[0u8; 8]);
        page.extend_from_slice(&7u32.to_le_bytes());
        page.extend_from_slice(&1u32.to_le_bytes());
        page.extend_from_slice(&[0u8; 4]);
        let segments: Vec<usize> = {
            let mut v = Vec::new();
            let mut remaining = packet.len();
            while remaining >= 255 {
                v.push(255);
                remaining -= 255;
            }
            v.push(remaining);
            v
        };
        page.push(segments.len() as u8);
        for s in &segments {
            page.push(*s as u8);
        }
        page.extend_from_slice(&packet);
        file.extend(page);
        let fields = parse_tags(&file).expect("ogg vorbis parses");
        assert_eq!(fields.title.as_deref(), Some("Ogg Song"));
        assert_eq!(fields.artist.as_deref(), Some("Singer"));

        let mut opus_packet = b"OpusTags".to_vec();
        opus_packet.extend_from_slice(&vorbis_comment(&[("TITLE", "Opus Song")]));
        let mut opus_file = ogg_page(9, 0, &[b"OpusHead...."]);
        opus_file.extend(ogg_page(9, 1, &[&opus_packet]));
        let fields = parse_tags(&opus_file).expect("opus parses");
        assert_eq!(fields.title.as_deref(), Some("Opus Song"));
    }

    // -- MP4 ----------------------------------------------------------------

    #[test]
    fn mp4_itunes_atoms() {
        let fields = parse_tags(&mp4_file()).expect("mp4 parses");
        assert_eq!(fields.title.as_deref(), Some("عنوان فارسی"));
        assert_eq!(fields.artist.as_deref(), Some("Artist"));
        assert_eq!(fields.album_artist.as_deref(), Some("Album Artist"));
        assert_eq!(fields.album.as_deref(), Some("Album"));
        assert_eq!(fields.year.as_deref(), Some("2024"));
        assert_eq!(fields.composer.as_deref(), Some("Composer"));
        assert_eq!(fields.lyrics.as_deref(), Some("la la"));
        assert_eq!(fields.track.as_deref(), Some("3/12"));
    }

    #[test]
    fn mp4_utf16_data_atom() {
        let mut body = Vec::new();
        body.extend_from_slice(&2u32.to_be_bytes()); // UTF-16
        body.extend_from_slice(&0u32.to_be_bytes());
        body.extend_from_slice(&[0xFE, 0xFF]);
        for unit in "عنوان".encode_utf16() {
            body.extend_from_slice(&unit.to_be_bytes());
        }
        let ilst = atom(b"ilst", &atom(b"\xa9nam", &atom(b"data", &body)));
        let mut meta_body = vec![0u8; 4];
        meta_body.extend(ilst);
        let moov = atom(b"moov", &atom(b"udta", &atom(b"meta", &meta_body)));
        let mut file = atom(b"ftyp", b"M4A \0\0\0\0");
        file.extend(moov);
        let fields = parse_tags(&file).expect("mp4 parses");
        assert_eq!(fields.title.as_deref(), Some("عنوان"));
    }

    // -- robustness ---------------------------------------------------------

    #[test]
    fn truncation_never_panics() {
        let mut frames = Vec::new();
        frames.extend(id3_frame(3, b"TIT2", &text_payload(1, "عنوان")));
        frames.extend(id3_frame(4, b"TIT2", &text_payload(3, "Title")));
        let fixtures: Vec<Vec<u8>> = vec![
            id3_tag(3, &frames),
            id3_tag(4, &frames),
            flac_file(&[("TITLE", "x"), ("LYRICS", "y")]),
            mp4_file(),
            {
                let mut p = b"\x03vorbis".to_vec();
                p.extend(vorbis_comment(&[("TITLE", "x")]));
                let mut f = ogg_page(1, 0, &[b"\x01vorbis...."]);
                f.extend(ogg_page(1, 1, &[&p]));
                f
            },
        ];
        for fixture in &fixtures {
            for len in 0..=fixture.len() {
                let _ = detect_container(&fixture[..len]);
                let _ = parse_tags(&fixture[..len]);
            }
        }
    }

    #[test]
    fn garbage_never_panics() {
        // Deterministic pseudo-random garbage behind each magic.
        let mut state: u32 = 0x1234_5678;
        let mut next = move || {
            state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            (state >> 24) as u8
        };
        for magic in [&b"ID3"[..], b"fLaC", b"OggS", b"RIFF"] {
            for _ in 0..200 {
                let mut buf = magic.to_vec();
                buf.extend((0..300).map(|_| next()));
                if magic == b"RIFF" {
                    buf[8..12].copy_from_slice(b"WAVE");
                }
                let _ = parse_tags(&buf);
            }
        }
        // MP4-shaped garbage.
        for _ in 0..200 {
            let mut buf = vec![0, 0, 0, 16];
            buf.extend_from_slice(b"ftyp");
            buf.extend((0..300).map(|_| next()));
            let _ = parse_tags(&buf);
        }
    }

    #[test]
    fn oversize_input_rejected() {
        let big = vec![0u8; MAX_INPUT_BYTES + 1];
        assert_eq!(parse_tags(&big), None);
    }
}
