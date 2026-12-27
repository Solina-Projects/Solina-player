package app.solina.player.presentation.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Contrast
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.solina.player.R
import app.solina.player.data.preferences.AppLanguage
import app.solina.player.data.preferences.AppThemeMode

/**
 * PS Music settings cards (ideas only, native implementation): big
 * rounded cards with segmented controls for Appearance and App
 * language, and the keep-playing-during-camera card with its warning.
 * No existing option is removed — every language stays reachable
 * under "More languages".
 */

@Composable
private fun PsSegmentedRow(
    options: List<Triple<String, String, ImageVector?>>,
    selectedKey: String,
    onSelect: (String) -> Unit,
    selectedContainer: Color,
    selectedContent: Color,
    unselectedContainer: Color,
    unselectedContent: Color
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { (key, label, icon) ->
            val selected = key == selectedKey
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(56.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(if (selected) selectedContainer else unselectedContainer)
                    .clickable { onSelect(key) },
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    if (icon != null) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = if (selected) selectedContent else unselectedContent,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) selectedContent else unselectedContent,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun PsCardHeader(
    icon: ImageVector,
    title: String,
    description: String,
    contentColor: Color,
    iconContainer: Color,
    iconTint: Color
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(iconContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(28.dp)
            )
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = contentColor
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor.copy(alpha = 0.72f)
            )
        }
    }
}

/** Appearance card: black card, Auto / Dark / Light segmented control. */
@Composable
fun PsAppearanceCard(
    selectedMode: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    // Black card in light theme; inverseSurface flips it in dark theme
    // so the card never disappears into the background.
    val cardColor = scheme.inverseSurface
    val cardContent = scheme.inverseOnSurface
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = cardColor,
        contentColor = cardContent
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            PsCardHeader(
                icon = Icons.Outlined.Contrast,
                title = stringResource(R.string.ps_appearance_title),
                description = stringResource(R.string.ps_appearance_desc),
                contentColor = cardContent,
                iconContainer = cardContent.copy(alpha = 0.14f),
                iconTint = cardContent
            )
            Spacer(modifier = Modifier.height(18.dp))
            PsSegmentedRow(
                options = listOf(
                    Triple(
                        AppThemeMode.FOLLOW_SYSTEM,
                        stringResource(R.string.ps_theme_auto),
                        Icons.Outlined.Contrast
                    ),
                    Triple(
                        AppThemeMode.DARK,
                        stringResource(R.string.ps_theme_dark),
                        Icons.Outlined.DarkMode
                    ),
                    Triple(
                        AppThemeMode.LIGHT,
                        stringResource(R.string.ps_theme_light),
                        Icons.Outlined.LightMode
                    )
                ),
                selectedKey = selectedMode,
                onSelect = onSelect,
                selectedContainer = cardContent,
                selectedContent = cardColor,
                unselectedContainer = cardContent.copy(alpha = 0.14f),
                unselectedContent = cardContent.copy(alpha = 0.85f)
            )
        }
    }
}

/**
 * App language card: Auto / فارسی / English segmented control, with
 * every other language still available under "More languages".
 */
@Composable
fun PsLanguageCard(
    selectedTag: String,
    allOptions: Map<String, String>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, scheme.outlineVariant, RoundedCornerShape(28.dp)),
        shape = RoundedCornerShape(28.dp),
        color = scheme.surfaceContainerLowest,
        contentColor = scheme.onSurface
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            PsCardHeader(
                icon = Icons.Outlined.Language,
                title = stringResource(R.string.ps_language_title),
                description = stringResource(R.string.ps_language_desc),
                contentColor = scheme.onSurface,
                iconContainer = scheme.surfaceContainerHighest,
                iconTint = scheme.onSurface
            )
            Spacer(modifier = Modifier.height(18.dp))
            PsSegmentedRow(
                options = listOf(
                    Triple(
                        AppLanguage.SYSTEM.tag,
                        stringResource(R.string.ps_language_auto),
                        null
                    ),
                    Triple(
                        AppLanguage.PERSIAN.tag,
                        stringResource(R.string.setcat_language_persian),
                        null
                    ),
                    Triple(
                        AppLanguage.ENGLISH.tag,
                        stringResource(R.string.setcat_language_english),
                        null
                    )
                ),
                selectedKey = selectedTag,
                onSelect = onSelect,
                selectedContainer = scheme.onSurface,
                selectedContent = scheme.surface,
                unselectedContainer = scheme.surfaceContainerHighest,
                unselectedContent = scheme.onSurface.copy(alpha = 0.75f)
            )
            Spacer(modifier = Modifier.height(8.dp))
            // Nothing removed: all languages stay selectable here.
            ThemeSelectorItem(
                label = stringResource(R.string.ps_language_more),
                description = stringResource(R.string.setcat_app_language_desc),
                options = allOptions,
                selectedKey = selectedTag,
                onSelectionChanged = onSelect,
                leadingIcon = {
                    Icon(
                        Icons.Outlined.Language,
                        null,
                        tint = MaterialTheme.colorScheme.secondary
                    )
                }
            )
        }
    }
}

/**
 * Keep playing during camera card, with the warning shown next to the
 * switch: music may be recorded in the video, and some phones or
 * camera apps may still lower or mute it.
 */
@Composable
fun PsKeepPlayingDuringCameraCard(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, scheme.outlineVariant, RoundedCornerShape(28.dp)),
        shape = RoundedCornerShape(28.dp),
        color = scheme.surfaceContainerLowest,
        contentColor = scheme.onSurface
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            PsCardHeader(
                icon = Icons.Rounded.PhotoCamera,
                title = stringResource(R.string.ps_camera_title),
                description = stringResource(R.string.ps_camera_desc),
                contentColor = scheme.onSurface,
                iconContainer = scheme.surfaceContainerHighest,
                iconTint = scheme.onSurface
            )
            Spacer(modifier = Modifier.height(18.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(scheme.surfaceContainerHighest)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(
                            if (checked) R.string.label_on else R.string.label_off
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = scheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.ps_camera_warning),
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurface.copy(alpha = 0.72f)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = checked,
                    onCheckedChange = onCheckedChange,
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = Color(0xFF2FBF71),
                        checkedThumbColor = Color(0xFF0B3D24),
                        checkedBorderColor = Color.Transparent
                    )
                )
            }
        }
    }
}
