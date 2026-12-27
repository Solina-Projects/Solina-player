@file:kotlin.OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package app.solina.player.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.CircularWavyProgressIndicator
import app.solina.player.presentation.components.player.MorphingPlayPauseIcon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.size.Size
import app.solina.player.R
import app.solina.player.data.model.Song
import app.solina.player.data.preferences.FloatingBarStyleNames
import app.solina.player.ui.theme.RoundedSans
import app.solina.player.utils.formatDuration
import kotlin.math.roundToLong

internal val LocalMaterialTheme = staticCompositionLocalOf<ColorScheme> { error("No ColorScheme provided") }

val MiniPlayerHeight = 64.dp

/**
 * PS Music white-card bar height (2026-12-27): cover/controls row, the
 * wavy progress bar inside the bar, and elapsed/total times under it.
 */
val PsMusicBarHeight = 124.dp

/** Collapsed height of the single music now-playing bar for [style]. */
fun floatingMusicBarHeight(style: String): Dp =
    if (style == FloatingBarStyleNames.CURRENT) MiniPlayerHeight else PsMusicBarHeight

/**
 * The live collapsed music-bar height, provided by MainActivity from the
 * appearance settings so list bottom padding follows the chosen bar style
 * instead of assuming the compact 64 dp bar.
 */
val LocalFloatingMusicBarHeight = compositionLocalOf { MiniPlayerHeight }

const val ANIMATION_DURATION_MS = 255
val MiniPlayerBottomSpacer = 8.dp

/**
 * Exact bottom space occupied by the floating playback bar (when visible),
 * the global navigation bar, the system navigation inset, their gap, and a
 * 16 dp breathing margin. MainActivity provides the live value; screens use
 * it as scroll-content bottom padding so the last row can always scroll
 * completely clear of both floating overlays.
 */
val LocalFloatingOverlayBottomClearance = compositionLocalOf {
    MiniPlayerHeight + NavBarContentHeight + MiniPlayerBottomSpacer + 16.dp
}

@Composable
fun getNavigationBarHeight(): Dp {
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    return sanitizeNavigationBarBottomInset(insets.calculateBottomPadding())
}

@Composable
internal fun MiniPlayerContentInternal(
    song: Song,
    isPlaying: Boolean,
    isOutputConnecting: Boolean,
    isPreparingPlayback: Boolean,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    canScroll: Boolean = true,
    // Appearance customisation (bug-fix round 2026-11-17, item 6):
    // the Home music bar can be resized independently; the floating
    // mini player always uses the fixed MiniPlayerHeight.
    contentHeight: Dp = MiniPlayerHeight,
    // R15 F7: true while the bar is a transparent glass pill over the
    // blurred list — title/artist then go white with a soft shadow
    // instead of the dark onPrimaryContainer colours.
    glassOn: Boolean = false
) {
    val hapticFeedback = LocalHapticFeedback.current
    val controlsEnabled = !isOutputConnecting && !isPreparingPlayback

    val previousInteraction = remember { MutableInteractionSource() }
    val playPauseInteraction = remember { MutableInteractionSource() }
    val nextInteraction = remember { MutableInteractionSource() }
    val miniPlayerIndication = remember { ripple(bounded = false) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(contentHeight)
            .padding(start = 10.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val albumArtModel = song.albumArtUriString?.takeIf { it.isNotBlank() }
        Box(contentAlignment = Alignment.Center) {
            key(song.id) {
                SmartImage(
                    model = albumArtModel,
                    contentDescription = stringResource(R.string.cd_album_art_for_title, song.title),
                    shape = CircleShape,
                    targetSize = Size(150, 150),
                    modifier = Modifier.size(44.dp)
                )
            }
            if (isOutputConnecting) {
                LoadingIndicator(
                    modifier = Modifier.size(24.dp),
                    color = LocalMaterialTheme.current.onPrimaryContainer
                )
            } else if (isPreparingPlayback) {
                CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center
        ) {
            val titleStyle = MaterialTheme.typography.titleSmall.copy(
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.2).sp,
                fontFamily = RoundedSans,
                color = if (glassOn) Color.White
                else LocalMaterialTheme.current.onPrimaryContainer,
                shadow = if (glassOn) Shadow(
                    color = Color.Black.copy(alpha = 0.45f),
                    offset = Offset(0f, 1f),
                    blurRadius = 4f
                ) else null
            )
            val artistStyle = MaterialTheme.typography.bodySmall.copy(
                fontSize = 13.sp,
                letterSpacing = 0.sp,
                fontFamily = RoundedSans,
                color = if (glassOn) Color.White.copy(alpha = 0.85f)
                else LocalMaterialTheme.current.onPrimaryContainer.copy(alpha = 0.7f),
                shadow = if (glassOn) Shadow(
                    color = Color.Black.copy(alpha = 0.45f),
                    offset = Offset(0f, 1f),
                    blurRadius = 4f
                ) else null
            )

            AutoScrollingText(
                text = when {
                    isOutputConnecting -> stringResource(R.string.mini_player_connecting_device)
                    isPreparingPlayback -> stringResource(R.string.mini_player_preparing_playback)
                    else -> song.title
                },
                style = titleStyle,
                // R15 F3: the marquee fade is drawn with BlendMode.DstIn,
                // which uses only the colour's alpha — so the solid
                // primaryContainer edge already fades correctly over a
                // transparent glass pill (no hue can leak through).
                gradientEdgeColor = LocalMaterialTheme.current.primaryContainer,
                canScroll = canScroll
            )
            AutoScrollingText(
                text = if (isPreparingPlayback) {
                    stringResource(R.string.mini_player_loading_audio)
                } else {
                    song.displayArtist.ifBlank { stringResource(R.string.unknown_artist) }
                },
                style = artistStyle,
                gradientEdgeColor = LocalMaterialTheme.current.primaryContainer,
                canScroll = canScroll
            )
        }
        // R15 F3: 12 dp gaps (was 8 dp) so the EQ bars no longer look
        // glued to the text on long titles.
        Spacer(modifier = Modifier.width(12.dp))

        // Live EQ bars (d3motion music-player / suno): four bars driven
        // by one infiniteTransition, only while actually playing.
        MiniEqBars(
            isPlaying = isPlaying && controlsEnabled,
            color = LocalMaterialTheme.current.primary
        )
        Spacer(modifier = Modifier.width(12.dp))

        // Media transport controls stay left-to-right in RTL locales.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(LocalMaterialTheme.current.onPrimary)
                        .clickable(
                            interactionSource = previousInteraction,
                            indication = miniPlayerIndication,
                            enabled = controlsEnabled
                        ) {
                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onPrevious()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipPrevious,
                        contentDescription = stringResource(R.string.previous_track),
                        tint = LocalMaterialTheme.current.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Spacer(modifier = Modifier.width(6.dp))

                val playPauseCorner by animateDpAsState(
                    targetValue = if (isPlaying) 10.dp else 18.dp,
                    animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                    label = "MiniPlayerPlayPauseCorner"
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(playPauseCorner))
                        .background(LocalMaterialTheme.current.primary)
                        .clickable(
                            interactionSource = playPauseInteraction,
                            indication = miniPlayerIndication,
                            enabled = controlsEnabled
                        ) {
                            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onPlayPause()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    MorphingPlayPauseIcon(
                        isPlaying = isPlaying,
                        tint = LocalMaterialTheme.current.onPrimary,
                        size = 20.dp
                    )
                }

                Spacer(modifier = Modifier.width(6.dp))

                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(LocalMaterialTheme.current.onPrimary)
                        .clickable(
                            interactionSource = nextInteraction,
                            indication = miniPlayerIndication,
                            enabled = controlsEnabled
                        ) { onNext() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipNext,
                        contentDescription = stringResource(R.string.next_track),
                        tint = LocalMaterialTheme.current.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

/**
 * PS Music white-card floating bar (ideas only, native implementation):
 * cover on the left, title + artist, previous, a big black rounded
 * play/pause button, next — and a wavy progress bar inside the bar
 * itself with elapsed/total times. This is the MUSIC state of the one
 * now-playing bar; the video state stays the small playing square, so
 * there is never a second now-playing card. Layout is forced LTR by
 * the caller, like every playback bar.
 */
@Composable
internal fun PsMusicMiniPlayerContent(
    song: Song,
    isPlaying: Boolean,
    isOutputConnecting: Boolean,
    isPreparingPlayback: Boolean,
    positionMs: Long,
    durationMs: Long,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val hapticFeedback = LocalHapticFeedback.current
    val controlsEnabled = !isOutputConnecting && !isPreparingPlayback
    val scheme = MaterialTheme.colorScheme
    // White card in light theme; the dark card keeps the same layout
    // with the play button inverted (white button, dark icon).
    val cardContent = scheme.onSurface
    val lightButton = scheme.surfaceContainerHighest
    val blackButton = scheme.onSurface
    val blackButtonContent = scheme.surface

    val totalMs = when {
        durationMs > 0L -> durationMs
        song.duration > 0L -> song.duration
        else -> 0L
    }
    var seekFraction by remember(song.id) { mutableFloatStateOf(-1f) }
    val progressFraction = when {
        seekFraction >= 0f -> seekFraction
        totalMs > 0L -> (positionMs.toFloat() / totalMs).coerceIn(0f, 1f)
        else -> 0f
    }
    val shownPositionMs = if (seekFraction >= 0f && totalMs > 0L) {
        (seekFraction * totalMs).roundToLong()
    } else {
        positionMs.coerceAtLeast(0L)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(PsMusicBarHeight)
            .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(contentAlignment = Alignment.Center) {
                key(song.id) {
                    SmartImage(
                        model = song.albumArtUriString?.takeIf { it.isNotBlank() },
                        contentDescription = stringResource(
                            R.string.cd_album_art_for_title,
                            song.title
                        ),
                        shape = RoundedCornerShape(16.dp),
                        targetSize = Size(200, 200),
                        modifier = Modifier.size(56.dp)
                    )
                }
                if (isOutputConnecting) {
                    LoadingIndicator(
                        modifier = Modifier.size(24.dp),
                        color = cardContent
                    )
                } else if (isPreparingPlayback) {
                    CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = when {
                        isOutputConnecting ->
                            stringResource(R.string.mini_player_connecting_device)
                        isPreparingPlayback ->
                            stringResource(R.string.mini_player_preparing_playback)
                        else -> song.title
                    },
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.2).sp,
                        fontFamily = RoundedSans,
                        color = cardContent
                    ),
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = if (isPreparingPlayback) {
                        stringResource(R.string.mini_player_loading_audio)
                    } else {
                        song.displayArtist.ifBlank { stringResource(R.string.unknown_artist) }
                    },
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 13.sp,
                        fontFamily = RoundedSans,
                        color = cardContent.copy(alpha = 0.62f)
                    ),
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(10.dp))

            // Transport controls stay left-to-right in every language.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(width = 44.dp, height = 56.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(lightButton)
                            .clickable(enabled = controlsEnabled) {
                                hapticFeedback.performHapticFeedback(
                                    HapticFeedbackType.TextHandleMove
                                )
                                onPrevious()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SkipPrevious,
                            contentDescription = stringResource(R.string.previous_track),
                            tint = cardContent,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .size(width = 68.dp, height = 56.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(blackButton)
                            .clickable(enabled = controlsEnabled) {
                                hapticFeedback.performHapticFeedback(
                                    HapticFeedbackType.TextHandleMove
                                )
                                onPlayPause()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        MorphingPlayPauseIcon(
                            isPlaying = isPlaying,
                            tint = blackButtonContent,
                            size = 28.dp
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .size(width = 44.dp, height = 56.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(lightButton)
                            .clickable(enabled = controlsEnabled) { onNext() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SkipNext,
                            contentDescription = stringResource(R.string.next_track),
                            tint = cardContent,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Wavy progress inside the bar itself, seekable like the full
        // player's seek bar (preview while dragging, commit on release).
        WavySliderExpressive(
            modifier = Modifier.fillMaxWidth(),
            value = { progressFraction },
            onValueChange = { fraction -> seekFraction = fraction.coerceIn(0f, 1f) },
            onValueCommit = { fraction ->
                if (totalMs > 0L) {
                    onSeek((fraction.coerceIn(0f, 1f) * totalMs).roundToLong())
                }
                seekFraction = -1f
            },
            enabled = controlsEnabled && totalMs > 0L,
            strokeWidth = 4.dp,
            thumbRadius = 7.dp,
            activeTrackColor = cardContent,
            inactiveTrackColor = cardContent.copy(alpha = 0.18f),
            thumbColor = cardContent,
            wavelength = 30.dp,
            isPlaying = isPlaying,
            semanticsLabel = stringResource(R.string.cd_playback_position)
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = formatDuration(shownPositionMs),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.sp,
                    fontFamily = RoundedSans,
                    color = cardContent.copy(alpha = 0.62f)
                ),
                maxLines = 1
            )
            Text(
                text = formatDuration(totalMs),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.sp,
                    fontFamily = RoundedSans,
                    color = cardContent.copy(alpha = 0.62f)
                ),
                maxLines = 1
            )
        }
    }
}
