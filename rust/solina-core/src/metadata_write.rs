//! Write-side audio metadata engine: byte-safe tag-segment rewriting.
//!
//! This is the write counterpart of [`crate::metadata`] (parse-only). It
//! transforms **only the tag segment** of a file — the ID3v2 tag, the FLAC
//! metadata blocks, or the MP4 `moov` atom — and never touches audio data
//! or does file IO. Kotlin locates the segment, hands its bytes here, and
//! streams the rest of the file unchanged around the returned segment
//! through the existing temp-copy / write-back machinery.
//!
//! Safety contract (this code rewrites user music files, so refusal beats
//! guessing everywhere):
//!
//! * Every length from the input is checked; malformed, truncated, or
//!   merely unusual structures yield [`Refusal`], never a panic and never
//!   a best-effort rewrite. Kotlin routes refused files to the existing
//!   library writers (TagLib / JAudioTagger / VorbisJava), which stay in
//!   place for exactly that uncovered slice.
//! * Frames / blocks / atoms this engine does not manage are copied
//!   byte-identically, in their original relative order. Only managed
//!   fields are removed and rewritten.
//! * WAV / OGG / AIFF / Opus writing is not covered here at all and stays
//!   with the libraries, as does MP4 rating (its native atom is not
//!   proven equivalent to the current JAudioTagger write) and custom
//!   fields whose key names a native field in some container (ISRC and
//!   friends — writing them as generic user fields would leave a stale
//!   native copy behind).
//!
//! Field semantics mirror the current Kotlin paths
//! (`SongMetadataEditor.editSongMetadata`): title/artist/album are always
//! written (blank artist/album deletes the field, as on the Opus path),
//! a blank album artist **keeps** the old value, blank
//! composer/genre/lyrics deletes, track 0 is written as `"0"`, disc
//! absent/zero deletes, ReplayGain and rating are Keep/Clear/Set, custom
//! fields are upsert/remove (with `DATE`/`YEAR` mapping to the native
//! release-date field), and cover art is keep/delete/set. Year is not a
//! standard field here; it changes only through a custom `DATE`.
//!
//! No external crates; compiles standalone with `rustc --test` apart from
//! the round-trip tests that use [`crate::metadata::parse_tags`].

/// Hard cap on a tag segment accepted for rewriting (48 MiB). Larger
/// segments (giant embedded artwork) are refused to the library writers;
/// the JNI payload cap is 64 MiB and the edit travels with the segment.
pub const MAX_SEGMENT_BYTES: usize = 48 * 1024 * 1024;
/// Cap on replacement cover-art bytes.
pub const MAX_COVER_BYTES: usize = 32 * 1024 * 1024;
/// Custom fields per edit (matches the Kotlin editor validation).
pub const MAX_CUSTOM_FIELDS: usize = 24;

/// Why a rewrite was refused. The string is a stable, log-only reason;
/// Kotlin treats every refusal the same way (library writer handles it).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Refusal(pub &'static str);

type R<T> = Result<T, Refusal>;

fn refuse<T>(why: &'static str) -> R<T> {
    Err(Refusal(why))
}

/// Keep / Clear / Set, mirroring Kotlin's `MetadataValueUpdate` and the
/// editor's ReplayGain update type.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Update<T> {
    Keep,
    Clear,
    Set(T),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CoverUpdate {
    Keep,
    Delete,
    Set { bytes: Vec<u8>, mime: String },
}

/// One metadata edit, already validated and normalised by Kotlin
/// (trimmed genre/lyrics, formatted ReplayGain, validated custom keys).
/// Rust re-validates everything that affects byte safety.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TagEdit {
    pub title: String,
    pub artist: String,
    pub album: String,
    /// `None` or blank keeps the existing album artist (current quirk).
    pub album_artist: Option<String>,
    /// Blank deletes.
    pub composer: String,
    /// Blank deletes.
    pub genre: String,
    /// Blank deletes.
    pub lyrics: String,
    /// Written verbatim, including 0.
    pub track: i32,
    /// `None` or `<= 0` deletes.
    pub disc: Option<i32>,
    pub replaygain_track: Update<String>,
    pub replaygain_album: Update<String>,
    /// 0–5 stars.
    pub rating: Update<u8>,
    /// `(key, value)`; `None` value removes. Keys are uppercase
    /// `[A-Z0-9 _.-]`, at most [`MAX_CUSTOM_FIELDS`] entries.
    pub custom: Vec<(String, Option<String>)>,
    pub cover: CoverUpdate,
}

const RG_TRACK_KEYS: [&str; 3] = [
    "REPLAYGAIN_TRACK_GAIN",
    "REPLAYGAIN_TRACK_GAIN_DB",
    "R128_TRACK_GAIN",
];
const RG_ALBUM_KEYS: [&str; 3] = [
    "REPLAYGAIN_ALBUM_GAIN",
    "REPLAYGAIN_ALBUM_GAIN_DB",
    "R128_ALBUM_GAIN",
];
const ALBUM_ARTIST_KEYS: [&str; 4] = ["ALBUMARTIST", "ALBUM ARTIST", "ALBUM_ARTIST", "BAND"];
const LYRICS_KEYS: [&str; 2] = ["LYRICS", "UNSYNCEDLYRICS"];
const RATING_KEYS: [&str; 2] = ["RATING", "POPULARIMETER"];
const COVER_COMMENT_KEYS: [&str; 3] = ["METADATA_BLOCK_PICTURE", "COVERART", "COVERARTMIME"];

/// Custom keys that name a native field in at least one container (or are
/// reserved/technical). Writing them generically could duplicate or
/// strand a native copy, so they are refused to the library writer,
/// which maps them through JAudioTagger `FieldKey`s. `DATE`/`YEAR` are
/// the deliberate exception: they map to the native release date here.
const NATIVE_CUSTOM_KEYS: &[&str] = &[
    "TITLE",
    "ARTIST",
    "ALBUM",
    "ALBUMARTIST",
    "ALBUM ARTIST",
    "ALBUM_ARTIST",
    "BAND",
    "COMPOSER",
    "GENRE",
    "LYRICS",
    "UNSYNCEDLYRICS",
    "TRACK",
    "TRACKNUMBER",
    "DISC",
    "DISCNUMBER",
    "DISC_NO",
    "TRACK_NO",
    "SINGLE_DISC_TRACK_NO",
    "RATING",
    "POPULARIMETER",
    "METADATA_BLOCK_PICTURE",
    "COVERART",
    "COVERARTMIME",
    "PICTURE",
    "REPLAYGAIN_TRACK_GAIN",
    "REPLAYGAIN_TRACK_GAIN_DB",
    "REPLAYGAIN_ALBUM_GAIN",
    "REPLAYGAIN_ALBUM_GAIN_DB",
    "R128_TRACK_GAIN",
    "R128_ALBUM_GAIN",
    // JAudioTagger FieldKey names with native representations.
    "ISRC",
    "BARCODE",
    "CATALOG_NO",
    "CATALOGNO",
    "LABEL",
    "LANGUAGE",
    "SCRIPT",
    "ENCODER",
    "ENCODED_BY",
    "LENGTH",
    "BPM",
    "TEMPO",
    "KEY",
    "INITIAL_KEY",
    "MUSICAL_KEY",
    "MOOD",
    "OCCASION",
    "QUALITY",
    "RANKING",
    "CONDUCTOR",
    "ARRANGER",
    "PRODUCER",
    "LYRICIST",
    "ORIGINAL_ARTIST",
    "ORIGINAL_ALBUM",
    "ORIGINAL_YEAR",
    "COPYRIGHT",
    "URL",
    "WEBSITE",
    "AMAZON_ID",
    "ASIN",
    "DISC_SUBTITLE",
    "SUBTITLE",
    "GROUPING",
    "WORK",
    "MOVEMENT",
    "MOVEMENT_NO",
    "MOVEMENT_TOTAL",
    "PART",
    "PART_NUMBER",
    "TOTAL_TRACKS",
    "TRACK_TOTAL",
    "TOTAL_DISCS",
    "DISC_TOTAL",
    "IS_COMPILATION",
    "COMPILATION",
    "COVER_ART",
    "ARTWORK",
    "COMMENT",
    "COMMENTS",
];

fn is_native_custom_key(key: &str) -> bool {
    NATIVE_CUSTOM_KEYS.contains(&key)
        || key.starts_with("MUSICBRAINZ_")
        || key.starts_with("ACOUSTID_")
}

fn check_text(value: &str) -> R<()> {
    if value.contains('\0') {
        return refuse("text contains NUL");
    }
    Ok(())
}

/// Validate the edit itself (not the segment). Returns the custom
/// DATE/YEAR update separately from the generic custom fields.
fn validate(edit: &TagEdit) -> R<Option<Option<String>>> {
    if edit.title.trim().is_empty() {
        return refuse("blank title");
    }
    for value in [
        &edit.title,
        &edit.artist,
        &edit.album,
        &edit.composer,
        &edit.genre,
        &edit.lyrics,
    ] {
        check_text(value)?;
    }
    if let Some(aa) = &edit.album_artist {
        check_text(aa)?;
    }
    if edit.track < 0 {
        return refuse("negative track");
    }
    for update in [&edit.replaygain_track, &edit.replaygain_album] {
        if let Update::Set(value) = update {
            if value.trim().is_empty() {
                return refuse("blank replaygain value");
            }
            check_text(value)?;
        }
    }
    if let Update::Set(rating) = edit.rating {
        if rating > 5 {
            return refuse("rating out of range");
        }
    }
    if edit.custom.len() > MAX_CUSTOM_FIELDS {
        return refuse("too many custom fields");
    }
    let mut date_update: Option<Option<String>> = None;
    let mut seen: Vec<&str> = Vec::new();
    for (key, value) in &edit.custom {
        if key.is_empty()
            || key.len() > 64
            || !key
                .bytes()
                .all(|b| b.is_ascii_uppercase() || b.is_ascii_digit() || b" _.-".contains(&b))
            || key.starts_with(' ')
            || key.ends_with(' ')
        {
            return refuse("invalid custom key");
        }
        if seen.contains(&key.as_str()) {
            return refuse("duplicate custom key");
        }
        seen.push(key);
        if let Some(value) = value {
            if value.trim().is_empty() || value.len() > 4096 {
                return refuse("invalid custom value");
            }
            check_text(value)?;
        }
        if key == "DATE" || key == "YEAR" {
            if date_update.is_some() {
                return refuse("both DATE and YEAR custom fields");
            }
            date_update = Some(value.clone());
        } else if is_native_custom_key(key) {
            return refuse("custom key has a native field; library writer handles it");
        }
    }
    if let CoverUpdate::Set { bytes, mime } = &edit.cover {
        if bytes.is_empty() || bytes.len() > MAX_COVER_BYTES {
            return refuse("cover size out of range");
        }
        if mime.is_empty() || mime.len() > 64 || !mime.bytes().all(|b| (0x21..=0x7E).contains(&b)) {
            return refuse("invalid cover mime type");
        }
    }
    Ok(date_update)
}

/// Generic custom fields (DATE/YEAR excluded; handled natively).
fn generic_custom(edit: &TagEdit) -> Vec<&(String, Option<String>)> {
    edit.custom
        .iter()
        .filter(|(key, _)| key != "DATE" && key != "YEAR")
        .collect()
}

fn album_artist_set(edit: &TagEdit) -> Option<&str> {
    edit.album_artist
        .as_deref()
        .filter(|value| !value.trim().is_empty())
}

fn disc_set(edit: &TagEdit) -> Option<i32> {
    edit.disc.filter(|disc| *disc > 0)
}

/// Managed generic keys whose existing copies must be removed because
/// this edit rewrites the corresponding field. Compared uppercase.
fn managed_generic_keys(edit: &TagEdit, date_present: bool) -> Vec<String> {
    let mut keys: Vec<String> = [
        "TITLE",
        "ARTIST",
        "ALBUM",
        "COMPOSER",
        "GENRE",
        "TRACKNUMBER",
        "TRACK",
        "DISCNUMBER",
        "DISC",
        "DISC_NO",
        "TRACK_NO",
    ]
    .iter()
    .map(|k| k.to_string())
    .collect();
    keys.extend(LYRICS_KEYS.iter().map(|k| k.to_string()));
    if album_artist_set(edit).is_some() {
        keys.extend(ALBUM_ARTIST_KEYS.iter().map(|k| k.to_string()));
    }
    if edit.replaygain_track != Update::Keep {
        keys.extend(RG_TRACK_KEYS.iter().map(|k| k.to_string()));
    }
    if edit.replaygain_album != Update::Keep {
        keys.extend(RG_ALBUM_KEYS.iter().map(|k| k.to_string()));
    }
    if edit.rating != Update::Keep {
        keys.extend(RATING_KEYS.iter().map(|k| k.to_string()));
    }
    if edit.cover != CoverUpdate::Keep {
        keys.extend(COVER_COMMENT_KEYS.iter().map(|k| k.to_string()));
    }
    if date_present {
        keys.push("DATE".to_string());
        keys.push("YEAR".to_string());
    }
    for (key, _) in generic_custom(edit) {
        keys.push(key.clone());
    }
    keys
}

/// `(key, value)` generic entries to write, in a fixed order: ReplayGain,
/// then custom fields in edit order. (Standard fields are written through
/// each container's native representation, not this list.)
fn generic_entries(edit: &TagEdit) -> Vec<(String, String)> {
    let mut out = Vec::new();
    if let Update::Set(value) = &edit.replaygain_track {
        out.push((RG_TRACK_KEYS[0].to_string(), value.clone()));
    }
    if let Update::Set(value) = &edit.replaygain_album {
        out.push((RG_ALBUM_KEYS[0].to_string(), value.clone()));
    }
    for (key, value) in generic_custom(edit) {
        if let Some(value) = value {
            out.push((key.clone(), value.clone()));
        }
    }
    out
}

fn check_segment(segment: &[u8]) -> R<()> {
    if segment.len() > MAX_SEGMENT_BYTES {
        return refuse("tag segment too large");
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// ID3v2.3 / v2.4 (MP3). v2.2, unsynchronisation, extended headers, footers,
// and compressed/encrypted/grouped frames are refused to the library.
// ---------------------------------------------------------------------------

fn synchsafe_decode(b: &[u8]) -> Option<usize> {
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

fn synchsafe_encode(n: usize) -> [u8; 4] {
    [
        ((n >> 21) & 0x7F) as u8,
        ((n >> 14) & 0x7F) as u8,
        ((n >> 7) & 0x7F) as u8,
        (n & 0x7F) as u8,
    ]
}

/// ID3 text payload body (without the encoding byte): UTF-8 for v2.4,
/// UTF-16LE with BOM for v2.3 (UTF-8 is not a v2.3 encoding).
fn id3_text_bytes(major: u8, text: &str) -> Vec<u8> {
    if major == 4 {
        text.as_bytes().to_vec()
    } else {
        let mut out = vec![0xFF, 0xFE];
        for unit in text.encode_utf16() {
            out.extend_from_slice(&unit.to_le_bytes());
        }
        out
    }
}

fn id3_terminator(major: u8) -> &'static [u8] {
    if major == 4 {
        &[0]
    } else {
        &[0, 0]
    }
}

fn id3_frame(major: u8, id: &[u8; 4], payload: &[u8]) -> R<Vec<u8>> {
    if payload.len() >= (1 << 28) {
        return refuse("id3 frame too large");
    }
    let mut out = Vec::with_capacity(payload.len() + 10);
    out.extend_from_slice(id);
    if major == 4 {
        out.extend_from_slice(&synchsafe_encode(payload.len()));
    } else {
        out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    }
    out.extend_from_slice(&[0, 0]);
    out.extend_from_slice(payload);
    Ok(out)
}

fn id3_text_frame(major: u8, id: &[u8; 4], text: &str) -> R<Vec<u8>> {
    let mut payload = vec![if major == 4 { 3 } else { 1 }];
    payload.extend(id3_text_bytes(major, text));
    id3_frame(major, id, &payload)
}

/// Decode a TXXX descriptor for managed-key matching. Strict: an
/// unparseable descriptor refuses the whole rewrite, because the frame
/// might be a managed field we would otherwise duplicate.
fn id3_txxx_descriptor(payload: &[u8]) -> R<String> {
    let (&encoding, rest) = payload.split_first().ok_or(Refusal("empty TXXX frame"))?;
    let descriptor: String = match encoding {
        0 => {
            let end = rest
                .iter()
                .position(|&b| b == 0)
                .ok_or(Refusal("unterminated TXXX descriptor"))?;
            rest[..end].iter().map(|&b| b as char).collect()
        }
        3 => {
            let end = rest
                .iter()
                .position(|&b| b == 0)
                .ok_or(Refusal("unterminated TXXX descriptor"))?;
            String::from_utf8(rest[..end].to_vec())
                .map_err(|_| Refusal("TXXX descriptor is not UTF-8"))?
        }
        1 | 2 => {
            // UTF-16; descriptor must be terminated by an aligned 00 00.
            let (body, big_endian) = if encoding == 1 {
                if rest.len() >= 2 && rest[0] == 0xFF && rest[1] == 0xFE {
                    (&rest[2..], false)
                } else if rest.len() >= 2 && rest[0] == 0xFE && rest[1] == 0xFF {
                    (&rest[2..], true)
                } else {
                    return refuse("TXXX UTF-16 descriptor without BOM");
                }
            } else {
                (rest, true)
            };
            let mut units = Vec::new();
            let mut i = 0;
            loop {
                if i + 1 >= body.len() {
                    return refuse("unterminated TXXX descriptor");
                }
                let unit = if big_endian {
                    u16::from_be_bytes([body[i], body[i + 1]])
                } else {
                    u16::from_le_bytes([body[i], body[i + 1]])
                };
                i += 2;
                if unit == 0 {
                    break;
                }
                units.push(unit);
            }
            String::from_utf16(&units).map_err(|_| Refusal("TXXX descriptor is not UTF-16"))?
        }
        _ => return refuse("unknown TXXX text encoding"),
    };
    Ok(descriptor.trim().to_ascii_uppercase())
}

/// Rewrite an ID3v2 tag segment. An empty segment creates a fresh v2.4
/// tag (Kotlin only passes empty when the file starts with MPEG frame
/// sync, i.e. provably has no ID3v2 tag). The returned segment replaces
/// exactly the input segment; everything after it (audio, ID3v1, APE)
/// is streamed unchanged by Kotlin.
pub fn rewrite_id3(segment: &[u8], edit: &TagEdit) -> R<Vec<u8>> {
    check_segment(segment)?;
    let date_update = validate(edit)?;
    let (major, revision, old_body_len, preserved) = if segment.is_empty() {
        (4u8, 0u8, 0usize, Vec::new())
    } else {
        if segment.len() < 10 || &segment[..3] != b"ID3" {
            return refuse("not an ID3v2 tag");
        }
        let major = segment[3];
        if major != 3 && major != 4 {
            // Includes v2.2: its 3-char frames and picture format are a
            // different writer; the library handles those files.
            return refuse("unsupported ID3 version");
        }
        if segment[5] != 0 {
            // Unsynchronisation / extended header / experimental /
            // footer: frame boundaries or extra structures we do not
            // rewrite.
            return refuse("ID3 header flags set");
        }
        let body_len = synchsafe_decode(&segment[6..10]).ok_or(Refusal("bad ID3 tag size"))?;
        if segment.len() != 10 + body_len {
            return refuse("ID3 segment length mismatch");
        }
        let body = &segment[10..];
        let managed_keys = managed_generic_keys(edit, date_update.is_some());
        let mut preserved: Vec<&[u8]> = Vec::new();
        let mut pos = 0usize;
        while pos < body.len() {
            if body[pos..].iter().all(|&b| b == 0) {
                break; // padding
            }
            if body.len() - pos < 10 {
                return refuse("truncated ID3 frame header");
            }
            let id = &body[pos..pos + 4];
            if !id
                .iter()
                .all(|b| b.is_ascii_uppercase() || b.is_ascii_digit())
            {
                return refuse("invalid ID3 frame id");
            }
            let size = if major == 4 {
                synchsafe_decode(&body[pos + 4..pos + 8])
                    .ok_or(Refusal("bad ID3v2.4 frame size"))?
            } else {
                u32::from_be_bytes([body[pos + 4], body[pos + 5], body[pos + 6], body[pos + 7]])
                    as usize
            };
            let end = pos
                .checked_add(10)
                .and_then(|start| start.checked_add(size))
                .filter(|&end| end <= body.len())
                .ok_or(Refusal("ID3 frame overruns tag"))?;
            let flag2 = body[pos + 9];
            let forbidden = if major == 4 { 0x4F } else { 0xE0 };
            if flag2 & forbidden != 0 {
                // Compression / encryption / grouping / per-frame
                // unsynchronisation / data-length indicator.
                return refuse("compressed or encrypted ID3 frame");
            }
            let payload = &body[pos + 10..end];
            let managed = match id {
                b"TIT2" | b"TPE1" | b"TALB" | b"TCOM" | b"TCON" | b"USLT" | b"TRCK" | b"TPOS" => {
                    true
                }
                b"TPE2" => album_artist_set(edit).is_some(),
                b"POPM" => edit.rating != Update::Keep,
                b"APIC" => edit.cover != CoverUpdate::Keep,
                b"TYER" | b"TDRC" | b"TDAT" => date_update.is_some(),
                b"TXXX" => managed_keys.contains(&id3_txxx_descriptor(payload)?),
                _ => false,
            };
            if !managed {
                preserved.push(&body[pos..end]);
            }
            pos = end;
        }
        (major, segment[4], body_len, preserved)
    };

    let mut frames: Vec<u8> = Vec::new();
    for frame in preserved {
        frames.extend_from_slice(frame);
    }
    let push_text = |id: &[u8; 4], text: &str, frames: &mut Vec<u8>| -> R<()> {
        if !text.trim().is_empty() {
            frames.extend(id3_text_frame(major, id, text)?);
        }
        Ok(())
    };
    push_text(b"TIT2", &edit.title, &mut frames)?;
    push_text(b"TPE1", &edit.artist, &mut frames)?;
    push_text(b"TALB", &edit.album, &mut frames)?;
    if let Some(aa) = album_artist_set(edit) {
        frames.extend(id3_text_frame(major, b"TPE2", aa)?);
    }
    push_text(b"TCOM", &edit.composer, &mut frames)?;
    push_text(b"TCON", &edit.genre, &mut frames)?;
    if !edit.lyrics.trim().is_empty() {
        let mut payload = vec![if major == 4 { 3 } else { 1 }];
        payload.extend_from_slice(b"eng");
        payload.extend_from_slice(id3_terminator(major));
        payload.extend(id3_text_bytes(major, &edit.lyrics));
        frames.extend(id3_frame(major, b"USLT", &payload)?);
    }
    frames.extend(id3_text_frame(major, b"TRCK", &edit.track.to_string())?);
    if let Some(disc) = disc_set(edit) {
        frames.extend(id3_text_frame(major, b"TPOS", &disc.to_string())?);
    }
    if let Some(Some(date)) = &date_update {
        let id: &[u8; 4] = if major == 4 { b"TDRC" } else { b"TYER" };
        frames.extend(id3_text_frame(major, id, date)?);
    }
    if let Update::Set(rating) = edit.rating {
        // POPM: empty email, rating byte on the established 0-255 scale,
        // zero play counter.
        let byte = [0u8, 1, 64, 128, 196, 255][rating as usize];
        frames.extend(id3_frame(major, b"POPM", &[0, byte, 0, 0, 0, 0])?);
    }
    for (key, value) in generic_entries(edit) {
        let mut payload = vec![if major == 4 { 3 } else { 1 }];
        payload.extend(id3_text_bytes(major, &key));
        payload.extend_from_slice(id3_terminator(major));
        payload.extend(id3_text_bytes(major, &value));
        frames.extend(id3_frame(major, b"TXXX", &payload)?);
    }
    if let CoverUpdate::Set { bytes, mime } = &edit.cover {
        // APIC with ISO-8859-1 mime/description is valid in both
        // versions; picture type 3 = front cover.
        let mut payload = vec![0u8];
        payload.extend_from_slice(mime.as_bytes());
        payload.push(0);
        payload.push(3);
        payload.extend_from_slice(b"Front Cover");
        payload.push(0);
        payload.extend_from_slice(bytes);
        frames.extend(id3_frame(major, b"APIC", &payload)?);
    }

    // Absorb into the old tag size when the new frames fit, so the audio
    // offset does not move; otherwise grow with modest padding.
    let body_len = if frames.len() <= old_body_len {
        old_body_len
    } else {
        frames.len() + 1024
    };
    if body_len >= (1 << 28) {
        return refuse("ID3 tag too large");
    }
    let mut out = Vec::with_capacity(10 + body_len);
    out.extend_from_slice(b"ID3");
    out.push(major);
    out.push(revision);
    out.push(0);
    out.extend_from_slice(&synchsafe_encode(body_len));
    out.extend_from_slice(&frames);
    out.resize(10 + body_len, 0);
    Ok(out)
}

// ---------------------------------------------------------------------------
// FLAC metadata blocks. STREAMINFO (any sample rate / bit depth, so
// hi-res files included), SEEKTABLE, CUESHEET and APPLICATION blocks are
// preserved verbatim; only the VORBIS_COMMENT block is rebuilt and the
// PICTURE block replaced on a cover update. PADDING absorbs size changes.
// ---------------------------------------------------------------------------

struct FlacBlock<'a> {
    block_type: u8,
    body: &'a [u8],
}

/// PNG IHDR / JPEG SOF dimensions for the PICTURE block header; `(0, 0)`
/// (unknown, which the format allows) for anything else. Bounded scan.
fn image_dimensions(bytes: &[u8]) -> (u32, u32) {
    if bytes.len() >= 24 && &bytes[..8] == b"\x89PNG\r\n\x1a\n" && &bytes[12..16] == b"IHDR" {
        let width = u32::from_be_bytes([bytes[16], bytes[17], bytes[18], bytes[19]]);
        let height = u32::from_be_bytes([bytes[20], bytes[21], bytes[22], bytes[23]]);
        return (width, height);
    }
    if bytes.len() >= 4 && bytes[0] == 0xFF && bytes[1] == 0xD8 {
        // Walk JPEG markers to a start-of-frame segment.
        let mut pos = 2usize;
        for _ in 0..256 {
            if pos + 4 > bytes.len() || bytes[pos] != 0xFF {
                break;
            }
            let marker = bytes[pos + 1];
            if marker == 0xD9 || marker == 0xDA {
                break;
            }
            let len = u16::from_be_bytes([bytes[pos + 2], bytes[pos + 3]]) as usize;
            if len < 2 || pos + 2 + len > bytes.len() {
                break;
            }
            if (0xC0..=0xCF).contains(&marker) && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            {
                if len >= 7 {
                    let height = u16::from_be_bytes([bytes[pos + 5], bytes[pos + 6]]) as u32;
                    let width = u16::from_be_bytes([bytes[pos + 7], bytes[pos + 8]]) as u32;
                    return (width, height);
                }
                break;
            }
            pos += 2 + len;
        }
    }
    (0, 0)
}

fn flac_picture_body(bytes: &[u8], mime: &str) -> Vec<u8> {
    let (width, height) = image_dimensions(bytes);
    let mut out = Vec::with_capacity(bytes.len() + 64);
    let push_u32 = |out: &mut Vec<u8>, value: u32| out.extend_from_slice(&value.to_be_bytes());
    push_u32(&mut out, 3); // front cover
    push_u32(&mut out, mime.len() as u32);
    out.extend_from_slice(mime.as_bytes());
    push_u32(&mut out, 11);
    out.extend_from_slice(b"Front Cover");
    push_u32(&mut out, width);
    push_u32(&mut out, height);
    push_u32(&mut out, 0); // colour depth unknown
    push_u32(&mut out, 0); // indexed colours
    push_u32(&mut out, bytes.len() as u32);
    out.extend_from_slice(bytes);
    out
}

/// Parse a VORBIS_COMMENT body into `(vendor, raw entries)`, strictly:
/// lengths must tile the block exactly and every entry must be
/// `KEY=value` with a printable-ASCII key.
fn parse_comment_block(body: &[u8]) -> R<(&[u8], Vec<&[u8]>)> {
    fn take<'a>(body: &'a [u8], pos: &mut usize) -> R<&'a [u8]> {
        if body.len() - *pos < 4 {
            return refuse("truncated vorbis comment");
        }
        let len = u32::from_le_bytes([body[*pos], body[*pos + 1], body[*pos + 2], body[*pos + 3]])
            as usize;
        *pos += 4;
        if len > body.len() - *pos {
            return refuse("vorbis comment entry overruns block");
        }
        let slice = &body[*pos..*pos + len];
        *pos += len;
        Ok(slice)
    }
    let mut pos = 0usize;
    let vendor = take(body, &mut pos)?;
    if body.len() - pos < 4 {
        return refuse("truncated vorbis comment");
    }
    let count =
        u32::from_le_bytes([body[pos], body[pos + 1], body[pos + 2], body[pos + 3]]) as usize;
    pos += 4;
    if count > 100_000 {
        return refuse("too many vorbis comment entries");
    }
    let mut entries = Vec::with_capacity(count.min(1024));
    for _ in 0..count {
        let entry = take(body, &mut pos)?;
        let eq = entry
            .iter()
            .position(|&b| b == b'=')
            .ok_or(Refusal("vorbis comment entry without ="))?;
        if eq == 0 || !entry[..eq].iter().all(|b| (0x20..=0x7D).contains(b)) {
            return refuse("invalid vorbis comment key");
        }
        entries.push(entry);
    }
    if pos != body.len() {
        return refuse("vorbis comment block has trailing bytes");
    }
    Ok((vendor, entries))
}

fn comment_key(entry: &[u8]) -> String {
    let eq = entry.iter().position(|&b| b == b'=').unwrap_or(entry.len());
    entry[..eq]
        .iter()
        .map(|b| b.to_ascii_uppercase() as char)
        .collect()
}

/// Rewrite the FLAC metadata-block segment (`fLaC` plus all metadata
/// blocks, exactly as Kotlin sliced it). Audio frames after the segment
/// are streamed unchanged.
pub fn rewrite_flac(segment: &[u8], edit: &TagEdit) -> R<Vec<u8>> {
    check_segment(segment)?;
    let date_update = validate(edit)?;
    if segment.len() < 4 || &segment[..4] != b"fLaC" {
        return refuse("not a FLAC stream");
    }
    let mut blocks: Vec<FlacBlock> = Vec::new();
    let mut pos = 4usize;
    loop {
        if segment.len() - pos < 4 {
            return refuse("truncated FLAC metadata block header");
        }
        let header = segment[pos];
        let last = header & 0x80 != 0;
        let block_type = header & 0x7F;
        if block_type > 6 {
            // 7-126 reserved, 127 invalid: not a structure we rewrite.
            return refuse("reserved FLAC metadata block type");
        }
        let len = ((segment[pos + 1] as usize) << 16)
            | ((segment[pos + 2] as usize) << 8)
            | segment[pos + 3] as usize;
        let start = pos + 4;
        let end = start
            .checked_add(len)
            .filter(|&end| end <= segment.len())
            .ok_or(Refusal("FLAC metadata block overruns segment"))?;
        blocks.push(FlacBlock {
            block_type,
            body: &segment[start..end],
        });
        pos = end;
        if last {
            break;
        }
        if blocks.len() > 128 {
            return refuse("too many FLAC metadata blocks");
        }
    }
    if pos != segment.len() {
        return refuse("FLAC segment has bytes after the last metadata block");
    }
    match blocks.first() {
        Some(first) if first.block_type == 0 && first.body.len() == 34 => {}
        _ => return refuse("FLAC stream without a leading STREAMINFO block"),
    }
    if blocks.iter().filter(|b| b.block_type == 4).count() > 1 {
        return refuse("multiple FLAC vorbis comment blocks");
    }

    // Rebuild the comment block.
    let managed_keys = managed_generic_keys(edit, date_update.is_some());
    let (vendor, preserved_entries): (Vec<u8>, Vec<&[u8]>) =
        match blocks.iter().find(|b| b.block_type == 4) {
            Some(comment) => {
                let (vendor, entries) = parse_comment_block(comment.body)?;
                let kept = entries
                    .into_iter()
                    .filter(|entry| !managed_keys.contains(&comment_key(entry)))
                    .collect();
                (vendor.to_vec(), kept)
            }
            None => (b"Solina Player".to_vec(), Vec::new()),
        };
    let mut new_entries: Vec<Vec<u8>> = preserved_entries.iter().map(|e| e.to_vec()).collect();
    let push_entry = |key: &str, value: &str, entries: &mut Vec<Vec<u8>>| {
        if !value.trim().is_empty() {
            entries.push(format!("{key}={value}").into_bytes());
        }
    };
    push_entry("TITLE", &edit.title, &mut new_entries);
    push_entry("ARTIST", &edit.artist, &mut new_entries);
    push_entry("ALBUM", &edit.album, &mut new_entries);
    if let Some(aa) = album_artist_set(edit) {
        new_entries.push(format!("ALBUMARTIST={aa}").into_bytes());
    }
    push_entry("COMPOSER", &edit.composer, &mut new_entries);
    push_entry("GENRE", &edit.genre, &mut new_entries);
    push_entry("LYRICS", &edit.lyrics, &mut new_entries);
    new_entries.push(format!("TRACKNUMBER={}", edit.track).into_bytes());
    if let Some(disc) = disc_set(edit) {
        new_entries.push(format!("DISCNUMBER={disc}").into_bytes());
    }
    if let Some(Some(date)) = &date_update {
        new_entries.push(format!("DATE={date}").into_bytes());
    }
    if let Update::Set(rating) = edit.rating {
        new_entries.push(format!("RATING={rating}").into_bytes());
    }
    for (key, value) in generic_entries(edit) {
        new_entries.push(format!("{key}={value}").into_bytes());
    }
    let mut comment_body = Vec::new();
    comment_body.extend_from_slice(&(vendor.len() as u32).to_le_bytes());
    comment_body.extend_from_slice(&vendor);
    comment_body.extend_from_slice(&(new_entries.len() as u32).to_le_bytes());
    for entry in &new_entries {
        comment_body.extend_from_slice(&(entry.len() as u32).to_le_bytes());
        comment_body.extend_from_slice(entry);
    }
    if comment_body.len() >= (1 << 24) {
        return refuse("FLAC comment block too large");
    }
    let picture_body = match &edit.cover {
        CoverUpdate::Set { bytes, mime } => {
            let body = flac_picture_body(bytes, mime);
            if body.len() >= (1 << 24) {
                return refuse("FLAC picture block too large");
            }
            Some(body)
        }
        _ => None,
    };

    // Assemble blocks: old order, comment rebuilt in place (or inserted
    // after STREAMINFO), picture blocks kept/replaced, padding dropped
    // and re-added to absorb the size change.
    let has_comment = blocks.iter().any(|b| b.block_type == 4);
    let mut out_blocks: Vec<(u8, Vec<u8>)> = Vec::new();
    let mut comment_placed = false;
    let mut picture_placed = false;
    for block in &blocks {
        match block.block_type {
            1 => {} // PADDING: re-added below
            4 => {
                out_blocks.push((4, comment_body.clone()));
                comment_placed = true;
                if let Some(picture) = &picture_body {
                    out_blocks.push((6, picture.clone()));
                    picture_placed = true;
                }
            }
            6 if edit.cover != CoverUpdate::Keep => {} // replaced below
            _ => out_blocks.push((block.block_type, block.body.to_vec())),
        }
        if !has_comment && !comment_placed && block.block_type == 0 {
            out_blocks.push((4, comment_body.clone()));
            comment_placed = true;
            if let Some(picture) = &picture_body {
                out_blocks.push((6, picture.clone()));
                picture_placed = true;
            }
        }
    }
    if picture_body.is_some() && !picture_placed {
        // Comment block existed but the loop above always places the
        // picture with it; this is unreachable, kept as a guard.
        return refuse("internal: picture not placed");
    }

    let content_len: usize = 4 + out_blocks
        .iter()
        .map(|(_, body)| 4 + body.len())
        .sum::<usize>();
    // Fill back to the old segment length with PADDING when it fits, so
    // the audio offset does not move; when growing, leave fresh padding
    // for the next edit. A remainder under 4 bytes cannot form a padding
    // block, so the segment simply shrinks by that much.
    let padding_len = if content_len + 4 <= segment.len() {
        Some(segment.len() - content_len - 4)
    } else if content_len > segment.len() {
        Some(4096)
    } else {
        None
    };
    if let Some(padding) = padding_len {
        if padding >= (1 << 24) {
            return refuse("FLAC padding too large");
        }
        out_blocks.push((1, vec![0u8; padding]));
    }

    let mut out = Vec::with_capacity(content_len + padding_len.map_or(0, |p| p + 4));
    out.extend_from_slice(b"fLaC");
    let last_index = out_blocks.len() - 1;
    for (index, (block_type, body)) in out_blocks.iter().enumerate() {
        let mut header = *block_type;
        if index == last_index {
            header |= 0x80;
        }
        out.push(header);
        out.push(((body.len() >> 16) & 0xFF) as u8);
        out.push(((body.len() >> 8) & 0xFF) as u8);
        out.push((body.len() & 0xFF) as u8);
        out.extend_from_slice(body);
    }
    Ok(out)
}

// ---------------------------------------------------------------------------
// MP4 / M4A `moov` atom. Only `udta/meta/ilst` is rebuilt; every other
// moov child is preserved verbatim except `stco`/`co64` chunk offsets,
// which are shifted when the moov size change moves the media data.
// Fragmented files (`mvex`) and rating edits are refused to the library.
// ---------------------------------------------------------------------------

struct Atom<'a> {
    kind: [u8; 4],
    /// Whole atom including header, exactly as stored.
    raw: &'a [u8],
    /// Body after the (possibly largesize) header.
    body: &'a [u8],
    largesize: bool,
}

/// Parse the atoms tiling `body` exactly. Any gap, overlap, size-0 atom,
/// or truncated header refuses: inside `moov` there is no legitimate
/// slack we could safely carry over.
fn parse_atoms(body: &[u8]) -> R<Vec<Atom<'_>>> {
    let mut atoms = Vec::new();
    let mut pos = 0usize;
    while pos < body.len() {
        if body.len() - pos < 8 {
            return refuse("truncated MP4 atom header");
        }
        let size32 = u32::from_be_bytes([body[pos], body[pos + 1], body[pos + 2], body[pos + 3]]);
        let kind = [body[pos + 4], body[pos + 5], body[pos + 6], body[pos + 7]];
        let (header_len, len, largesize) = match size32 {
            0 => return refuse("size-0 MP4 atom inside moov"),
            1 => {
                if body.len() - pos < 16 {
                    return refuse("truncated MP4 largesize atom");
                }
                let mut raw = [0u8; 8];
                raw.copy_from_slice(&body[pos + 8..pos + 16]);
                let large = u64::from_be_bytes(raw);
                if large < 16 || large > (body.len() - pos) as u64 {
                    return refuse("MP4 largesize atom out of bounds");
                }
                (16usize, large as usize, true)
            }
            size if size < 8 => return refuse("MP4 atom size smaller than header"),
            size => {
                let len = size as usize;
                if len > body.len() - pos {
                    return refuse("MP4 atom overruns parent");
                }
                (8usize, len, false)
            }
        };
        atoms.push(Atom {
            kind,
            raw: &body[pos..pos + len],
            body: &body[pos + header_len..pos + len],
            largesize,
        });
        pos += len;
        if atoms.len() > 10_000 {
            return refuse("too many MP4 atoms");
        }
    }
    Ok(atoms)
}

fn build_atom(kind: &[u8; 4], body: &[u8], largesize: bool) -> R<Vec<u8>> {
    let header_len = if largesize { 16 } else { 8 };
    let total = body
        .len()
        .checked_add(header_len)
        .ok_or(Refusal("MP4 atom too large"))?;
    if !largesize && total > u32::MAX as usize {
        return refuse("MP4 atom too large");
    }
    let mut out = Vec::with_capacity(total);
    if largesize {
        out.extend_from_slice(&1u32.to_be_bytes());
        out.extend_from_slice(kind);
        out.extend_from_slice(&(total as u64).to_be_bytes());
    } else {
        out.extend_from_slice(&(total as u32).to_be_bytes());
        out.extend_from_slice(kind);
    }
    out.extend_from_slice(body);
    Ok(out)
}

fn mp4_data_atom(data_type: u32, value: &[u8]) -> R<Vec<u8>> {
    let mut body = Vec::with_capacity(value.len() + 8);
    body.extend_from_slice(&data_type.to_be_bytes());
    body.extend_from_slice(&0u32.to_be_bytes()); // locale
    body.extend_from_slice(value);
    build_atom(b"data", &body, false)
}

fn mp4_text_item(kind: &[u8; 4], text: &str) -> R<Vec<u8>> {
    build_atom(kind, &mp4_data_atom(1, text.as_bytes())?, false)
}

fn mp4_pair_item(kind: &[u8; 4], number: i32) -> R<Vec<u8>> {
    if !(0..=u16::MAX as i32).contains(&number) {
        return refuse("track/disc number does not fit MP4 pair atom");
    }
    let mut value = Vec::with_capacity(8);
    value.extend_from_slice(&0u16.to_be_bytes()); // reserved
    value.extend_from_slice(&(number as u16).to_be_bytes());
    value.extend_from_slice(&0u16.to_be_bytes()); // total unknown
    value.extend_from_slice(&0u16.to_be_bytes()); // reserved
    build_atom(kind, &mp4_data_atom(0, &value)?, false)
}

fn mp4_reverse_dns_item(key: &str, value: &str) -> R<Vec<u8>> {
    let mut mean_body = vec![0u8; 4]; // version/flags
    mean_body.extend_from_slice(b"com.apple.iTunes");
    let mut name_body = vec![0u8; 4];
    name_body.extend_from_slice(key.as_bytes());
    let mut body = Vec::new();
    body.extend(build_atom(b"mean", &mean_body, false)?);
    body.extend(build_atom(b"name", &name_body, false)?);
    body.extend(mp4_data_atom(1, value.as_bytes())?);
    build_atom(b"----", &body, false)
}

/// Identify a `----` item's `(issuer, name)`. Strict: a reverse-DNS item
/// we cannot identify might be a managed field, so it refuses.
fn reverse_dns_identity(item: &Atom) -> R<(String, String)> {
    let children = parse_atoms(item.body)?;
    let mut issuer: Option<String> = None;
    let mut name: Option<String> = None;
    let mut data_count = 0usize;
    for child in &children {
        match &child.kind {
            b"mean" | b"name" => {
                if child.body.len() < 4 {
                    return refuse("truncated MP4 reverse-DNS mean/name atom");
                }
                let text = String::from_utf8(child.body[4..].to_vec())
                    .map_err(|_| Refusal("MP4 reverse-DNS mean/name is not UTF-8"))?;
                let slot = if &child.kind == b"mean" {
                    &mut issuer
                } else {
                    &mut name
                };
                if slot.is_some() {
                    return refuse("duplicate MP4 reverse-DNS mean/name atom");
                }
                *slot = Some(text);
            }
            b"data" => data_count += 1,
            _ => return refuse("unexpected atom inside MP4 reverse-DNS item"),
        }
    }
    match (issuer, name) {
        (Some(issuer), Some(name)) if data_count >= 1 => Ok((issuer, name)),
        _ => refuse("MP4 reverse-DNS item without mean/name/data"),
    }
}

/// Validate a managed standard item before replacing it: exactly one
/// `data` sub-atom (several for `covr`, which is replaced wholesale),
/// with a data type we understand for that item.
fn validate_managed_item(item: &Atom) -> R<()> {
    let children = parse_atoms(item.body)?;
    if children.iter().any(|child| &child.kind != b"data") {
        return refuse("managed MP4 item with non-data sub-atoms");
    }
    if &item.kind != b"covr" && children.len() != 1 {
        return refuse("managed MP4 item with multiple data atoms");
    }
    for child in &children {
        if child.body.len() < 8 {
            return refuse("truncated MP4 data atom");
        }
        let data_type =
            u32::from_be_bytes([child.body[0], child.body[1], child.body[2], child.body[3]])
                & 0x00FF_FFFF;
        let understood = match &item.kind {
            // Text items: UTF-8 or UTF-16 (replaced with UTF-8).
            b"\xa9nam" | b"\xa9ART" | b"aART" | b"\xa9alb" | b"\xa9wrt" | b"\xa9gen"
            | b"\xa9lyr" | b"\xa9day" => data_type == 1 || data_type == 2,
            // Binary pair / genre index items.
            b"trkn" | b"disk" | b"gnre" => data_type == 0 || data_type == 21,
            // Cover: JPEG / PNG / unspecified binary.
            b"covr" => data_type == 0 || data_type == 13 || data_type == 14,
            _ => false,
        };
        if !understood {
            return refuse("managed MP4 item with unknown data type");
        }
    }
    Ok(())
}

fn rebuild_ilst(existing: Option<&Atom>, edit: &TagEdit, date_present: bool) -> R<Vec<u8>> {
    let managed_keys = managed_generic_keys(edit, date_present);
    let mut body: Vec<u8> = Vec::new();
    if let Some(ilst) = existing {
        for item in parse_atoms(ilst.body)? {
            let managed = match &item.kind {
                b"\xa9nam" | b"\xa9ART" | b"\xa9alb" | b"\xa9wrt" | b"\xa9gen" | b"gnre"
                | b"\xa9lyr" | b"trkn" | b"disk" => true,
                b"aART" => album_artist_set(edit).is_some(),
                b"\xa9day" => date_present,
                b"covr" => edit.cover != CoverUpdate::Keep,
                b"----" => {
                    let (issuer, name) = reverse_dns_identity(&item)?;
                    issuer.eq_ignore_ascii_case("com.apple.iTunes")
                        && managed_keys.contains(&name.trim().to_ascii_uppercase())
                }
                _ => false,
            };
            if managed {
                if &item.kind != b"----" {
                    validate_managed_item(&item)?;
                }
            } else {
                body.extend_from_slice(item.raw);
            }
        }
    }
    let push_text = |kind: &[u8; 4], text: &str, body: &mut Vec<u8>| -> R<()> {
        if !text.trim().is_empty() {
            body.extend(mp4_text_item(kind, text)?);
        }
        Ok(())
    };
    push_text(b"\xa9nam", &edit.title, &mut body)?;
    push_text(b"\xa9ART", &edit.artist, &mut body)?;
    push_text(b"\xa9alb", &edit.album, &mut body)?;
    if let Some(aa) = album_artist_set(edit) {
        body.extend(mp4_text_item(b"aART", aa)?);
    }
    push_text(b"\xa9wrt", &edit.composer, &mut body)?;
    push_text(b"\xa9gen", &edit.genre, &mut body)?;
    push_text(b"\xa9lyr", &edit.lyrics, &mut body)?;
    body.extend(mp4_pair_item(b"trkn", edit.track)?);
    if let Some(disc) = disc_set(edit) {
        body.extend(mp4_pair_item(b"disk", disc)?);
    }
    // DATE and generic entries are appended by the caller, which owns
    // the date update; see rewrite_mp4_moov.
    let _ = date_present;
    Ok(body)
}

/// Shift `stco`/`co64` entries in a rebuilt moov body. Only the known
/// container path `trak/mdia/minf/stbl` is descended into; everything
/// else is copied verbatim. Entries pointing at or after the old moov
/// end move by `delta`; entries inside the old moov refuse.
fn shift_chunk_offsets(
    moov_children: Vec<Atom>,
    moov_start: u64,
    old_moov_len: u64,
    delta: i64,
    rebuilt_udta: Option<Vec<u8>>,
) -> R<Vec<u8>> {
    fn shift_atom(atom: &Atom, moov_start: u64, old_moov_end: u64, delta: i64) -> R<Vec<u8>> {
        let entry_size = if &atom.kind == b"stco" { 4 } else { 8 };
        if atom.body.len() < 8 {
            return refuse("truncated MP4 chunk offset atom");
        }
        let count =
            u32::from_be_bytes([atom.body[4], atom.body[5], atom.body[6], atom.body[7]]) as usize;
        if atom.body.len() != 8 + count * entry_size {
            return refuse("MP4 chunk offset atom size mismatch");
        }
        let mut body = Vec::with_capacity(atom.body.len());
        body.extend_from_slice(&atom.body[..8]);
        for i in 0..count {
            let at = 8 + i * entry_size;
            let entry: u64 = if entry_size == 4 {
                u32::from_be_bytes([
                    atom.body[at],
                    atom.body[at + 1],
                    atom.body[at + 2],
                    atom.body[at + 3],
                ]) as u64
            } else {
                let mut raw = [0u8; 8];
                raw.copy_from_slice(&atom.body[at..at + 8]);
                u64::from_be_bytes(raw)
            };
            if entry == 0 || (entry >= moov_start && entry < old_moov_end) {
                return refuse("MP4 chunk offset points inside moov");
            }
            let shifted = if entry >= old_moov_end {
                entry
                    .checked_add_signed(delta)
                    .filter(|&value| value > 0)
                    .ok_or(Refusal("MP4 chunk offset shift overflows"))?
            } else {
                entry
            };
            if entry_size == 4 {
                if shifted > u32::MAX as u64 {
                    return refuse("MP4 chunk offset shift overflows stco");
                }
                body.extend_from_slice(&(shifted as u32).to_be_bytes());
            } else {
                body.extend_from_slice(&shifted.to_be_bytes());
            }
        }
        build_atom(&atom.kind, &body, atom.largesize)
    }

    fn walk(
        atoms: Vec<Atom>,
        depth: usize,
        moov_start: u64,
        old_moov_end: u64,
        delta: i64,
    ) -> R<Vec<u8>> {
        let mut out = Vec::new();
        for atom in &atoms {
            match &atom.kind {
                b"trak" | b"mdia" | b"minf" | b"stbl" if depth < 6 => {
                    let children = parse_atoms(atom.body)?;
                    let body = walk(children, depth + 1, moov_start, old_moov_end, delta)?;
                    out.extend(build_atom(&atom.kind, &body, atom.largesize)?);
                }
                b"stco" | b"co64" => {
                    out.extend(shift_atom(atom, moov_start, old_moov_end, delta)?);
                }
                _ => out.extend_from_slice(atom.raw),
            }
        }
        Ok(out)
    }

    let old_moov_end = moov_start
        .checked_add(old_moov_len)
        .ok_or(Refusal("MP4 moov offset overflow"))?;
    let mut out = Vec::new();
    let mut udta_written = false;
    for atom in &moov_children {
        if &atom.kind == b"udta" {
            if let Some(udta) = &rebuilt_udta {
                out.extend_from_slice(udta);
                udta_written = true;
                continue;
            }
        }
        match &atom.kind {
            b"trak" => {
                let children = parse_atoms(atom.body)?;
                let body = walk(children, 1, moov_start, old_moov_end, delta)?;
                out.extend(build_atom(b"trak", &body, atom.largesize)?);
            }
            _ => out.extend_from_slice(atom.raw),
        }
    }
    if let Some(udta) = &rebuilt_udta {
        if !udta_written {
            out.extend_from_slice(udta);
        }
    }
    Ok(out)
}

/// Rewrite an MP4 `moov` atom segment. `moov_start` is the atom's byte
/// offset in the file, needed to shift chunk offsets when the moov
/// precedes the media data and its size changes. Kotlin streams the
/// bytes before and after the moov unchanged.
pub fn rewrite_mp4_moov(segment: &[u8], moov_start: u64, edit: &TagEdit) -> R<Vec<u8>> {
    check_segment(segment)?;
    let date_update = validate(edit)?;
    if edit.rating != Update::Keep {
        // The current writer's MP4 rating representation (JAudioTagger
        // FieldKey.RATING) is not proven byte-equivalent to any atom we
        // would write, so rating edits stay with the library.
        return refuse("MP4 rating edit; library writer handles it");
    }
    let top = parse_atoms(segment)?;
    if top.len() != 1 || &top[0].kind != b"moov" {
        return refuse("segment is not a single moov atom");
    }
    let moov = &top[0];
    let children = parse_atoms(moov.body)?;
    if children.iter().any(|atom| &atom.kind == b"mvex") {
        return refuse("fragmented MP4 (mvex); library writer handles it");
    }
    if children.iter().any(|atom| &atom.kind == b"meta") {
        // QuickTime-style moov/meta/ilst: creating a second
        // udta/meta/ilst would leave a stale tag behind.
        return refuse("MP4 meta directly under moov; library writer handles it");
    }
    let udtas: Vec<&Atom> = children.iter().filter(|a| &a.kind == b"udta").collect();
    if udtas.len() > 1 {
        return refuse("multiple MP4 udta atoms");
    }

    // Locate meta/ilst, remembering siblings to preserve.
    let mut udta_siblings: Vec<&[u8]> = Vec::new();
    let mut meta_siblings: Vec<&[u8]> = Vec::new();
    let mut meta_version_flags = [0u8; 4];
    let mut existing_ilst: Option<Atom> = None;
    let mut have_meta = false;
    if let Some(udta) = udtas.first() {
        let udta_children = parse_atoms(udta.body)?;
        if udta_children.iter().any(|atom| &atom.kind == b"ilst") {
            return refuse("MP4 ilst directly under udta; library writer handles it");
        }
        let metas: Vec<&Atom> = udta_children
            .iter()
            .filter(|a| &a.kind == b"meta")
            .collect();
        if metas.len() > 1 {
            return refuse("multiple MP4 meta atoms");
        }
        for child in &udta_children {
            if &child.kind != b"meta" {
                udta_siblings.push(child.raw);
            }
        }
        if let Some(meta) = metas.first() {
            have_meta = true;
            if meta.body.len() < 4 {
                return refuse("truncated MP4 meta atom");
            }
            meta_version_flags.copy_from_slice(&meta.body[..4]);
            let meta_children = parse_atoms(&meta.body[4..])?;
            let ilsts: Vec<&Atom> = meta_children
                .iter()
                .filter(|a| &a.kind == b"ilst")
                .collect();
            if ilsts.len() > 1 {
                return refuse("multiple MP4 ilst atoms");
            }
            for child in &meta_children {
                if &child.kind == b"ilst" {
                    existing_ilst = Some(Atom {
                        kind: child.kind,
                        raw: child.raw,
                        body: child.body,
                        largesize: child.largesize,
                    });
                } else {
                    meta_siblings.push(child.raw);
                }
            }
        }
    }

    let mut ilst_body = rebuild_ilst(existing_ilst.as_ref(), edit, date_update.is_some())?;
    if let Some(Some(date)) = &date_update {
        ilst_body.extend(mp4_text_item(b"\xa9day", date)?);
    }
    for (key, value) in generic_entries(edit) {
        ilst_body.extend(mp4_reverse_dns_item(&key, &value)?);
    }
    if let CoverUpdate::Set { bytes, .. } = &edit.cover {
        let data_type = if bytes.starts_with(&[0xFF, 0xD8]) {
            13 // JPEG
        } else if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
            14 // PNG
        } else {
            return refuse("MP4 cover is not JPEG or PNG; library writer handles it");
        };
        ilst_body.extend(build_atom(
            b"covr",
            &mp4_data_atom(data_type, bytes)?,
            false,
        )?);
    }
    let ilst = build_atom(b"ilst", &ilst_body, false)?;

    let mut meta_body = Vec::new();
    meta_body.extend_from_slice(&meta_version_flags);
    if have_meta {
        for sibling in &meta_siblings {
            meta_body.extend_from_slice(sibling);
        }
    } else {
        // A fresh meta needs its handler atom: 'mdir' with an empty name.
        let mut hdlr_body = Vec::new();
        hdlr_body.extend_from_slice(&[0u8; 4]); // version/flags
        hdlr_body.extend_from_slice(&0u32.to_be_bytes()); // pre_defined
        hdlr_body.extend_from_slice(b"mdir");
        hdlr_body.extend_from_slice(&[0u8; 12]); // reserved
        hdlr_body.push(0); // empty handler name
        meta_body.extend(build_atom(b"hdlr", &hdlr_body, false)?);
    }
    meta_body.extend(ilst);
    let meta = build_atom(b"meta", &meta_body, false)?;

    let mut udta_body = Vec::new();
    for sibling in &udta_siblings {
        udta_body.extend_from_slice(sibling);
    }
    udta_body.extend(meta);
    let udta = build_atom(b"udta", &udta_body, false)?;

    // First pass with the rebuilt udta to learn the size change, then
    // shift chunk offsets if the media data moves.
    let provisional_body = shift_chunk_offsets(
        children,
        moov_start,
        segment.len() as u64,
        0,
        Some(udta.clone()),
    )?;
    let provisional = build_atom(b"moov", &provisional_body, moov.largesize)?;
    let delta = provisional.len() as i64 - segment.len() as i64;
    if delta == 0 {
        return Ok(provisional);
    }
    // Re-parse the provisional moov (its chunk offsets are still the old
    // ones) and shift them by the real delta. The udta inside is already
    // the rebuilt one, so no replacement is needed this time.
    let provisional_top = parse_atoms(&provisional)?;
    let provisional_children = parse_atoms(provisional_top[0].body)?;
    let shifted_body = shift_chunk_offsets(
        provisional_children,
        moov_start,
        segment.len() as u64,
        delta,
        None,
    )?;
    let out = build_atom(b"moov", &shifted_body, moov.largesize)?;
    if out.len() as i64 - segment.len() as i64 != delta {
        return refuse("internal: MP4 moov size changed during offset shift");
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::metadata::parse_tags;

    fn base_edit() -> TagEdit {
        TagEdit {
            title: "عنوان تازه".to_string(),
            artist: "خواننده".to_string(),
            album: "Album".to_string(),
            album_artist: None,
            composer: "Composer".to_string(),
            genre: "Rock".to_string(),
            lyrics: "متن ترانه".to_string(),
            track: 3,
            disc: Some(1),
            replaygain_track: Update::Keep,
            replaygain_album: Update::Keep,
            rating: Update::Keep,
            custom: Vec::new(),
            cover: CoverUpdate::Keep,
        }
    }

    const AUDIO: &[u8] = b"\xff\xfb\x90\x00FAKE-AUDIO-PAYLOAD-0123456789";

    fn contains(haystack: &[u8], needle: &[u8]) -> bool {
        !needle.is_empty()
            && haystack
                .windows(needle.len())
                .any(|window| window == needle)
    }

    // -- ID3 fixtures -------------------------------------------------------

    fn frame(major: u8, id: &[u8; 4], payload: &[u8]) -> Vec<u8> {
        id3_frame(major, id, payload).unwrap()
    }

    fn text_frame(major: u8, id: &[u8; 4], text: &str) -> Vec<u8> {
        frame(
            major,
            id,
            &[
                &[if major == 4 { 3 } else { 1 }][..],
                &id3_text_bytes(major, text),
            ]
            .concat(),
        )
    }

    fn txxx_frame(major: u8, key: &str, value: &str) -> Vec<u8> {
        let mut payload = vec![if major == 4 { 3 } else { 1 }];
        payload.extend(id3_text_bytes(major, key));
        payload.extend_from_slice(id3_terminator(major));
        payload.extend(id3_text_bytes(major, value));
        frame(major, b"TXXX", &payload)
    }

    fn id3_segment(major: u8, frames: &[u8], padding: usize) -> Vec<u8> {
        let body_len = frames.len() + padding;
        let mut out = Vec::new();
        out.extend_from_slice(b"ID3");
        out.extend_from_slice(&[major, 0, 0]);
        out.extend_from_slice(&synchsafe_encode(body_len));
        out.extend_from_slice(frames);
        out.resize(10 + body_len, 0);
        out
    }

    #[test]
    fn id3_v23_and_v24_round_trip_preserving_unknown() {
        for major in [3u8, 4] {
            let unknown = frame(major, b"PRIV", b"owner\0\x01\x02\x03secret");
            let unknown_txxx = txxx_frame(major, "FEELING", "Calm");
            let mut frames = Vec::new();
            frames.extend(text_frame(major, b"TIT2", "Old Title"));
            frames.extend(&unknown);
            frames.extend(text_frame(major, b"TPE2", "Old Album Artist"));
            frames.extend(&unknown_txxx);
            frames.extend(txxx_frame(major, "REPLAYGAIN_TRACK_GAIN_DB", "-1.00 dB"));
            let segment = id3_segment(major, &frames, 2048);

            let mut edit = base_edit();
            // Blank album artist keeps the old TPE2; ReplayGain Set
            // replaces the stale _DB variant too.
            edit.album_artist = Some("  ".to_string());
            edit.replaygain_track = Update::Set("-6.54 dB".to_string());
            edit.rating = Update::Set(4);
            edit.custom = vec![
                ("FEELING".to_string(), Some("Bright".to_string())),
                ("DATE".to_string(), Some("2024-05-01".to_string())),
            ];
            let out = rewrite_id3(&segment, &edit).expect("rewrite");
            // Padding absorbed the growth: audio offset unchanged.
            assert_eq!(out.len(), segment.len(), "major {major}");
            assert!(contains(&out, &unknown), "unknown frame verbatim");
            let mut file = out.clone();
            file.extend_from_slice(AUDIO);
            assert_eq!(&file[out.len()..], AUDIO, "audio payload unchanged");
            let fields = parse_tags(&file).expect("parse rewritten");
            assert_eq!(fields.title.as_deref(), Some("عنوان تازه"));
            assert_eq!(fields.artist.as_deref(), Some("خواننده"));
            assert_eq!(fields.album.as_deref(), Some("Album"));
            assert_eq!(fields.album_artist.as_deref(), Some("Old Album Artist"));
            assert_eq!(fields.composer.as_deref(), Some("Composer"));
            assert_eq!(fields.genre.as_deref(), Some("Rock"));
            assert_eq!(fields.lyrics.as_deref(), Some("متن ترانه"));
            assert_eq!(fields.track.as_deref(), Some("3"));
            assert_eq!(fields.disc.as_deref(), Some("1"));
            assert_eq!(fields.year.as_deref(), Some("2024"));
            // POPM rating byte for 4 stars, TXXX values present once.
            assert!(contains(&out, &[0, 196, 0, 0, 0, 0]));
            assert!(!contains(&out, b"REPLAYGAIN_TRACK_GAIN_DB") || major == 3);
            assert!(!contains(&out, b"Old Title") || major == 3);
        }
    }

    #[test]
    fn id3_growth_blank_deletes_and_track_zero() {
        let segment = id3_segment(4, &text_frame(4, b"TIT2", "Old"), 0);
        let mut edit = base_edit();
        edit.artist = String::new();
        edit.album = String::new();
        edit.composer = String::new();
        edit.genre = String::new();
        edit.lyrics = String::new();
        edit.track = 0;
        edit.disc = None;
        edit.cover = CoverUpdate::Set {
            bytes: vec![0xFF, 0xD8, 1, 2, 3],
            mime: "image/jpeg".to_string(),
        };
        let out = rewrite_id3(&segment, &edit).expect("rewrite");
        assert!(out.len() > segment.len());
        let mut file = out;
        file.extend_from_slice(AUDIO);
        let fields = parse_tags(&file).expect("parse");
        assert_eq!(fields.title.as_deref(), Some("عنوان تازه"));
        assert_eq!(fields.artist, None);
        assert_eq!(fields.album, None);
        assert_eq!(fields.genre, None);
        assert_eq!(fields.lyrics, None);
        assert_eq!(fields.track.as_deref(), Some("0"));
        assert_eq!(fields.disc, None);
        assert!(contains(&file, b"APIC"));
        assert!(contains(&file, b"Front Cover"));

        // Cover delete + rating clear remove APIC/POPM.
        let segment = file[..file.len() - AUDIO.len()].to_vec();
        let mut edit = base_edit();
        edit.cover = CoverUpdate::Delete;
        edit.rating = Update::Clear;
        let out = rewrite_id3(&segment, &edit).expect("rewrite");
        assert!(!contains(&out, b"APIC"));
        assert!(!contains(&out, b"POPM"));
    }

    #[test]
    fn id3_create_tag_when_absent() {
        let out = rewrite_id3(&[], &base_edit()).expect("create");
        assert_eq!(&out[..5], b"ID3\x04\x00");
        let mut file = out;
        file.extend_from_slice(AUDIO);
        let fields = parse_tags(&file).expect("parse");
        assert_eq!(fields.title.as_deref(), Some("عنوان تازه"));
    }

    #[test]
    fn id3_refusals() {
        let edit = base_edit();
        // v2.2
        let mut segment = id3_segment(3, &text_frame(3, b"TIT2", "Old"), 0);
        segment[3] = 2;
        assert!(rewrite_id3(&segment, &edit).is_err());
        // Header flags: unsync / extended / footer.
        for flag in [0x80u8, 0x40, 0x20, 0x10] {
            let mut segment = id3_segment(4, &text_frame(4, b"TIT2", "Old"), 0);
            segment[5] = flag;
            assert!(rewrite_id3(&segment, &edit).is_err(), "flag {flag:#x}");
        }
        // Compressed frame flag (v2.4 second flag byte 0x08).
        let mut compressed = text_frame(4, b"PRIV", "x");
        compressed[9] = 0x08;
        assert!(rewrite_id3(&id3_segment(4, &compressed, 0), &edit).is_err());
        // Truncated frame / bad synchsafe / segment length mismatch.
        let segment = id3_segment(4, &text_frame(4, b"TIT2", "Old"), 0);
        assert!(rewrite_id3(&segment[..segment.len() - 2], &edit).is_err());
        let mut bad = segment.clone();
        bad[6] = 0x80;
        assert!(rewrite_id3(&bad, &edit).is_err());
        // Native custom key refused.
        let mut edit = base_edit();
        edit.custom = vec![("ISRC".to_string(), Some("ABC".to_string()))];
        assert!(rewrite_id3(&segment, &edit).is_err());
    }

    // -- FLAC fixtures ------------------------------------------------------

    fn flac_block(block_type: u8, body: &[u8], last: bool) -> Vec<u8> {
        let mut out = vec![block_type | if last { 0x80 } else { 0 }];
        out.push(((body.len() >> 16) & 0xFF) as u8);
        out.push(((body.len() >> 8) & 0xFF) as u8);
        out.push((body.len() & 0xFF) as u8);
        out.extend_from_slice(body);
        out
    }

    fn comment_body(vendor: &[u8], entries: &[&[u8]]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&(vendor.len() as u32).to_le_bytes());
        out.extend_from_slice(vendor);
        out.extend_from_slice(&(entries.len() as u32).to_le_bytes());
        for entry in entries {
            out.extend_from_slice(&(entry.len() as u32).to_le_bytes());
            out.extend_from_slice(entry);
        }
        out
    }

    fn streaminfo() -> Vec<u8> {
        // 192 kHz / 32-bit hi-res STREAMINFO shape; content is opaque
        // here and must survive verbatim.
        let mut body = vec![0u8; 34];
        body[10] = 0x2E;
        body[11] = 0xE0;
        body[12] = 0xF0;
        body
    }

    #[test]
    fn flac_round_trip_padding_picture_legacy_and_unknown() {
        let application = flac_block(2, b"TESTunknown-application-data", false);
        let seektable = flac_block(3, &[0u8; 18], false);
        let comment = comment_body(
            b"vendor-string-xyz",
            &[
                b"TITLE=Old",
                b"ALBUMARTIST=Old AA",
                b"CUSTOMKEEP=keep-me",
                b"METADATA_BLOCK_PICTURE=legacybase64",
                b"REPLAYGAIN_ALBUM_GAIN=-2.00 dB",
            ],
        );
        let picture = flac_block(6, b"old-picture-body", false);
        let mut segment = b"fLaC".to_vec();
        segment.extend(flac_block(0, &streaminfo(), false));
        segment.extend(&application);
        segment.extend(flac_block(4, &comment, false));
        segment.extend(&seektable);
        segment.extend(&picture);
        segment.extend(flac_block(1, &[0u8; 8192], true));

        let mut edit = base_edit();
        edit.replaygain_album = Update::Clear;
        edit.rating = Update::Set(5);
        edit.cover = CoverUpdate::Set {
            bytes: png_fixture(),
            mime: "image/png".to_string(),
        };
        let out = rewrite_flac(&segment, &edit).expect("rewrite");
        // Padding absorbed: segment length unchanged.
        assert_eq!(out.len(), segment.len());
        assert!(contains(&out, &application[4..]), "APPLICATION verbatim");
        assert!(contains(&out, &seektable[4..]), "SEEKTABLE verbatim");
        assert!(contains(&out, b"vendor-string-xyz"), "vendor preserved");
        assert!(
            contains(&out, b"CUSTOMKEEP=keep-me"),
            "unknown entry verbatim"
        );
        assert!(
            !contains(&out, b"legacybase64"),
            "legacy picture comment removed"
        );
        assert!(!contains(&out, b"old-picture-body"), "old PICTURE replaced");
        assert!(
            !contains(&out, b"REPLAYGAIN_ALBUM_GAIN"),
            "album gain cleared"
        );
        assert!(contains(&out, b"RATING=5"));
        assert!(contains(&out, &streaminfo()), "STREAMINFO verbatim");
        let mut file = out;
        file.extend_from_slice(AUDIO);
        let fields = parse_tags(&file).expect("parse");
        assert_eq!(fields.title.as_deref(), Some("عنوان تازه"));
        assert_eq!(fields.album_artist.as_deref(), Some("Old AA"));
        assert_eq!(fields.track.as_deref(), Some("3"));
        assert_eq!(fields.lyrics.as_deref(), Some("متن ترانه"));
    }

    fn png_fixture() -> Vec<u8> {
        let mut png = b"\x89PNG\r\n\x1a\n".to_vec();
        png.extend_from_slice(&13u32.to_be_bytes());
        png.extend_from_slice(b"IHDR");
        png.extend_from_slice(&2u32.to_be_bytes()); // width
        png.extend_from_slice(&3u32.to_be_bytes()); // height
        png.extend_from_slice(&[8, 6, 0, 0, 0, 0, 0, 0, 0]);
        png
    }

    #[test]
    fn flac_no_padding_no_comment_and_cover_delete() {
        // No comment block, no padding: comment is created, file grows.
        let mut segment = b"fLaC".to_vec();
        segment.extend(flac_block(0, &streaminfo(), true));
        let out = rewrite_flac(&segment, &base_edit()).expect("rewrite");
        let mut file = out.clone();
        file.extend_from_slice(AUDIO);
        let fields = parse_tags(&file).expect("parse");
        assert_eq!(fields.title.as_deref(), Some("عنوان تازه"));
        assert_eq!(&file[out.len()..], AUDIO);

        // Cover delete removes PICTURE and legacy comments.
        let comment = comment_body(b"v", &[b"TITLE=Old", b"COVERART=legacy"]);
        let mut segment = b"fLaC".to_vec();
        segment.extend(flac_block(0, &streaminfo(), false));
        segment.extend(flac_block(4, &comment, false));
        segment.extend(flac_block(6, b"picture", true));
        let mut edit = base_edit();
        edit.cover = CoverUpdate::Delete;
        let out = rewrite_flac(&segment, &edit).expect("rewrite");
        assert!(!contains(&out, b"picture"));
        assert!(!contains(&out, b"COVERART"));
    }

    #[test]
    fn flac_refusals() {
        let edit = base_edit();
        // Reserved block type.
        let mut segment = b"fLaC".to_vec();
        segment.extend(flac_block(0, &streaminfo(), false));
        segment.extend(flac_block(7, b"nope", true));
        assert!(rewrite_flac(&segment, &edit).is_err());
        // Missing STREAMINFO.
        let mut segment = b"fLaC".to_vec();
        segment.extend(flac_block(4, &comment_body(b"v", &[]), true));
        assert!(rewrite_flac(&segment, &edit).is_err());
        // Two comment blocks.
        let mut segment = b"fLaC".to_vec();
        segment.extend(flac_block(0, &streaminfo(), false));
        segment.extend(flac_block(4, &comment_body(b"v", &[]), false));
        segment.extend(flac_block(4, &comment_body(b"v", &[]), true));
        assert!(rewrite_flac(&segment, &edit).is_err());
        // Entry without '='.
        let mut segment = b"fLaC".to_vec();
        segment.extend(flac_block(0, &streaminfo(), false));
        segment.extend(flac_block(4, &comment_body(b"v", &[b"NOEQUALS"]), true));
        assert!(rewrite_flac(&segment, &edit).is_err());
        // Truncated / no last block.
        let mut segment = b"fLaC".to_vec();
        segment.extend(flac_block(0, &streaminfo(), false));
        assert!(rewrite_flac(&segment, &edit).is_err());
        assert!(rewrite_flac(&segment[..20], &edit).is_err());
        assert!(rewrite_flac(b"fLaC", &edit).is_err());
        assert!(rewrite_flac(b"NOPE....", &edit).is_err());
    }

    // -- MP4 fixtures -------------------------------------------------------

    fn atom(kind: &[u8; 4], body: &[u8]) -> Vec<u8> {
        build_atom(kind, body, false).unwrap()
    }

    fn largesize_atom(kind: &[u8; 4], body: &[u8]) -> Vec<u8> {
        build_atom(kind, body, true).unwrap()
    }

    fn data_atom(data_type: u32, value: &[u8]) -> Vec<u8> {
        mp4_data_atom(data_type, value).unwrap()
    }

    fn text_item(kind: &[u8; 4], text: &str) -> Vec<u8> {
        atom(kind, &data_atom(1, text.as_bytes()))
    }

    fn stco_atom(entries: &[u32]) -> Vec<u8> {
        let mut body = vec![0u8; 4];
        body.extend_from_slice(&(entries.len() as u32).to_be_bytes());
        for entry in entries {
            body.extend_from_slice(&entry.to_be_bytes());
        }
        atom(b"stco", &body)
    }

    fn co64_atom(entries: &[u64]) -> Vec<u8> {
        let mut body = vec![0u8; 4];
        body.extend_from_slice(&(entries.len() as u32).to_be_bytes());
        for entry in entries {
            body.extend_from_slice(&entry.to_be_bytes());
        }
        atom(b"co64", &body)
    }

    fn trak_with_offsets(offset_atom: Vec<u8>) -> Vec<u8> {
        let stbl = atom(b"stbl", &offset_atom);
        let minf = atom(b"minf", &stbl);
        let mdia = atom(b"mdia", &minf);
        atom(b"trak", &mdia)
    }

    fn ilst_atom(items: &[u8]) -> Vec<u8> {
        let ilst = atom(b"ilst", items);
        let mut meta_body = vec![0u8; 4];
        meta_body.extend(atom(b"hdlr", &[0u8; 24]));
        meta_body.extend(ilst);
        let meta = atom(b"meta", &meta_body);
        atom(b"udta", &meta)
    }

    fn moov_with(ilst_items: &[u8], extra_children: &[u8]) -> Vec<u8> {
        let mut body = Vec::new();
        body.extend(atom(b"mvhd", &[0u8; 100]));
        body.extend(extra_children);
        body.extend(ilst_atom(ilst_items));
        atom(b"moov", &body)
    }

    fn wrap_mp4(moov: &[u8]) -> Vec<u8> {
        let mut file = atom(b"ftyp", b"M4A \0\0\0\0M4A mp42");
        file.extend_from_slice(moov);
        file.extend(atom(b"mdat", AUDIO));
        file
    }

    #[test]
    fn mp4_round_trip_unknown_preserved_and_gnre_removed() {
        let unknown_item = text_item(b"\xa9too", "Some Encoder");
        let unknown_rd = mp4_reverse_dns_item("FEELING", "Calm").unwrap();
        let mut items = Vec::new();
        items.extend(text_item(b"\xa9nam", "Old"));
        items.extend(&unknown_item);
        items.extend(&unknown_rd);
        // gnre numeric genre (17 = Rock index+1) and a UTF-16 title item
        // shape are managed and replaced.
        items.extend(atom(b"gnre", &data_atom(0, &18u16.to_be_bytes())));
        items.extend(mp4_reverse_dns_item("REPLAYGAIN_TRACK_GAIN", "-1.00 dB").unwrap());
        let unknown_child = atom(b"free", b"keep-this-free-atom");
        let moov = moov_with(&items, &unknown_child);

        let mut edit = base_edit();
        edit.replaygain_track = Update::Set("-6.54 dB".to_string());
        edit.custom = vec![
            ("FEELING".to_string(), Some("Bright".to_string())),
            ("DATE".to_string(), Some("2024-05-01".to_string())),
        ];
        edit.cover = CoverUpdate::Set {
            bytes: png_fixture(),
            mime: "image/png".to_string(),
        };
        // moov after mdat: chunk offsets point before it, no shift.
        let out = rewrite_mp4_moov(&moov, 10_000, &edit).expect("rewrite");
        assert!(contains(&out, &unknown_item), "unknown ilst item verbatim");
        assert!(
            contains(&out, &unknown_child),
            "unknown moov child verbatim"
        );
        assert!(!contains(&out, b"gnre"), "numeric genre replaced by text");
        assert!(contains(&out, b"covr"));
        let fields = parse_tags(&wrap_mp4(&out)).expect("parse");
        assert_eq!(fields.title.as_deref(), Some("عنوان تازه"));
        assert_eq!(fields.artist.as_deref(), Some("خواننده"));
        assert_eq!(fields.genre.as_deref(), Some("Rock"));
        assert_eq!(fields.year.as_deref(), Some("2024"));
        assert_eq!(fields.track.as_deref(), Some("3"));
        assert_eq!(fields.disc.as_deref(), Some("1"));
        assert_eq!(fields.lyrics.as_deref(), Some("متن ترانه"));
    }

    #[test]
    fn mp4_moov_before_mdat_shifts_stco_and_co64() {
        for use_co64 in [false, true] {
            // Layout: ftyp(24) + moov + mdat. Chunk offsets are filled
            // in after measuring the moov, pointing into the mdat.
            let items = text_item(b"\xa9nam", "Old");
            let placeholder = if use_co64 {
                co64_atom(&[0, 0])
            } else {
                stco_atom(&[0, 0])
            };
            let moov = moov_with(&items, &trak_with_offsets(placeholder));
            let moov_start = 24u64;
            let mdat_payload = moov_start + moov.len() as u64 + 8;
            let offsets = if use_co64 {
                co64_atom(&[mdat_payload, mdat_payload + 16])
            } else {
                stco_atom(&[mdat_payload as u32, (mdat_payload + 16) as u32])
            };
            let moov = moov_with(&items, &trak_with_offsets(offsets));
            assert_eq!(moov_start + moov.len() as u64 + 8, mdat_payload);

            let mut edit = base_edit();
            edit.lyrics = "x".repeat(500); // force growth
            let out = rewrite_mp4_moov(&moov, moov_start, &edit).expect("rewrite");
            let delta = out.len() as i64 - moov.len() as i64;
            assert!(delta > 0);
            let shifted = (mdat_payload as i64 + delta) as u64;
            if use_co64 {
                assert!(contains(&out, &shifted.to_be_bytes()), "co64 shifted");
                assert!(contains(&out, &(shifted + 16).to_be_bytes()));
            } else {
                assert!(
                    contains(&out, &(shifted as u32).to_be_bytes()),
                    "stco shifted"
                );
                assert!(contains(&out, &((shifted + 16) as u32).to_be_bytes()));
            }
            // The shifted offset lands exactly on the mdat payload in
            // the reassembled file.
            let mut file = atom(b"ftyp", b"M4A \0\0\0\0M4A mp42");
            assert_eq!(file.len() as u64, moov_start);
            file.extend_from_slice(&out);
            file.extend(atom(b"mdat", AUDIO));
            assert_eq!(
                &file[shifted as usize..shifted as usize + AUDIO.len()],
                AUDIO
            );
        }
    }

    #[test]
    fn mp4_largesize_moov_and_created_ilst() {
        // No udta at all, largesize moov header.
        let mut body = Vec::new();
        body.extend(atom(b"mvhd", &[0u8; 100]));
        let moov = largesize_atom(b"moov", &body);
        let out = rewrite_mp4_moov(&moov, 24, &base_edit()).expect("rewrite");
        assert_eq!(&out[..8], &[0, 0, 0, 1, b'm', b'o', b'o', b'v']);
        let fields = parse_tags(&wrap_mp4(&out)).expect("parse");
        assert_eq!(fields.title.as_deref(), Some("عنوان تازه"));
        assert!(contains(&out, b"hdlr"));
        assert!(contains(&out, b"mdir"));
    }

    #[test]
    fn mp4_cover_jpeg_and_delete() {
        let mut items = Vec::new();
        items.extend(text_item(b"\xa9nam", "Old"));
        items.extend(atom(b"covr", &data_atom(13, &[0xFF, 0xD8, 9, 9, 9])));
        let moov = moov_with(&items, &[]);
        let mut edit = base_edit();
        edit.cover = CoverUpdate::Delete;
        let out = rewrite_mp4_moov(&moov, 24, &edit).expect("rewrite");
        assert!(!contains(&out, b"covr"));

        let mut edit = base_edit();
        edit.cover = CoverUpdate::Set {
            bytes: vec![0xFF, 0xD8, 0xFF, 0xE0, 1, 2],
            mime: "image/jpeg".to_string(),
        };
        let out = rewrite_mp4_moov(&moov, 24, &edit).expect("rewrite");
        assert!(contains(&out, b"covr"));
        // GIF cover refused to the library.
        edit.cover = CoverUpdate::Set {
            bytes: b"GIF89a....".to_vec(),
            mime: "image/gif".to_string(),
        };
        assert!(rewrite_mp4_moov(&moov, 24, &edit).is_err());
    }

    #[test]
    fn mp4_refusals() {
        let items = text_item(b"\xa9nam", "Old");
        let moov = moov_with(&items, &[]);
        // Rating edits stay with the library.
        let mut edit = base_edit();
        edit.rating = Update::Set(3);
        assert!(rewrite_mp4_moov(&moov, 24, &edit).is_err());
        // Fragmented MP4.
        let fragmented = moov_with(&items, &atom(b"mvex", &[0u8; 8]));
        assert!(rewrite_mp4_moov(&fragmented, 24, &base_edit()).is_err());
        // Multiple data atoms in a managed item.
        let mut two_data = data_atom(1, b"One");
        two_data.extend(data_atom(1, b"Two"));
        let moov = moov_with(&atom(b"\xa9nam", &two_data), &[]);
        assert!(rewrite_mp4_moov(&moov, 24, &base_edit()).is_err());
        // Chunk offset pointing inside the moov.
        let moov = moov_with(&items, &trak_with_offsets(stco_atom(&[40])));
        let mut edit = base_edit();
        edit.lyrics = "y".repeat(400);
        assert!(rewrite_mp4_moov(&moov, 24, &edit).is_err());
        // Truncated atom / not a moov.
        assert!(rewrite_mp4_moov(&moov[..moov.len() - 3], 24, &base_edit()).is_err());
        assert!(rewrite_mp4_moov(b"not a moov atom...", 0, &base_edit()).is_err());
        assert!(rewrite_mp4_moov(&[], 0, &base_edit()).is_err());
    }

    // -- robustness ---------------------------------------------------------

    #[test]
    fn truncation_and_mutation_never_panic() {
        let edit = base_edit();
        let id3 = id3_segment(4, &text_frame(4, b"TIT2", "Old"), 16);
        let mut flac = b"fLaC".to_vec();
        flac.extend(flac_block(0, &streaminfo(), false));
        flac.extend(flac_block(
            4,
            &comment_body(b"v", &[b"TITLE=Old", b"FEELING=Calm"]),
            true,
        ));
        let moov = moov_with(
            &text_item(b"\xa9nam", "Old"),
            &trak_with_offsets(stco_atom(&[100_000])),
        );
        for segment in [&id3, &flac, &moov] {
            for len in 0..=segment.len() {
                let _ = rewrite_id3(&segment[..len], &edit);
                let _ = rewrite_flac(&segment[..len], &edit);
                let _ = rewrite_mp4_moov(&segment[..len], 24, &edit);
            }
        }
        // Deterministic single-byte mutations: refusal or a rewrite
        // that still parses; never a panic.
        let mut state: u32 = 0x9E37_79B9;
        let mut next = move || {
            state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            (state >> 24) as u8
        };
        for _ in 0..600 {
            for (segment, kind) in [(&id3, 0), (&flac, 1), (&moov, 2)] {
                let mut mutated = segment.clone();
                let at = (next() as usize) % mutated.len();
                mutated[at] = next();
                let result = match kind {
                    0 => rewrite_id3(&mutated, &edit),
                    1 => rewrite_flac(&mutated, &edit),
                    _ => rewrite_mp4_moov(&mutated, 24, &edit),
                };
                if let Ok(out) = result {
                    let file = match kind {
                        0 | 1 => {
                            let mut f = out;
                            f.extend_from_slice(AUDIO);
                            f
                        }
                        _ => wrap_mp4(&out),
                    };
                    let fields = parse_tags(&file).expect("rewritten output parses");
                    assert_eq!(fields.title.as_deref(), Some("عنوان تازه"));
                }
            }
        }
    }
}
