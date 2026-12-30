package app.solina.player.presentation.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.solina.player.ui.theme.LocalSolinaPlayerDarkTheme
import app.solina.player.ui.theme.RoundedSans

/**
 * Shared Music/Video library design language (UI unification, 2026-12-30).
 *
 * The Music library is the reference: gradient header with a big bold
 * title and circular tonal buttons, pill tabs, a tertiary main-action
 * pill (Shuffle) with a tonal sort circle, and segmented
 * surfaceContainerLow cards with 50 dp artwork tiles and 36 dp tonal
 * trailing circles. Video screens reuse these exact composables so the
 * two sections read as one design instead of two apps.
 */

/**
 * The one folder icon for both sections, replacing the scalloped
 * clover blob behind the music folder glyph and the bare video folder
 * glyph: a rounded-square tonal tile in the song-artwork size/radius
 * family (50 dp, 20% corner) holding a clean two-tone folder — a
 * lighter back panel with its tab, a pale sheet peeking out, and a
 * solid primary front panel. Theme tokens only, so it follows
 * light/dark and dynamic colour; [tileColor]/[backColor]/[frontColor]
 * let a caller restate the tones (e.g. the file explorer's blocked
 * folders) without forking the shape.
 */
@Composable
fun SolinaFolderIcon(
    modifier: Modifier = Modifier,
    size: Dp = 50.dp,
    contentDescription: String? = null,
    tileColor: Color? = null,
    backColor: Color? = null,
    frontColor: Color? = null
) {
    val colors = MaterialTheme.colorScheme
    val tile = tileColor ?: colors.primaryContainer
    val back = backColor ?: colors.primary.copy(alpha = 0.38f)
    val front = frontColor ?: colors.primary
    val sheet = colors.onPrimary.copy(alpha = 0.55f)
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.20f))
            .background(tile)
            .then(
                if (contentDescription != null) {
                    Modifier.semantics { this.contentDescription = contentDescription }
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(size)) {
            val w = this.size.width
            val h = this.size.height
            val radius = CornerRadius(w * 0.07f, h * 0.07f)
            // Back panel: body plus the folder tab on its top start side.
            drawRoundRect(
                color = back,
                topLeft = Offset(w * 0.18f, h * 0.34f),
                size = Size(w * 0.64f, h * 0.42f),
                cornerRadius = radius
            )
            drawRoundRect(
                color = back,
                topLeft = Offset(w * 0.18f, h * 0.27f),
                size = Size(w * 0.30f, h * 0.14f),
                cornerRadius = CornerRadius(w * 0.06f, h * 0.06f)
            )
            // Sheet peeking out between the panels.
            drawRoundRect(
                color = sheet,
                topLeft = Offset(w * 0.30f, h * 0.38f),
                size = Size(w * 0.40f, h * 0.16f),
                cornerRadius = CornerRadius(w * 0.03f, h * 0.03f)
            )
            // Front panel.
            drawRoundRect(
                color = front,
                topLeft = Offset(w * 0.18f, h * 0.46f),
                size = Size(w * 0.64f, h * 0.30f),
                cornerRadius = radius
            )
        }
    }
}

/** Circular tonal header button: 36 dp surfaceContainerHighest, primary glyph. */
@Composable
fun LibraryHeaderButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    // The one accent-filled primary action in a header (Home search):
    // primaryContainer fill instead of the tonal surface circle.
    accent: Boolean = false
) {
    FilledIconButton(
        modifier = modifier.size(36.dp),
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = if (accent) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHighest
            },
            contentColor = if (accent) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.primary
            }
        ),
        onClick = onClick
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(20.dp)
        )
    }
}

/** [LibraryHeaderButton] for drawable-painter glyphs (e.g. the settings gear). */
@Composable
fun LibraryHeaderButton(
    painter: Painter,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    FilledIconButton(
        modifier = modifier.size(36.dp),
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.primary
        ),
        onClick = onClick
    ) {
        Icon(
            painter = painter,
            contentDescription = contentDescription,
            modifier = Modifier.size(20.dp)
        )
    }
}

/**
 * The library gradient header: theme-derived gradient clipped to
 * rounded bottom corners, a 52 dp row with the big bold one-line title
 * and circular tonal actions, and an optional second row (the pill
 * tabs in Music, Name/Count in Video).
 */
@Composable
fun LibraryGradientHeader(
    title: String,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
    belowContent: (@Composable () -> Unit)? = null
) {
    LibraryGradientHeader(
        modifier = modifier,
        titleContent = {
            Text(
                text = title,
                fontFamily = RoundedSans,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.primary,
                fontSize = 34.sp, // net ~29sp after the 0.85 section font scale
                letterSpacing = 0.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        actions = actions,
        belowContent = belowContent
    )
}

@Composable
fun LibraryGradientHeader(
    modifier: Modifier = Modifier,
    titleContent: @Composable RowScope.() -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    belowContent: (@Composable () -> Unit)? = null
) {
    val dm = LocalSolinaPlayerDarkTheme.current
    val colorScheme = MaterialTheme.colorScheme
    val headerGradient = Brush.verticalGradient(
        colors = listOf(
            colorScheme.primaryContainer.copy(alpha = if (dm) 0.55f else 0.42f),
            colorScheme.secondaryContainer.copy(alpha = if (dm) 0.38f else 0.30f),
            colorScheme.surfaceContainer.copy(alpha = 0.12f)
        )
    )
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp))
            .background(headerGradient)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .height(52.dp)
                .padding(start = 16.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            titleContent()
            actions()
        }
        belowContent?.invoke()
    }
}

/**
 * The tertiary main-action pill (Music Shuffle / New, Video Play all):
 * 38 dp, fully rounded, tertiaryContainer with a soft shadow.
 */
@Composable
fun LibraryMainActionPill(
    text: String,
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(26.dp),
    iconModifier: Modifier = Modifier
) {
    FilledTonalButton(
        onClick = onClick,
        shape = shape,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer
        ),
        elevation = ButtonDefaults.buttonElevation(defaultElevation = 4.dp, pressedElevation = 6.dp),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        modifier = modifier.height(38.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                modifier = iconModifier.size(20.dp)
            )
            Text(
                text = text,
                overflow = TextOverflow.Ellipsis,
                maxLines = 1,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

/**
 * Trailing tonal circle on a library card (song heart/overflow, video
 * play/chevron): 36 dp surfaceContainerHigh with an onSurface glyph.
 * A null [onClick] renders the same circle as decoration (the chevron,
 * whose tap target is the whole card).
 */
@Composable
fun LibraryTrailingCircleButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    iconSize: Dp = 20.dp
) {
    if (onClick != null) {
        FilledIconButton(
            onClick = onClick,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface
            ),
            modifier = modifier.size(36.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                modifier = Modifier.size(iconSize)
            )
        }
    } else {
        Box(
            modifier = modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(iconSize)
            )
        }
    }
}

/**
 * A library list card: segmented [shape], surfaceContainerLow resting
 * (secondaryContainer while selected, matching the song rows), no
 * elevation. Long-press is supported for multi-selection.
 */
@Composable
fun LibraryListCard(
    shape: Shape,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = shape,
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        contentColor = if (selected) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        }
    ) {
        content()
    }
}

/**
 * A toggle in the library pill language (Video "Show folder paths"):
 * a surfaceContainerLow pill carrying the label and its switch, the
 * whole pill tappable.
 */
@Composable
fun LibraryTogglePill(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .combinedClickable(onClick = { onCheckedChange(!checked) })
            .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}

/**
 * Frame-clock animated gradient colours for the Home heroes: when the
 * current song/video changes, the card gradient cross-fades to the new
 * artwork colours over ~600 ms driven by withFrameNanos, so it still
 * animates on ROMs with animator duration scale 0.
 */
@Composable
fun rememberAnimatedGradientColors(
    target: List<Color>,
    durationMillis: Int = 600
): List<Color> {
    var displayed by remember {
        mutableStateOf(target)
    }
    LaunchedEffect(target) {
        if (displayed == target) return@LaunchedEffect
        val from = displayed
        val startNanos = withFrameNanos { it }
        while (true) {
            val frameNanos = withFrameNanos { it }
            val fraction = ((frameNanos - startNanos) / 1_000_000f / durationMillis)
                .coerceIn(0f, 1f)
            val eased = fraction * fraction * (3f - 2f * fraction)
            displayed = target.mapIndexed { index, color ->
                androidx.compose.ui.graphics.lerp(
                    from.getOrElse(index) { color },
                    color,
                    eased
                )
            }
            if (fraction >= 1f) break
        }
    }
    return displayed
}

/**
 * The one empty-state language for Home, Music and Video: a 76 dp
 * rounded-square tonal tile with the section glyph, RoundedSans title,
 * muted subtitle and an optional recovery action, same spacing
 * everywhere. Each caller keeps its own strings and recovery action;
 * distinct states (permission off, folders hidden, truly empty) stay
 * distinct, only the visual language is shared.
 */
@Composable
fun SolinaEmptyState(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    iconPainter: Painter? = null,
    compact: Boolean = false,
    action: (@Composable () -> Unit)? = null
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = if (compact) 8.dp else 28.dp,
                vertical = if (compact) 12.dp else 24.dp
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            modifier = Modifier
                .size(76.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center
        ) {
            when {
                icon != null -> Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(34.dp)
                )
                iconPainter != null -> Icon(
                    painter = iconPainter,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(34.dp)
                )
            }
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontFamily = RoundedSans,
                fontWeight = FontWeight.SemiBold,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
        action?.invoke()
    }
}

/**
 * The one loading language: skeleton song/video rows (segmented card,
 * artwork tile, two text lines) with a frame-clock shimmer pulse, plus
 * an optional localized label. Same skeleton on Home, Music and Video.
 */
@Composable
fun SolinaLoadingState(
    modifier: Modifier = Modifier,
    label: String? = null,
    rows: Int = 3
) {
    var phase by remember {
        mutableFloatStateOf(0f)
    }
    LaunchedEffect(Unit) {
        var lastNanos = withFrameNanos { it }
        while (true) {
            val frameNanos = withFrameNanos { it }
            val deltaMillis = ((frameNanos - lastNanos) / 1_000_000f).coerceIn(0f, 100f)
            lastNanos = frameNanos
            phase = (phase + deltaMillis / 1200f) % 1f
        }
    }
    val pulse = 0.5f + 0.5f * kotlin.math.sin(phase * 2f * Math.PI.toFloat())
    val skeletonColor = androidx.compose.ui.graphics.lerp(
        MaterialTheme.colorScheme.surfaceContainerHigh,
        MaterialTheme.colorScheme.surfaceContainerHighest,
        pulse
    )
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        repeat(rows) { index ->
            val shape = when {
                rows == 1 -> RoundedCornerShape(24.dp)
                index == 0 -> RoundedCornerShape(
                    topStart = 24.dp, topEnd = 24.dp,
                    bottomStart = 8.dp, bottomEnd = 8.dp
                )
                index == rows - 1 -> RoundedCornerShape(
                    topStart = 8.dp, topEnd = 8.dp,
                    bottomStart = 24.dp, bottomEnd = 24.dp
                )
                else -> RoundedCornerShape(8.dp)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(horizontal = 13.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(50.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(skeletonColor)
                )
                Spacer(Modifier.width(14.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.7f)
                            .height(16.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(skeletonColor)
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.45f)
                            .height(13.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(skeletonColor)
                    )
                }
            }
        }
        if (label != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}
