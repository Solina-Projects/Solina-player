package app.solina.player.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.solina.player.R
import app.solina.player.data.stats.StatsTimeRange
import app.solina.player.presentation.stats.displayNameRes
import app.solina.player.presentation.viewmodel.HomeStatsOverviewState
import app.solina.player.utils.formatListeningDurationCompact

/**
 * Compact Home stats row (2026-12-27 Home redesign): one tidy row —
 * listening time • total plays • top track — instead of the huge
 * card. Tapping opens the full Stats screen. The stats week starts
 * on Saturday (Persian week).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsOverviewCard(
    state: HomeStatsOverviewState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    videoCount: Int = 0,
    inProgressVideosCount: Int = 0,
    showVideoSummary: Boolean = false
) {
    val summary = (state as? HomeStatsOverviewState.Ready)?.summary
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        onClick = onClick
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.BarChart,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(20.dp)
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(R.string.presentation_batch_g_stats_overview_title) +
                        " · " + stringResource(
                            (summary?.range ?: StatsTimeRange.WEEK).displayNameRes()
                        ),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val detail = when {
                    summary == null -> stringResource(
                        R.string.presentation_batch_g_stats_empty_no_timeline_subtitle
                    )
                    else -> {
                        val plays = pluralStringResource(
                            R.plurals.stats_plays_count,
                            summary.totalPlayCount,
                            summary.totalPlayCount
                        )
                        val topTrack = summary.topSongs.firstOrNull()?.title
                        listOfNotNull(
                            formatListeningDurationCompact(summary.totalDurationMs),
                            plays,
                            topTrack
                        ).joinToString(" • ")
                    }
                }
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (showVideoSummary && videoCount > 0) {
                    Text(
                        text = if (inProgressVideosCount > 0) {
                            stringResource(
                                R.string.home_stats_video_summary_with_progress,
                                videoCount,
                                inProgressVideosCount
                            )
                        } else {
                            stringResource(
                                R.string.home_stats_video_summary_plain,
                                videoCount
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
