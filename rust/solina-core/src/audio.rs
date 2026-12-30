//! Software audio effect chain, ported from
//! `app/src/main/java/app/solina/player/data/equalizer/EqualizerDsp.kt`.
//!
//! Chain: 10 peaking bands -> bass low-shelf -> mid/side widener ->
//! headroom + loudness gain -> peak limiter.
//!
//! Behaviour matches the Kotlin original:
//! - Gains glide to new values (25 ms), so slider drags and toggles don't click.
//! - Boosts are paid for with automatic headroom (pre-gain = peak of the
//!   response curve, sampled at 96 log-spaced points from 20 Hz), so the EQ
//!   itself never clips; the limiter only catches what loudness gain and
//!   widening add on top.
//! - Filters at 0 dB are skipped, and a neutral chain reports
//!   [`Equalizer::is_bypassed`] so the caller can pass the decoder buffer
//!   through untouched (note: `process` itself still runs the limiter, exactly
//!   like the Kotlin `process`; bypassing is the caller's decision).
//! - Double precision throughout: low bands at high sample rates are too
//!   noisy in float biquads.
//!
//! Differences forced by the Rust/JNI setting (documented, not silent):
//! - Channel count is capped at 8 and the filter state is a fixed array, so
//!   the whole state serializes into a fixed `[f64; STATE_LEN]` for stateless
//!   JNI calls. `configure` with a channel count outside `1..=8` (or a
//!   non-positive sample rate) makes `process` a no-op instead of allocating
//!   an unbounded state array like the Kotlin version would.
//! - `frame_count` is bounded by the sample slice length.
//! - `update` compares settings by value; Kotlin compares by reference
//!   (`===`). Equal values produce equal targets either way.
//! - No allocation in `process` (fixed arrays only).
//!
//! Not thread-safe; owned by one playback thread, same as the original.

use std::f64::consts::PI;

pub const BAND_COUNT: usize = 10;
const MAX_BAND_DB: i32 = 15;
const MAX_BASS_BOOST_DB: f64 = 12.0;
const BAND_CENTER_HZ: [f64; BAND_COUNT] = [
    31.0, 62.0, 125.0, 250.0, 500.0, 1_000.0, 2_000.0, 4_000.0, 8_000.0, 16_000.0,
];
const BAND_Q: f64 = 1.41; // one octave per band
const BASS_SHELF_HZ: f64 = 100.0;
const MAX_EXTRA_SIDE_GAIN: f64 = 1.0; // full virtualizer doubles the side signal
const LIMITER_CEILING: f64 = 1.0; // full scale: only true overs are limited
const LIMITER_RELEASE_SECONDS: f64 = 0.08;
const GLIDE_SECONDS: f64 = 0.025;
const BLOCK_FRAMES: usize = 32;
const RESPONSE_POINTS: usize = 96;
const SNAP: f64 = 1e-3;

const MAX_CHANNELS: usize = 8;

const SHELF: usize = BAND_COUNT;
const FILTER_COUNT: usize = BAND_COUNT + 1;
const GAIN: usize = FILTER_COUNT; // headroom + loudness, dB
const SIDE: usize = FILTER_COUNT + 1; // extra side gain, linear
const PARAM_COUNT: usize = FILTER_COUNT + 2;

/// What the software effect chain should do. Units match the UI and stored
/// preferences: band levels in dB (-15..15), strengths 0..1000, loudness gain
/// in millibels (0..1000). Out-of-range values are clamped in `update`,
/// exactly as in Kotlin.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct AudioSettings {
    pub equalizer_enabled: bool,
    pub band_levels_db: [i32; 10],
    pub bass_boost_enabled: bool,
    pub bass_boost_strength: i32,
    pub virtualizer_enabled: bool,
    pub virtualizer_strength: i32,
    pub loudness_enabled: bool,
    pub loudness_gain_mb: i32,
}

impl AudioSettings {
    /// Any effect switched on; playback then has to stay on the PCM path
    /// (no offload). Mirrors Kotlin `anyEnabled`.
    pub fn any_enabled(&self) -> bool {
        self.equalizer_enabled
            || self.bass_boost_enabled
            || self.virtualizer_enabled
            || self.loudness_enabled
    }
}

/// Serialized state layout (all `f64`, for a JNI `DoubleArray`):
///
/// ```text
/// [0]        version (1.0)
/// [1]        sample_rate
/// [2]        channel_count
/// [3]        glide_alpha
/// [4]        release_alpha
/// [5]        linear_gain
/// [6]        limiter_gain
/// [7]        applied-settings flag (0.0 / 1.0)
/// [8..12]    settings flags: equalizer, bass boost, virtualizer, loudness
/// [12..15]   bass_boost_strength, virtualizer_strength, loudness_gain_mb
/// [15..25]   band_levels_db[10]
/// [25..38]   target[13]
/// [38..51]   current[13]
/// [51..106]  coefficients[11 filters * 5]
/// [106..282] filter state[11 filters * 8 channels * 2] (channels capped at 8)
/// ```
pub const STATE_LEN: usize = 282;

const STATE_VERSION: f64 = 1.0;
const OFF_SAMPLE_RATE: usize = 1;
const OFF_CHANNELS: usize = 2;
const OFF_GLIDE_ALPHA: usize = 3;
const OFF_RELEASE_ALPHA: usize = 4;
const OFF_LINEAR_GAIN: usize = 5;
const OFF_LIMITER_GAIN: usize = 6;
const OFF_APPLIED_FLAG: usize = 7;
const OFF_SETTINGS: usize = 8; // 4 flags + 3 strengths + 10 bands = 17
const OFF_TARGET: usize = OFF_SETTINGS + 17;
const OFF_CURRENT: usize = OFF_TARGET + PARAM_COUNT;
const OFF_COEFFICIENTS: usize = OFF_CURRENT + PARAM_COUNT;
const OFF_FILTER_STATE: usize = OFF_COEFFICIENTS + FILTER_COUNT * 5;

pub struct Equalizer {
    sample_rate: i32,
    channel_count: i32,
    target: [f64; PARAM_COUNT],
    current: [f64; PARAM_COUNT],
    coefficients: [f64; FILTER_COUNT * 5],
    /// [filter][channel][s1, s2], channels capped at [`MAX_CHANNELS`].
    state: [f64; FILTER_COUNT * MAX_CHANNELS * 2],
    glide_alpha: f64,
    release_alpha: f64,
    linear_gain: f64,
    limiter_gain: f64,
    applied_settings: Option<AudioSettings>,
}

impl Default for Equalizer {
    fn default() -> Self {
        Self::new()
    }
}

impl Equalizer {
    pub fn new() -> Self {
        Equalizer {
            sample_rate: 0,
            channel_count: 0,
            target: [0.0; PARAM_COUNT],
            current: [0.0; PARAM_COUNT],
            coefficients: [0.0; FILTER_COUNT * 5],
            state: [0.0; FILTER_COUNT * MAX_CHANNELS * 2],
            glide_alpha: 0.0,
            release_alpha: 0.0,
            linear_gain: 1.0,
            limiter_gain: 1.0,
            applied_settings: None,
        }
    }

    /// True when processing would not change the signal.
    pub fn is_bypassed(&self) -> bool {
        if self.limiter_gain != 1.0 {
            return false;
        }
        for p in 0..PARAM_COUNT {
            if self.current[p] != 0.0 || self.target[p] != 0.0 {
                return false;
            }
        }
        true
    }

    pub fn configure(&mut self, sample_rate: i32, channel_count: i32) {
        if sample_rate == self.sample_rate && channel_count == self.channel_count {
            return;
        }
        self.sample_rate = sample_rate;
        self.channel_count = channel_count;
        self.state = [0.0; FILTER_COUNT * MAX_CHANNELS * 2];
        if sample_rate > 0 {
            self.glide_alpha =
                1.0 - (-(BLOCK_FRAMES as f64) / (GLIDE_SECONDS * sample_rate as f64)).exp();
            self.release_alpha =
                1.0 - (-1.0 / (LIMITER_RELEASE_SECONDS * sample_rate as f64)).exp();
        } else {
            self.glide_alpha = 0.0;
            self.release_alpha = 0.0;
        }
        // Usable bands and headroom depend on the rate.
        if let Some(settings) = self.applied_settings {
            self.compute_targets(&settings);
        }
        // Jump, don't glide: a band above the new Nyquist limit is unstable
        // at any non-zero gain.
        self.reset();
    }

    pub fn update(&mut self, settings: &AudioSettings) {
        if self.applied_settings.as_ref() == Some(settings) {
            return;
        }
        self.applied_settings = Some(*settings);
        if self.sample_rate > 0 {
            self.compute_targets(settings);
        }
    }

    /// Drops filter history (seek/flush) and jumps straight to the target
    /// settings.
    pub fn reset(&mut self) {
        self.state = [0.0; FILTER_COUNT * MAX_CHANNELS * 2];
        self.limiter_gain = 1.0;
        self.current = self.target;
        for f in 0..FILTER_COUNT {
            let gain_db = self.current[f];
            self.design(f, gain_db, f * 5);
        }
        self.linear_gain = db_to_linear(self.current[GAIN]);
    }

    /// Processes `frame_count` interleaved frames in place; samples are full
    /// scale ±1. No-op when not configured with 1..=8 channels and a positive
    /// sample rate. `frame_count` is bounded by the slice length. Allocates
    /// nothing.
    pub fn process(&mut self, samples: &mut [f64], frame_count: usize) {
        let channels = self.channel_count;
        if self.sample_rate <= 0 || !(1..=MAX_CHANNELS as i32).contains(&channels) {
            return;
        }
        let channels = channels as usize;
        let frames_total = frame_count.min(samples.len() / channels);
        let mut start = 0usize;
        while start < frames_total {
            let frames = BLOCK_FRAMES.min(frames_total - start);
            self.glide();
            self.run_filters(samples, start, frames, channels);
            self.run_output_stage(samples, start, frames, channels);
            start += frames;
        }
    }

    /// Writes the full state into `out` (needs [`STATE_LEN`] elements; a
    /// shorter slice gets a truncated prefix, extra elements are zeroed).
    pub fn write_state(&self, out: &mut [f64]) {
        for v in out.iter_mut() {
            *v = 0.0;
        }
        if out.is_empty() {
            return;
        }
        let mut buf = [0.0f64; STATE_LEN];
        buf[0] = STATE_VERSION;
        buf[OFF_SAMPLE_RATE] = self.sample_rate as f64;
        buf[OFF_CHANNELS] = self.channel_count as f64;
        buf[OFF_GLIDE_ALPHA] = self.glide_alpha;
        buf[OFF_RELEASE_ALPHA] = self.release_alpha;
        buf[OFF_LINEAR_GAIN] = self.linear_gain;
        buf[OFF_LIMITER_GAIN] = self.limiter_gain;
        if let Some(s) = &self.applied_settings {
            buf[OFF_APPLIED_FLAG] = 1.0;
            buf[OFF_SETTINGS] = bool_to_f64(s.equalizer_enabled);
            buf[OFF_SETTINGS + 1] = bool_to_f64(s.bass_boost_enabled);
            buf[OFF_SETTINGS + 2] = bool_to_f64(s.virtualizer_enabled);
            buf[OFF_SETTINGS + 3] = bool_to_f64(s.loudness_enabled);
            buf[OFF_SETTINGS + 4] = s.bass_boost_strength as f64;
            buf[OFF_SETTINGS + 5] = s.virtualizer_strength as f64;
            buf[OFF_SETTINGS + 6] = s.loudness_gain_mb as f64;
            for (i, band) in s.band_levels_db.iter().enumerate() {
                buf[OFF_SETTINGS + 7 + i] = *band as f64;
            }
        }
        buf[OFF_TARGET..OFF_TARGET + PARAM_COUNT].copy_from_slice(&self.target);
        buf[OFF_CURRENT..OFF_CURRENT + PARAM_COUNT].copy_from_slice(&self.current);
        buf[OFF_COEFFICIENTS..OFF_COEFFICIENTS + FILTER_COUNT * 5]
            .copy_from_slice(&self.coefficients);
        buf[OFF_FILTER_STATE..OFF_FILTER_STATE + self.state.len()].copy_from_slice(&self.state);
        let n = out.len().min(STATE_LEN);
        out[..n].copy_from_slice(&buf[..n]);
    }

    /// Restores state written by [`Equalizer::write_state`]. Returns `false`
    /// (leaving `self` untouched) on a short slice, unknown version, or any
    /// non-finite / out-of-range value, so a corrupt JNI array can never
    /// poison the DSP.
    pub fn read_state(&mut self, input: &[f64]) -> bool {
        if input.len() < STATE_LEN || input[0] != STATE_VERSION {
            return false;
        }
        let sample_rate = input[OFF_SAMPLE_RATE];
        let channels = input[OFF_CHANNELS];
        // 0 = never configured; otherwise a sane PCM rate / capped channels.
        if !is_int_in(sample_rate, 0, 768_000) || !is_int_in(channels, 0, MAX_CHANNELS as i32) {
            return false;
        }
        let glide_alpha = input[OFF_GLIDE_ALPHA];
        let release_alpha = input[OFF_RELEASE_ALPHA];
        let linear_gain = input[OFF_LINEAR_GAIN];
        let limiter_gain = input[OFF_LIMITER_GAIN];
        if !is_finite_in(glide_alpha, 0.0, 1.0)
            || !is_finite_in(release_alpha, 0.0, 1.0)
            || !is_finite_in(linear_gain, 0.0, 16.0)
            || !is_finite_in(limiter_gain, 0.0, 1.0)
        {
            return false;
        }
        let applied = match input[OFF_APPLIED_FLAG] {
            0.0 => None,
            1.0 => {
                let mut flags = [false; 4];
                for (i, flag) in flags.iter_mut().enumerate() {
                    match input[OFF_SETTINGS + i] {
                        0.0 => *flag = false,
                        1.0 => *flag = true,
                        _ => return false,
                    }
                }
                let mut ints = [0i32; 13];
                for (i, v) in ints.iter_mut().enumerate() {
                    let raw = input[OFF_SETTINGS + 4 + i];
                    if !is_int_in(raw, -100_000, 100_000) {
                        return false;
                    }
                    *v = raw as i32;
                }
                let mut bands = [0i32; BAND_COUNT];
                bands.copy_from_slice(&ints[3..3 + BAND_COUNT]);
                Some(AudioSettings {
                    equalizer_enabled: flags[0],
                    band_levels_db: bands,
                    bass_boost_enabled: flags[1],
                    bass_boost_strength: ints[0],
                    virtualizer_enabled: flags[2],
                    virtualizer_strength: ints[1],
                    loudness_enabled: flags[3],
                    loudness_gain_mb: ints[2],
                })
            }
            _ => return false,
        };
        // Params are dB / linear gains (|v| <= ~40 in practice); coefficients
        // and filter history stay small for stable biquads. Loose finite caps
        // reject garbage without rejecting any state this code can produce.
        for v in &input[OFF_TARGET..OFF_COEFFICIENTS] {
            if !is_finite_in(*v, -1_000.0, 1_000.0) {
                return false;
            }
        }
        for v in &input[OFF_COEFFICIENTS..STATE_LEN] {
            if !is_finite_in(*v, -1.0e6, 1.0e6) {
                return false;
            }
        }

        self.sample_rate = sample_rate as i32;
        self.channel_count = channels as i32;
        self.glide_alpha = glide_alpha;
        self.release_alpha = release_alpha;
        self.linear_gain = linear_gain;
        self.limiter_gain = limiter_gain;
        self.applied_settings = applied;
        self.target
            .copy_from_slice(&input[OFF_TARGET..OFF_TARGET + PARAM_COUNT]);
        self.current
            .copy_from_slice(&input[OFF_CURRENT..OFF_CURRENT + PARAM_COUNT]);
        self.coefficients
            .copy_from_slice(&input[OFF_COEFFICIENTS..OFF_COEFFICIENTS + FILTER_COUNT * 5]);
        self.state.copy_from_slice(
            &input[OFF_FILTER_STATE..OFF_FILTER_STATE + FILTER_COUNT * MAX_CHANNELS * 2],
        );
        true
    }

    fn compute_targets(&mut self, settings: &AudioSettings) {
        for b in 0..BAND_COUNT {
            let usable =
                settings.equalizer_enabled && BAND_CENTER_HZ[b] < 0.45 * self.sample_rate as f64;
            self.target[b] = if usable {
                settings.band_levels_db[b].clamp(-MAX_BAND_DB, MAX_BAND_DB) as f64
            } else {
                0.0
            };
        }
        self.target[SHELF] = if settings.bass_boost_enabled {
            settings.bass_boost_strength.clamp(0, 1000) as f64 / 1000.0 * MAX_BASS_BOOST_DB
        } else {
            0.0
        };
        let loudness_db = if settings.loudness_enabled {
            settings.loudness_gain_mb.clamp(0, 1000) as f64 / 100.0
        } else {
            0.0
        };
        self.target[GAIN] = loudness_db - self.peak_response_db();
        self.target[SIDE] = if settings.virtualizer_enabled && self.channel_count == 2 {
            settings.virtualizer_strength.clamp(0, 1000) as f64 / 1000.0 * MAX_EXTRA_SIDE_GAIN
        } else {
            0.0
        };
    }

    /// Highest boost of the target filter cascade between 20 Hz and 20 kHz,
    /// in dB (>= 0).
    fn peak_response_db(&self) -> f64 {
        if !(0..FILTER_COUNT).any(|f| self.target[f] > 0.0) {
            return 0.0; // cuts never exceed 0 dB
        }
        let mut response_coefficients = [0.0f64; FILTER_COUNT * 5];
        for f in 0..FILTER_COUNT {
            design_into(
                self.sample_rate,
                f,
                self.target[f],
                &mut response_coefficients,
                f * 5,
            );
        }
        let max_hz = 20_000.0f64.min(0.45 * self.sample_rate as f64);
        let mut peak_db = 0.0f64;
        for i in 0..RESPONSE_POINTS {
            let hz = 20.0 * (max_hz / 20.0).powf(i as f64 / (RESPONSE_POINTS - 1) as f64);
            let w = 2.0 * PI * hz / self.sample_rate as f64;
            let cos1 = w.cos();
            let sin1 = w.sin();
            let cos2 = (2.0 * w).cos();
            let sin2 = (2.0 * w).sin();
            let mut db = 0.0f64;
            for f in 0..FILTER_COUNT {
                if self.target[f] == 0.0 {
                    continue;
                }
                let o = f * 5;
                let b0 = response_coefficients[o];
                let b1 = response_coefficients[o + 1];
                let b2 = response_coefficients[o + 2];
                let a1 = response_coefficients[o + 3];
                let a2 = response_coefficients[o + 4];
                let num_re = b0 + b1 * cos1 + b2 * cos2;
                let num_im = b1 * sin1 + b2 * sin2;
                let den_re = 1.0 + a1 * cos1 + a2 * cos2;
                let den_im = a1 * sin1 + a2 * sin2;
                db += 10.0
                    * ((num_re * num_re + num_im * num_im) / (den_re * den_re + den_im * den_im))
                        .log10();
            }
            peak_db = peak_db.max(db);
        }
        peak_db
    }

    fn glide(&mut self) {
        for p in 0..PARAM_COUNT {
            let t = self.target[p];
            let c = self.current[p];
            if c == t {
                continue;
            }
            let next = if (t - c).abs() < SNAP {
                t
            } else {
                c + (t - c) * self.glide_alpha
            };
            self.current[p] = next;
            if p < FILTER_COUNT {
                self.design(p, next, p * 5);
                // A 0 dB filter is skipped; restart it from silence when it
                // comes back.
                if next == 0.0 {
                    // State is laid out with the MAX_CHANNELS stride; only
                    // the live channels of this filter are cleared, matching
                    // Kotlin's per-configure layout.
                    let channels = self.channel_count.max(0) as usize;
                    for ch in 0..channels {
                        let si = (p * MAX_CHANNELS + ch) * 2;
                        self.state[si] = 0.0;
                        self.state[si + 1] = 0.0;
                    }
                }
            } else if p == GAIN {
                self.linear_gain = db_to_linear(next);
            }
        }
    }

    fn run_filters(&mut self, samples: &mut [f64], start: usize, frames: usize, channels: usize) {
        for f in 0..FILTER_COUNT {
            if self.current[f] == 0.0 {
                continue;
            }
            let o = f * 5;
            let b0 = self.coefficients[o];
            let b1 = self.coefficients[o + 1];
            let b2 = self.coefficients[o + 2];
            let a1 = self.coefficients[o + 3];
            let a2 = self.coefficients[o + 4];
            for ch in 0..channels {
                let si = (f * MAX_CHANNELS + ch) * 2;
                let mut s1 = self.state[si];
                let mut s2 = self.state[si + 1];
                let mut i = start * channels + ch;
                for _ in 0..frames {
                    // Transposed direct form II.
                    let x = samples[i];
                    let y = b0 * x + s1;
                    s1 = b1 * x - a1 * y + s2;
                    s2 = b2 * x - a2 * y;
                    samples[i] = y;
                    i += channels;
                }
                self.state[si] = s1;
                self.state[si + 1] = s2;
            }
        }
    }

    fn run_output_stage(
        &mut self,
        samples: &mut [f64],
        start: usize,
        frames: usize,
        channels: usize,
    ) {
        let gain = self.linear_gain;
        let side_gain = 1.0 + self.current[SIDE];
        let widen = channels == 2 && side_gain != 1.0;
        let mut i = start * channels;
        for _ in 0..frames {
            if widen {
                let mid = (samples[i] + samples[i + 1]) * 0.5;
                let side = (samples[i] - samples[i + 1]) * 0.5 * side_gain;
                samples[i] = mid + side;
                samples[i + 1] = mid - side;
            }
            let mut peak = 0.0f64;
            for ch in i..i + channels {
                let v = samples[ch] * gain;
                samples[ch] = v;
                peak = peak.max(v.abs());
            }
            // Instant attack keeps every frame under the ceiling; release
            // glides back to unity.
            let required = if peak > LIMITER_CEILING {
                LIMITER_CEILING / peak
            } else {
                1.0
            };
            self.limiter_gain = if required < self.limiter_gain {
                required
            } else {
                let released =
                    self.limiter_gain + (required - self.limiter_gain) * self.release_alpha;
                if released > 0.9999 {
                    1.0
                } else {
                    released
                }
            };
            if self.limiter_gain != 1.0 {
                for ch in i..i + channels {
                    samples[ch] *= self.limiter_gain;
                }
            }
            i += channels;
        }
    }

    fn design(&mut self, f: usize, gain_db: f64, o: usize) {
        // Split the borrow: coefficients are written while sample_rate is read.
        let sample_rate = self.sample_rate;
        design_into(sample_rate, f, gain_db, &mut self.coefficients, o);
    }
}

/// RBJ cookbook biquad for filter `f` at `gain_db`, normalised by a0:
/// b0, b1, b2, a1, a2.
fn design_into(sample_rate: i32, f: usize, gain_db: f64, out: &mut [f64], o: usize) {
    if gain_db == 0.0 || sample_rate == 0 {
        out[o] = 1.0;
        out[o + 1] = 0.0;
        out[o + 2] = 0.0;
        out[o + 3] = 0.0;
        out[o + 4] = 0.0;
        return;
    }
    let a = 10.0f64.powf(gain_db / 40.0);
    if f == SHELF {
        let w0 = 2.0 * PI * BASS_SHELF_HZ / sample_rate as f64;
        let cos_w = w0.cos();
        let two_sqrt_a_alpha = 2.0 * a.sqrt() * w0.sin() / 2.0f64.sqrt(); // shelf slope S = 1
        let a0 = (a + 1.0) + (a - 1.0) * cos_w + two_sqrt_a_alpha;
        out[o] = a * ((a + 1.0) - (a - 1.0) * cos_w + two_sqrt_a_alpha) / a0;
        out[o + 1] = 2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w) / a0;
        out[o + 2] = a * ((a + 1.0) - (a - 1.0) * cos_w - two_sqrt_a_alpha) / a0;
        out[o + 3] = -2.0 * ((a - 1.0) + (a + 1.0) * cos_w) / a0;
        out[o + 4] = ((a + 1.0) + (a - 1.0) * cos_w - two_sqrt_a_alpha) / a0;
    } else {
        let w0 = 2.0 * PI * BAND_CENTER_HZ[f] / sample_rate as f64;
        let cos_w = w0.cos();
        let alpha = w0.sin() / (2.0 * BAND_Q);
        let a0 = 1.0 + alpha / a;
        out[o] = (1.0 + alpha * a) / a0;
        out[o + 1] = -2.0 * cos_w / a0;
        out[o + 2] = (1.0 - alpha * a) / a0;
        out[o + 3] = -2.0 * cos_w / a0;
        out[o + 4] = (1.0 - alpha / a) / a0;
    }
}

fn db_to_linear(db: f64) -> f64 {
    10.0f64.powf(db / 20.0)
}

fn bool_to_f64(v: bool) -> f64 {
    if v {
        1.0
    } else {
        0.0
    }
}

fn is_finite_in(v: f64, lo: f64, hi: f64) -> bool {
    v.is_finite() && v >= lo && v <= hi
}

fn is_int_in(v: f64, lo: i32, hi: i32) -> bool {
    v.is_finite() && v.fract() == 0.0 && v >= lo as f64 && v <= hi as f64
}

/// Crossfade gains `(outgoing, incoming)` for `progress` in 0..1 (clamped;
/// non-finite progress is treated as 0).
///
/// Matches the app exactly: `DualPlayerEngine.performOverlapTransition`
/// applies `utils/Envelope.kt`'s `envelope(progress, curve)` to both
/// players, `volIn = envelope(p, curveIn)`,
/// `volOut = 1 - envelope(p, curveOut)`. For a single shared curve this is
/// `(1.0 - envelope(p), envelope(p))` with:
///
/// - `0` — LINEAR: `envelope = p`
/// - `1` — S_CURVE: `envelope = (1 - cos(pi*p)) / 2` (the app default curve
///   for both directions in `TransitionSettings`)
/// - `2` — LOG: `envelope = sqrt(p)`
/// - `3` — EXP: `envelope = p * p`
/// - anything else — LINEAR
pub fn crossfade_gains(progress: f64, curve: u8) -> (f64, f64) {
    let p = if progress.is_finite() {
        progress.clamp(0.0, 1.0)
    } else {
        0.0
    };
    let envelope = match curve {
        1 => (1.0 - (PI * p).cos()) / 2.0,
        2 => p.sqrt(),
        3 => p * p,
        _ => p,
    };
    (1.0 - envelope, envelope)
}

/// Peak-per-bucket waveform, matching `LocalWaveform.kt` semantics: the
/// Kotlin decoder fills 180 bins by presentation timestamp, each bin keeping
/// the maximum absolute sample value (16-bit PCM scaled by 1/32768), with no
/// normalisation and no RMS. Here the already-decoded `samples` (full scale
/// ±1) are split proportionally into `buckets` bins (capped at 4096) and each
/// bin keeps its peak absolute value. Empty input yields zeroed buckets;
/// `buckets == 0` yields an empty vec; non-finite samples count as silence.
pub fn waveform_peaks(samples: &[f32], buckets: usize) -> Vec<f32> {
    let buckets = buckets.min(4096);
    let mut peaks = vec![0.0f32; buckets];
    if buckets == 0 || samples.is_empty() {
        return peaks;
    }
    let len = samples.len();
    for (i, sample) in samples.iter().enumerate() {
        // Proportional bin assignment, same shape as Kotlin's
        // (presentationTimeUs * bins / duration), clamped to the last bin.
        let bin = (i * buckets / len).min(buckets - 1);
        let v = sample.abs();
        if v.is_finite() && v > peaks[bin] {
            peaks[bin] = v;
        }
    }
    peaks
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sine(frames: usize, channels: usize, hz: f64, sample_rate: f64, amp: f64) -> Vec<f64> {
        let mut out = Vec::with_capacity(frames * channels);
        for n in 0..frames {
            let v = amp * (2.0 * PI * hz * n as f64 / sample_rate).sin();
            for _ in 0..channels {
                out.push(v);
            }
        }
        out
    }

    fn peak(samples: &[f64]) -> f64 {
        samples.iter().fold(0.0f64, |m, v| m.max(v.abs()))
    }

    fn rms(samples: &[f64]) -> f64 {
        (samples.iter().map(|v| v * v).sum::<f64>() / samples.len() as f64).sqrt()
    }

    #[test]
    fn bypass_is_identity_within_full_scale() {
        let mut eq = Equalizer::new();
        eq.configure(48_000, 2);
        eq.update(&AudioSettings::default());
        assert!(eq.is_bypassed());
        let input = sine(4_800, 2, 440.0, 48_000.0, 0.9);
        let mut samples = input.clone();
        eq.process(&mut samples, 4_800);
        assert_eq!(samples, input);
        assert!(eq.is_bypassed());
    }

    #[test]
    fn unconfigured_and_bad_channels_are_noop() {
        let mut eq = Equalizer::new();
        let mut samples = vec![0.5, -0.5, 2.0, -2.0];
        eq.process(&mut samples, 2);
        assert_eq!(samples, vec![0.5, -0.5, 2.0, -2.0]);

        eq.configure(48_000, 16); // over the 8-channel cap
        eq.update(&AudioSettings {
            loudness_enabled: true,
            loudness_gain_mb: 1000,
            ..Default::default()
        });
        eq.process(&mut samples, 2);
        assert_eq!(samples, vec![0.5, -0.5, 2.0, -2.0]);

        // frame_count bounded by the slice: asking for more frames than the
        // buffer holds must not panic or read past it.
        let mut eq = Equalizer::new();
        eq.configure(48_000, 2);
        eq.update(&AudioSettings {
            loudness_enabled: true,
            loudness_gain_mb: 1000,
            ..Default::default()
        });
        eq.reset();
        let mut short = vec![0.1, 0.1];
        eq.process(&mut short, usize::MAX);
        assert!(short[0] > 0.1);
    }

    #[test]
    fn band_boost_changes_signal_and_never_clips() {
        let mut bands = [0i32; 10];
        bands[5] = 15; // 1 kHz, +15 dB
        let settings = AudioSettings {
            equalizer_enabled: true,
            band_levels_db: bands,
            ..Default::default()
        };
        let mut eq = Equalizer::new();
        eq.configure(48_000, 1);
        eq.update(&settings);
        eq.reset();
        assert!(!eq.is_bypassed());

        // Loud 1 kHz sine: headroom pays for the boost, limiter caps at 1.0.
        let input = sine(48_000, 1, 1_000.0, 48_000.0, 0.99);
        let mut samples = input.clone();
        eq.process(&mut samples, 48_000);
        assert!(peak(&samples) <= 1.0, "peak {}", peak(&samples));
        assert_ne!(samples, input);

        // Relative boost: 1 kHz passes far louder than 100 Hz through the
        // same +15 dB / headroom chain.
        let mut eq2 = Equalizer::new();
        eq2.configure(48_000, 1);
        eq2.update(&settings);
        eq2.reset();
        let mut low = sine(48_000, 1, 100.0, 48_000.0, 0.5);
        eq2.process(&mut low, 48_000);
        let tail = &samples[24_000..];
        let low_tail = &low[24_000..];
        assert!(
            rms(tail) > rms(low_tail) * 2.0,
            "1k rms {} vs 100Hz rms {}",
            rms(tail),
            rms(low_tail)
        );
    }

    #[test]
    fn loudness_and_limiter_cap_at_full_scale() {
        let mut eq = Equalizer::new();
        eq.configure(48_000, 2);
        eq.update(&AudioSettings {
            loudness_enabled: true,
            loudness_gain_mb: 1000, // +10 dB
            ..Default::default()
        });
        eq.reset();
        let mut samples = sine(48_000, 2, 440.0, 48_000.0, 0.99);
        eq.process(&mut samples, 48_000);
        assert!(peak(&samples) <= 1.0, "peak {}", peak(&samples));
        assert!(peak(&samples) > 0.99); // limiter rides the ceiling
    }

    #[test]
    fn bass_shelf_and_virtualizer_do_something() {
        // Bass shelf boosts lows relative to highs.
        let bass = AudioSettings {
            bass_boost_enabled: true,
            bass_boost_strength: 1000,
            ..Default::default()
        };
        let run = |hz: f64| {
            let mut eq = Equalizer::new();
            eq.configure(48_000, 1);
            eq.update(&bass);
            eq.reset();
            let mut s = sine(48_000, 1, hz, 48_000.0, 0.5);
            eq.process(&mut s, 48_000);
            rms(&s[24_000..])
        };
        assert!(run(50.0) > run(5_000.0) * 1.5);

        // Virtualizer widens: opposite-phase stereo gets louder, mono-mid
        // content is unchanged.
        let virt = AudioSettings {
            virtualizer_enabled: true,
            virtualizer_strength: 1000,
            ..Default::default()
        };
        let mut eq = Equalizer::new();
        eq.configure(48_000, 2);
        eq.update(&virt);
        eq.reset();
        let mut side_only = Vec::new();
        for n in 0..4_800 {
            let v = 0.4 * (2.0 * PI * 440.0 * n as f64 / 48_000.0).sin();
            side_only.push(v);
            side_only.push(-v);
        }
        let before = peak(&side_only);
        eq.process(&mut side_only, 4_800);
        assert!(peak(&side_only) > before * 1.9, "side doubled");

        let mut eq = Equalizer::new();
        eq.configure(48_000, 2);
        eq.update(&virt);
        eq.reset();
        let mono = sine(4_800, 2, 440.0, 48_000.0, 0.4);
        let mut samples = mono.clone();
        eq.process(&mut samples, 4_800);
        for (a, b) in samples.iter().zip(mono.iter()) {
            assert!((a - b).abs() < 1e-12);
        }
    }

    #[test]
    fn glide_is_gradual_and_reset_jumps() {
        let loud = AudioSettings {
            loudness_enabled: true,
            loudness_gain_mb: 1000,
            ..Default::default()
        };
        // Glide: one 32-frame block after update is only part-way to +10 dB.
        let mut eq = Equalizer::new();
        eq.configure(48_000, 1);
        eq.update(&loud);
        let mut block = vec![0.1f64; 32];
        eq.process(&mut block, 32);
        assert!(block[0] > 0.1 && block[0] < 0.1 * 3.0, "glide {}", block[0]);
        // After enough blocks it settles at the target gain.
        let mut settle = vec![0.1f64; 48_000];
        eq.process(&mut settle, 48_000);
        let last = settle[settle.len() - 1];
        assert!(
            (last - 0.1 * 10.0f64.powf(0.5)).abs() < 1e-6,
            "settled {last}"
        );

        // Turning everything off glides back to bypass.
        eq.update(&AudioSettings::default());
        assert!(!eq.is_bypassed());
        let mut quiet = vec![0.1f64; 48_000];
        eq.process(&mut quiet, 48_000);
        assert!(eq.is_bypassed());

        // Reset jumps straight to target and clears filter history: output
        // after reset equals a fresh equalizer with the same settings.
        let mut bands = [0i32; 10];
        bands[2] = 12;
        bands[7] = -9;
        let settings = AudioSettings {
            equalizer_enabled: true,
            band_levels_db: bands,
            bass_boost_enabled: true,
            bass_boost_strength: 500,
            ..Default::default()
        };
        let mut used = Equalizer::new();
        used.configure(44_100, 2);
        used.update(&settings);
        let mut noise = sine(8_820, 2, 123.0, 44_100.0, 0.8);
        used.process(&mut noise, 8_820);
        used.reset();

        let mut fresh = Equalizer::new();
        fresh.configure(44_100, 2);
        fresh.update(&settings);
        fresh.reset();

        let input = sine(8_820, 2, 1_000.0, 44_100.0, 0.7);
        let mut a = input.clone();
        let mut b = input;
        used.process(&mut a, 8_820);
        fresh.process(&mut b, 8_820);
        assert_eq!(a, b);
    }

    #[test]
    fn state_round_trip_gives_identical_output() {
        assert!(STATE_LEN <= 512);
        let mut bands = [0i32; 10];
        bands[0] = 6;
        bands[5] = -4;
        bands[9] = 10;
        let settings = AudioSettings {
            equalizer_enabled: true,
            band_levels_db: bands,
            bass_boost_enabled: true,
            bass_boost_strength: 700,
            virtualizer_enabled: true,
            virtualizer_strength: 400,
            loudness_enabled: true,
            loudness_gain_mb: 300,
        };
        let mut eq = Equalizer::new();
        eq.configure(48_000, 2);
        eq.update(&settings);
        // Process a partial glide so current != target and filter state and
        // limiter are all non-trivial when serialized.
        let mut warm = sine(1_000, 2, 60.0, 48_000.0, 0.99);
        eq.process(&mut warm, 1_000);

        let mut state = [0.0f64; STATE_LEN];
        eq.write_state(&mut state);

        let mut restored = Equalizer::new();
        assert!(restored.read_state(&state));
        assert_eq!(restored.is_bypassed(), eq.is_bypassed());

        let input = sine(9_600, 2, 330.0, 48_000.0, 0.95);
        let mut a = input.clone();
        let mut b = input;
        eq.process(&mut a, 4_800);
        restored.process(&mut b, 4_800);
        assert_eq!(a, b);

        // Re-serializing the restored copy reproduces the same array.
        let mut eq2 = Equalizer::new();
        assert!(eq2.read_state(&state));
        let mut state2 = [0.0f64; STATE_LEN];
        eq2.write_state(&mut state2);
        assert_eq!(state, state2);

        // Corrupt inputs are rejected without touching the equalizer.
        let mut victim = Equalizer::new();
        victim.configure(48_000, 2);
        assert!(!victim.read_state(&state[..STATE_LEN - 1]));
        let mut bad = state;
        bad[0] = 99.0;
        assert!(!victim.read_state(&bad));
        let mut bad = state;
        bad[OFF_COEFFICIENTS] = f64::NAN;
        assert!(!victim.read_state(&bad));
        let mut bad = state;
        bad[OFF_CHANNELS] = 64.0;
        assert!(!victim.read_state(&bad));
        assert!(victim.is_bypassed());
    }

    #[test]
    fn crossfade_endpoints_and_curves() {
        for curve in 0..=3u8 {
            let (out0, in0) = crossfade_gains(0.0, curve);
            let (out1, in1) = crossfade_gains(1.0, curve);
            assert!(
                (out0 - 1.0).abs() < 1e-12 && in0.abs() < 1e-12,
                "curve {curve} start"
            );
            assert!(
                out1.abs() < 1e-12 && (in1 - 1.0).abs() < 1e-12,
                "curve {curve} end"
            );
            // Clamped outside 0..1.
            assert_eq!(crossfade_gains(-0.5, curve), crossfade_gains(0.0, curve));
            assert_eq!(crossfade_gains(1.5, curve), crossfade_gains(1.0, curve));
            // Outgoing + incoming always sum to 1 (envelope applied to both).
            for i in 0..=10 {
                let (out, inc) = crossfade_gains(i as f64 / 10.0, curve);
                assert!((out + inc - 1.0).abs() < 1e-12, "curve {curve} i {i}");
            }
        }
        // 0 = LINEAR.
        assert_eq!(crossfade_gains(0.3, 0), (0.7, 0.3));
        // 1 = S_CURVE: midpoint half/half, quarter matches (1 - cos(pi/4)) / 2.
        let (out, inc) = crossfade_gains(0.5, 1);
        assert!((out - 0.5).abs() < 1e-12 && (inc - 0.5).abs() < 1e-12);
        let (_, inc) = crossfade_gains(0.25, 1);
        assert!((inc - (1.0 - (PI / 4.0).cos()) / 2.0).abs() < 1e-12);
        // 2 = LOG: sqrt.
        let (out, inc) = crossfade_gains(0.25, 2);
        assert!((inc - 0.5).abs() < 1e-12 && (out - 0.5).abs() < 1e-12);
        // 3 = EXP: p*p.
        let (out, inc) = crossfade_gains(0.5, 3);
        assert!((inc - 0.25).abs() < 1e-12 && (out - 0.75).abs() < 1e-12);
        // Unknown curve falls back to LINEAR.
        assert_eq!(crossfade_gains(0.3, 200), crossfade_gains(0.3, 0));
        // Non-finite progress is treated as the start.
        assert_eq!(crossfade_gains(f64::NAN, 1), crossfade_gains(0.0, 1));
    }

    #[test]
    fn waveform_peaks_match_bin_semantics() {
        assert_eq!(waveform_peaks(&[], 4), vec![0.0, 0.0, 0.0, 0.0]);
        assert_eq!(waveform_peaks(&[0.5, -0.5], 0), Vec::<f32>::new());
        // Peak absolute value per proportional bin, no normalisation.
        let samples = [0.1f32, -0.9, 0.2, 0.3, -0.4, 0.05, 0.0, 0.7];
        assert_eq!(waveform_peaks(&samples, 4), vec![0.9, 0.3, 0.4, 0.7]);
        assert_eq!(waveform_peaks(&samples, 1), vec![0.9]);
        // More buckets than samples: empty bins stay zero.
        let peaks = waveform_peaks(&[0.5, -0.25], 4);
        assert_eq!(peaks, vec![0.5, 0.0, 0.25, 0.0]);
        // Bucket cap.
        assert_eq!(waveform_peaks(&samples, 100_000).len(), 4096);
        // Non-finite samples count as silence.
        assert_eq!(
            waveform_peaks(&[f32::NAN, f32::INFINITY, 0.5], 1),
            vec![0.5]
        );
    }
}
