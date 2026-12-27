package app.solina.player.presentation.components

import app.solina.player.presentation.navigation.navigateHomeSafely
import app.solina.player.presentation.navigation.navigateToTopLevelSafely

import android.os.SystemClock
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import app.solina.player.BottomNavItem
import app.solina.player.data.preferences.NavBarStyle
import app.solina.player.presentation.components.scoped.CustomNavigationBarItem
import app.solina.player.presentation.navigation.Screen
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val NavBarContentHeight = 90.dp
internal val NavBarCompactContentHeight = 64.dp
internal val NavBarContentHeightFullWidth = NavBarContentHeight
internal val MaxNavigationBarBottomInset = 96.dp

internal fun sanitizeNavigationBarBottomInset(systemNavBarInset: Dp): Dp {
    if (!systemNavBarInset.value.isFinite()) return 0.dp
    return systemNavBarInset.coerceIn(0.dp, MaxNavigationBarBottomInset)
}

internal fun calculatePlayerSheetCollapsedTargetY(
    containerHeightPx: Float,
    collapsedContentHeightPx: Float,
    bottomMarginPx: Float,
    bottomSpacerPx: Float
): Float {
    val safeContainerHeightPx = containerHeightPx.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    val safeCollapsedContentHeightPx = collapsedContentHeightPx.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    val safeBottomMarginPx = bottomMarginPx.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    val safeBottomSpacerPx = bottomSpacerPx.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    val maxTargetY = (safeContainerHeightPx - safeCollapsedContentHeightPx).coerceAtLeast(0f)

    return (safeContainerHeightPx - safeCollapsedContentHeightPx - safeBottomMarginPx - safeBottomSpacerPx)
        .coerceIn(0f, maxTargetY)
}

internal fun resolveNavBarContentHeight(compactMode: Boolean): Dp =
    if (compactMode) NavBarCompactContentHeight else NavBarContentHeight

internal fun resolveMainScreenBottomGradientHeight(
    compactMode: Boolean,
    useNavigationRail: Boolean = false,
    // PS Music ideas: gradient follows the live bar height.
    miniPlayerHeight: Dp = MiniPlayerHeight
): Dp =
    if (useNavigationRail) {
        miniPlayerHeight + MiniPlayerBottomSpacer + 24.dp
    } else {
        resolveNavBarContentHeight(compactMode) +
            miniPlayerHeight + MiniPlayerBottomSpacer + 8.dp
    }

internal fun resolveNavBarSurfaceHeight(
    navBarStyle: String,
    systemNavBarInset: Dp,
    compactMode: Boolean
): Dp {
    val contentHeight = resolveNavBarContentHeight(compactMode)
    return if (navBarStyle == NavBarStyle.FULL_WIDTH) {
        contentHeight + systemNavBarInset
    } else {
        contentHeight
    }
}

internal fun resolveNavBarOccupiedHeight(
    systemNavBarInset: Dp,
    compactMode: Boolean,
    useNavigationRail: Boolean = false
): Dp = if (useNavigationRail) 0.dp else resolveNavBarContentHeight(compactMode) + systemNavBarInset

/**
 * Home monitor round 2 (2026-12-02): the global bar has 5 top-level tabs,
 * so a detail / sub-screen must still highlight its section's tab — an
 * exact route match alone would leave every detail screen with no selected
 * tab. [currentRoute] is the NavController destination route (a pattern,
 * e.g. "video_folder/{folderPath}"), so prefix matching works like
 * elsewhere.
 */
internal fun isGlobalNavItemSelected(currentRoute: String?, screen: Screen): Boolean {
    if (currentRoute == null) return false
    if (currentRoute == screen.route) return true
    return when (screen) {
        Screen.VideoFolders -> currentRoute == Screen.VideoLibrary.route ||
            currentRoute.startsWith("video_folder")
        Screen.Library -> currentRoute.startsWith("album_detail") ||
            currentRoute.startsWith("artist_detail") ||
            currentRoute.startsWith("genre_detail") ||
            currentRoute.startsWith("playlist_detail") ||
            currentRoute == Screen.DailyMixScreen.route ||
            currentRoute == Screen.RecentlyPlayed.route
        Screen.Settings -> currentRoute.startsWith("settings") ||
            currentRoute == Screen.AppearanceCustomization.route ||
            currentRoute == Screen.HomeCustomization.route ||
            currentRoute == Screen.MusicCustomization.route ||
            currentRoute == Screen.VideoCustomization.route ||
            currentRoute == Screen.PaletteStyle.route ||
            currentRoute == Screen.Experimental.route ||
            currentRoute == Screen.LyricsSettings.route ||
            currentRoute == Screen.ArtistSettings.route ||
            currentRoute == Screen.Equalizer.route ||
            currentRoute == Screen.DelimiterConfig.route ||
            currentRoute == Screen.WordDelimiterConfig.route ||
            currentRoute == Screen.ExcludedDirectories.route ||
            currentRoute == Screen.DeviceCapabilities.route ||
            currentRoute == Screen.Accounts.route ||
            currentRoute == Screen.About.route ||
            currentRoute == Screen.Licenses.route ||
            currentRoute == Screen.Updates.route ||
            currentRoute == Screen.EasterEgg.route ||
            currentRoute == Screen.AudioBookmarks.route ||
            currentRoute.startsWith("audio_bookmarks")
        else -> false
    }
}

@Composable
private fun PlayerInternalNavigationItemsRow(
    navController: NavHostController,
    navItems: ImmutableList<BottomNavItem>,
    currentRoute: String?,
    modifier: Modifier = Modifier,
    navBarStyle: String,
    compactMode: Boolean,
    bottomBarPadding: Dp,
    onSearchIconDoubleTap: () -> Unit
) {
    val navBarInsetPadding = sanitizeNavigationBarBottomInset(
        WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    )
    val innerRowPadding = (navBarInsetPadding - bottomBarPadding).coerceAtLeast(0.dp)
    val latestCurrentRoute by rememberUpdatedState(currentRoute)
    val latestOnSearchIconDoubleTap by rememberUpdatedState(onSearchIconDoubleTap)
    val latestNavigationEnabled by rememberUpdatedState(currentRoute != null)

    val rowModifier = if (navBarStyle == NavBarStyle.FULL_WIDTH) {
        modifier
            .fillMaxWidth()
            .padding(top = 0.dp, bottom = innerRowPadding, start = 12.dp, end = 12.dp)
    } else {
        modifier
            .padding(start = 10.dp, end = 10.dp, bottom = innerRowPadding)
            .fillMaxWidth()
    }
    // Round 2 (2026-12-02): drag the bar's pill sideways to move the
    // selection to the next / previous tab. RTL-aware: dragging left
    // moves toward the visually next tab in both directions.
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val hapticFeedback = LocalHapticFeedback.current
    val swipeThresholdPx = with(density) { 48.dp.toPx() }
    val latestNavItems by rememberUpdatedState(navItems)
    Row(
        modifier = rowModifier.pointerInput(latestNavItems, latestCurrentRoute) {
            var totalX = 0f
            detectHorizontalDragGestures(
                onDragStart = { totalX = 0f },
                onDragEnd = {
                    val items = latestNavItems
                    val route = latestCurrentRoute ?: return@detectHorizontalDragGestures
                    val currentIndex = items.indexOfFirst {
                        isGlobalNavItemSelected(route, it.screen)
                    }
                    if (currentIndex < 0) return@detectHorizontalDragGestures
                    val step = when {
                        totalX < -swipeThresholdPx ->
                            if (layoutDirection == LayoutDirection.Rtl) 1 else -1
                        totalX > swipeThresholdPx ->
                            if (layoutDirection == LayoutDirection.Rtl) -1 else 1
                        else -> return@detectHorizontalDragGestures
                    }
                    val targetIndex = (currentIndex + step).coerceIn(0, items.lastIndex)
                    if (targetIndex == currentIndex) return@detectHorizontalDragGestures
                    val target = items[targetIndex]
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (target.screen == Screen.Home) {
                        navController.navigateHomeSafely()
                    } else {
                        navController.navigateToTopLevelSafely(target.screen.route)
                    }
                },
                onHorizontalDrag = { _, dragAmount -> totalX += dragAmount }
            )
        },
        horizontalArrangement = Arrangement.SpaceAround,
        verticalAlignment = Alignment.CenterVertically
    ) {
        val scope = rememberCoroutineScope()
        var lastSearchTapTimestamp by remember { mutableStateOf(0L) }
        navItems.forEach { item ->
            val isSelected = isGlobalNavItemSelected(currentRoute, item.screen)
            val selectedColor = MaterialTheme.colorScheme.primary
            val unselectedColor = MaterialTheme.colorScheme.onSurfaceVariant
            val indicatorColorFromTheme = MaterialTheme.colorScheme.secondaryContainer

            val iconPainterResId = if (isSelected && item.selectedIconResId != null && item.selectedIconResId != 0) {
                item.selectedIconResId
            } else {
                item.iconResId
            }
            // Keyed on the resolved text so a language change rebuilds the lambdas.
            val label = stringResource(item.labelResId)
            val iconLambda: @Composable () -> Unit = remember(iconPainterResId, label) {
                {
                    Icon(
                        painter = painterResource(id = iconPainterResId),
                        contentDescription = label
                    )
                }
            }
            val selectedIconLambda: @Composable () -> Unit = remember(iconPainterResId, label) {
                {
                    Icon(
                        painter = painterResource(id = iconPainterResId),
                        contentDescription = label
                    )
                }
            }
            // Round 2 (2026-12-02): icons only — the label is shown for
            // the active tab alone (alwaysShowLabel below).
            val labelLambda: (@Composable () -> Unit)? = remember(label) {
                { Text(label) }
            }
            val onClickLambda: () -> Unit = remember(item.screen.route, navController, scope) {
                click@{
                    if (!latestNavigationEnabled) {
                        lastSearchTapTimestamp = 0L
                        return@click
                    }

                    val itemRoute = item.screen.route
                    val isSearchTab = itemRoute == Screen.Search.route
                    val isAlreadySelected = latestCurrentRoute == itemRoute

                    // Bottom-bar feedback (2026-11-16): Home must always
                    // land on the main Home page, in both the music and
                    // the video sections. The generic top-level navigation
                    // pops to the launch tab, which need not be Home.
                    if (itemRoute == Screen.Home.route) {
                        lastSearchTapTimestamp = 0L
                        if (!isAlreadySelected) {
                            navController.navigateHomeSafely()
                        }
                        return@click
                    }

                    if (isSearchTab) {
                        val now = SystemClock.elapsedRealtime()
                        val isDoubleTap = now - lastSearchTapTimestamp <= 350L
                        lastSearchTapTimestamp = now

                        if (!isAlreadySelected) {
                            if (!navController.navigateToTopLevelSafely(itemRoute)) {
                                lastSearchTapTimestamp = 0L
                                return@click
                            }
                        }

                        if (isDoubleTap) {
                            lastSearchTapTimestamp = 0L
                            if (isAlreadySelected) {
                                latestOnSearchIconDoubleTap()
                            } else {
                                scope.launch {
                                    delay(160L)
                                    latestOnSearchIconDoubleTap()
                                }
                            }
                        }
                    } else if (!isAlreadySelected) {
                        lastSearchTapTimestamp = 0L
                        navController.navigateToTopLevelSafely(itemRoute)
                    } else {
                        lastSearchTapTimestamp = 0L
                    }
                }
            }
            CustomNavigationBarItem(
                modifier = Modifier.weight(1f),
                selected = isSelected,
                onClick = onClickLambda,
                enabled = currentRoute != null,
                compactMode = compactMode,
                icon = iconLambda,
                selectedIcon = selectedIconLambda,
                label = labelLambda,
                contentDescription = label,
                alwaysShowLabel = false,
                selectedIconColor = selectedColor,
                unselectedIconColor = unselectedColor,
                selectedTextColor = selectedColor,
                unselectedTextColor = unselectedColor,
                indicatorColor = indicatorColorFromTheme
            )
        }
    }
}

@Composable
fun PlayerInternalNavigationBar(
    navController: NavHostController,
    navItems: ImmutableList<BottomNavItem>,
    currentRoute: String?,
    modifier: Modifier = Modifier,
    navBarStyle: String,
    compactMode: Boolean,
    bottomBarPadding: Dp = 0.dp,
    onSearchIconDoubleTap: () -> Unit = {}
) {
    PlayerInternalNavigationItemsRow(
        navController = navController,
        navItems = navItems,
        currentRoute = currentRoute,
        navBarStyle = navBarStyle,
        compactMode = compactMode,
        bottomBarPadding = bottomBarPadding,
        onSearchIconDoubleTap = onSearchIconDoubleTap,
        modifier = modifier
    )
}
