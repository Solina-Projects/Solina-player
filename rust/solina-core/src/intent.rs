//! Bounded Rust playlist-intent engine, ported from the pure Kotlin NLP
//! package (`data/playlist/nlp/`) plus the diversity selection of
//! `DailyMixManager.pickWithDiversity`.
//!
//! Ported Kotlin logic:
//! - `PlaylistIntentEngine.parse`: `[Target BPM: …]` / `[Target Length: …]`
//!   directive stripping, free-text `120 bpm`, negation scopes
//!   (`rock without metal`, `sin reggaeton`), strict cues are dropped,
//!   decade/year slots (`decadeRangeOf`), mood slot filling with genre
//!   words masked out (`requiredMoods`), and the `heavy` → guitar-family
//!   reading. Library-dependent parts (artist resolution, TF-IDF term
//!   weights, concept table, seed-artist similarity) have no input in this
//!   API and are not ported; unresolved artist/title words surface as
//!   [`PlaylistIntent::keywords`] instead.
//! - `GenreTaxonomy`: the full ordered entry table (family, energy,
//!   song/query aliases), the precise-genre list, `resolve` (first
//!   substring match, most-specific-first), `queryGenres` (longest alias
//!   first, consumed token spans), `matchesGenre` (boundary-aware evidence
//!   aliases, incl. the rock/alternative special case), `queryFamilies`.
//! - `MoodProfile`: all seven profiles with their EN/ES synonyms, phrases,
//!   genre families, bonuses, energy bands and preferred BPM.
//! - `NlpText.normalize`/`stem` and `NlpLexicon` stopwords, negation cues
//!   and spelled-out decades (EN/ES).
//! - `PlaylistIntentEngine.scoreSong`/`energyScore` weights, adapted to the
//!   fields [`score_track`] receives: decade +25, genre +30, genre family
//!   +18, artist keyword +15, title keyword +10, mood bonus capped at 45,
//!   mood energy-band conflict −25, genre-energy gaussian (max 15,
//!   sigma 32 BPM on the 60–180 slider scale, −12 beyond 55 BPM).
//! - `DailyMixManager.pickWithDiversity` caps in [`select_mix`]
//!   (≤2 per artist, genre caps by limit, unknown-genre caps, fill pass).
//!   Engagement/favorite/recency ranking needs library state and is not
//!   ported; ties break by input index (Kotlin: song id).
//!
//! Extensions (the Kotlin lexicon is English+Spanish only; there is no
//! Persian or language slot in it):
//! - Persian equivalents of the existing mood/genre/decade vocabulary,
//!   Persian stopwords/negation (`بدون`, `نه`, …), Arabic-script folding
//!   (ي/ك/ة, Persian/Arabic digits, ZWNJ) in normalization.
//! - `language`: explicit language words only (`english`, `فارسی`, … →
//!   `en`/`fa`/`es`/`ar`/`tr`); [`score_track`] adds a small ±5
//!   script-match heuristic for it.
//! - `before/after <year>` and multi-decade spans for `min_year`/`max_year`.
//! - `energy` is 0..=100: explicit BPM first, then the matched moods'
//!   preferred BPM, then mean genre energy, mapped through Kotlin's
//!   60–180 BPM slider scale (`genreEnergyToBpm` inverse).
//!
//! Bounds: query capped at 512 chars, track fields at 512 chars,
//! keywords at 32, [`select_mix`] at 20,000 tracks / limit 1,000.
//! No external crates; diacritic folding is table-driven for Latin-1
//! letters (Kotlin uses full NFD), so rarer precomposed letters outside
//! that table do not fold.

/// Structured interpretation of a natural-language playlist query.
/// Mirrors the slots of Kotlin `PlaylistIntentEngine.ParsedQuery` that do
/// not need a library index: `requiredGenres` → `genres`,
/// `requiredMoods` → `moods` (lowercase profile names), `yearRange` →
/// `decades`/`min_year`/`max_year`, `effectiveTargetBpm` → `energy`
/// (0..=100), `contentStems` minus slot words → `keywords`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PlaylistIntent {
    /// Canonical genre names (see [`normalize_genre`]), in query order.
    pub genres: Vec<String>,
    /// Mood profile names: chill, workout, sad, happy, favorites,
    /// discovery, recent (Kotlin `MoodProfile` entries, enum order).
    pub moods: Vec<String>,
    /// Decade start years named in the query (e.g. 1990 for `90s`).
    pub decades: Vec<i32>,
    pub min_year: Option<i32>,
    pub max_year: Option<i32>,
    /// Target energy 0..=100, when the query implies one.
    pub energy: Option<i32>,
    /// Explicitly named language: "en", "fa", "es", "ar" or "tr".
    pub language: Option<String>,
    /// Remaining content-word stems (artist/title hints), max 32.
    pub keywords: Vec<String>,
}

const MAX_QUERY_CHARS: usize = 512;
const MAX_FIELD_CHARS: usize = 512;
const MAX_KEYWORDS: usize = 32;
const MAX_TRACKS: usize = 20_000;
const MAX_LIMIT: usize = 1_000;
const BOUNDARY: &str = "__boundary__";

// ---------------------------------------------------------------------------
// Genre taxonomy (GenreTaxonomy.kt). Tuple: (canonical, family, energy %,
// song aliases, query aliases). Kotlin entries carry no name; the canonical
// name is the first query alias (first song alias when query-empty), with
// lo-fi/k-pop/r&b spelled conventionally. The first 16 rows are Kotlin's
// PRECISE_GENRES (family/energy via its `resolve`), then ENTRIES in order.
// Persian aliases are appended to the entries they name.
// ---------------------------------------------------------------------------

type GenreEntry = (
    &'static str,
    &'static str,
    i32,
    &'static [&'static str],
    &'static [&'static str],
);
const PRECISE_COUNT: usize = 16;
const GENRES: &[GenreEntry] = &[
    (
        "hard rock",
        "guitar",
        80,
        &["hard rock", "هارد راک"],
        &["hard rock", "هارد راک"],
    ),
    (
        "classic rock",
        "guitar",
        80,
        &["classic rock"],
        &["classic rock"],
    ),
    (
        "alternative rock",
        "guitar",
        80,
        &["alternative rock"],
        &["alternative rock"],
    ),
    (
        "indie rock",
        "guitar",
        80,
        &["indie rock", "ایندی راک"],
        &["indie rock", "ایندی راک"],
    ),
    (
        "progressive rock",
        "guitar",
        80,
        &["progressive rock"],
        &["progressive rock"],
    ),
    (
        "death metal",
        "guitar",
        92,
        &["death metal"],
        &["death metal"],
    ),
    (
        "black metal",
        "guitar",
        92,
        &["black metal"],
        &["black metal"],
    ),
    (
        "power metal",
        "guitar",
        92,
        &["power metal"],
        &["power metal"],
    ),
    (
        "progressive metal",
        "guitar",
        92,
        &["progressive metal"],
        &["progressive metal"],
    ),
    ("nu metal", "guitar", 92, &["nu metal"], &["nu metal"]),
    ("pop punk", "guitar", 90, &["pop punk"], &["pop punk"]),
    ("ska punk", "guitar", 90, &["ska punk"], &["ska punk"]),
    ("indie pop", "guitar", 60, &["indie pop"], &["indie pop"]),
    ("dance pop", "pop", 70, &["dance pop"], &["dance pop"]),
    ("synth pop", "pop", 65, &["synth pop"], &["synth pop"]),
    (
        "deep house",
        "electronic",
        80,
        &["deep house"],
        &["deep house"],
    ),
    (
        "post-rock",
        "guitar",
        45,
        &["post-rock", "post rock"],
        &["post-rock", "post rock"],
    ),
    (
        "trap latino",
        "latin",
        78,
        &["trap latino", "trap latin", "latin trap"],
        &["trap latino", "latin trap"],
    ),
    (
        "reggaeton",
        "latin",
        80,
        &["reggaeton", "reggaetón", "perreo"],
        &["reggaeton", "perreo"],
    ),
    ("dancehall", "reggae", 75, &["dancehall"], &["dancehall"]),
    (
        "lo-fi",
        "chill_ambient",
        25,
        &["lo-fi", "lofi", "lo fi", "لوفای"],
        &["lofi", "lo-fi", "lo fi", "لوفای"],
    ),
    (
        "trip hop",
        "chill_ambient",
        40,
        &["trip hop", "triphop", "trip-hop"],
        &["trip hop", "triphop"],
    ),
    (
        "hip hop",
        "urban",
        70,
        &["hip hop", "hip-hop", "hiphop", "هیپ هاپ"],
        &["hip hop", "hip-hop", "hiphop", "هیپ هاپ"],
    ),
    ("trap", "urban", 78, &["trap", "ترپ"], &["trap", "ترپ"]),
    ("phonk", "urban", 80, &["phonk"], &["phonk"]),
    ("drill", "urban", 80, &["drill"], &["drill"]),
    ("grime", "urban", 80, &["grime"], &["grime"]),
    ("rap", "urban", 72, &["rap", "رپ"], &["rap", "رپ"]),
    ("metalcore", "guitar", 96, &["metalcore"], &["metalcore"]),
    ("deathcore", "guitar", 96, &["deathcore"], &["deathcore"]),
    ("grindcore", "guitar", 96, &["grindcore"], &["grindcore"]),
    ("thrash", "guitar", 96, &["thrash"], &["thrash"]),
    ("djent", "guitar", 96, &["djent"], &["djent"]),
    ("screamo", "guitar", 96, &["screamo"], &["screamo"]),
    ("mathcore", "guitar", 96, &["mathcore"], &["mathcore"]),
    (
        "metal",
        "guitar",
        92,
        &["metal", "متال"],
        &["metal", "heavy", "متال"],
    ),
    ("hardcore", "guitar", 95, &["hardcore"], &["hardcore"]),
    ("punk", "guitar", 90, &["punk", "پانک"], &["punk", "پانک"]),
    ("grunge", "guitar", 75, &["grunge"], &["grunge"]),
    ("emo", "guitar", 70, &["emo"], &["emo"]),
    ("shoegaze", "guitar", 50, &["shoegaze"], &["shoegaze"]),
    (
        "rock and roll",
        "guitar",
        68,
        &[
            "rock and roll",
            "rock n roll",
            "rock & roll",
            "rock'n'roll",
            "rockabilly",
        ],
        &["rock and roll", "rock n roll", "rock & roll", "rockabilly"],
    ),
    ("rock", "guitar", 80, &["rock", "راک"], &["rock", "راک"]),
    (
        "alternative",
        "guitar",
        60,
        &["alternative", "alt rock", "indie", "آلترناتیو"],
        &["alternative", "indie", "آلترناتیو"],
    ),
    (
        "dubstep",
        "electronic",
        90,
        &["dubstep", "داب استپ"],
        &["dubstep", "داب استپ"],
    ),
    (
        "drum and bass",
        "electronic",
        90,
        &["drum and bass", "drum & bass", "drum n bass", "dnb"],
        &["drum and bass", "drum n bass", "dnb"],
    ),
    (
        "hardstyle",
        "electronic",
        95,
        &["hardstyle", "gabber"],
        &["hardstyle"],
    ),
    (
        "breakcore",
        "electronic",
        96,
        &["breakcore"],
        &["breakcore"],
    ),
    (
        "techno",
        "electronic",
        85,
        &["techno", "تکنو"],
        &["techno", "تکنو"],
    ),
    (
        "house",
        "electronic",
        80,
        &["house", "هاوس"],
        &["house", "هاوس"],
    ),
    (
        "trance",
        "electronic",
        80,
        &["trance", "ترنس"],
        &["trance", "ترنس"],
    ),
    (
        "synthwave",
        "electronic",
        60,
        &["synthwave", "darksynth", "retrowave"],
        &["synthwave"],
    ),
    (
        "edm",
        "electronic",
        90,
        &["edm", "ای دی ام"],
        &["edm", "ای دی ام"],
    ),
    (
        "industrial",
        "electronic",
        85,
        &["industrial"],
        &["industrial"],
    ),
    (
        "electronic",
        "electronic",
        85,
        &[
            "electronic",
            "electronica",
            "electrónica",
            "electro",
            "الکترونیک",
        ],
        &["electronic", "electronica", "electro", "الکترونیک"],
    ),
    ("dub", "reggae", 50, &["dub"], &[]),
    (
        "reggae",
        "reggae",
        60,
        &["reggae", "رگی"],
        &["reggae", "رگی"],
    ),
    ("ska", "reggae", 75, &["ska"], &["ska"]),
    (
        "synthpop",
        "pop",
        65,
        &["synthpop", "synth pop"],
        &["synthpop"],
    ),
    (
        "k-pop",
        "pop",
        75,
        &["k-pop", "kpop", "j-pop", "jpop", "c-pop", "cpop", "کی پاپ"],
        &["kpop", "k-pop", "jpop", "j-pop", "کی پاپ"],
    ),
    ("pop", "pop", 70, &["pop", "پاپ"], &["pop", "پاپ"]),
    (
        "r&b",
        "rnb_soul",
        55,
        &["r&b", "rnb", "r and b", "rhythm and blues"],
        &["rnb", "r&b"],
    ),
    (
        "neo soul",
        "rnb_soul",
        50,
        &["neo soul", "neo-soul"],
        &["neo soul"],
    ),
    (
        "soul",
        "rnb_soul",
        55,
        &["soul", "motown", "سول"],
        &["soul", "motown", "سول"],
    ),
    ("funk", "rnb_soul", 70, &["funk", "فانک"], &["funk", "فانک"]),
    ("gospel", "rnb_soul", 60, &["gospel"], &["gospel"]),
    ("blues", "jazz", 45, &["blues", "بلوز"], &["blues", "بلوز"]),
    (
        "bossa nova",
        "jazz",
        35,
        &["bossa nova", "bossa"],
        &["bossa nova", "bossa"],
    ),
    (
        "swing",
        "jazz",
        55,
        &["swing", "bebop", "big band", "dixieland"],
        &["swing", "bebop"],
    ),
    ("jazz", "jazz", 45, &["jazz", "جاز"], &["jazz", "جاز"]),
    (
        "banda sonora",
        "classical",
        45,
        &["banda sonora", "banda de sonido"],
        &[],
    ),
    (
        "salsa",
        "latin",
        75,
        &["salsa", "سالسا"],
        &["salsa", "سالسا"],
    ),
    ("bachata", "latin", 60, &["bachata"], &["bachata"]),
    ("merengue", "latin", 78, &["merengue"], &["merengue"]),
    ("cumbia", "latin", 70, &["cumbia"], &["cumbia"]),
    ("dembow", "latin", 82, &["dembow"], &["dembow"]),
    (
        "banda",
        "latin",
        65,
        &[
            "banda",
            "norteño",
            "norteno",
            "corrido",
            "corridos",
            "ranchera",
            "mariachi",
            "vallenato",
            "regional mexican",
        ],
        &[
            "banda",
            "corridos",
            "corrido",
            "mariachi",
            "ranchera",
            "norteno",
            "vallenato",
        ],
    ),
    (
        "latin",
        "latin",
        72,
        &["latin", "latino", "latina", "latín", "لاتین"],
        &["latin", "latino", "لاتین"],
    ),
    ("flamenco", "world", 60, &["flamenco"], &["flamenco"]),
    (
        "afrobeat",
        "world",
        70,
        &["afrobeat", "afrobeats", "afro"],
        &["afrobeat", "afrobeats"],
    ),
    ("amapiano", "world", 70, &["amapiano"], &["amapiano"]),
    (
        "classical",
        "classical",
        35,
        &[
            "classical",
            "clasica",
            "clásica",
            "clasico",
            "orchestr",
            "orquesta",
            "symphony",
            "sinfonia",
            "concerto",
            "concierto",
            "sonata",
            "opera",
            "ópera",
            "baroque",
            "barroco",
            "کلاسیک",
        ],
        &["classical", "clasica", "orchestral", "opera", "کلاسیک"],
    ),
    (
        "piano",
        "classical",
        30,
        &["piano", "پیانو"],
        &["piano", "پیانو"],
    ),
    (
        "soundtrack",
        "classical",
        45,
        &[
            "soundtrack",
            "score",
            "cinematic",
            "banda sonora",
            "موسیقی متن",
        ],
        &["soundtrack", "cinematic", "موسیقی متن"],
    ),
    ("new age", "chill_ambient", 18, &["new age"], &["new age"]),
    (
        "ambient",
        "chill_ambient",
        25,
        &["ambient", "امبینت"],
        &["ambient", "امبینت"],
    ),
    (
        "downtempo",
        "chill_ambient",
        30,
        &["downtempo"],
        &["downtempo"],
    ),
    (
        "vaporwave",
        "chill_ambient",
        30,
        &["vaporwave"],
        &["vaporwave"],
    ),
    (
        "chillout",
        "chill_ambient",
        28,
        &[
            "chillout",
            "chill out",
            "chillhop",
            "chillstep",
            "chillwave",
            "chill",
        ],
        &[],
    ),
    (
        "meditation",
        "chill_ambient",
        12,
        &["meditation", "meditacion", "meditación"],
        &[],
    ),
    (
        "folk",
        "folk_country",
        40,
        &["folk", "فولک"],
        &["folk", "فولک"],
    ),
    (
        "country",
        "folk_country",
        55,
        &["country", "کانتری"],
        &["country", "کانتری"],
    ),
    (
        "bluegrass",
        "folk_country",
        55,
        &["bluegrass"],
        &["bluegrass"],
    ),
    (
        "americana",
        "folk_country",
        50,
        &["americana"],
        &["americana"],
    ),
    (
        "singer-songwriter",
        "folk_country",
        40,
        &["singer-songwriter", "singer songwriter", "cantautor"],
        &["singer-songwriter", "cantautor"],
    ),
    (
        "acoustic",
        "folk_country",
        35,
        &["acoustic", "acustico", "acústico", "unplugged", "آکوستیک"],
        &["acoustic", "acustico", "unplugged", "آکوستیک"],
    ),
];

fn entry_by_canonical(canonical: &str) -> Option<&'static GenreEntry> {
    GENRES.iter().find(|e| e.0 == canonical)
}

/// Kotlin `GenreTaxonomy.resolve`: first entry (precise rows excluded, as in
/// Kotlin) whose any song alias is a substring of the normalized genre.
fn resolve_entry(normalized_genre: &str) -> Option<&'static GenreEntry> {
    if normalized_genre.trim().is_empty() || normalized_genre.contains("unknown") {
        return None;
    }
    GENRES[PRECISE_COUNT..]
        .iter()
        .find(|e| e.3.iter().any(|a| normalized_genre.contains(&normalize(a))))
}

/// Canonical genre name for a free-form tag or query word, or `None` when
/// unrecognized (incl. blank/`unknown`, per `DailyMixManager.
/// normalizeGenreKey`). Precise genres win over their parent entry
/// ("death metal" stays "death metal"); otherwise Kotlin `resolve` order
/// applies ("lo-fi hip hop" → "lo-fi", "Electrónica" → "electronic",
/// "راک" → "rock"). Bare "heavy"/"سنگین" reads as "metal", the concrete
/// slot behind Kotlin's guitar-family cue.
pub fn normalize_genre(value: &str) -> Option<String> {
    let normalized = normalize(&cap(value, MAX_FIELD_CHARS));
    let trimmed = normalized.trim();
    if trimmed.is_empty() || trimmed.contains("unknown") {
        return None;
    }
    if trimmed == "heavy" || trimmed == "سنگین" {
        return Some("metal".to_string());
    }
    let tokens = tokenize(trimmed);
    for entry in &GENRES[..PRECISE_COUNT] {
        if entry.3.iter().any(|a| contains_phrase(&tokens, a)) {
            return Some(entry.0.to_string());
        }
    }
    resolve_entry(trimmed).map(|e| e.0.to_string())
}

/// All aliases (song + query, deduplicated, table order) of the genre that
/// `canonical` resolves to — any alias works as input, not just the
/// canonical name. When `canonical` names a family ("guitar", "urban",
/// "rnb_soul", "electronic", "pop", "latin", "jazz", "folk_country",
/// "classical", "chill_ambient", "reggae", "world"), returns that family's
/// canonical genre names instead. Unknown input yields an empty vec.
pub fn genre_aliases(canonical: &str) -> Vec<String> {
    let key = normalize(&cap(canonical, MAX_FIELD_CHARS));
    let key = key.trim().replace(['-', ' '], "_");
    if GENRES.iter().any(|e| e.1 == key) {
        let mut out: Vec<String> = Vec::new();
        for entry in GENRES.iter().filter(|e| e.1 == key) {
            if !out.iter().any(|c| c == entry.0) {
                out.push(entry.0.to_string());
            }
        }
        return out;
    }
    let Some(name) = normalize_genre(canonical) else {
        return Vec::new();
    };
    let Some(entry) = entry_by_canonical(&name) else {
        return Vec::new();
    };
    let mut out: Vec<String> = Vec::new();
    for alias in entry.3.iter().chain(entry.4.iter()) {
        if !out.iter().any(|a| a == alias) {
            out.push(alias.to_string());
        }
    }
    out
}

/// Super-family of a genre tag (Kotlin `GenreTaxonomy.familyOf`), as the
/// lowercase family name used by [`genre_aliases`].
pub fn genre_family(value: &str) -> Option<String> {
    let normalized = normalize(&cap(value, MAX_FIELD_CHARS));
    resolve_entry(normalized.trim()).map(|e| e.1.to_string())
}

/// Coarse genre energy 0..=100 (Kotlin `GenreTaxonomy.energyOf` × 100).
pub fn genre_energy(value: &str) -> Option<i32> {
    let normalized = normalize(&cap(value, MAX_FIELD_CHARS));
    resolve_entry(normalized.trim()).map(|e| e.2)
}

/// Kotlin `GenreTaxonomy.matchesGenre`: boundary-aware evidence aliases,
/// including the extra subgenre evidence for metal/rock and the
/// "alternative metal is not rock" guard.
fn matches_genre(normalized_genre: &str, requirement: &GenreEntry) -> bool {
    let tokens = tokenize(normalized_genre);
    let extra: &[&str] = match requirement.0 {
        "metal" => &[
            "metalcore",
            "deathcore",
            "grindcore",
            "thrash",
            "djent",
            "mathcore",
        ],
        "rock" => &["grunge", "alternative", "indie", "shoegaze", "rockabilly"],
        _ => &[],
    };
    if requirement.0 == "rock" && !contains_phrase(&tokens, "rock") {
        let resolved = resolve_entry(normalized_genre);
        let sibling = resolved.is_some_and(|e| e.3.iter().any(|a| extra.contains(a)));
        if !sibling {
            return false;
        }
    }
    requirement
        .3
        .iter()
        .chain(extra.iter())
        .any(|a| contains_phrase(&tokens, a))
}

// ---------------------------------------------------------------------------
// Mood profiles (MoodProfile.kt). Persian synonyms/phrases are appended to
// the profile they translate; everything else is the Kotlin table verbatim.
// ---------------------------------------------------------------------------

struct Mood {
    name: &'static str,
    genre_kind: bool,
    synonyms: &'static [&'static str],
    phrases: &'static [&'static str],
    genre_families: &'static [&'static str],
    bonus: i32,
    min_energy: i32,
    max_energy: i32,
    preferred_bpm: i32, // 0 = none
    target_energy: i32, // -1 = none, else percent
}

const MOODS: &[Mood] = &[
    Mood {
        name: "chill",
        genre_kind: true,
        bonus: 15,
        synonyms: &[
            "chill",
            "chillout",
            "relax",
            "relajar",
            "relajante",
            "tranquilo",
            "calma",
            "calm",
            "suave",
            "soft",
            "study",
            "estudiar",
            "sleep",
            "dormir",
            "peaceful",
            "meditation",
            "meditacion",
            "ambient",
            "acoustic",
            "acustico",
            "lofi",
            "quiet",
            "instrumental",
            "piano",
            "jazz",
            "paz",
            "desconectar",
            "sereno",
            "mellow",
            "relajado",
            "lounge",
            "downtempo",
            "unwind",
            "zen",
            "آرام",
            "آرامش",
            "خواب",
            "مطالعه",
            "ملایم",
            "بی کلام",
            "مدیتیشن",
            "سکوت",
        ],
        phrases: &[
            "lo fi",
            "lo-fi",
            "chill out",
            "wind down",
            "para dormir",
            "para estudiar",
            "background music",
            "calm down",
            "low energy",
            "برای خواب",
            "برای مطالعه",
        ],
        genre_families: &[
            "classical",
            "jazz",
            "lofi",
            "lo-fi",
            "acoustic",
            "ambient",
            "blues",
            "chillout",
            "chill",
            "downtempo",
            "new age",
            "trip hop",
            "triphop",
            "post-rock",
            "meditation",
        ],
        min_energy: 0,
        max_energy: 65,
        preferred_bpm: 80,
        target_energy: 20,
    },
    Mood {
        name: "workout",
        genre_kind: true,
        bonus: 15,
        synonyms: &[
            "workout",
            "gym",
            "gimnasio",
            "run",
            "correr",
            "cardio",
            "energetic",
            "energico",
            "fast",
            "hype",
            "pump",
            "power",
            "aggressive",
            "agresivo",
            "metal",
            "electronic",
            "electronica",
            "dance",
            "upbeat",
            "intense",
            "intenso",
            "heavy",
            "entrenar",
            "ejercicio",
            "entrenamiento",
            "energia",
            "motivacion",
            "adrenalina",
            "beast",
            "runner",
            "jog",
            "trotar",
            "treadmill",
            "ورزش",
            "باشگاه",
            "دویدن",
            "پرانرژی",
            "تند",
            "سنگین",
            "انرژی",
            "قدرتی",
        ],
        phrases: &[
            "lift weights",
            "lifting weights",
            "work out",
            "working out",
            "hit the gym",
            "levantar pesas",
            "para entrenar",
            "para correr",
            "pump up",
            "get pumped",
            "high energy",
            "برای ورزش",
            "برای دویدن",
        ],
        genre_families: &[
            "rock",
            "metal",
            "electronic",
            "edm",
            "dance",
            "techno",
            "house",
            "pop",
            "hip hop",
            "rap",
            "punk",
            "drum and bass",
            "dubstep",
            "hardcore",
            "deathcore",
            "grindcore",
            "metalcore",
            "thrash",
            "djent",
            "screamo",
            "hardstyle",
            "dnb",
            "trap",
            "phonk",
            "industrial",
            "breakcore",
        ],
        min_energy: 55,
        max_energy: 100,
        preferred_bpm: 150,
        target_energy: 90,
    },
    Mood {
        name: "sad",
        genre_kind: true,
        bonus: 15,
        synonyms: &[
            "sad",
            "triste",
            "melancholy",
            "melancolia",
            "melancolico",
            "crying",
            "llorar",
            "broken",
            "roto",
            "rainy",
            "rain",
            "lluvia",
            "dark",
            "oscuro",
            "somber",
            "blue",
            "depressed",
            "deprimido",
            "depre",
            "slow",
            "lento",
            "nostalgia",
            "nostalgico",
            "bajon",
            "heartbreak",
            "lonely",
            "solitario",
            "غمگین",
            "ناراحت",
            "دلتنگ",
            "بارانی",
            "آهسته",
            "تنها",
            "گریه",
        ],
        phrases: &[
            "feel sad",
            "rainy day",
            "broken heart",
            "dia lluvioso",
            "para llorar",
            "me siento triste",
            "روز بارانی",
        ],
        genre_families: &[
            "acoustic",
            "folk",
            "classical",
            "blues",
            "soul",
            "ballad",
            "slowcore",
            "sad",
        ],
        min_energy: 0,
        max_energy: 65,
        preferred_bpm: 80,
        target_energy: 25,
    },
    Mood {
        name: "happy",
        genre_kind: true,
        bonus: 15,
        synonyms: &[
            "happy",
            "feliz",
            "joy",
            "alegria",
            "alegre",
            "party",
            "fiesta",
            "dance",
            "celebration",
            "celebracion",
            "upbeat",
            "sunny",
            "bright",
            "fun",
            "diversion",
            "summer",
            "verano",
            "animado",
            "contento",
            "groovy",
            "vibrante",
            "شاد",
            "خوشحال",
            "مهمانی",
            "رقص",
            "جشن",
            "تابستانی",
        ],
        phrases: &[
            "feel good",
            "good vibes",
            "feel happy",
            "buena onda",
            "buen humor",
            "para bailar",
            "good mood",
            "حال خوب",
        ],
        genre_families: &[
            "pop", "dance", "reggae", "funk", "disco", "latin", "salsa", "afrobeat", "house",
        ],
        min_energy: 40,
        max_energy: 100,
        preferred_bpm: 120,
        target_energy: 70,
    },
    Mood {
        name: "favorites",
        genre_kind: false,
        bonus: 35,
        synonyms: &[
            "favorite",
            "favorito",
            "loved",
            "liked",
            "top",
            "best",
            "mejor",
            "preferido",
            "gustar",
            "محبوب",
            "بهترین",
            "علاقه",
        ],
        phrases: &[
            "most played",
            "most listened",
            "mas escuchada",
            "me gusta",
            "my favorites",
            "los mejores",
            "the best",
            "مورد علاقه",
        ],
        genre_families: &[],
        min_energy: 0,
        max_energy: 100,
        preferred_bpm: 0,
        target_energy: -1,
    },
    Mood {
        name: "discovery",
        genre_kind: false,
        bonus: 35,
        synonyms: &[
            "discover",
            "descubrir",
            "new",
            "nuevo",
            "fresh",
            "unplayed",
            "recommendation",
            "recomendacion",
            "random",
            "aleatorio",
            "desconocido",
            "surprise",
            "sorpresa",
            "explore",
            "explorar",
            "جدید",
            "کشف",
            "تازه",
            "غافلگیری",
            "تصادفی",
        ],
        phrases: &[
            "never heard",
            "new to me",
            "something new",
            "algo nuevo",
            "no escuchada",
            "surprise me",
            "یه چیز جدید",
        ],
        genre_families: &[],
        min_energy: 0,
        max_energy: 100,
        preferred_bpm: 0,
        target_energy: -1,
    },
    Mood {
        name: "recent",
        genre_kind: false,
        bonus: 35,
        synonyms: &[
            "recent",
            "reciente",
            "recently",
            "recientemente",
            "ultimo",
            "latest",
            "agregado",
            "anadido",
            "nuevo",
            "fresh",
            "lanzamiento",
            "اخیر",
            "جدیدترین",
            "آخرین",
        ],
        phrases: &[
            "recently added",
            "just added",
            "recien agregada",
            "recien anadido",
            "last added",
            "newly added",
            "تازه اضافه",
        ],
        genre_families: &[],
        min_energy: 0,
        max_energy: 100,
        preferred_bpm: 0,
        target_energy: -1,
    },
];

impl Mood {
    /// Kotlin `MoodProfile.matchesGenre`: bidirectional containment.
    fn matches_genre(&self, normalized_genre: &str) -> bool {
        !normalized_genre.is_empty()
            && self.genre_families.iter().any(|f| {
                let f = normalize(f);
                normalized_genre.contains(&f) || f.contains(normalized_genre)
            })
    }
}

// ---------------------------------------------------------------------------
// Lexicon (NlpLexicon.kt + Persian additions)
// ---------------------------------------------------------------------------

const STOP_WORDS: &[&str] = &[
    "the",
    "a",
    "an",
    "and",
    "or",
    "but",
    "if",
    "then",
    "else",
    "when",
    "at",
    "from",
    "by",
    "for",
    "with",
    "about",
    "against",
    "between",
    "into",
    "through",
    "during",
    "before",
    "after",
    "above",
    "below",
    "to",
    "of",
    "in",
    "on",
    "some",
    "any",
    "that",
    "this",
    "my",
    "me",
    "i",
    "you",
    "it",
    "is",
    "are",
    "want",
    "wanna",
    "gonna",
    "de",
    "la",
    "el",
    "y",
    "en",
    "para",
    "con",
    "por",
    "un",
    "una",
    "lo",
    "los",
    "las",
    "que",
    "mi",
    "mis",
    "es",
    "algo",
    "del",
    "al",
    "o",
    "pero",
    "music",
    "song",
    "playlist",
    "songs",
    "tracks",
    "track",
    "cancion",
    "canciones",
    "musica",
    "reproducir",
    "play",
    "list",
    "lista",
    "temas",
    "tema",
    "quiero",
    "escuchar",
    "show",
    "give",
    "poner",
    "pon",
    "dame",
    "hazme",
    "crear",
    "crea",
    "make",
    "generate",
    "genera",
    "tunes",
    "vibes",
    "mood",
    // Persian function/filler words.
    "آهنگ",
    "موسیقی",
    "پلی",
    "لیست",
    "بذار",
    "بزار",
    "پخش",
    "کن",
    "میخوام",
    "می",
    "خوام",
    "یه",
    "یک",
    "برای",
    "با",
    "و",
    "در",
    "از",
    "به",
    "رو",
    "را",
    "که",
    "این",
    "اون",
    "آن",
    "چیزی",
    "بده",
    "بساز",
    "گوش",
    "بدم",
    "دهه",
    "میلادی",
    "قبل",
    "بعد",
    "تا",
];

const NEGATION_CUES: &[&str] = &[
    "no",
    "not",
    "without",
    "except",
    "excluding",
    "avoid",
    "skip",
    "sin",
    "menos",
    "excepto",
    "salvo",
    "nada",
    "بدون",
    "نه",
    "بجز",
    "جز",
    "نباشه",
    "نباشد",
];

/// Words that close a negation scope (Kotlin SCOPE_BOUNDARIES + Persian).
const SCOPE_BOUNDARIES: &[&str] = &[
    "but", "pero", "for", "para", "with", "con", "from", "by", "de", "ولی", "اما", "برای",
];

const STRICT_CUES: &[&str] = &[
    "only",
    "solo",
    "solamente",
    "exclusively",
    "exclusivamente",
    "فقط",
];

const SPELLED_DECADES: &[(&str, i32)] = &[
    ("fifties", 1950),
    ("cincuenta", 1950),
    ("cincuentas", 1950),
    ("sixties", 1960),
    ("sesenta", 1960),
    ("sesentas", 1960),
    ("seventies", 1970),
    ("setenta", 1970),
    ("setentas", 1970),
    ("eighties", 1980),
    ("ochenta", 1980),
    ("ochentas", 1980),
    ("nineties", 1990),
    ("noventa", 1990),
    ("noventas", 1990),
];

const LANGUAGES: &[(&str, &str)] = &[
    ("english", "en"),
    ("انگلیسی", "en"),
    ("persian", "fa"),
    ("farsi", "fa"),
    ("فارسی", "fa"),
    ("spanish", "es"),
    ("espanol", "es"),
    ("اسپانیایی", "es"),
    ("arabic", "ar"),
    ("عربی", "ar"),
    ("turkish", "tr"),
    ("ترکی", "tr"),
];

// ---------------------------------------------------------------------------
// Text normalization / stemming (NlpText.kt + Arabic-script folding)
// ---------------------------------------------------------------------------

fn cap(value: &str, max_chars: usize) -> String {
    value.chars().take(max_chars).collect()
}

fn fold_char(c: char, out: &mut String) {
    match c {
        // Combining marks and Arabic vowel marks/tatweel: dropped (NFD strip).
        '\u{300}'..='\u{36f}' | '\u{64b}'..='\u{652}' | '\u{670}' | '\u{640}' => {}
        // ZWNJ/ZWJ separate words (هیپ‌هاپ → هیپ هاپ).
        '\u{200c}' | '\u{200d}' => out.push(' '),
        // Persian/Arabic digits → ASCII.
        '۰'..='۹' => out.push(char::from_digit(c as u32 - '۰' as u32, 10).unwrap()),
        '٠'..='٩' => out.push(char::from_digit(c as u32 - '٠' as u32, 10).unwrap()),
        // Arabic-script letter variants → Persian forms.
        'ي' | 'ى' | 'ئ' => out.push('ی'),
        'ك' => out.push('ک'),
        'ة' | 'ۀ' => out.push('ه'),
        'أ' | 'إ' | 'آ' | 'ٱ' => out.push('ا'),
        'ؤ' => out.push('و'),
        // Latin-1 diacritic folding (the decomposable letters).
        'à' | 'á' | 'â' | 'ã' | 'ä' | 'å' => out.push('a'),
        'è' | 'é' | 'ê' | 'ë' => out.push('e'),
        'ì' | 'í' | 'î' | 'ï' => out.push('i'),
        'ò' | 'ó' | 'ô' | 'õ' | 'ö' => out.push('o'),
        'ù' | 'ú' | 'û' | 'ü' => out.push('u'),
        'ý' | 'ÿ' => out.push('y'),
        'ñ' => out.push('n'),
        'ç' => out.push('c'),
        _ => out.push(c),
    }
}

/// Lowercase + fold, Kotlin `NlpText.normalize` (plus script folding above).
fn normalize(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for c in text.chars() {
        for lower in c.to_lowercase() {
            fold_char(lower, &mut out);
        }
    }
    out
}

/// Split normalized text on non-alphanumeric (keeping '#'), Kotlin
/// `PHRASE_WORDS`. Single-char tokens are kept (r&b, k-pop need them);
/// callers filter by length where Kotlin does.
fn tokenize(normalized: &str) -> Vec<String> {
    normalized
        .split(|c: char| !(c.is_alphanumeric() || c == '#'))
        .filter(|t| !t.is_empty())
        .map(str::to_string)
        .collect()
}

/// Token sequence containment: boundary-aware phrase match, the token-level
/// equivalent of Kotlin `GenreTaxonomy.phrasePattern`.
fn contains_phrase(tokens: &[String], phrase: &str) -> bool {
    let target = tokenize(&normalize(phrase));
    !target.is_empty()
        && tokens.len() >= target.len()
        && tokens.windows(target.len()).any(|w| w == target.as_slice())
}

/// Kotlin `NlpText.stem`, verbatim (char counts instead of UTF-16 units).
fn stem(token: &str) -> String {
    let len = token.chars().count();
    if len <= 4 || token.chars().any(|c| c.is_numeric()) {
        return token.to_string();
    }
    let drop_last =
        |t: &str, n: usize| -> String { t.chars().take(t.chars().count() - n).collect() };
    if token.ends_with("ing") && len - 3 >= 4 {
        return undouble(&drop_last(token, 3));
    }
    if token.ends_with("ed") && len - 2 >= 4 {
        return undouble(&drop_last(token, 2));
    }
    let mut t = token.to_string();
    if t.ends_with('s') && t.chars().count() - 1 >= 4 {
        t = drop_last(&t, 1);
    }
    if t.ends_with('e') && t.chars().count() - 1 >= 4 {
        t = drop_last(&t, 1);
    }
    if (t.ends_with('o') || t.ends_with('a')) && t.chars().count() - 1 >= 4 {
        t = drop_last(&t, 1);
    }
    t
}

fn undouble(stem: &str) -> String {
    let chars: Vec<char> = stem.chars().collect();
    if chars.len() <= 3 || chars[chars.len() - 1] != chars[chars.len() - 2] {
        return stem.to_string();
    }
    if "aeioulsz".contains(chars[chars.len() - 1]) {
        return stem.to_string();
    }
    chars[..chars.len() - 1].iter().collect()
}

// ---------------------------------------------------------------------------
// Query parsing (PlaylistIntentEngine.parse, library-free slots)
// ---------------------------------------------------------------------------

enum YearSlot {
    Decade(i32),
    Year(i32),
}

/// Kotlin `decadeRangeOf`: spelled decades, `90s`, `1990s`, bare exact year.
/// Years are bounded to 1901..=2100 (Kotlin only checks `> 1900`).
fn year_slot_of(token: &str) -> Option<YearSlot> {
    if let Some((_, start)) = SPELLED_DECADES.iter().find(|(name, _)| *name == token) {
        return Some(YearSlot::Decade(*start));
    }
    let (digits, has_s) = match token.strip_suffix('s') {
        Some(d) => (d, true),
        None => (token, false),
    };
    if digits.is_empty() || !digits.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    match digits.len() {
        2 if has_s => {
            let short: i32 = digits.parse().ok()?;
            let start = if short <= 30 {
                2000 + short
            } else {
                1900 + short
            };
            Some(YearSlot::Decade(start))
        }
        4 => {
            let year: i32 = digits.parse().ok()?;
            if !(1901..=2100).contains(&year) {
                return None;
            }
            if has_s {
                Some(YearSlot::Decade(year))
            } else {
                Some(YearSlot::Year(year))
            }
        }
        _ => None,
    }
}

/// Extract a `[target bpm: N]` directive value and strip target directives.
fn strip_directives(query: &str) -> (String, Option<i32>) {
    let lower = normalize(query);
    let mut out = String::with_capacity(lower.len());
    let mut bpm = None;
    let mut rest = lower.as_str();
    while let Some(open) = rest.find('[') {
        out.push_str(&rest[..open]);
        out.push(' ');
        let after = &rest[open + 1..];
        match after.find(']') {
            Some(close) => {
                let inner = &after[..close];
                if inner.contains("target") && inner.contains("bpm") {
                    let digits: String = inner.chars().filter(|c| c.is_ascii_digit()).collect();
                    bpm = digits
                        .parse::<i32>()
                        .ok()
                        .filter(|v| (20..=400).contains(v));
                } else if !(inner.contains("target") && inner.contains("length")) {
                    out.push_str(inner);
                }
                rest = &after[close + 1..];
            }
            None => {
                rest = after;
                break;
            }
        }
    }
    out.push_str(rest);
    (out, bpm)
}

/// Parse a natural-language playlist query (capped at 512 chars) into
/// genre/mood/decade/year/energy/language/keyword slots. English and
/// Spanish vocabulary is Kotlin's; Persian equivalents are included.
/// Negated scopes (`without metal`, `بدون متال`) contribute nothing.
pub fn parse_intent(query: &str) -> PlaylistIntent {
    let capped = cap(query, MAX_QUERY_CHARS);
    let (directive_free, directive_bpm) = strip_directives(&capped);

    // Scope tokens: words plus clause punctuation, as in Kotlin.
    let mut tokens: Vec<String> = Vec::new();
    let mut current = String::new();
    for c in directive_free.chars() {
        if c.is_alphanumeric() || c == '#' {
            current.push(c);
        } else {
            if !current.is_empty() {
                tokens.push(std::mem::take(&mut current));
            }
            if ",;.!?".contains(c) {
                tokens.push(c.to_string());
            }
        }
    }
    if !current.is_empty() {
        tokens.push(current);
    }

    // Free-text BPM ("120 bpm" / "120bpm") wins over the directive, as in
    // Kotlin; its tokens never reach the content slots.
    let mut text_bpm = None;
    let mut kept: Vec<String> = Vec::with_capacity(tokens.len());
    let mut i = 0;
    while i < tokens.len() {
        let token = &tokens[i];
        let glued = token
            .strip_suffix("bpm")
            .filter(|d| (2..=3).contains(&d.len()) && d.chars().all(|c| c.is_ascii_digit()));
        if let Some(digits) = glued {
            text_bpm = digits.parse::<i32>().ok();
            i += 1;
        } else if token.chars().all(|c| c.is_ascii_digit())
            && (2..=3).contains(&token.len())
            && tokens.get(i + 1).is_some_and(|t| t == "bpm")
        {
            text_bpm = token.parse::<i32>().ok();
            i += 2;
        } else {
            kept.push(token.clone());
            i += 1;
        }
    }
    let target_bpm = text_bpm
        .filter(|v| (20..=400).contains(v))
        .or(directive_bpm);

    let mut intent = PlaylistIntent::default();
    let mut positive: Vec<String> = Vec::new();
    let mut negating = false;
    let mut prev: Vec<String> = Vec::new(); // last positive tokens, for before/after
    for token in &kept {
        if (negating && SCOPE_BOUNDARIES.contains(&token.as_str()))
            || [";", ".", "!", "?"].contains(&token.as_str())
        {
            negating = false;
            positive.push(BOUNDARY.to_string());
            continue;
        }
        if NEGATION_CUES.contains(&token.as_str()) {
            negating = true;
            positive.push(BOUNDARY.to_string());
            continue;
        }
        if STRICT_CUES.contains(&token.as_str()) || token == "," {
            continue;
        }
        if negating {
            continue; // excluded slots have no field in this API
        }
        positive.push(token.clone());
        match year_slot_of(token) {
            Some(YearSlot::Decade(start)) => {
                if !intent.decades.contains(&start) {
                    intent.decades.push(start);
                }
                intent.min_year = Some(intent.min_year.map_or(start, |m| m.min(start)));
                intent.max_year = Some(intent.max_year.map_or(start + 9, |m| m.max(start + 9)));
            }
            Some(YearSlot::Year(year)) if prev.last().is_some_and(|t| t == "دهه") => {
                // دهه ۱۹۹۰: the Persian decade word makes it a decade slot.
                let start = year / 10 * 10;
                if !intent.decades.contains(&start) {
                    intent.decades.push(start);
                }
                intent.min_year = Some(intent.min_year.map_or(start, |m| m.min(start)));
                intent.max_year = Some(intent.max_year.map_or(start + 9, |m| m.max(start + 9)));
            }
            Some(YearSlot::Year(year)) => {
                let before = prev
                    .iter()
                    .rev()
                    .take(2)
                    .any(|t| t == "before" || t == "قبل");
                let after = prev
                    .iter()
                    .rev()
                    .take(2)
                    .any(|t| t == "after" || t == "بعد");
                if before {
                    intent.max_year = Some(intent.max_year.map_or(year - 1, |m| m.min(year - 1)));
                } else if after {
                    intent.min_year = Some(intent.min_year.map_or(year + 1, |m| m.max(year + 1)));
                } else {
                    intent.min_year = Some(intent.min_year.map_or(year, |m| m.min(year)));
                    intent.max_year = Some(intent.max_year.map_or(year, |m| m.max(year)));
                }
            }
            None => {}
        }
        prev.push(token.clone());
    }
    if let (Some(min), Some(max)) = (intent.min_year, intent.max_year) {
        if min > max {
            intent.min_year = Some(max);
            intent.max_year = Some(min);
        }
    }

    // Genre slot: Kotlin queryGenres — aliases longest-first, spans consumed.
    let words: Vec<String> = positive.iter().map(|t| stem(t)).collect();
    let mut consumed = vec![false; words.len()];
    let mut found: Vec<(usize, &'static GenreEntry)> = Vec::new();
    let mut candidates: Vec<(&'static GenreEntry, Vec<String>)> = Vec::new();
    for entry in GENRES {
        for alias in entry.4 {
            if *alias == "heavy" {
                continue; // family cue only, handled below
            }
            let target: Vec<String> = tokenize(&normalize(alias))
                .iter()
                .map(|t| stem(t))
                .collect();
            if !target.is_empty() {
                candidates.push((entry, target));
            }
        }
    }
    candidates.sort_by_key(|(_, target)| std::cmp::Reverse(target.len())); // stable
    for (entry, target) in &candidates {
        if words.len() < target.len() {
            continue;
        }
        for start in 0..=words.len() - target.len() {
            let hit = target
                .iter()
                .enumerate()
                .all(|(k, t)| !consumed[start + k] && &words[start + k] == t);
            if hit {
                for k in 0..target.len() {
                    consumed[start + k] = true;
                }
                if !found.iter().any(|(_, e)| e.0 == entry.0) {
                    found.push((start, entry));
                }
            }
        }
    }
    // Bare "heavy"/"سنگین" names the guitar family; as a concrete slot it
    // reads as metal unless another guitar genre was already named.
    let heavy = positive.iter().any(|t| t == "heavy" || t == "سنگین");
    if heavy && !found.iter().any(|(_, e)| e.1 == "guitar") {
        if let Some(metal) = entry_by_canonical("metal") {
            let at = positive
                .iter()
                .position(|t| t == "heavy" || t == "سنگین")
                .unwrap_or(0);
            found.push((at, metal));
        }
    }
    found.sort_by_key(|(at, _)| *at);
    intent.genres = found.iter().map(|(_, e)| e.0.to_string()).collect();

    // Mood slot on genre-masked text (Kotlin requiredMoods): a genre noun
    // alone ("jazz", "metal") is not also a mood.
    let masked: Vec<String> = positive
        .iter()
        .enumerate()
        .map(|(idx, t)| {
            if consumed[idx] {
                BOUNDARY.to_string()
            } else {
                t.clone()
            }
        })
        .collect();
    let masked_text = masked.join(" ");
    let masked_fused = masked_text.replace(' ', "");
    let masked_stems: Vec<String> = masked
        .iter()
        .filter(|t| t.as_str() != BOUNDARY)
        .map(|t| stem(t))
        .collect();
    let mut matched_moods: Vec<&Mood> = Vec::new();
    for mood in MOODS {
        let synonym_hit = mood
            .synonyms
            .iter()
            .any(|s| masked_stems.contains(&stem(&normalize(s))));
        let phrase_hit = mood.phrases.iter().any(|p| {
            let phrase = tokenize(&normalize(p)).join(" ");
            masked_text.contains(&phrase) || masked_fused.contains(&phrase.replace(' ', ""))
        });
        if synonym_hit || phrase_hit {
            matched_moods.push(mood);
            intent.moods.push(mood.name.to_string());
        }
    }

    // Language: explicit words only, first one wins.
    intent.language = positive.iter().find_map(|t| {
        LANGUAGES
            .iter()
            .find(|(word, _)| word == t)
            .map(|(_, code)| code.to_string())
    });

    // Keywords: positive content stems outside every filled slot.
    let mood_stems: Vec<String> = MOODS
        .iter()
        .flat_map(|m| m.synonyms.iter().map(|s| stem(&normalize(s))))
        .collect();
    for (idx, token) in positive.iter().enumerate() {
        if consumed[idx]
            || token == BOUNDARY
            || token.chars().count() < 2
            || STOP_WORDS.iter().any(|w| normalize(w) == *token)
            || year_slot_of(token).is_some()
            || LANGUAGES.iter().any(|(word, _)| word == token)
        {
            continue;
        }
        let stemmed = stem(token);
        if mood_stems.contains(&stemmed) || intent.keywords.contains(&stemmed) {
            continue;
        }
        if intent.keywords.len() < MAX_KEYWORDS {
            intent.keywords.push(stemmed);
        }
    }

    // Energy: explicit BPM, else mood preferred BPM, else mean genre energy.
    intent.energy = if let Some(bpm) = target_bpm {
        Some(bpm_to_energy(bpm))
    } else {
        let bpms: Vec<i32> = matched_moods
            .iter()
            .filter(|m| m.genre_kind && m.preferred_bpm > 0)
            .map(|m| m.preferred_bpm)
            .collect();
        if !bpms.is_empty() {
            Some(bpm_to_energy(bpms.iter().sum::<i32>() / bpms.len() as i32))
        } else if !found.is_empty() {
            Some(found.iter().map(|(_, e)| e.2).sum::<i32>() / found.len() as i32)
        } else {
            None
        }
    };

    intent
}

/// Inverse of Kotlin `genreEnergyToBpm` (60 + energy×120), as percent.
fn bpm_to_energy(bpm: i32) -> i32 {
    (((bpm - 60) as f64 * 100.0 / 120.0).round() as i32).clamp(0, 100)
}

fn energy_to_bpm(energy_percent: i32) -> f64 {
    60.0 + energy_percent as f64 * 120.0 / 100.0
}

// ---------------------------------------------------------------------------
// Scoring (PlaylistIntentEngine.scoreSong / energyScore, adapted)
// ---------------------------------------------------------------------------

/// Deterministic relevance score of one track for `intent`; higher is
/// better, 0 is neutral. Weights are Kotlin's (see module docs); slots the
/// track cannot satisfy (wrong genre family, year outside the range) score
/// negatively, mirroring Kotlin's eligibility exclusion. Behavioral moods
/// (favorites/discovery/recent) need library state and add nothing here.
pub fn score_track(
    intent: &PlaylistIntent,
    title: &str,
    artist: &str,
    genre: &str,
    year: i32,
) -> i32 {
    let title_norm = normalize(&cap(title, MAX_FIELD_CHARS));
    let artist_norm = normalize(&cap(artist, MAX_FIELD_CHARS));
    let genre_norm = normalize(&cap(genre, MAX_FIELD_CHARS));
    let genre_trim = genre_norm.trim();
    let resolved = resolve_entry(genre_trim);
    let mut score: i32 = 0;

    // Decade/year slot (DECADE_BONUS; outside the range is excluded in
    // Kotlin, hence the symmetric penalty, unknown year included).
    if intent.min_year.is_some() || intent.max_year.is_some() {
        let inside = year > 0
            && intent.min_year.is_none_or(|min| year >= min)
            && intent.max_year.is_none_or(|max| year <= max);
        score += if inside { 25 } else { -25 };
    }

    // Genre slot: exact evidence +30, same family +18, otherwise −18
    // (Kotlin cross-family exclusion). Unknown genre cannot satisfy it.
    if !intent.genres.is_empty() {
        let mut best = -18;
        for name in &intent.genres {
            let Some(entry) = entry_by_canonical(name) else {
                continue;
            };
            if matches_genre(genre_trim, entry) {
                best = best.max(30);
            } else if resolved.is_some_and(|r| r.1 == entry.1) {
                best = best.max(18);
            }
        }
        score += best;
    }

    // Keyword hints: artist +15, title +10 per stem (Kotlin field bases at
    // rarity weight 1); the full keyword phrase naming the artist earns the
    // exact-artist bonus instead of the per-word artist points.
    let artist_stems: Vec<String> = tokenize(&artist_norm).iter().map(|t| stem(t)).collect();
    let title_stems: Vec<String> = tokenize(&title_norm).iter().map(|t| stem(t)).collect();
    let phrase_in_artist = intent.keywords.len() > 1
        && artist_stems
            .windows(intent.keywords.len())
            .any(|w| w == intent.keywords.as_slice());
    if phrase_in_artist {
        score += 40;
    }
    for keyword in &intent.keywords {
        if !phrase_in_artist && artist_stems.contains(keyword) {
            score += 15;
        }
        if title_stems.contains(keyword) {
            score += 10;
        }
    }

    // Mood bonuses (capped at 45) plus the genre-energy band check.
    let mut mood_bonus = 0;
    for name in &intent.moods {
        let Some(mood) = MOODS.iter().find(|m| m.name == name) else {
            continue;
        };
        if !mood.genre_kind {
            continue;
        }
        if mood.matches_genre(genre_trim) {
            mood_bonus += mood.bonus;
        }
        if let Some(entry) = resolved {
            if entry.2 < mood.min_energy || entry.2 > mood.max_energy {
                score -= 25; // MOOD_ENERGY_CONFLICT_PENALTY
            } else if mood.target_energy >= 0 {
                // genreEnergyAffinity: gaussian on the energy axis.
                let distance = (entry.2 - mood.target_energy) as f64 / 100.0;
                let ratio = distance / (32.0 / 120.0);
                score += (15.0 * (-ratio * ratio).exp()).round() as i32;
            }
        }
    }
    score += mood_bonus.min(45);

    // Target-energy proximity on the genre-energy axis (Kotlin's explicit
    // BPM-slider path): gaussian max 15, sigma 32, −12 beyond 55 BPM.
    if let (Some(target), Some(entry)) = (intent.energy, resolved) {
        let distance = (energy_to_bpm(entry.2) - energy_to_bpm(target)).abs();
        let ratio = distance / 32.0;
        score += (15.0 * (-ratio * ratio).exp()).round() as i32;
        if distance > 55.0 {
            score -= 12;
        }
    }

    // Language script heuristic (extension; no Kotlin counterpart).
    if let Some(language) = &intent.language {
        let arabic_script = title_norm
            .chars()
            .chain(artist_norm.chars())
            .any(|c| ('\u{600}'..='\u{6ff}').contains(&c));
        let wants_arabic = matches!(language.as_str(), "fa" | "ar");
        score += if arabic_script == wants_arabic { 5 } else { -5 };
    }

    score
}

/// Deterministic mix selection: rank `tracks` (title, artist, genre, year)
/// by [`score_track`] descending, input index ascending on ties, then pick
/// with `DailyMixManager.pickWithDiversity` caps — at most 2 tracks per
/// artist, per-genre caps by limit (≤12→2, ≤30→3, else 4; unknown genre
/// 1/2/3) — and a final fill pass in ranked order when caps leave the mix
/// short. Returns indices into `tracks`, in selection order. Favorite
/// cap relief (+1) needs library state and is not applied; tracks with an
/// empty artist share one artist bucket.
pub fn select_mix(
    intent: &PlaylistIntent,
    tracks: &[(&str, &str, &str, i32)],
    limit: usize,
) -> Vec<usize> {
    let limit = limit.min(MAX_LIMIT).min(tracks.len().min(MAX_TRACKS));
    if limit == 0 {
        return Vec::new();
    }
    let mut ranked: Vec<(usize, i32)> = tracks
        .iter()
        .take(MAX_TRACKS)
        .enumerate()
        .map(|(idx, (title, artist, genre, year))| {
            (idx, score_track(intent, title, artist, genre, *year))
        })
        .collect();
    ranked.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(&b.0)));

    let known_cap = if limit <= 12 {
        2
    } else if limit <= 30 {
        3
    } else {
        4
    };
    let unknown_cap = if limit <= 12 {
        1
    } else if limit <= 30 {
        2
    } else {
        3
    };
    let mut selected: Vec<usize> = Vec::with_capacity(limit);
    let mut artist_counts: Vec<(String, usize)> = Vec::new();
    let mut genre_counts: Vec<(String, usize)> = Vec::new();
    let mut unknown_count = 0usize;
    let count_of = |counts: &[(String, usize)], key: &str| {
        counts.iter().find(|(k, _)| k == key).map_or(0, |(_, n)| *n)
    };
    let bump = |counts: &mut Vec<(String, usize)>, key: &str| {
        if let Some(slot) = counts.iter_mut().find(|(k, _)| k == key) {
            slot.1 += 1;
        } else {
            counts.push((key.to_string(), 1));
        }
    };

    for (idx, _) in &ranked {
        if selected.len() >= limit {
            break;
        }
        let (_, artist, genre, _) = tracks[*idx];
        let artist_key = normalize(&cap(artist, MAX_FIELD_CHARS));
        if count_of(&artist_counts, artist_key.trim()) >= 2 {
            continue;
        }
        match normalize_genre(genre) {
            Some(genre_key) => {
                if count_of(&genre_counts, &genre_key) >= known_cap {
                    continue;
                }
                bump(&mut genre_counts, &genre_key);
            }
            None => {
                if unknown_count >= unknown_cap {
                    continue;
                }
                unknown_count += 1;
            }
        }
        bump(&mut artist_counts, artist_key.trim());
        selected.push(*idx);
    }
    if selected.len() < limit {
        for (idx, _) in &ranked {
            if selected.len() >= limit {
                break;
            }
            if !selected.contains(idx) {
                selected.push(*idx);
            }
        }
    }
    selected
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn english_chill_jazz_nineties() {
        let intent = parse_intent("chill jazz from the 90s");
        assert_eq!(intent.genres, ["jazz"]);
        assert_eq!(intent.moods, ["chill"]);
        assert_eq!(intent.decades, [1990]);
        assert_eq!(intent.min_year, Some(1990));
        assert_eq!(intent.max_year, Some(1999));
        assert_eq!(intent.energy, Some(17)); // chill preferred 80 BPM
        assert!(intent.keywords.is_empty());
    }

    #[test]
    fn phrase_mood_and_genre_masking() {
        // Kotlin: "tunes to lift weights to" triggers WORKOUT by phrase.
        assert_eq!(parse_intent("tunes to lift weights to").moods, ["workout"]);
        // A bare genre noun is not also a mood (requiredMoods masking).
        let jazz = parse_intent("jazz");
        assert_eq!(jazz.genres, ["jazz"]);
        assert!(jazz.moods.is_empty());
        assert_eq!(jazz.energy, Some(45));
        // "heavy" alone reads as metal + workout, never as pop energy.
        let heavy = parse_intent("heavy");
        assert_eq!(heavy.genres, ["metal"]);
        assert_eq!(heavy.moods, ["workout"]);
    }

    #[test]
    fn negation_and_accents() {
        let intent = parse_intent("rock without metal");
        assert_eq!(intent.genres, ["rock"]);
        assert_eq!(parse_intent("sin reggaeton").genres, Vec::<String>::new());
        // Accent folding + stemming: melancólico == melancolico → sad.
        assert_eq!(parse_intent("melancólico").moods, ["sad"]);
        assert_eq!(parse_intent("melancolico").moods, ["sad"]);
        assert_eq!(parse_intent("nineties rock").decades, [1990]);
        assert_eq!(parse_intent("para entrenar").moods, ["workout"]);
    }

    #[test]
    fn bpm_directive_and_text() {
        let intent = parse_intent("chillout\n[Target BPM: 60 BPM]\n[Target Length: 25 songs]");
        assert_eq!(intent.moods, ["chill"]);
        assert_eq!(intent.energy, Some(0));
        assert!(intent.keywords.is_empty());
        assert_eq!(parse_intent("rock 150 bpm").energy, Some(75));
        assert_eq!(parse_intent("").energy, None);
    }

    #[test]
    fn persian_query() {
        let intent = parse_intent("آهنگ آرام جاز دهه ۱۹۹۰");
        assert_eq!(intent.genres, ["jazz"]);
        assert_eq!(intent.moods, ["chill"]);
        assert_eq!(intent.decades, [1990]);
        assert_eq!(intent.min_year, Some(1990));
        assert_eq!(intent.max_year, Some(1999));

        let intent = parse_intent("پاپ شاد فارسی");
        assert_eq!(intent.genres, ["pop"]);
        assert_eq!(intent.moods, ["happy"]);
        assert_eq!(intent.language.as_deref(), Some("fa"));

        // Negation + heavy in Persian; Arabic-script variants fold.
        let intent = parse_intent("راك سنگين بدون متال");
        assert_eq!(intent.genres, ["rock"]);
        assert_eq!(intent.moods, ["workout"]);
    }

    #[test]
    fn genre_normalization_and_aliases() {
        assert_eq!(normalize_genre("Lo-Fi Hip Hop").as_deref(), Some("lo-fi"));
        assert_eq!(
            normalize_genre("Electrónica").as_deref(),
            Some("electronic")
        );
        assert_eq!(
            normalize_genre("Death Metal").as_deref(),
            Some("death metal")
        );
        assert_eq!(
            normalize_genre("Rock & Roll").as_deref(),
            Some("rock and roll")
        );
        assert_eq!(normalize_genre("راک").as_deref(), Some("rock"));
        assert_eq!(normalize_genre("unknown"), None);
        assert_eq!(normalize_genre("  "), None);
        assert_eq!(genre_family("alternative rock").as_deref(), Some("guitar"));
        assert_eq!(genre_energy("metal"), Some(92));

        let rock = genre_aliases("rock");
        assert!(rock.iter().any(|a| a == "راک"));
        let guitar = genre_aliases("guitar");
        assert!(guitar.iter().any(|a| a == "metal"));
        assert!(guitar.iter().any(|a| a == "rock"));
        assert!(genre_aliases("not a genre").is_empty());
    }

    #[test]
    fn scoring_order() {
        let intent = parse_intent("chill jazz 90s");
        let jazz = score_track(&intent, "Blue Note", "Someone", "Jazz", 1995);
        let metal = score_track(&intent, "Heavy", "Someone", "Metal", 1995);
        let jazz_wrong_decade = score_track(&intent, "Blue Note", "Someone", "Jazz", 2015);
        assert!(jazz > jazz_wrong_decade);
        assert!(jazz_wrong_decade > metal);

        // Same family beats a foreign family for a concrete genre.
        let rock = parse_intent("rock");
        let grunge = score_track(&rock, "T", "A", "Grunge", 2000);
        let pop = score_track(&rock, "T", "A", "Pop", 2000);
        assert!(grunge > pop);

        // Artist keyword beats title keyword beats no keyword.
        let named = parse_intent("linkin park");
        assert_eq!(named.keywords, ["linkin", "park"]);
        let by_artist = score_track(&named, "Numb", "Linkin Park", "Rock", 2003);
        let by_title = score_track(&named, "Linkin Park Tribute", "Other", "Rock", 2003);
        let neither = score_track(&named, "Numb", "Other", "Rock", 2003);
        assert!(by_artist > by_title && by_title > neither);
    }

    #[test]
    fn select_mix_diversity() {
        let intent = parse_intent("rock");
        let tracks: Vec<(&str, &str, &str, i32)> = vec![
            ("One", "Alpha", "Rock", 2000),
            ("Two", "Alpha", "Rock", 2000),
            ("Three", "Alpha", "Rock", 2000),
            ("Four", "Beta", "Grunge", 2000),
            ("Five", "Gamma", "Rock", 2000),
        ];
        // Artist cap 2 defers the third Alpha track behind Beta; the fill
        // pass still completes the mix in ranked order.
        assert_eq!(select_mix(&intent, &tracks, 4), [0, 1, 3, 2]);
        assert_eq!(select_mix(&intent, &tracks, 0), Vec::<usize>::new());
    }

    #[test]
    fn bounds() {
        let long = format!("{} rock", "x".repeat(600));
        assert!(parse_intent(&long).genres.is_empty());
        let many = (0..100)
            .map(|n| format!("word{n}"))
            .collect::<Vec<_>>()
            .join(" ");
        assert!(parse_intent(&many).keywords.len() <= MAX_KEYWORDS);
    }
}
