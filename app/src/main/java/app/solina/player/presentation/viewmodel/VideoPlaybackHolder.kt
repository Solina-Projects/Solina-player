package app.solina.player.presentation.viewmodel

import android.content.Context
import android.content.Intent
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import app.solina.player.data.media.VideoSubtitleNormalizer
import app.solina.player.data.media.VideoSubtitleTreeSearcher
import app.solina.player.data.model.ExternalVideoSubtitle
import app.solina.player.data.model.VideoItem
import app.solina.player.data.model.VideoPlaybackSettings
import app.solina.player.data.model.VideoProgressEntry
import app.solina.player.data.preferences.LastPlaybackKind
import app.solina.player.data.preferences.UserPreferencesRepository
import app.solina.player.data.repository.VideoRepository
import app.solina.player.data.service.VideoPlaybackService
import app.solina.player.utils.ExternalUriResolver
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

data class VideoPlaybackError(
    val uri: String,
    val message: String,
    val canRetrySoftware: Boolean,
    /** Sender app gave no read grant for this URI (e.g. Telegram Plus FileProvider). */
    val isPermissionDenied: Boolean = false
)

/**
 * App-scoped owner of the video ExoPlayer, queue, sleep timer, A-B repeat,
 * decoder telemetry, error recovery, and background MediaSessionService lifecycle.
 */
@OptIn(UnstableApi::class)
@Singleton
class VideoPlaybackHolder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val videoRepository: VideoRepository,
    private val userPreferencesRepository: UserPreferencesRepository
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Records video as the last-used playback surface. Called when playback
     * is requested/starts and when the queue advances, not merely when a
     * resume position happens to be saved.
     */
    private fun markVideoAsLastPlayed() {
        scope.launch {
            userPreferencesRepository.markLastPlaybackKind(LastPlaybackKind.VIDEO)
        }
    }

    private var exoPlayer: ExoPlayer? = null
    private var playerDecoderMode: String? = null
    private var activeVideoDecoderName: String? = null

    /** The live player, or null before the first video is played. */
    val playerOrNull: ExoPlayer?
        get() = exoPlayer

    private val _player = MutableStateFlow<ExoPlayer?>(null)
    val player: StateFlow<ExoPlayer?> = _player.asStateFlow()

    private val _currentVideo = MutableStateFlow<VideoItem?>(null)
    val currentVideo: StateFlow<VideoItem?> = _currentVideo.asStateFlow()

    private val _queueUris = MutableStateFlow<List<String>>(emptyList())
    val queueUris: StateFlow<List<String>> = _queueUris.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _tracks = MutableStateFlow<Tracks?>(null)
    val tracks: StateFlow<Tracks?> = _tracks.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(1f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    private val _decoderMode = MutableStateFlow("auto")
    private val _resumeBehaviour = MutableStateFlow("always")
    private val _backgroundPlaybackEnabled = MutableStateFlow(false)
    val backgroundPlaybackEnabled: StateFlow<Boolean> = _backgroundPlaybackEnabled.asStateFlow()

    private val _volume = MutableStateFlow(1f)
    val volume: StateFlow<Float> = _volume.asStateFlow()

    /** Real displayed video size (pixel ratio and rotation applied), for PiP aspect ratio. */
    private val _displaySize = MutableStateFlow<Pair<Int, Int>?>(null)
    val displaySize: StateFlow<Pair<Int, Int>?> = _displaySize.asStateFlow()

    private val _boostDb = MutableStateFlow(0)
    val boostDb: StateFlow<Int> = _boostDb.asStateFlow()
    private var loudnessEnhancer: android.media.audiofx.LoudnessEnhancer? = null
    private var enhancerSessionId = C.AUDIO_SESSION_ID_UNSET

    private val _decoderBadge = MutableStateFlow("HW")
    val decoderBadge: StateFlow<String> = _decoderBadge.asStateFlow()

    private val _playbackError = MutableStateFlow<VideoPlaybackError?>(null)
    val playbackError: StateFlow<VideoPlaybackError?> = _playbackError.asStateFlow()

    // Holder-owned playback modes (survive leaving/reopening VideoPlayerScreen via mini bar).
    private val _shuffleEnabled = MutableStateFlow(false)
    val shuffleEnabled: StateFlow<Boolean> = _shuffleEnabled.asStateFlow()

    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF)
    val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()
    private var preMuteVolume = 1f

    // A-B Repeat
    private val _aPointMs = MutableStateFlow(-1L)
    val aPointMs: StateFlow<Long> = _aPointMs.asStateFlow()
    private val _bPointMs = MutableStateFlow(-1L)
    val bPointMs: StateFlow<Long> = _bPointMs.asStateFlow()
    private var abRepeatJob: Job? = null
    private var abMessage: androidx.media3.exoplayer.PlayerMessage? = null

    // Sleep timer (lives in holder so background playback sleep timer continues ticking).
    private val _sleepTimerMinutes = MutableStateFlow(0)
    val sleepTimerMinutes: StateFlow<Int> = _sleepTimerMinutes.asStateFlow()
    private val _sleepTimerRemainingSeconds = MutableStateFlow(0)
    val sleepTimerRemainingSeconds: StateFlow<Int> = _sleepTimerRemainingSeconds.asStateFlow()
    private var sleepJob: Job? = null
    private var sleepTickJob: Job? = null

    // Resume prompt for "ask" resume behaviour.
    private var promptUri: String? = null
    private val _pendingResumePromptMs = MutableStateFlow<Long?>(null)
    val pendingResumePromptMs: StateFlow<Long?> = _pendingResumePromptMs.asStateFlow()

    private val progressMap = MutableStateFlow<Map<String, VideoProgressEntry>>(emptyMap())
    val progress = progressMap.asStateFlow()

    // Per-video playback choices (subtitle / audio track, speed, gesture
    // brightness) remembered across sessions and restored when a video
    // (re)opens — from the mini player, Home, or the player itself.
    private val playbackSettingsMap =
        MutableStateFlow<Map<String, VideoPlaybackSettings>>(emptyMap())
    val choices = playbackSettingsMap.asStateFlow()

    // Gesture-set screen brightness for the current video (0.05..1).
    private val _gestureBrightness = MutableStateFlow<Float?>(null)
    val gestureBrightness: StateFlow<Float?> = _gestureBrightness.asStateFlow()

    /** URI of the video whose saved track selections were last restored. */
    private var restoredSettingsUri: String? = null
    private var restoredSubtitleApplied = false
    private var restoredAudioApplied = false

    /** Subtitle delay (+ = later) for the current video, reset on every new video. */
    private val _subtitleDelayMs = MutableStateFlow(0L)
    val subtitleDelayMs: StateFlow<Long> = _subtitleDelayMs.asStateFlow()

    private val externalSubtitles =
        MutableStateFlow<Map<String, ExternalVideoSubtitle>>(emptyMap())

    private fun isSoftwareCodecName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val lower = name.lowercase()
        return lower.startsWith("omx.google.") ||
            lower.startsWith("c2.android.") ||
            lower.contains("ffmpeg") ||
            lower.contains("sw")
    }

    private fun computeDecoderBadge() {
        val activeName = activeVideoDecoderName
        if (!activeName.isNullOrBlank()) {
            _decoderBadge.value = if (isSoftwareCodecName(activeName)) "SW" else "HW"
            return
        }
        if (playerDecoderMode == "software") {
            _decoderBadge.value = "SW"
            return
        }
        val format = exoPlayer?.videoFormat
        if (format == null) {
            _decoderBadge.value = "HW"
            return
        }
        _decoderBadge.value = runCatching {
            val mime = format.sampleMimeType ?: return@runCatching "HW"
            val mediaFormat = MediaFormat.createVideoFormat(
                mime,
                format.width.takeIf { it > 0 } ?: 1280,
                format.height.takeIf { it > 0 } ?: 720
            )
            val codecName = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .findDecoderForFormat(mediaFormat)
            when {
                codecName == null -> "SW"
                isSoftwareCodecName(codecName) -> "SW"
                else -> "HW"
            }
        }.getOrElse { "HW" }
    }

    private var pollJob: Job? = null

    /** URI already auto-retried with the software decoder (so we never loop). */
    private var autoRetriedSoftwareUri: String? = null

    private val analyticsListener = object : AnalyticsListener {
        override fun onAudioSessionIdChanged(eventTime: AnalyticsListener.EventTime, audioSessionId: Int) {
            applyBoost()
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            activeVideoDecoderName = decoderName
            computeDecoderBadge()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            _isLoading.value = playbackState == Player.STATE_BUFFERING
            _isPlaying.value = exoPlayer?.isPlaying == true
            if (playbackState == Player.STATE_READY) {
                _playbackError.value = null
            }
            if (playbackState == Player.STATE_ENDED) {
                _currentVideo.value?.let { finished ->
                    scope.launch {
                        userPreferencesRepository.saveVideoProgress(
                            uri = finished.contentUriString,
                            positionMs = 0L,
                            durationMs = finished.durationMs
                        )
                    }
                }
                stopBackgroundService()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _isPlaying.value = isPlaying
            if (isPlaying) {
                markVideoAsLastPlayed()
                startPolling()
                if (_backgroundPlaybackEnabled.value) {
                    startBackgroundServiceIfNeeded()
                }
            } else {
                stopPolling()
                exoPlayer?.let { p ->
                    _positionMs.value = p.currentPosition
                    _durationMs.value = p.duration.coerceAtLeast(0L)
                }
                saveResumePosition()
            }
        }

        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
            if (videoSize.width <= 0 || videoSize.height <= 0) return
            val w = (videoSize.width * videoSize.pixelWidthHeightRatio).toInt().coerceAtLeast(1)
            val h = videoSize.height
            val rotated = videoSize.unappliedRotationDegrees % 180 != 0
            _displaySize.value = if (rotated) h to w else w to h
        }

        override fun onTracksChanged(tracks: Tracks) {
            _tracks.value = tracks
            computeDecoderBadge()
            applySavedTrackSelections()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val uri = mediaItem?.localConfiguration?.uri?.toString() ?: return
            // Queue auto-advance/skip can change the item without an
            // isPlaying transition; it is still the newest playback.
            if (exoPlayer?.isPlaying == true) markVideoAsLastPlayed()
            // A video that finished on its own and moved to the next queue item must
            // not stay "half-watched": clear its saved progress (position 0 removes it).
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                _currentVideo.value?.takeIf { it.contentUriString != uri }?.let { finished ->
                    scope.launch {
                        userPreferencesRepository.saveVideoProgress(
                            uri = finished.contentUriString,
                            positionMs = 0L,
                            durationMs = finished.durationMs
                        )
                    }
                }
            }
            if (autoRetriedSoftwareUri != uri) autoRetriedSoftwareUri = null
            if (uri != _currentVideo.value?.contentUriString) _subtitleDelayMs.value = 0L
            activeVideoDecoderName = null
            _playbackError.value = null
            _positionMs.value = 0L
            _durationMs.value = 0L
            clearABRepeat()
            if (uri != promptUri) _pendingResumePromptMs.value = null
            scope.launch {
                val video = videoRepository.getVideoByContentUri(uri)
                if (exoPlayer?.currentMediaItem?.localConfiguration?.uri?.toString() != uri) return@launch
                _currentVideo.value = video
                if (video != null) {
                    restoreSavedSettingsFor(video.contentUriString)
                    maybeAutoLoadSidecarSubtitle(video)
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val uri = _currentVideo.value?.contentUriString
                ?: exoPlayer?.currentMediaItem?.localConfiguration?.uri?.toString()
                ?: ""
            _isLoading.value = false
            _isPlaying.value = false
            stopPolling()
            val message = error.cause?.localizedMessage?.takeIf { it.isNotBlank() }
                ?: error.localizedMessage
                ?: error.errorCodeName
            val canRetrySw = playerDecoderMode != "software"
            Timber.tag("VideoPlaybackHolder").e(error, "Video playback error for %s", uri)
            // Decoder failures: transparently retry once with the software decoder
            // instead of showing a raw technical error.
            val isDecoderError = error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
            if (isDecoderError && canRetrySw && uri.isNotBlank() && autoRetriedSoftwareUri != uri) {
                autoRetriedSoftwareUri = uri
                // Post (non-immediate) so the player is not released inside its own callback.
                scope.launch(Dispatchers.Main) { retryWithSoftwareDecoder() }
                return
            }
            val permissionDenied = ExternalUriResolver.isPermissionDeniedError(error) ||
                ExternalUriResolver.isPermissionDeniedMessage(message)
            _playbackError.value = VideoPlaybackError(
                uri = uri,
                message = message,
                // A software decoder cannot fix a missing URI read grant.
                canRetrySoftware = canRetrySw && !permissionDenied,
                isPermissionDenied = permissionDenied
            )
        }
    }

    init {
        scope.launch {
            _playbackSpeed.value = userPreferencesRepository.videoPlaybackSpeedFlow.first()
            _volume.value = userPreferencesRepository.videoVolumeFlow.first()
        }
        scope.launch {
            userPreferencesRepository.videoDecoderModeFlow.collect { _decoderMode.value = it }
        }
        scope.launch {
            userPreferencesRepository.videoResumeBehaviourFlow.collect { _resumeBehaviour.value = it }
        }
        scope.launch {
            userPreferencesRepository.videoBackgroundPlaybackFlow.collect { enabled ->
                _backgroundPlaybackEnabled.value = enabled
                if (enabled && exoPlayer?.isPlaying == true) {
                    startBackgroundServiceIfNeeded()
                } else if (!enabled) {
                    stopBackgroundService()
                }
            }
        }
        scope.launch {
            userPreferencesRepository.videoProgressMapFlow.collect { map ->
                progressMap.value = map
            }
        }
        scope.launch {
            userPreferencesRepository.videoPlaybackSettingsMapFlow.collect { map ->
                playbackSettingsMap.value = map
            }
        }
        scope.launch {
            externalSubtitles.value = userPreferencesRepository
                .videoExternalSubtitlesFlow.first()
                .associateBy { it.videoUri }
        }
    }

    private fun buildMediaItem(contentUriString: String, titleHint: String? = null): MediaItem {
        val builder = MediaItem.Builder().setUri(Uri.parse(contentUriString))
        val title = titleHint ?: _currentVideo.value?.takeIf { it.contentUriString == contentUriString }?.displayTitle
        if (!title.isNullOrBlank()) {
            builder.setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .build()
            )
        }
        externalSubtitles.value[contentUriString]?.let { external ->
            builder.setSubtitleConfigurations(
                listOf(
                    MediaItem.SubtitleConfiguration.Builder(
                        VideoSubtitleNormalizer.prepare(
                            context = context,
                            source = Uri.parse(external.subUri),
                            mimeType = external.mimeType,
                            delayMs = _subtitleDelayMs.value
                        )
                    )
                        .setMimeType(external.mimeType)
                        .setLanguage(C.LANGUAGE_UNDETERMINED)
                        .setLabel(external.label)
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build()
                )
            )
        }
        return builder.build()
    }

    /**
     * Best-effort auto-discovery of a sidecar subtitle (.srt / .vtt / .ass / .ssa)
     * matching the video filename in the same local directory when no manual external
     * subtitle has been set for this video.
     */
    private suspend fun maybeAutoLoadSidecarSubtitle(video: VideoItem) {
        if (externalSubtitles.value.containsKey(video.contentUriString)) return
        val videoPath = video.path ?: return
        val treeUriString = userPreferencesRepository.videoSubtitleTreeUriFlow.first()
        val sidecar = withContext(Dispatchers.IO) {
            val suffixesForTree = listOf("", ".fa", ".fas", ".per", ".persian", ".en", ".eng")
            val extensionsForTree = listOf(
                "srt" to MimeTypes.APPLICATION_SUBRIP,
                "vtt" to MimeTypes.TEXT_VTT,
                "ass" to MimeTypes.TEXT_SSA,
                "ssa" to MimeTypes.TEXT_SSA
            )
            runCatching {
                val file = File(videoPath)
                val parent = file.parentFile ?: return@runCatching null
                val stem = file.nameWithoutExtension
                if (stem.isBlank()) return@runCatching null
                val extensions = listOf(
                    "srt" to MimeTypes.APPLICATION_SUBRIP,
                    "vtt" to MimeTypes.TEXT_VTT,
                    "ass" to MimeTypes.TEXT_SSA,
                    "ssa" to MimeTypes.TEXT_SSA
                )
                // Plain "name.srt" first, then language-tagged variants ("name.fa.srt", ...).
                val suffixes = listOf("", ".fa", ".fas", ".per", ".persian", ".en", ".eng")
                for (suffix in suffixes) {
                    for ((ext, mime) in extensions) {
                        val candidate = File(parent, "$stem$suffix.$ext")
                        if (candidate.exists() && candidate.isFile && candidate.canRead()) {
                            return@runCatching Triple(Uri.fromFile(candidate), candidate.name, mime)
                        }
                    }
                }
                null
            }.getOrNull() ?: runCatching {
                // Android 11+: plain File access to .srt is blocked, so fall back to the
                // folder the user granted through the Storage Access Framework.
                val tree = treeUriString?.let(Uri::parse) ?: return@runCatching null
                val stem = File(videoPath).nameWithoutExtension.takeIf { it.isNotBlank() }
                    ?: return@runCatching null
                val names = suffixesForTree.flatMap { suffix ->
                    extensionsForTree.map { (ext, _) -> "$stem$suffix.$ext" }
                }
                val found = VideoSubtitleTreeSearcher.find(context, tree, names) ?: return@runCatching null
                val foundName = found.lastPathSegment?.substringAfterLast('/') ?: names.first()
                val mime = extensionsForTree.firstOrNull { (ext, _) -> foundName.endsWith(".$ext", ignoreCase = true) }
                    ?.second ?: MimeTypes.APPLICATION_SUBRIP
                Triple(found, foundName, mime)
            }.getOrNull()
        } ?: return

        val player = exoPlayer ?: return
        val currentUri = player.currentMediaItem?.localConfiguration?.uri?.toString()
        if (currentUri != video.contentUriString) return
        val (subUri, label, mime) = sidecar
        val entry = ExternalVideoSubtitle(
            videoUri = video.contentUriString,
            subUri = subUri.toString(),
            label = label,
            mimeType = mime
        )
        externalSubtitles.value = externalSubtitles.value + (video.contentUriString to entry)
        val pos = player.currentPosition
        val wasPlaying = player.isPlaying
        val idx = player.currentMediaItemIndex
        if (idx >= 0 && idx < player.mediaItemCount) {
            player.replaceMediaItem(idx, buildMediaItem(video.contentUriString, video.displayTitle))
            player.seekTo(pos)
            if (wasPlaying) player.play() else player.pause()
        }
    }

    /**
     * Attach an external subtitle file (.srt / .vtt / .ass / .ssa) to the playing video
     * while preserving its play/pause state and current position.
     */
    fun attachExternalSubtitle(subUri: Uri, label: String, mimeType: String): String {
        val player = exoPlayer ?: return label
        val videoUri = _currentVideo.value?.contentUriString ?: return label
        val entry = ExternalVideoSubtitle(
            videoUri = videoUri,
            subUri = subUri.toString(),
            label = label,
            mimeType = mimeType
        )
        externalSubtitles.value = externalSubtitles.value + (videoUri to entry)
        scope.launch { userPreferencesRepository.setExternalVideoSubtitle(entry) }
        val position = player.currentPosition
        val wasPlaying = player.isPlaying
        val index = player.currentMediaItemIndex
        if (index in 0 until player.mediaItemCount) {
            player.replaceMediaItem(index, buildMediaItem(videoUri))
            player.seekTo(position)
            if (wasPlaying) player.play() else player.pause()
        }
        return label
    }

    /** Rebuilds the current media item (new subtitle / delay) keeping position and play state. */
    private fun reapplyCurrentMediaItem() {
        val player = exoPlayer ?: return
        val uri = _currentVideo.value?.contentUriString ?: return
        val position = player.currentPosition
        val wasPlaying = player.isPlaying
        val index = player.currentMediaItemIndex
        if (index in 0 until player.mediaItemCount) {
            player.replaceMediaItem(index, buildMediaItem(uri))
            player.seekTo(position)
            if (wasPlaying) player.play() else player.pause()
        }
    }

    /** Shifts the active external subtitle by [delayMs] (clamped to +-60 s). */
    fun setSubtitleDelay(delayMs: Long) {
        val videoUri = _currentVideo.value?.contentUriString ?: return
        if (!externalSubtitles.value.containsKey(videoUri)) return
        _subtitleDelayMs.value = delayMs.coerceIn(-60_000L, 60_000L)
        scope.launch {
            withContext(Dispatchers.IO) {
                externalSubtitles.value[videoUri]?.let {
                    VideoSubtitleNormalizer.prepare(context, Uri.parse(it.subUri), it.mimeType, _subtitleDelayMs.value)
                }
            }
            reapplyCurrentMediaItem()
        }
    }

    fun hasExternalSubtitle(): Boolean =
        _currentVideo.value?.contentUriString?.let { externalSubtitles.value.containsKey(it) } == true

    private fun computeStartPositionFor(
        contentUriString: String,
        explicitStartPositionMs: Long
    ): Long {
        if (_resumeBehaviour.value == "start_over") {
            _pendingResumePromptMs.value = null
            return 0L
        }
        val savedPos = if (explicitStartPositionMs > 0L) {
            explicitStartPositionMs
        } else {
            progressMap.value[contentUriString]?.positionMs ?: 0L
        }
        if (_resumeBehaviour.value == "ask" && savedPos > 10_000L) {
            promptUri = contentUriString
            _pendingResumePromptMs.value = savedPos
            return 0L
        }
        _pendingResumePromptMs.value = null
        return savedPos
    }

    fun acceptResumePrompt() {
        val target = _pendingResumePromptMs.value ?: return
        _pendingResumePromptMs.value = null
        seekTo(target)
    }

    fun dismissResumePrompt() {
        _pendingResumePromptMs.value = null
    }

    fun restartFromBeginning() {
        _pendingResumePromptMs.value = null
        seekTo(0L)
    }

    // ---- Per-video playback choices: save + restore ----

    /**
     * Apply the remembered speed and gesture brightness for [uri]. Track
     * selections are applied separately in [applySavedTrackSelections] once
     * the tracks for the video are known. A video with no saved choices
     * keeps the global speed and no brightness override.
     */
    private fun restoreSavedSettingsFor(uri: String) {
        val settings = playbackSettingsMap.value[uri]
        settings?.speed?.let { saved ->
            _playbackSpeed.value = saved.coerceIn(0.1f, 4f)
            exoPlayer?.setPlaybackSpeed(_playbackSpeed.value)
        }
        _gestureBrightness.value = settings?.brightness
    }

    /**
     * Re-apply the remembered subtitle / audio track for the current video
     * once its tracks are known. Runs on every tracks change but applies at
     * most once per video; a label that is not among the current tracks yet
     * (e.g. a sidecar subtitle still loading) is retried on the next
     * tracks change instead of being dropped.
     */
    private fun applySavedTrackSelections() {
        val player = exoPlayer ?: return
        val video = _currentVideo.value ?: return
        val settings = playbackSettingsMap.value[video.contentUriString] ?: return
        if (restoredSettingsUri != video.contentUriString) {
            restoredSettingsUri = video.contentUriString
            restoredSubtitleApplied = false
            restoredAudioApplied = false
        }
        if (!restoredSubtitleApplied) {
            val label = settings.subtitleLabel
            when {
                label == null -> restoredSubtitleApplied = true // never chosen: default stands
                label.isEmpty() -> {
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                    restoredSubtitleApplied = true
                }
                else -> {
                    val group = findTrackGroup(
                        player.currentTracks.groups
                            .filter { it.type == C.TRACK_TYPE_TEXT },
                        label,
                        "Subtitle"
                    )
                    if (group != null) {
                        val override = TrackSelectionOverride(group.mediaTrackGroup, 0)
                        player.trackSelectionParameters = player.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(override)
                            .build()
                        restoredSubtitleApplied = true
                    }
                }
            }
        }
        if (!restoredAudioApplied) {
            val label = settings.audioLabel
            if (label == null) {
                restoredAudioApplied = true // never chosen: default stands
            } else {
                val group = findTrackGroup(
                    player.currentTracks.groups
                        .filter { it.type == C.TRACK_TYPE_AUDIO },
                    label,
                    "Track"
                )
                if (group != null) {
                    val override = TrackSelectionOverride(group.mediaTrackGroup, 0)
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .setOverrideForType(override)
                        .build()
                    restoredAudioApplied = true
                }
            }
        }
    }

    /**
     * Find a track group by the label the UI shows for it — the same label
     * computation as the player ViewModel (format label, else language,
     * else "Prefix N" within the filtered list).
     */
    private fun findTrackGroup(
        groups: List<Tracks.Group>,
        label: String,
        fallbackPrefix: String
    ): Tracks.Group? = groups.withIndex().firstOrNull { (index, group) ->
        val format = group.mediaTrackGroup.getFormat(0)
        val computed = format.label?.takeIf { it.isNotBlank() }
            ?: format.language?.takeIf { it.isNotBlank() }
            ?: "$fallbackPrefix ${index + 1}"
        computed == label
    }?.value

    /** Remember the subtitle choice for the current video (`null` = off). */
    fun saveSubtitleChoice(label: String?) {
        val uri = _currentVideo.value?.contentUriString ?: return
        scope.launch { userPreferencesRepository.saveVideoSubtitleChoice(uri, label) }
    }

    /** Remember the audio track choice for the current video. */
    fun saveAudioChoice(label: String) {
        val uri = _currentVideo.value?.contentUriString ?: return
        scope.launch { userPreferencesRepository.saveVideoAudioChoice(uri, label) }
    }

    /** Remember the gesture-set screen brightness for the current video. */
    fun setGestureBrightness(fraction: Float) {
        val clamped = fraction.coerceIn(0.05f, 1f)
        _gestureBrightness.value = clamped
        val uri = _currentVideo.value?.contentUriString ?: return
        scope.launch { userPreferencesRepository.saveVideoBrightnessChoice(uri, clamped) }
    }

    private fun buildPlayer(forceSoftware: Boolean = false): ExoPlayer {
        val effectiveMode = if (forceSoftware) "software" else _decoderMode.value
        val renderersFactory = when (effectiveMode) {
            "hardware" -> DefaultRenderersFactory(context)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            "software" -> DefaultRenderersFactory(context)
                .setMediaCodecSelector(MediaCodecSelector.PREFER_SOFTWARE)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            else -> DefaultRenderersFactory(context)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        }
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        return ExoPlayer.Builder(context)
            .setRenderersFactory(renderersFactory)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
            .apply {
                addListener(playerListener)
                addAnalyticsListener(analyticsListener)
                volume = if (_isMuted.value) 0f else _volume.value
                setPlaybackSpeed(_playbackSpeed.value)
                shuffleModeEnabled = _shuffleEnabled.value
                repeatMode = _repeatMode.value
                val deviceLanguage = java.util.Locale.getDefault().language
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setPreferredAudioLanguages(deviceLanguage)
                    .setPreferredTextLanguages(deviceLanguage, "en")
                    .setSelectUndeterminedTextLanguage(true)
                    .build()
            }
    }

    private fun ensurePlayer(forceRebuildSoftware: Boolean = false): ExoPlayer {
        val current = exoPlayer
        val targetMode = if (forceRebuildSoftware) "software" else _decoderMode.value
        if (!forceRebuildSoftware && current != null && playerDecoderMode == targetMode) {
            return current
        }
        releasePlayer()
        // The new player starts with default track selection: the saved
        // subtitle / audio choices must be re-applied when its tracks arrive.
        restoredSettingsUri = null
        restoredSubtitleApplied = false
        restoredAudioApplied = false
        val player = buildPlayer(forceSoftware = forceRebuildSoftware)
        exoPlayer = player
        _player.value = player
        _displaySize.value = null
        playerDecoderMode = targetMode
        return player
    }

    fun clearError() {
        _playbackError.value = null
    }

    fun retryCurrent() = rebuildAndResume(forceSoftware = false)

    fun retryWithSoftwareDecoder() = rebuildAndResume(forceSoftware = true)

    /**
     * Re-prepares playback at the same position, keeping the whole queue and the
     * current index (the old retry collapsed the queue to a single item).
     */
    private fun rebuildAndResume(forceSoftware: Boolean) {
        markVideoAsLastPlayed()
        val uri = _currentVideo.value?.contentUriString
            ?: _playbackError.value?.uri?.takeIf { it.isNotBlank() }
            ?: return
        val pos = _positionMs.value.takeIf { it > 0L } ?: currentPositionMs()
        val queue = _queueUris.value.takeIf { it.isNotEmpty() && uri in it } ?: listOf(uri)
        val index = queue.indexOf(uri).coerceAtLeast(0)
        _playbackError.value = null
        val p = ensurePlayer(forceRebuildSoftware = forceSoftware)
        p.setMediaItems(queue.map { buildMediaItem(it) }, index, pos.coerceAtLeast(0L))
        p.prepare()
        p.play()
        _isLoading.value = true
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            // This holder is the single periodic writer for all video surfaces.
            var lastSave = android.os.SystemClock.elapsedRealtime()
            while (isActive) {
                val p = exoPlayer ?: break
                if (!p.isPlaying) break
                _positionMs.value = p.currentPosition
                _durationMs.value = p.duration.coerceAtLeast(0L)
                _isPlaying.value = true
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastSave >= 15_000L) {
                    lastSave = now
                    saveResumePosition()
                }
                delay(if (_positionMs.subscriptionCount.value == 0) 1000L else 250L)
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    fun playBookmark(uri: String, position: Long) {
        play(uri)
        dismissResumePrompt()
        seekTo(position)
    }

    fun play(contentUriString: String, startPositionMs: Long = 0L) {
        markVideoAsLastPlayed()
        val current = exoPlayer
        _playbackError.value = null
        if (current != null && current.currentMediaItem?.localConfiguration?.uri?.toString() == contentUriString) {
            val effectiveStart = if (startPositionMs > 0L) {
                computeStartPositionFor(contentUriString, startPositionMs)
            } else 0L
            if (effectiveStart > 0 && abs(current.currentPosition - effectiveStart) > 1_000L) {
                current.seekTo(effectiveStart)
            }
            if (current.playbackState == Player.STATE_IDLE) {
                current.prepare()
            }
            restoreSavedSettingsFor(contentUriString)
            current.play()
            return
        }
        val effectiveStartPositionMs = computeStartPositionFor(contentUriString, startPositionMs)
        activeVideoDecoderName = null
        _subtitleDelayMs.value = 0L
        _queueUris.value = listOf(contentUriString)
        _positionMs.value = 0L
        _durationMs.value = 0L
        _tracks.value = null
        clearABRepeat()
        restoreSavedSettingsFor(contentUriString)
        ensurePlayer().apply {
            setMediaItem(buildMediaItem(contentUriString))
            prepare()
            if (effectiveStartPositionMs > 0) seekTo(effectiveStartPositionMs)
            setPlaybackSpeed(_playbackSpeed.value)
            volume = if (_isMuted.value) 0f else _volume.value
            play()
        }
        _isLoading.value = true
        startPolling()
        scope.launch {
            val video = videoRepository.getVideoByContentUri(contentUriString)
            if (exoPlayer?.currentMediaItem?.localConfiguration?.uri?.toString() != contentUriString) return@launch
            _currentVideo.value = video
            if (video != null) maybeAutoLoadSidecarSubtitle(video)
        }
    }

    suspend fun loadVideo(contentUriString: String) {
        val existing = _currentVideo.value
        if (existing?.contentUriString == contentUriString) return
        _currentVideo.value = videoRepository.getVideoByContentUri(contentUriString)
    }

    fun playQueue(
        contentUriStrings: List<String>,
        startIndex: Int = 0,
        startPositionMs: Long = 0L
    ) {
        if (contentUriStrings.isEmpty()) return
        if (contentUriStrings.size == 1) {
            play(contentUriStrings.first(), startPositionMs)
            return
        }
        markVideoAsLastPlayed()
        val wantedIndex = startIndex.coerceIn(0, contentUriStrings.lastIndex)
        val wantedUri = contentUriStrings[wantedIndex]
        val current = exoPlayer
        _playbackError.value = null
        if (current != null && _queueUris.value == contentUriStrings &&
            current.currentMediaItemIndex == wantedIndex
        ) {
            val effectiveStart = if (startPositionMs > 0L) {
                computeStartPositionFor(wantedUri, startPositionMs)
            } else 0L
            if (effectiveStart > 0 && abs(current.currentPosition - effectiveStart) > 1_000L) {
                current.seekTo(effectiveStart)
            }
            if (current.playbackState == Player.STATE_IDLE) {
                current.prepare()
            }
            restoreSavedSettingsFor(wantedUri)
            current.play()
            return
        }
        val effectiveStartPositionMs = computeStartPositionFor(wantedUri, startPositionMs)
        activeVideoDecoderName = null
        _subtitleDelayMs.value = 0L
        _queueUris.value = contentUriStrings
        _positionMs.value = 0L
        _durationMs.value = 0L
        _tracks.value = null
        clearABRepeat()
        restoreSavedSettingsFor(wantedUri)
        ensurePlayer().apply {
            setMediaItems(
                contentUriStrings.map { buildMediaItem(it) },
                wantedIndex,
                effectiveStartPositionMs.coerceAtLeast(0L)
            )
            prepare()
            setPlaybackSpeed(_playbackSpeed.value)
            volume = if (_isMuted.value) 0f else _volume.value
            play()
        }
        _isLoading.value = true
        startPolling()
        scope.launch {
            val video = videoRepository.getVideoByContentUri(wantedUri)
            if (exoPlayer?.currentMediaItem?.localConfiguration?.uri?.toString() != wantedUri) return@launch
            _currentVideo.value = video
            if (video != null) maybeAutoLoadSidecarSubtitle(video)
        }
    }

    fun removeQueueItem(index: Int) {
        val player = exoPlayer ?: return
        val currentList = _queueUris.value.toMutableList()
        if (index !in currentList.indices || currentList.size <= 1) return
        if (index == player.currentMediaItemIndex) return
        currentList.removeAt(index)
        _queueUris.value = currentList
        if (index < player.mediaItemCount) {
            player.removeMediaItem(index)
        }
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        val player = exoPlayer ?: return
        val currentList = _queueUris.value.toMutableList()
        if (fromIndex !in currentList.indices || toIndex !in currentList.indices || fromIndex == toIndex) return
        val item = currentList.removeAt(fromIndex)
        currentList.add(toIndex, item)
        _queueUris.value = currentList
        if (fromIndex < player.mediaItemCount && toIndex < player.mediaItemCount) {
            player.moveMediaItem(fromIndex, toIndex)
        }
    }

    fun currentPositionMs(): Long = exoPlayer?.currentPosition ?: 0L

    fun saveResumePosition() {
        if (_pendingResumePromptMs.value != null) return
        val video = _currentVideo.value ?: return
        val position = currentPositionMs()
        val duration = video.durationMs.takeIf { it > 0L } ?: (exoPlayer?.duration ?: 0L)
        scope.launch {
            userPreferencesRepository.saveVideoProgress(
                uri = video.contentUriString,
                positionMs = position,
                durationMs = duration,
                resumeTitle = video.displayTitle
            )
        }
    }

    fun clearResumePosition() {
        scope.launch { userPreferencesRepository.clearVideoResume() }
    }

    fun setSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.1f, 4f)
        _playbackSpeed.value = clamped
        exoPlayer?.setPlaybackSpeed(clamped)
        scope.launch {
            userPreferencesRepository.setVideoPlaybackSpeed(clamped)
            _currentVideo.value?.contentUriString?.let { uri ->
                userPreferencesRepository.saveVideoSpeedChoice(uri, clamped)
            }
        }
    }

    fun setSpeedLive(speed: Float) {
        val clamped = speed.coerceIn(0.1f, 4f)
        _playbackSpeed.value = clamped
        exoPlayer?.setPlaybackSpeed(clamped)
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        _volume.value = clamped
        if (clamped > 0f && _isMuted.value) {
            _isMuted.value = false
        }
        exoPlayer?.volume = clamped
        scope.launch { userPreferencesRepository.setVideoVolume(clamped) }
    }

    fun setVolumeLive(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        _volume.value = clamped
        if (clamped > 0f && _isMuted.value) {
            _isMuted.value = false
        }
        exoPlayer?.volume = clamped
    }

    fun toggleMute() {
        if (_isMuted.value) {
            _isMuted.value = false
            setVolume(preMuteVolume.coerceAtLeast(0.1f))
        } else {
            preMuteVolume = _volume.value.coerceAtLeast(0.1f)
            _isMuted.value = true
            exoPlayer?.volume = 0f
        }
    }

    fun toggleShuffle() {
        val next = !_shuffleEnabled.value
        _shuffleEnabled.value = next
        exoPlayer?.shuffleModeEnabled = next
    }

    fun cycleRepeatMode() {
        val next = when (_repeatMode.value) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ONE
            Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }
        _repeatMode.value = next
        exoPlayer?.repeatMode = next
    }

    fun repeatRange(start: Long, end: Long) {
        val player = exoPlayer ?: return
        if (start < 0 || end <= start || (player.duration > 0 && end > player.duration)) return
        clearABRepeat()
        _aPointMs.value = start
        _bPointMs.value = end
        player.seekTo(start)
        scheduleAbLoopMessage(end)
        player.play()
    }

    fun tapABRepeat() {
        val player = exoPlayer
        if (_aPointMs.value < 0) {
            _aPointMs.value = player?.currentPosition ?: 0L
            return
        }
        if (_bPointMs.value < 0) {
            val b = player?.currentPosition ?: 0L
            if (b <= _aPointMs.value) {
                _aPointMs.value = b
                return
            }
            _bPointMs.value = b
            scheduleAbLoopMessage(b)
            return
        }
        clearABRepeat()
    }

    /**
     * Frame-accurate A-B loop: Media3 delivers the message exactly when playback
     * reaches point B (no 200 ms polling overshoot), then we jump back to A.
     */
    private fun scheduleAbLoopMessage(bMs: Long) {
        val player = exoPlayer ?: return
        abMessage?.cancel()
        abMessage = player.createMessage { _, _ ->
            val a = _aPointMs.value
            if (a >= 0L && _bPointMs.value > a) exoPlayer?.seekTo(a)
        }
            .setLooper(android.os.Looper.getMainLooper())
            .setPosition(player.currentMediaItemIndex, bMs)
            .setDeleteAfterDelivery(false)
            .send()
    }

    fun clearABRepeat() {
        abMessage?.cancel()
        abMessage = null
        abRepeatJob?.cancel()
        abRepeatJob = null
        _aPointMs.value = -1L
        _bPointMs.value = -1L
    }

    fun setSleepTimer(minutes: Int) {
        sleepJob?.cancel()
        sleepTickJob?.cancel()
        _sleepTimerMinutes.value = minutes
        if (minutes <= 0) {
            _sleepTimerRemainingSeconds.value = 0
            return
        }
        _sleepTimerRemainingSeconds.value = minutes * 60
        sleepTickJob = scope.launch {
            while (isActive && _sleepTimerRemainingSeconds.value > 0) {
                delay(1_000L)
                _sleepTimerRemainingSeconds.value =
                    (_sleepTimerRemainingSeconds.value - 1).coerceAtLeast(0)
            }
        }
        sleepJob = scope.launch {
            delay(minutes * 60_000L)
            pause()
            _sleepTimerMinutes.value = 0
            _sleepTimerRemainingSeconds.value = 0
            sleepTickJob?.cancel()
            stopBackgroundService()
        }
    }

    /** Software volume boost in dB (0 = off, up to +12) using a LoudnessEnhancer. */
    fun setBoostDb(db: Int) {
        _boostDb.value = db.coerceIn(0, 12)
        applyBoost()
    }

    private fun applyBoost() {
        val id = exoPlayer?.audioSessionId ?: return
        if (id == C.AUDIO_SESSION_ID_UNSET) return
        runCatching {
            val enhancer = loudnessEnhancer?.takeIf { enhancerSessionId == id } ?: run {
                runCatching { loudnessEnhancer?.release() }
                android.media.audiofx.LoudnessEnhancer(id).also {
                    loudnessEnhancer = it
                    enhancerSessionId = id
                }
            }
            enhancer.setTargetGain(_boostDb.value * 100)
            enhancer.enabled = _boostDb.value > 0
        }.onFailure { Timber.tag("VideoPlaybackHolder").w(it, "LoudnessEnhancer unavailable") }
    }

    /**
     * While the app is in the background with background playback on, the video track is
     * disabled so the decoder stops burning battery for frames nobody sees.
     */
    fun setVideoTrackEnabled(enabled: Boolean) {
        val player = exoPlayer ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled)
            .build()
    }

    fun startBackgroundServiceIfNeeded() {
        if (!_backgroundPlaybackEnabled.value || exoPlayer == null) return
        runCatching {
            val intent = Intent(context, VideoPlaybackService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }.onFailure { e ->
            Timber.tag("VideoPlaybackHolder").w(e, "Unable to start VideoPlaybackService")
        }
    }

    fun stopBackgroundService() {
        runCatching {
            context.stopService(Intent(context, VideoPlaybackService::class.java))
        }
    }

    fun seekTo(positionMs: Long) {
        val player = exoPlayer ?: return
        val mediaStoreDuration = _currentVideo.value?.takeIf {
            it.contentUriString == player.currentMediaItem?.localConfiguration?.uri?.toString()
        }?.durationMs ?: 0L
        val duration = maxOf(player.duration.coerceAtLeast(0L), mediaStoreDuration)
        val clamped = if (duration > 0L) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        player.seekTo(clamped)
        _positionMs.value = clamped
    }

    fun seekBy(deltaMs: Long) {
        val player = exoPlayer ?: return
        seekTo(player.currentPosition + deltaMs)
    }

    fun togglePlayPause() {
        val player = exoPlayer ?: return
        if (player.isPlaying) {
            player.pause()
        } else {
            markVideoAsLastPlayed()
            player.play()
        }
    }

    fun seekToNext() {
        val player = exoPlayer ?: return
        if (player.mediaItemCount > 1) {
            markVideoAsLastPlayed()
            player.seekToNext()
            return
        }
        // Single-video queue (opened from Home / mini player / search):
        // step to the next video in the library instead of doing nothing.
        stepToLibraryNeighbour(1)
    }

    fun seekToPrevious() {
        val player = exoPlayer ?: return
        if (player.mediaItemCount > 1) {
            markVideoAsLastPlayed()
            player.seekToPrevious()
            return
        }
        // Single-video queue: like ExoPlayer, restart the current video
        // when more than 3s in; otherwise step to the previous video in
        // the library.
        if ((player.currentPosition) > 3_000L) {
            seekTo(0L)
            return
        }
        stepToLibraryNeighbour(-1)
    }

    private fun stepToLibraryNeighbour(step: Int) {
        val currentUri = _currentVideo.value?.contentUriString ?: return
        scope.launch {
            val all = runCatching { videoRepository.getVideosOnce() }.getOrNull()
                ?: return@launch
            val index = all.indexOfFirst { it.contentUriString == currentUri }
            if (index < 0) return@launch
            val neighbour = all.getOrNull(index + step) ?: return@launch
            play(neighbour.contentUriString)
        }
    }

    fun playQueueIndex(index: Int) {
        val player = exoPlayer ?: return
        if (index in 0 until player.mediaItemCount) {
            markVideoAsLastPlayed()
            player.seekTo(index, 0L)
            player.play()
        }
    }

    suspend fun getVideoByUri(contentUriString: String): VideoItem? =
        videoRepository.getVideoByContentUri(contentUriString)

    suspend fun getVideosByUris(contentUriStrings: List<String>): List<VideoItem> =
        videoRepository.getVideosByContentUris(contentUriStrings)

    fun pause() {
        exoPlayer?.pause()
    }

    /**
     * Stop playback of [uri] and drop it from the player, releasing the file
     * so it can be deleted. No-op when another video (or nothing) is playing.
     */
    fun stopIfPlaying(uri: String) {
        if (_currentVideo.value?.contentUriString != uri) return
        exoPlayer?.let { player ->
            player.pause()
            player.stop()
            player.clearMediaItems()
        }
        _currentVideo.value = null
        _queueUris.value = emptyList()
        _isPlaying.value = false
        _positionMs.value = 0L
        _durationMs.value = 0L
        _tracks.value = null
        clearABRepeat()
        stopBackgroundService()
    }

    fun resume() {
        if (exoPlayer != null) markVideoAsLastPlayed()
        exoPlayer?.play()
    }

    fun setShuffleEnabled(enabled: Boolean) {
        _shuffleEnabled.value = enabled
        exoPlayer?.shuffleModeEnabled = enabled
    }

    fun setRepeatMode(@Player.RepeatMode mode: Int) {
        _repeatMode.value = mode
        exoPlayer?.repeatMode = mode
    }

    private fun releasePlayer() {
        _pendingResumePromptMs.value = null
        pollJob?.cancel()
        pollJob = null
        clearABRepeat()
        activeVideoDecoderName = null
        _isPlaying.value = false
        _positionMs.value = 0L
        _durationMs.value = 0L
        exoPlayer?.removeListener(playerListener)
        exoPlayer?.removeAnalyticsListener(analyticsListener)
        runCatching { loudnessEnhancer?.release() }
        loudnessEnhancer = null
        enhancerSessionId = C.AUDIO_SESSION_ID_UNSET
        exoPlayer?.release()
        exoPlayer = null
        _player.value = null
        playerDecoderMode = null
        _tracks.value = null
        stopBackgroundService()
    }
}
