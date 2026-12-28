package app.solina.player.presentation.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.solina.player.R
import app.solina.player.data.model.SortDirection
import app.solina.player.data.model.SortOption
import app.solina.player.presentation.library.SortSheetConfig
import app.solina.player.presentation.library.SortSheetEntry
import app.solina.player.ui.theme.RoundedSans
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import racra.compose.smooth_corner_rect_library.AbsoluteSmoothCornerShape

/**
 * Sort sheet for a library list.
 *
 * [secondaryOptions] adds a second set of options for other items on the same screen, such as the
 * songs inside a folder next to its subfolders. A switcher under the title then picks which set
 * the sheet shows, labelled [primaryTargetLabel] and [secondaryTargetLabel]; it opens on the
 * secondary set when [initiallyShowSecondary] is true.
 *
 * When [onManageConfigChange] is provided, a pencil next to the title opens an edit mode where
 * each method can be enabled/disabled and moved up/down. [manageConfig] is the stored layout
 * (see SortSheetConfig); methods in [defaultDisabledMethodKeys] start in the disabled section.
 * The secondary set has its own manage config so the two targets keep separate layouts.
 * A currently-applied method that gets disabled stays applied (the direction control still
 * flips it) and simply leaves the normal list until it is re-enabled.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibrarySortBottomSheet(
    title: String,
    options: ImmutableList<SortOption>,
    selectedOption: SortOption?,
    onDismiss: () -> Unit,
    onOptionSelected: (SortOption) -> Unit,
    onDirectionToggle: (SortOption) -> Unit = onOptionSelected,
    secondaryOptions: ImmutableList<SortOption> = persistentListOf(),
    secondarySelectedOption: SortOption? = null,
    onSecondaryOptionSelected: (SortOption) -> Unit = {},
    onSecondaryDirectionToggle: (SortOption) -> Unit = onSecondaryOptionSelected,
    primaryTargetLabel: String = "",
    secondaryTargetLabel: String = "",
    initiallyShowSecondary: Boolean = false,
    showViewToggle: Boolean = false,
    viewSectionTitle: String = "View",
    viewToggleLabel: String = "Playlist View",
    viewToggleChecked: Boolean = false,
    onViewToggleChange: (Boolean) -> Unit = {},
    viewToggleContent: (@Composable () -> Unit)? = null,
    sourceToggleContent: (@Composable () -> Unit)? = null,
    extraContent: (@Composable () -> Unit)? = null,
    manageConfig: String? = null,
    onManageConfigChange: ((String?) -> Unit)? = null,
    defaultDisabledMethodKeys: Set<String> = emptySet(),
    secondaryManageConfig: String? = null,
    onSecondaryManageConfigChange: ((String?) -> Unit)? = null,
    secondaryDefaultDisabledMethodKeys: Set<String> = emptySet()
) {
    val sheetState = rememberModalSheetState(skipPartiallyExpanded = true)

    val selectedColor = MaterialTheme.colorScheme.secondaryContainer
    val unselectedColor = MaterialTheme.colorScheme.surfaceContainerLow

    val boxBackgroundColor by animateColorAsState(
        targetValue = if (viewToggleChecked) MaterialTheme.colorScheme.tertiary else unselectedColor,
        label = "boxBackgroundColorAnimation"
    )

    val boxCornerRadius by animateDpAsState(
        targetValue = if (viewToggleChecked) 18.dp else 50.dp,
        label = "boxCornerRadiusAnimation"
    )

    val hasSecondaryTarget = secondaryOptions.isNotEmpty()
    var secondaryTargetChosen by rememberSaveable { mutableStateOf(initiallyShowSecondary) }
    val showSecondaryTarget = hasSecondaryTarget && secondaryTargetChosen
    var editing by rememberSaveable { mutableStateOf(false) }
    val canManageCurrentTarget =
        if (showSecondaryTarget) onSecondaryManageConfigChange != null
        else onManageConfigChange != null

    GlassModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = { BottomSheetDefaults.DragHandle() },
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 8.dp
    ) {
        // Scrolls when edit mode or the view/source sections outgrow short screens.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 0.dp)
                .selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    fontFamily = RoundedSans,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 2.dp)
                )
                if (canManageCurrentTarget) {
                    IconButton(
                        onClick = { editing = !editing },
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(
                                if (editing) {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                }
                            )
                    ) {
                        Icon(
                            imageVector = if (editing) Icons.Rounded.Check else Icons.Rounded.Edit,
                            contentDescription = stringResource(
                                if (editing) {
                                    R.string.sort_manage_done_cd
                                } else {
                                    R.string.sort_manage_edit_cd
                                }
                            ),
                            modifier = Modifier.size(20.dp),
                            tint = if (editing) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))

            if (hasSecondaryTarget) {
                LibrarySheetSortTargetSwitcher(
                    modifier = Modifier.padding(bottom = 10.dp),
                    primaryLabel = primaryTargetLabel,
                    secondaryLabel = secondaryTargetLabel,
                    secondarySelected = showSecondaryTarget,
                    onSecondarySelectedChange = {
                        secondaryTargetChosen = it
                        editing = false
                    }
                )
            }

            AnimatedContent(
                targetState = showSecondaryTarget,
                transitionSpec = {
                    fadeIn(animationSpec = tween(durationMillis = 220, delayMillis = 90)) togetherWith
                        fadeOut(animationSpec = tween(durationMillis = 90))
                },
                label = "sortTargetSwitch"
            ) { secondary ->
                if (secondary) {
                    LibrarySheetSortSection(
                        options = secondaryOptions,
                        selectedOption = secondarySelectedOption,
                        onOptionSelected = onSecondaryOptionSelected,
                        onDirectionToggle = onSecondaryDirectionToggle,
                        selectedColor = selectedColor,
                        unselectedColor = unselectedColor,
                        editing = editing,
                        manageConfig = secondaryManageConfig,
                        onManageConfigChange = onSecondaryManageConfigChange,
                        defaultDisabledMethodKeys = secondaryDefaultDisabledMethodKeys
                    )
                } else {
                    LibrarySheetSortSection(
                        options = options,
                        selectedOption = selectedOption,
                        onOptionSelected = onOptionSelected,
                        onDirectionToggle = onDirectionToggle,
                        selectedColor = selectedColor,
                        unselectedColor = unselectedColor,
                        editing = editing,
                        manageConfig = manageConfig,
                        onManageConfigChange = onManageConfigChange,
                        defaultDisabledMethodKeys = defaultDisabledMethodKeys
                    )
                }
            }

            if (!editing && (showViewToggle || viewToggleContent != null)) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = viewSectionTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = RoundedSans,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 2.dp, top = 6.dp, bottom = 6.dp)
                )

                if (viewToggleContent != null) {
                    viewToggleContent()
                } else {
                    LibrarySheetToggleCard(
                        label = viewToggleLabel,
                        checked = viewToggleChecked,
                        boxBackgroundColor = boxBackgroundColor,
                        boxCornerRadius = boxCornerRadius,
                        onCheckedChange = onViewToggleChange
                    )
                }
            }

            if (!editing && sourceToggleContent != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.presentation_batch_g_sort_source),
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = RoundedSans,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 2.dp, top = 6.dp, bottom = 6.dp)
                )
                sourceToggleContent()
            }

            if (!editing && extraContent != null) {
                Spacer(modifier = Modifier.height(10.dp))
                extraContent()
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun LibrarySheetSortSection(
    options: ImmutableList<SortOption>,
    selectedOption: SortOption?,
    onOptionSelected: (SortOption) -> Unit,
    onDirectionToggle: (SortOption) -> Unit,
    selectedColor: Color,
    unselectedColor: Color,
    editing: Boolean = false,
    manageConfig: String? = null,
    onManageConfigChange: ((String?) -> Unit)? = null,
    defaultDisabledMethodKeys: Set<String> = emptySet(),
    modifier: Modifier = Modifier
) {
    // Local override so toggles/moves apply instantly while the stored value
    // round-trips through DataStore; UNSET means "follow the stored config".
    var localConfig by remember { mutableStateOf<String?>(UNSET_CONFIG) }
    val effectiveConfig = if (localConfig == UNSET_CONFIG) manageConfig else localConfig

    fun applyEntries(entries: List<SortSheetEntry>) {
        val encoded = SortSheetConfig.encode(entries)
        localConfig = encoded
        onManageConfigChange?.invoke(encoded)
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        @Suppress("UNCHECKED_CAST")
        val safeOptions = remember(options) {
            (options as List<SortOption?>).filterNotNull()
        }
        val resolvedSelectedOption = remember(safeOptions, selectedOption) {
            safeOptions.firstOrNull { option ->
                option.storageKey == selectedOption?.storageKey
            } ?: selectedOption ?: safeOptions.firstOrNull()
        }
        val methodOptions = remember(safeOptions) {
            safeOptions
                .map { it.methodOption() }
                .distinctBy { it.methodKey }
        }
        val entries = remember(methodOptions, effectiveConfig, defaultDisabledMethodKeys) {
            SortSheetConfig.resolve(
                methodKeys = methodOptions.map { it.methodKey },
                defaultDisabledMethodKeys = defaultDisabledMethodKeys,
                stored = effectiveConfig
            )
        }
        val optionByMethodKey = remember(methodOptions) {
            methodOptions.associateBy { it.methodKey }
        }
        val selectedDirection = resolvedSelectedOption?.direction
        val shouldShowDirectionToggle = remember(methodOptions) {
            methodOptions.any { it.canFlipDirection }
        }

        if (editing && onManageConfigChange != null) {
            Text(
                text = stringResource(R.string.sort_manage_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 2.dp, bottom = 2.dp)
            )
            val enabledEntries = entries.filter { it.enabled }
            val disabledEntries = entries.filter { !it.enabled }
            SortManageSectionHeader(text = stringResource(R.string.label_enabled))
            enabledEntries.forEachIndexed { index, entry ->
                val option = optionByMethodKey[entry.methodKey] ?: return@forEachIndexed
                SortManageRow(
                    option = option,
                    entry = entry,
                    isApplied = resolvedSelectedOption?.methodKey == entry.methodKey,
                    canMoveUp = index > 0,
                    canMoveDown = index < enabledEntries.lastIndex,
                    canDisable = enabledEntries.size > 1,
                    unselectedColor = unselectedColor,
                    onToggle = { applyEntries(SortSheetConfig.toggle(entries, entry.methodKey)) },
                    onMoveUp = { applyEntries(SortSheetConfig.move(entries, entry.methodKey, -1)) },
                    onMoveDown = { applyEntries(SortSheetConfig.move(entries, entry.methodKey, +1)) }
                )
            }
            if (disabledEntries.isNotEmpty()) {
                SortManageSectionHeader(text = stringResource(R.string.label_disabled))
                disabledEntries.forEachIndexed { index, entry ->
                    val option = optionByMethodKey[entry.methodKey] ?: return@forEachIndexed
                    SortManageRow(
                        option = option,
                        entry = entry,
                        isApplied = resolvedSelectedOption?.methodKey == entry.methodKey,
                        canMoveUp = index > 0,
                        canMoveDown = index < disabledEntries.lastIndex,
                        canDisable = true,
                        unselectedColor = unselectedColor,
                        onToggle = { applyEntries(SortSheetConfig.toggle(entries, entry.methodKey)) },
                        onMoveUp = { applyEntries(SortSheetConfig.move(entries, entry.methodKey, -1)) },
                        onMoveDown = { applyEntries(SortSheetConfig.move(entries, entry.methodKey, +1)) }
                    )
                }
            }
            TextButton(
                onClick = {
                    localConfig = null
                    onManageConfigChange(null)
                },
                modifier = Modifier.align(Alignment.End)
            ) {
                Text(text = stringResource(R.string.sort_manage_reset))
            }
            return@Column
        }

        if (shouldShowDirectionToggle && resolvedSelectedOption != null) {
            LibrarySheetSortDirectionControl(
                modifier = Modifier.padding(bottom = 10.dp),
                selectedDirection = selectedDirection,
                enabled = resolvedSelectedOption.canFlipDirection,
                onDirectionSelected = { direction ->
                    onDirectionToggle(resolvedSelectedOption.resolveForDirection(direction))
                }
            )
        }

        Column(
            modifier = Modifier.clip(RoundedCornerShape(16.dp)),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            entries.filter { it.enabled }.forEach { entry ->
                val option = optionByMethodKey[entry.methodKey] ?: return@forEach
                val isSelected = resolvedSelectedOption?.methodKey == option.methodKey

                Surface(
                    color = if (isSelected) selectedColor else unselectedColor,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .selectable(
                            selected = isSelected,
                            onClick = {
                                // A newly chosen method starts in its natural direction
                                // (newest/longest/largest first, names A-Z). Only tapping
                                // the already-selected method keeps its flipped direction;
                                // the direction control above is how that direction changes.
                                onOptionSelected(
                                    if (isSelected) {
                                        resolvedSelectedOption ?: option
                                    } else {
                                        option.methodOption()
                                    }
                                )
                            },
                            role = Role.RadioButton
                        )
                        .semantics { this.selected = isSelected }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .padding(start = 16.dp, end = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(option.methodLabelRes),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                        SortRadioIndicator(selected = isSelected)
                    }
                }
            }
        }
    }
}

private const val UNSET_CONFIG = "\u0000unset"

@Composable
private fun SortRadioIndicator(selected: Boolean) {
    Box(
        modifier = Modifier
            .size(20.dp)
            .clip(CircleShape)
            .border(
                width = 2.dp,
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                },
                shape = CircleShape
            ),
        contentAlignment = Alignment.Center
    ) {
        if (selected) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
            )
        }
    }
}

@Composable
private fun SortManageSectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 10.dp, bottom = 4.dp)
    )
}

@Composable
private fun SortManageRow(
    option: SortOption,
    entry: SortSheetEntry,
    isApplied: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    canDisable: Boolean,
    unselectedColor: Color,
    onToggle: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit
) {
    val label = stringResource(option.methodLabelRes)
    Surface(
        color = unselectedColor,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .alpha(if (entry.enabled) 1f else 0.65f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(start = 12.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isApplied) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.size(6.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = onMoveUp,
                enabled = canMoveUp,
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowUp,
                    contentDescription = stringResource(R.string.sort_manage_move_up_cd),
                    modifier = Modifier.size(22.dp)
                )
            }
            IconButton(
                onClick = onMoveDown,
                enabled = canMoveDown,
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = stringResource(R.string.sort_manage_move_down_cd),
                    modifier = Modifier.size(22.dp)
                )
            }
            val toggleDescription = stringResource(
                if (entry.enabled) R.string.sort_manage_disable_cd else R.string.sort_manage_enable_cd,
                label
            )
            Switch(
                checked = entry.enabled,
                onCheckedChange = { onToggle() },
                enabled = !entry.enabled || canDisable,
                modifier = Modifier.semantics { contentDescription = toggleDescription }
            )
        }
    }
    Spacer(modifier = Modifier.height(3.dp))
}

@Composable
private fun LibrarySheetSortTargetSwitcher(
    primaryLabel: String,
    secondaryLabel: String,
    secondarySelected: Boolean,
    onSecondarySelectedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ToggleSegmentButton(
            modifier = Modifier.weight(1f),
            active = !secondarySelected,
            // Container pair, not primary/onPrimary: a pale dynamic primary
            // makes white text on the active segment unreadable.
            activeColor = MaterialTheme.colorScheme.primaryContainer,
            inactiveColor = MaterialTheme.colorScheme.surfaceVariant,
            activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            inactiveContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            activeCornerRadius = 20.dp,
            onClick = { onSecondarySelectedChange(false) },
            text = primaryLabel
        )
        ToggleSegmentButton(
            modifier = Modifier.weight(1f),
            active = secondarySelected,
            activeColor = MaterialTheme.colorScheme.primaryContainer,
            inactiveColor = MaterialTheme.colorScheme.surfaceVariant,
            activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            inactiveContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            activeCornerRadius = 20.dp,
            onClick = { onSecondarySelectedChange(true) },
            text = secondaryLabel
        )
    }
}

/**
 * Compact ascending/descending segmented control. When the applied method has no
 * direction (Default Order), it collapses to a single "original order" row so the
 * sheet height stays stable.
 */
@Composable
private fun LibrarySheetSortDirectionControl(
    modifier: Modifier = Modifier,
    selectedDirection: SortDirection?,
    enabled: Boolean,
    onDirectionSelected: (SortDirection) -> Unit
) {
    if (!enabled || selectedDirection == null) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .height(40.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.presentation_batch_g_sort_order),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.presentation_batch_g_sort_original_order),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        return
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        SortDirectionSegment(
            modifier = Modifier.weight(1f),
            label = stringResource(R.string.presentation_batch_g_sort_ascending),
            icon = Icons.Rounded.ArrowUpward,
            active = selectedDirection == SortDirection.Ascending,
            onClick = { onDirectionSelected(SortDirection.Ascending) }
        )
        SortDirectionSegment(
            modifier = Modifier.weight(1f),
            label = stringResource(R.string.presentation_batch_g_sort_descending),
            icon = Icons.Rounded.ArrowDownward,
            active = selectedDirection == SortDirection.Descending,
            onClick = { onDirectionSelected(SortDirection.Descending) }
        )
    }
}

@Composable
private fun SortDirectionSegment(
    modifier: Modifier = Modifier,
    label: String,
    icon: ImageVector,
    active: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(
                if (active) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    Color.Transparent
                }
            )
            .selectable(selected = active, onClick = onClick, role = Role.RadioButton)
            .semantics { this.selected = active },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = if (active) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
        Spacer(modifier = Modifier.size(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = if (active) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

@Composable
internal fun LibrarySheetToggleCard(
    label: String,
    checked: Boolean,
    boxBackgroundColor: Color,
    boxCornerRadius: Dp,
    onCheckedChange: (Boolean) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 0.dp)
            .clip(
                AbsoluteSmoothCornerShape(
                    cornerRadiusBL = boxCornerRadius,
                    smoothnessAsPercentBR = 60,
                    cornerRadiusTR = boxCornerRadius,
                    smoothnessAsPercentTL = 60,
                    cornerRadiusTL = boxCornerRadius,
                    smoothnessAsPercentBL = 60,
                    cornerRadiusBR = boxCornerRadius,
                    smoothnessAsPercentTR = 60
                )
            )
            .background(color = boxBackgroundColor)
            .clickable(onClick = { onCheckedChange(!checked) })
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp, horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 6.dp, end = 8.dp),
                style = MaterialTheme.typography.bodyLarge,
                color = if (checked) MaterialTheme.colorScheme.onTertiary else MaterialTheme.colorScheme.onSurface
            )
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                // Checked, the card itself is `tertiary`, so the switch inverts the usual
                // roles: an onTertiary track with a tertiary thumb. Both pairs are contrast-
                // guaranteed in every palette, unlike onTertiaryContainer on tertiary.
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.tertiary,
                    checkedTrackColor = MaterialTheme.colorScheme.onTertiary,
                    checkedBorderColor = MaterialTheme.colorScheme.onTertiary,
                    checkedIconColor = MaterialTheme.colorScheme.onTertiary,
                    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant
                ),
                thumbContent = if (checked) {
                    {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = stringResource(R.string.presentation_batch_g_cd_switch_on),
                            modifier = Modifier.size(SwitchDefaults.IconSize),
                        )
                    }
                } else {
                    null
                }
            )
        }
    }
}
