package app.solina.player.presentation.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.DashboardCustomize
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults.topAppBarColors
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.solina.player.BuildConfig
import app.solina.player.R
import app.solina.player.data.cloud.CloudFeatures
import app.solina.player.ui.theme.RoundedSans
import app.solina.player.ui.theme.SolinaPlayerStatusBarStyle
import java.util.Calendar

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GenreGradientTopBar(
    title: String,
    startColor: Color,
    endColor: Color,
    contentColor: Color,
    scrollBehavior: TopAppBarScrollBehavior,
    onNavigationIconClick: () -> Unit,
) {
    val gradientBrush = remember(startColor, endColor) {
        Brush.verticalGradient(colors = listOf(startColor, endColor))
    }

    SolinaPlayerStatusBarStyle(color = startColor)

    LargeTopAppBar(
        scrollBehavior = scrollBehavior,
        title = {
            Text(
                modifier = Modifier.padding(start = 6.dp),
                text = title,
                color = contentColor,
                fontFamily = RoundedSans
            )
        },
        expandedHeight = 160.dp,
        modifier = Modifier.background(brush = gradientBrush),
        navigationIcon = {
            IconButton(
                modifier = Modifier.padding(start = 10.dp),
                onClick = onNavigationIconClick,
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = contentColor
                )
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.auth_cd_back),
                    tint = startColor
                )
            }
        },
        colors = topAppBarColors(
            containerColor = Color.Transparent,
            scrolledContainerColor = Color.Transparent,
            titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            navigationIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
    )
}

/**
 * Home header on the shared Music/Video header design (LibraryDesign,
 * 2026-12-30): the same gradient, 52 dp row, padding and 36 dp circular
 * tonal buttons as the Library and Video folders headers. Home keeps
 * its greeting + app-name title block; search is the one accent-filled
 * primary action, customize next, settings last — the same order as
 * Music (customize, settings) and Video (search first, settings last).
 */
@Composable
fun HomeGradientTopBar(
    onNavigationIconClick: () -> Unit,
    onMoreOptionsClick: () -> Unit,
    onBetaClick: () -> Unit,
    onStreamingClick: () -> Unit,
    onMenuClick: () -> Unit,
    onCustomizeClick: () -> Unit = {},
    onSearchClick: () -> Unit = {},
    showSearchAction: Boolean = false,
    showGreetingHeader: Boolean = true,
    showChangelogButton: Boolean = false,
    showBuildBadge: Boolean = false,
    isScrolled: Boolean = false,
) {
    SolinaPlayerStatusBarStyle(
        color = if (isScrolled) {
            MaterialTheme.colorScheme.surfaceContainer
        } else {
            MaterialTheme.colorScheme.background
        }
    )

    val greetingRes = remember {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        when (hour) {
            in 5..11 -> R.string.home_greeting_morning
            in 12..17 -> R.string.home_greeting_afternoon
            in 18..22 -> R.string.home_greeting_evening
            else -> R.string.home_greeting_night
        }
    }

    LibraryGradientHeader(
        titleContent = {
            LibraryHeaderButton(
                icon = Icons.Rounded.Menu,
                contentDescription = stringResource(R.string.sidebar_open),
                onClick = onMenuClick
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(0.dp)
            ) {
                if (showGreetingHeader) {
                    Text(
                        text = stringResource(greetingRes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontFamily = RoundedSans,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 24.sp,
                        lineHeight = 28.sp
                    ),
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (showBuildBadge) {
                FilledTonalButton(
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ),
                    onClick = onBetaClick
                ) {
                    Text(
                        text = when (BuildConfig.BUILD_TYPE) {
                            "release" -> stringResource(R.string.presentation_batch_g_topbar_build_stable)
                            "debug" -> stringResource(R.string.presentation_batch_g_topbar_build_debug)
                            else -> BuildConfig.BUILD_TYPE.replaceFirstChar { it.uppercase() }
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        },
        actions = {
            AnimatedVisibility(
                visible = showSearchAction,
                enter = fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.85f),
                exit = fadeOut(tween(150)) + scaleOut(tween(150), targetScale = 0.85f)
            ) {
                LibraryHeaderButton(
                    icon = Icons.Rounded.Search,
                    contentDescription = stringResource(R.string.cd_search_icon),
                    onClick = onSearchClick,
                    accent = true
                )
            }
            if (CloudFeatures.ENABLED) {
                LibraryHeaderButton(
                    icon = Icons.Rounded.Cloud,
                    contentDescription = stringResource(R.string.presentation_batch_g_streaming_title),
                    onClick = onStreamingClick
                )
            }
            LibraryHeaderButton(
                icon = Icons.Rounded.DashboardCustomize,
                contentDescription = stringResource(R.string.home_customize_title),
                onClick = onCustomizeClick
            )
            if (showChangelogButton) {
                LibraryHeaderButton(
                    painter = painterResource(R.drawable.round_newspaper_24),
                    contentDescription = stringResource(R.string.presentation_batch_g_topbar_cd_changelog),
                    onClick = onMoreOptionsClick
                )
            }
            LibraryHeaderButton(
                painter = painterResource(R.drawable.rounded_settings_24),
                contentDescription = stringResource(R.string.settings_top_bar_title),
                onClick = onNavigationIconClick
            )
        }
    )
}
