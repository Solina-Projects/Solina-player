//! Queue / shuffle logic (expansion package g, narrow slice), ported from
//! `QueueUtils.kt`, `QueueWindowPolicy.kt`, `PlaylistTagPool.kt` and the
//! reorder core of `PlaybackStateHolder.reorderQueueInPlace` /
//! `playlistIdsLinedUpWith`.
//!
//! One bundled op (38) with a sub-kind byte; see `dispatch_queue`. Kotlin
//! keeps the player, queue state holders, widget and Compose sheets, and
//! applies the plans returned here (`moveMediaItem`, timeline splices).
//! Sleep-timer / repeat-count state machines stay in Kotlin untouched.
//!
//! Failure semantics (Kotlin side, documented at each wrapper): a `None`
//! from this engine means identity shuffle order, no neighbour artwork,
//! the whole queue as the crossfade window, no restore splice, and no
//! in-place reorder (the existing rebuild fallback runs). There is no
//! Kotlin duplicate of any of this logic.
//!
//! Shuffle parity: the permutation is exactly the old Kotlin
//! `generateShuffleOrder` / `generateShuffleOrderStartAtZero` — pool of
//! every index except the clamped anchor, Fisher-Yates from the last pool
//! slot down with `random.nextInt(i + 1)`, then the anchor either back at
//! its own position (mode 0) or first (mode 1). The RNG is
//! `kotlin.random.Random(seed)` (XorWow, see `mix::XorWow`, golden-checked
//! against the documented `Random(42)` sequence), so a seed reproduces
//! the Kotlin permutation bit for bit. Production passes a fresh seed
//! drawn from `Random.Default`; the old code passed `Random.Default`
//! itself, which is the same distribution with no observable sequence.

use std::collections::{HashMap, VecDeque};

use crate::mix::XorWow;
use crate::scan::is_kotlin_blank;
use crate::{Reader, Writer};

/// Cap on queue-sized inputs; a queue past this fails closed (`None`)
/// instead of allocating without limit. Far above any real queue.
const MAX_QUEUE_ITEMS: u32 = 1_000_000;

// Sub-kinds of op 38.
const KIND_SHUFFLE: u8 = 0;
const KIND_NEIGHBOR_ARTWORK: u8 = 1;
const KIND_WINDOW_BOUNDS: u8 = 2;
const KIND_RESTORE_PLAN: u8 = 3;
const KIND_REORDER_PLAN: u8 = 4;
const KIND_LINED_UP: u8 = 5;
const KIND_TAG_ASSIGN: u8 = 6;

/// Anchored Fisher-Yates permutation of `0..size`.
///
/// `start_at_zero == false`: the anchor stays at its own index and the
/// shuffled pool fills the other slots in order. `true`: the anchor leads
/// and the pool follows. The anchor is clamped into range, as in Kotlin.
/// Sizes 0 and 1 are the identity and consume no randomness.
pub fn shuffle_permutation(size: i32, anchor: i32, start_at_zero: bool, seed: i64) -> Vec<i32> {
    if size <= 1 {
        return (0..size.max(0)).collect();
    }
    let clamped_anchor = anchor.clamp(0, size - 1);
    let mut pool: Vec<i32> = (0..size).filter(|&i| i != clamped_anchor).collect();
    let mut rng = XorWow::new(seed);
    // Kotlin: for (i in pool.lastIndex downTo 1) swap(pool[i], pool[nextInt(i + 1)]).
    for i in (1..pool.len()).rev() {
        let j = rng.next_int_until(i as i32 + 1) as usize;
        pool.swap(i, j);
    }
    if start_at_zero {
        let mut order = Vec::with_capacity(size as usize);
        order.push(clamped_anchor);
        order.extend_from_slice(&pool);
        order
    } else {
        let mut pool_iter = pool.into_iter();
        (0..size)
            .map(|i| {
                if i == clamped_anchor {
                    clamped_anchor
                } else {
                    pool_iter.next().expect("pool holds size - 1 indices")
                }
            })
            .collect()
    }
}

/// Album-art URIs within `radius` of `index`, centre excluded, blanks
/// skipped, duplicates removed keeping first occurrence — the old
/// `QueueUtils.neighborArtworkUris`.
///
/// Only the window around the index crosses JNI: `window` holds the URIs
/// starting at queue position `window_start` (Kotlin slices it purely to
/// bound the payload). Every selection decision — index in range, radius,
/// centre exclusion, blank, distinct — is made here, so a window wider
/// than the radius changes nothing. A negative radius is the empty range
/// Kotlin's `index - radius..index + radius` produced.
pub fn neighbor_artwork_uris(
    queue_size: i32,
    index: i32,
    radius: i32,
    window_start: i32,
    window: &[Option<String>],
) -> Vec<String> {
    if index < 0 || index >= queue_size {
        return Vec::new();
    }
    // Wrapping arithmetic reproduces Kotlin's Int range
    // `index - radius..index + radius` exactly, including a negative
    // radius (empty range) and overflow at extreme radii.
    let low = index.wrapping_sub(radius) as i64;
    let high = index.wrapping_add(radius) as i64;
    if low > high {
        return Vec::new();
    }
    let mut out: Vec<String> = Vec::new();
    for (offset, uri) in window.iter().enumerate() {
        let position = window_start as i64 + offset as i64;
        if position < low || position > high || position == index as i64 {
            continue;
        }
        if position < 0 || position >= queue_size as i64 {
            continue;
        }
        if let Some(uri) = uri {
            if !is_kotlin_blank(uri) && !out.contains(uri) {
                out.push(uri.clone());
            }
        }
    }
    out
}

/// Half-open `[start, end)` crossfade window around `target_index` in a
/// `count`-item queue, at most `max_items` wide. Wrapping arithmetic
/// reproduces Kotlin `Int` overflow exactly for out-of-contract inputs.
pub fn window_bounds(target_index: i32, count: i32, max_items: i32) -> (i32, i32) {
    if count <= max_items {
        return (0, count);
    }
    let half_window = max_items / 2;
    let mut start = target_index.wrapping_sub(half_window).max(0);
    let end = start.wrapping_add(max_items).min(count);
    start = end.wrapping_sub(max_items).max(0);
    (start, end)
}

/// Splice ranges (inclusive `first..=last`) turning a window back into
/// the full queue: `(tail, head)`, tail appended before head is
/// prepended. `None` when the window is not a valid slice of the queue.
pub fn restore_plan(
    window_start: i32,
    window_length: i32,
    queue_size: i32,
) -> Option<(Option<(i32, i32)>, Option<(i32, i32)>)> {
    if queue_size < 0 || window_length < 0 || window_start < 0 {
        return None;
    }
    let window_end = window_start.wrapping_add(window_length);
    if window_end > queue_size {
        return None;
    }
    let tail = if window_end < queue_size {
        Some((window_end, queue_size - 1))
    } else {
        None
    };
    let head = if window_start > 0 {
        Some((0, window_start - 1))
    } else {
        None
    };
    Some((tail, head))
}

/// Move plan (`(from, to)` pairs, applied in order) turning the player's
/// current entries into the desired order, or `None` when that is not a
/// pure reorder (empty desired queue, size or media-id multiset
/// mismatch) — the caller then rebuilds, exactly as the old in-place
/// reorder returning false did, except no partial moves have happened.
///
/// Tag matching mirrors the Kotlin original: when `desired_tags` lines
/// up with `desired_ids`, each desired entry prefers the first later
/// copy carrying its own tag; if no copy with that tag is left, any copy
/// of the song takes the place (and an already-placed copy of the song
/// stays). A `desired_tags` of the wrong length is ignored entirely,
/// as `takeIf { it.size == desiredIds.size }` did.
pub fn reorder_plan(
    current_ids: &[String],
    current_tags: &[Option<String>],
    desired_ids: &[String],
    desired_tags: Option<&[Option<String>]>,
) -> Option<Vec<(i32, i32)>> {
    if desired_ids.is_empty() || current_ids.len() != desired_ids.len() {
        return None;
    }
    let tags_to_match = desired_tags.filter(|tags| tags.len() == desired_ids.len());
    if tags_to_match.is_some() && current_tags.len() != current_ids.len() {
        return None;
    }

    let mut current_counts: HashMap<&str, usize> = HashMap::new();
    for id in current_ids {
        *current_counts.entry(id.as_str()).or_insert(0) += 1;
    }
    let mut desired_counts: HashMap<&str, usize> = HashMap::new();
    for id in desired_ids {
        *desired_counts.entry(id.as_str()).or_insert(0) += 1;
    }
    if current_counts != desired_counts {
        return None;
    }

    let mut ids: Vec<&str> = current_ids.iter().map(String::as_str).collect();
    let mut tags: Vec<Option<&str>> = current_tags.iter().map(|t| t.as_deref()).collect();
    let mut moves = Vec::new();

    for target in 0..desired_ids.len() {
        let desired_id = desired_ids[target].as_str();
        let desired_tag = tags_to_match.map(|tags| tags[target].as_deref());
        let holds_desired = |index: usize, ids: &[&str], tags: &[Option<&str>]| {
            ids[index] == desired_id
                && match desired_tag {
                    None => true,
                    Some(tag) => tags[index] == tag,
                }
        };
        if holds_desired(target, &ids, &tags) {
            continue;
        }
        let mut from = (target + 1..ids.len()).find(|&i| holds_desired(i, &ids, &tags));
        if from.is_none() {
            // No copy with this tag is left, so any copy of the song
            // takes the place.
            if ids[target] == desired_id {
                continue;
            }
            from = (target + 1..ids.len()).find(|&i| ids[i] == desired_id);
        }
        let from = from?;
        moves.push((from as i32, target as i32));
        let moved_id = ids.remove(from);
        ids.insert(target, moved_id);
        if tags_to_match.is_some() {
            let moved_tag = tags.remove(from);
            tags.insert(target, moved_tag);
        }
    }
    Some(moves)
}

/// Playlist ids by position when `entries` holds exactly `queue_ids` in
/// that order, otherwise `None` (`playlistIdsLinedUpWith`).
pub fn playlist_ids_lined_up_with(
    queue_ids: &[String],
    entries: &[(String, Option<String>)],
) -> Option<Vec<Option<String>>> {
    if entries.len() != queue_ids.len() {
        return None;
    }
    if entries
        .iter()
        .zip(queue_ids)
        .any(|((media_id, _), queue_id)| media_id != queue_id)
    {
        return None;
    }
    Some(entries.iter().map(|(_, tag)| tag.clone()).collect())
}

/// Batch form of `PlaylistTagPool`: hand the tags of `entries` back out
/// to `requests` (media ids in rebuild order), one tag per tagged entry,
/// first tagged copy first, so a song never comes back with more tagged
/// copies than it had and a song the player did not hold gets no tag.
///
/// `consume` sets aside one entry the rebuild keeps as it is (its tag is
/// removed from the pool before handing out; a null tag consumes
/// nothing). `skip_index` is the rebuilt position of that kept entry:
/// it receives no hand-out, matching the old call order where the kept
/// index was never requested. A `skip_index` outside `requests` (the
/// Kotlin side passes -1 for none) skips nothing.
pub fn assign_playlist_tags(
    entries: &[(String, Option<String>)],
    consume: Option<(&str, Option<&str>)>,
    requests: &[String],
    skip_index: i32,
) -> Vec<Option<String>> {
    let mut tags_by_media_id: HashMap<&str, VecDeque<&str>> = HashMap::new();
    for (media_id, playlist_id) in entries {
        if let Some(playlist_id) = playlist_id {
            tags_by_media_id
                .entry(media_id.as_str())
                .or_default()
                .push_back(playlist_id.as_str());
        }
    }
    if let Some((media_id, Some(playlist_id))) = consume {
        if let Some(queue) = tags_by_media_id.get_mut(media_id) {
            if let Some(position) = queue.iter().position(|tag| *tag == playlist_id) {
                queue.remove(position);
            }
        }
    }
    requests
        .iter()
        .enumerate()
        .map(|(index, media_id)| {
            if index as i32 == skip_index {
                return None;
            }
            tags_by_media_id
                .get_mut(media_id.as_str())
                .and_then(|queue| queue.pop_front())
                .map(str::to_string)
        })
        .collect()
}

fn read_strings(r: &mut Reader) -> Option<Vec<String>> {
    let n = r.count(MAX_QUEUE_ITEMS)?;
    let mut out = Vec::with_capacity(n);
    for _ in 0..n {
        out.push(r.string()?);
    }
    Some(out)
}

fn read_opt_strings(r: &mut Reader) -> Option<Vec<Option<String>>> {
    let n = r.count(MAX_QUEUE_ITEMS)?;
    let mut out = Vec::with_capacity(n);
    for _ in 0..n {
        out.push(r.opt_string()?);
    }
    Some(out)
}

fn read_entries(r: &mut Reader) -> Option<Vec<(String, Option<String>)>> {
    let n = r.count(MAX_QUEUE_ITEMS)?;
    let mut out = Vec::with_capacity(n);
    for _ in 0..n {
        out.push((r.string()?, r.opt_string()?));
    }
    Some(out)
}

fn write_opt_strings(w: &mut Writer, values: &[Option<String>]) {
    w.u32(values.len() as u32);
    for value in values {
        w.opt_string(value);
    }
}

/// Op 38: queue bundle. First byte is the sub-kind.
pub(crate) fn dispatch_queue(r: &mut Reader) -> Option<Vec<u8>> {
    let mut w = Writer::default();
    match r.u8()? {
        KIND_SHUFFLE => {
            let size = r.i32()?;
            let anchor = r.i32()?;
            let start_at_zero = r.bool()?;
            let seed = r.i64()?;
            if !(0..=MAX_QUEUE_ITEMS as i32).contains(&size) {
                return None;
            }
            let order = shuffle_permutation(size, anchor, start_at_zero, seed);
            w.u32(order.len() as u32);
            for index in order {
                w.i32(index);
            }
        }
        KIND_NEIGHBOR_ARTWORK => {
            let queue_size = r.i32()?;
            let index = r.i32()?;
            let radius = r.i32()?;
            let window_start = r.i32()?;
            let window = read_opt_strings(r)?;
            let uris = neighbor_artwork_uris(queue_size, index, radius, window_start, &window);
            w.u32(uris.len() as u32);
            for uri in &uris {
                w.string(uri);
            }
        }
        KIND_WINDOW_BOUNDS => {
            let (start, end) = window_bounds(r.i32()?, r.i32()?, r.i32()?);
            w.i32(start);
            w.i32(end);
        }
        KIND_RESTORE_PLAN => {
            let plan = restore_plan(r.i32()?, r.i32()?, r.i32()?);
            match plan {
                None => w.bool(false),
                Some((tail, head)) => {
                    w.bool(true);
                    for range in [tail, head] {
                        match range {
                            None => w.bool(false),
                            Some((first, last)) => {
                                w.bool(true);
                                w.i32(first);
                                w.i32(last);
                            }
                        }
                    }
                }
            }
        }
        KIND_REORDER_PLAN => {
            let current_ids = read_strings(r)?;
            let has_tags = r.bool()?;
            let current_tags = if has_tags {
                read_opt_strings(r)?
            } else {
                Vec::new()
            };
            let desired_ids = read_strings(r)?;
            let desired_tags = if has_tags {
                Some(read_opt_strings(r)?)
            } else {
                None
            };
            match reorder_plan(
                &current_ids,
                &current_tags,
                &desired_ids,
                desired_tags.as_deref(),
            ) {
                None => w.bool(false),
                Some(moves) => {
                    w.bool(true);
                    w.u32(moves.len() as u32);
                    for (from, to) in moves {
                        w.i32(from);
                        w.i32(to);
                    }
                }
            }
        }
        KIND_LINED_UP => {
            let queue_ids = read_strings(r)?;
            let entries = read_entries(r)?;
            match playlist_ids_lined_up_with(&queue_ids, &entries) {
                None => w.bool(false),
                Some(tags) => {
                    w.bool(true);
                    write_opt_strings(&mut w, &tags);
                }
            }
        }
        KIND_TAG_ASSIGN => {
            let entries = read_entries(r)?;
            let consume = if r.bool()? {
                Some((r.string()?, r.opt_string()?))
            } else {
                None
            };
            let requests = read_strings(r)?;
            let skip_index = r.i32()?;
            let tags = assign_playlist_tags(
                &entries,
                consume
                    .as_ref()
                    .map(|(id, tag)| (id.as_str(), tag.as_deref())),
                &requests,
                skip_index,
            );
            write_opt_strings(&mut w, &tags);
        }
        _ => return None,
    }
    Some(w.buf)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn strings(values: &[&str]) -> Vec<String> {
        values.iter().map(|v| v.to_string()).collect()
    }

    fn opt_strings(values: &[Option<&str>]) -> Vec<Option<String>> {
        values.iter().map(|v| v.map(str::to_string)).collect()
    }

    // Seeded goldens: the Kotlin algorithm over kotlin.random.Random(seed)
    // (XorWow; Random(42).nextInt(100) = 33, 40, 41, ... is documented and
    // asserted in mix.rs). Sizes 0/1/2/3/10, anchor start/mid/end and out
    // of range on both sides, both modes.
    #[test]
    fn shuffle_seeded_goldens() {
        let cases: &[(i32, i32, bool, i64, &[i32])] = &[
            (0, 0, false, 42, &[]),
            (0, 0, true, 42, &[]),
            (1, 0, false, 42, &[0]),
            (1, 5, true, 42, &[0]),
            (2, 0, false, 42, &[0, 1]),
            (2, 0, true, 42, &[0, 1]),
            (2, 1, false, 42, &[0, 1]),
            (2, 1, true, 42, &[1, 0]),
            (3, 1, false, 42, &[0, 1, 2]),
            (3, 1, true, 42, &[1, 0, 2]),
            (10, 0, false, 42, &[0, 6, 4, 5, 8, 2, 3, 7, 1, 9]),
            (10, 0, true, 42, &[0, 6, 4, 5, 8, 2, 3, 7, 1, 9]),
            (10, 5, false, 42, &[6, 3, 4, 8, 1, 5, 2, 7, 0, 9]),
            (10, 5, true, 42, &[5, 6, 3, 4, 8, 1, 2, 7, 0, 9]),
            (10, 9, false, 42, &[5, 3, 4, 7, 1, 2, 6, 0, 8, 9]),
            (10, 9, true, 42, &[9, 5, 3, 4, 7, 1, 2, 6, 0, 8]),
            (10, -3, false, 42, &[0, 6, 4, 5, 8, 2, 3, 7, 1, 9]),
            (10, 99, true, 42, &[9, 5, 3, 4, 7, 1, 2, 6, 0, 8]),
            (10, 3, false, 0, &[5, 1, 7, 3, 6, 2, 9, 8, 0, 4]),
            (10, 3, true, 0, &[3, 5, 1, 7, 6, 2, 9, 8, 0, 4]),
            (10, 3, false, 1, &[6, 2, 1, 3, 7, 5, 8, 9, 0, 4]),
            (10, 3, false, 7, &[1, 5, 4, 3, 7, 8, 2, 0, 6, 9]),
            (10, 3, true, 99, &[3, 8, 0, 7, 2, 5, 6, 9, 4, 1]),
            (10, 3, false, -1, &[0, 7, 9, 3, 2, 6, 1, 8, 5, 4]),
        ];
        for (size, anchor, start_at_zero, seed, expected) in cases {
            assert_eq!(
                shuffle_permutation(*size, *anchor, *start_at_zero, *seed),
                *expected,
                "size={size} anchor={anchor} start_at_zero={start_at_zero} seed={seed}"
            );
        }
    }

    #[test]
    fn shuffle_size_1000_golden_checksum_and_anchor() {
        let order = shuffle_permutation(1000, 500, false, 42);
        assert_eq!(order.len(), 1000);
        assert_eq!(order[500], 500);
        assert_eq!(&order[..5], &[668, 915, 736, 634, 18]);
        let mut sorted = order.clone();
        sorted.sort_unstable();
        assert_eq!(sorted, (0..1000).collect::<Vec<_>>());
        let checksum = order.iter().enumerate().fold(0u64, |h, (i, v)| {
            h.wrapping_mul(31).wrapping_add(*v as u64 + i as u64)
        });
        assert_eq!(checksum, 11_354_718_227_773_580_916);

        let order = shuffle_permutation(1000, 999, true, 7);
        assert_eq!(order[0], 999);
        let checksum = order.iter().enumerate().fold(0u64, |h, (i, v)| {
            h.wrapping_mul(31).wrapping_add(*v as u64 + i as u64)
        });
        assert_eq!(checksum, 4_507_957_958_133_364_408);
    }

    #[test]
    fn neighbor_artwork_matches_queue_utils_test() {
        let window = opt_strings(&[
            Some("art-0"),
            Some("art-1"),
            Some("art-2"),
            Some("art-3"),
            Some("art-4"),
        ]);
        assert_eq!(
            neighbor_artwork_uris(5, 2, 1, 0, &window),
            strings(&["art-1", "art-3"])
        );
        assert_eq!(
            neighbor_artwork_uris(5, 2, 2, 0, &window),
            strings(&["art-0", "art-1", "art-3", "art-4"])
        );
        assert_eq!(
            neighbor_artwork_uris(3, 0, 1, 0, &window),
            strings(&["art-1"])
        );
        assert_eq!(
            neighbor_artwork_uris(3, 2, 1, 0, &window),
            strings(&["art-1"])
        );
        assert!(neighbor_artwork_uris(1, 0, 1, 0, &window).is_empty());
        assert!(neighbor_artwork_uris(3, -1, 1, 0, &window).is_empty());
        assert!(neighbor_artwork_uris(3, 3, 1, 0, &window).is_empty());
        assert!(neighbor_artwork_uris(0, 0, 1, 0, &[]).is_empty());
        assert!(neighbor_artwork_uris(5, 2, 0, 0, &window).is_empty());
        assert!(neighbor_artwork_uris(5, 2, -1, 0, &window).is_empty());
        // Extreme radii wrap Kotlin's Int range to empty.
        assert!(neighbor_artwork_uris(5, 2, i32::MAX, 0, &window).is_empty());
        assert!(neighbor_artwork_uris(5, 2, i32::MIN, 0, &window).is_empty());

        let blanks = opt_strings(&[None, Some("art-1"), Some("  "), Some("art-3"), Some("")]);
        assert!(neighbor_artwork_uris(5, 1, 1, 0, &blanks).is_empty());
        assert!(neighbor_artwork_uris(5, 3, 1, 0, &blanks).is_empty());
        assert_eq!(
            neighbor_artwork_uris(5, 2, 1, 0, &blanks),
            strings(&["art-1", "art-3"])
        );

        let same_album = opt_strings(&[Some("album-a"), Some("current"), Some("album-a")]);
        assert_eq!(
            neighbor_artwork_uris(3, 1, 1, 0, &same_album),
            strings(&["album-a"])
        );

        // Window slice offset: only positions 1..=3 sent for index 2.
        let slice = opt_strings(&[Some("art-1"), Some("art-2"), Some("art-3")]);
        assert_eq!(
            neighbor_artwork_uris(5, 2, 1, 1, &slice),
            strings(&["art-1", "art-3"])
        );
    }

    // Port of QueueWindowPolicyTest plus an exhaustive small grid.
    #[test]
    fn window_bounds_and_restore_plan() {
        let max = 200;
        assert_eq!(window_bounds(3, max, max), (0, max));
        let (start, end) = window_bounds(2500, 5000, max);
        assert_eq!(end - start, max);
        assert!((start..end).contains(&2500));
        assert_eq!(window_bounds(0, 5000, max), (0, max));
        assert_eq!(window_bounds(4999, 5000, max), (5000 - max, 5000));

        assert_eq!(
            restore_plan(100, 200, 1000),
            Some((Some((300, 999)), Some((0, 99))))
        );
        assert_eq!(restore_plan(0, 40, 40), Some((None, None)));
        assert_eq!(restore_plan(0, 200, 5000), Some((Some((200, 4999)), None)));
        assert_eq!(restore_plan(4800, 200, 5000), Some((None, Some((0, 4799)))));
        assert_eq!(restore_plan(4900, 200, 5000), None);
        assert_eq!(restore_plan(-1, 10, 100), None);
        assert_eq!(restore_plan(0, -1, 100), None);
        assert_eq!(restore_plan(0, 200, 0), None);
        assert_eq!(restore_plan(0, 0, -1), None);
        assert_eq!(restore_plan(0, 0, 0), Some((None, None)));

        // Every window a large queue can produce restores each item once.
        for target in (0..5000).step_by(137) {
            let (start, end) = window_bounds(target, 5000, max);
            let (tail, head) = restore_plan(start, end - start, 5000).expect("valid window");
            let restored = (end - start)
                + tail.map_or(0, |(first, last)| last - first + 1)
                + head.map_or(0, |(first, last)| last - first + 1);
            assert_eq!(restored, 5000, "target={target}");
        }

        // Exhaustive grid against the Kotlin arithmetic transcribed
        // directly (small values, no overflow in either).
        for count in -2..=12 {
            for max_items in -1..=6 {
                for target in -3..=14 {
                    let expected = if count <= max_items {
                        (0, count)
                    } else {
                        let half = max_items / 2;
                        let mut start = (target - half).max(0);
                        let end = (start + max_items).min(count);
                        start = (end - max_items).max(0);
                        (start, end)
                    };
                    assert_eq!(
                        window_bounds(target, count, max_items),
                        expected,
                        "target={target} count={count} max={max_items}"
                    );
                }
            }
        }
        for queue_size in -1..=8 {
            for window_start in -1..=8 {
                for window_length in -1..=8 {
                    let plan = restore_plan(window_start, window_length, queue_size);
                    let valid = queue_size >= 0
                        && window_length >= 0
                        && window_start >= 0
                        && window_start + window_length <= queue_size;
                    assert_eq!(plan.is_some(), valid);
                    if let Some((tail, head)) = plan {
                        let mut restored: Vec<i32> =
                            (window_start..window_start + window_length).collect();
                        if let Some((first, last)) = tail {
                            restored.extend(first..=last);
                        }
                        if let Some((first, last)) = head {
                            restored.extend(first..=last);
                        }
                        restored.sort_unstable();
                        assert_eq!(restored, (0..queue_size).collect::<Vec<_>>());
                    }
                }
            }
        }
    }

    fn apply_moves<T: Clone>(items: &[T], moves: &[(i32, i32)]) -> Vec<T> {
        let mut items = items.to_vec();
        for &(from, to) in moves {
            let item = items.remove(from as usize);
            items.insert(to as usize, item);
        }
        items
    }

    #[test]
    fn reorder_plan_plain_and_duplicates() {
        // Already in order: no moves.
        assert_eq!(
            reorder_plan(&strings(&["a", "b"]), &[], &strings(&["a", "b"]), None),
            Some(vec![])
        );
        // Plain reversal.
        let moves = reorder_plan(
            &strings(&["a", "b", "c"]),
            &[],
            &strings(&["c", "b", "a"]),
            None,
        )
        .expect("plan");
        assert_eq!(
            apply_moves(&strings(&["a", "b", "c"]), &moves),
            strings(&["c", "b", "a"])
        );

        // Duplicate-heavy without tags: copies are interchangeable.
        let current = strings(&["x", "a", "x", "x", "a"]);
        let desired = strings(&["a", "x", "x", "a", "x"]);
        let moves = reorder_plan(&current, &[], &desired, None).expect("plan");
        assert_eq!(apply_moves(&current, &moves), desired);

        // Mismatches and empty desired queue are not reorders.
        assert_eq!(
            reorder_plan(&strings(&["a"]), &[], &strings(&["b"]), None),
            None
        );
        assert_eq!(
            reorder_plan(&strings(&["a", "a"]), &[], &strings(&["a", "b"]), None),
            None
        );
        assert_eq!(
            reorder_plan(&strings(&["a"]), &[], &strings(&["a", "a"]), None),
            None
        );
        assert_eq!(reorder_plan(&[], &[], &[], None), None);
    }

    #[test]
    fn reorder_plan_tag_matching_prefers_own_tag_copy() {
        // x queued from playlist p and by hand; desired puts the hand
        // copy first, so the untagged copy must move ahead of the tagged.
        let current_ids = strings(&["x", "a", "x"]);
        let current_tags = opt_strings(&[Some("p"), Some("p"), None]);
        let desired_ids = strings(&["x", "x", "a"]);
        let desired_tags = opt_strings(&[None, Some("p"), Some("p")]);
        let moves = reorder_plan(
            &current_ids,
            &current_tags,
            &desired_ids,
            Some(&desired_tags),
        )
        .expect("plan");
        assert_eq!(apply_moves(&current_ids, &moves), desired_ids);
        assert_eq!(apply_moves(&current_tags, &moves), desired_tags);

        // Duplicate-heavy with two playlists interleaved.
        let current_ids = strings(&["x", "x", "x", "y", "y"]);
        let current_tags = opt_strings(&[Some("p"), Some("q"), None, None, Some("p")]);
        let desired_ids = strings(&["y", "x", "x", "y", "x"]);
        let desired_tags = opt_strings(&[Some("p"), None, Some("q"), None, Some("p")]);
        let moves = reorder_plan(
            &current_ids,
            &current_tags,
            &desired_ids,
            Some(&desired_tags),
        )
        .expect("plan");
        assert_eq!(apply_moves(&current_ids, &moves), desired_ids);
        assert_eq!(apply_moves(&current_tags, &moves), desired_tags);
    }

    #[test]
    fn reorder_plan_tag_fallback_when_tag_copy_missing() {
        // Desired tag r does not exist on any x copy: any copy takes the
        // place, and an already-placed x stays put.
        let current_ids = strings(&["x", "a", "x"]);
        let current_tags = opt_strings(&[Some("p"), None, None]);
        let desired_ids = strings(&["x", "x", "a"]);
        let desired_tags = opt_strings(&[Some("r"), Some("p"), None]);
        let moves = reorder_plan(
            &current_ids,
            &current_tags,
            &desired_ids,
            Some(&desired_tags),
        )
        .expect("plan");
        // Target 0: x already there (wrong tag, no r copy) -> stays.
        // Target 1: p copy is behind at 0, not reachable; the untagged
        // copy at 2 moves in. Final tags [p, null, null].
        assert_eq!(moves, vec![(2, 1)]);
        assert_eq!(apply_moves(&current_ids, &moves), desired_ids);

        // Wrong-length desired tags are ignored, as in Kotlin.
        let short_tags = opt_strings(&[Some("p")]);
        let moves = reorder_plan(
            &strings(&["b", "a"]),
            &opt_strings(&[None, None]),
            &strings(&["a", "b"]),
            Some(&short_tags),
        )
        .expect("plan");
        assert_eq!(moves, vec![(1, 0)]);
    }

    #[test]
    fn lined_up_with() {
        let entries = vec![
            ("a".to_string(), Some("p".to_string())),
            ("x".to_string(), None),
            ("x".to_string(), Some("p".to_string())),
        ];
        assert_eq!(
            playlist_ids_lined_up_with(&strings(&["a", "x", "x"]), &entries),
            Some(opt_strings(&[Some("p"), None, Some("p")]))
        );
        assert_eq!(
            playlist_ids_lined_up_with(&strings(&["x", "a", "x"]), &entries),
            None
        );
        assert_eq!(
            playlist_ids_lined_up_with(&strings(&["a", "x"]), &entries),
            None
        );
        assert_eq!(playlist_ids_lined_up_with(&[], &[]), Some(vec![]));
    }

    // Port of PlaylistTagPoolTest, in batch form.
    #[test]
    fn tag_assign_matches_playlist_tag_pool_test() {
        let entries = |pairs: &[(&str, Option<&str>)]| {
            pairs
                .iter()
                .map(|(id, tag)| (id.to_string(), tag.map(str::to_string)))
                .collect::<Vec<_>>()
        };
        // Untagged copy of a playlist song stays untagged after a rebuild.
        assert_eq!(
            assign_playlist_tags(
                &entries(&[
                    ("a", Some("p")),
                    ("x", Some("p")),
                    ("b", Some("p")),
                    ("x", None)
                ]),
                None,
                &strings(&["x", "x"]),
                -1,
            ),
            opt_strings(&[Some("p"), None])
        );
        // Tag goes to the first rebuilt copy even when an untagged copy
        // sat ahead in the player.
        assert_eq!(
            assign_playlist_tags(
                &entries(&[("x", None), ("a", Some("p")), ("x", Some("p"))]),
                None,
                &strings(&["x"]),
                -1,
            ),
            opt_strings(&[Some("p")])
        );
        // Preserved current entry's tag is not handed to its duplicate.
        assert_eq!(
            assign_playlist_tags(
                &entries(&[("x", Some("p")), ("a", Some("p")), ("x", None)]),
                Some(("x", Some("p"))),
                &strings(&["x"]),
                -1,
            ),
            opt_strings(&[None])
        );
        // Preserved untagged current entry leaves the playlist copy its tag.
        assert_eq!(
            assign_playlist_tags(
                &entries(&[("x", Some("p")), ("x", None)]),
                Some(("x", None)),
                &strings(&["x"]),
                -1,
            ),
            opt_strings(&[Some("p")])
        );
        // Song missing from the player gets no tag.
        assert_eq!(
            assign_playlist_tags(&entries(&[("a", Some("p"))]), None, &strings(&["z"]), -1),
            opt_strings(&[None])
        );
        // Every copy queued from the playlist keeps its tag.
        assert_eq!(
            assign_playlist_tags(
                &entries(&[("x", Some("p")), ("x", Some("p"))]),
                None,
                &strings(&["x", "x", "x"]),
                -1,
            ),
            opt_strings(&[Some("p"), Some("p"), None])
        );
        // Distinct tags hand out in entry order; consume removes the
        // first matching copy only.
        assert_eq!(
            assign_playlist_tags(
                &entries(&[("x", Some("p")), ("x", Some("q")), ("x", Some("p"))]),
                Some(("x", Some("p"))),
                &strings(&["x", "x", "x"]),
                -1,
            ),
            opt_strings(&[Some("q"), Some("p"), None])
        );
        // Skipped kept position takes no hand-out.
        assert_eq!(
            assign_playlist_tags(
                &entries(&[("x", Some("p")), ("x", None)]),
                Some(("x", None)),
                &strings(&["x", "x"]),
                0,
            ),
            opt_strings(&[None, Some("p")])
        );
    }
}
