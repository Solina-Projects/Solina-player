package app.solina.player.presentation.components

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOff
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.solina.player.R

class VideoAccessState internal constructor(
    val granted: Boolean,
    val request: () -> Unit
)

private fun videoPermission(): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_VIDEO
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

/**
 * Video access is optional during setup, so the Video section itself must
 * be able to explain and recover from a missing/revoked permission instead
 * of silently presenting the MediaStore query result as an empty library.
 */
@Composable
fun rememberVideoAccessState(onGranted: () -> Unit): VideoAccessState {
    val context = LocalContext.current
    val permission = remember { videoPermission() }
    fun isGranted(): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    var granted by remember(permission) { mutableStateOf(isGranted()) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { result ->
        granted = result || isGranted()
        if (granted) onGranted()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, permission) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val nowGranted = isGranted()
                if (nowGranted && !granted) onGranted()
                granted = nowGranted
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    return VideoAccessState(
        granted = granted,
        request = { if (!granted) launcher.launch(permission) }
    )
}

@Composable
fun VideoHiddenFoldersBanner(
    hiddenFolderCount: Int,
    onShowAllFolders: () -> Unit,
    onManageHiddenFolders: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (hiddenFolderCount <= 0) return
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        ),
        elevation = CardDefaults.cardElevation(0.dp)
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.video_hidden_folders_banner, hiddenFolderCount),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onManageHiddenFolders) {
                Text(stringResource(R.string.video_manage_folder_visibility))
            }
            TextButton(onClick = onShowAllFolders) {
                Text(stringResource(R.string.video_show_all_folders))
            }
        }
    }
}

/**
 * An empty Video library always says why: permission off, every folder
 * hidden, still loading, or genuinely no videos. Each state has its own
 * recovery action in the Video section.
 */
@Composable
fun VideoLibraryEmptyState(
    hasVideoAccess: Boolean,
    onRequestVideoAccess: () -> Unit,
    videosLoaded: Boolean,
    rawVideoCount: Int,
    hiddenFolderCount: Int,
    onShowAllFolders: () -> Unit,
    onManageHiddenFolders: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Distinct states, one shared visual language (LibraryDesign):
    // permission off / all folders hidden / loading / truly empty.
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        when {
            !hasVideoAccess -> SolinaEmptyState(
                title = stringResource(R.string.video_permission_needed_title),
                subtitle = stringResource(R.string.video_permission_needed_subtitle),
                icon = Icons.Rounded.Lock,
                action = {
                    LibraryMainActionPill(
                        text = stringResource(R.string.video_grant_access),
                        icon = Icons.Rounded.LockOpen,
                        contentDescription = null,
                        onClick = onRequestVideoAccess
                    )
                }
            )

            rawVideoCount > 0 && hiddenFolderCount > 0 -> SolinaEmptyState(
                title = stringResource(R.string.video_hidden_folders_title),
                subtitle = stringResource(R.string.video_hidden_folders_subtitle, rawVideoCount),
                icon = Icons.Rounded.FolderOff,
                action = {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        LibraryMainActionPill(
                            text = stringResource(R.string.video_show_all_folders),
                            icon = Icons.Rounded.Visibility,
                            contentDescription = null,
                            onClick = onShowAllFolders
                        )
                        OutlinedButton(onClick = onManageHiddenFolders) {
                            Text(stringResource(R.string.video_manage_folder_visibility))
                        }
                    }
                }
            )

            !videosLoaded -> SolinaLoadingState(
                label = stringResource(R.string.video_loading_library)
            )

            else -> SolinaEmptyState(
                title = stringResource(R.string.video_no_videos_title),
                subtitle = stringResource(R.string.video_no_videos_subtitle),
                icon = Icons.Rounded.VideoLibrary,
                action = {
                    LibraryMainActionPill(
                        text = stringResource(R.string.video_refresh_library),
                        icon = Icons.Rounded.Refresh,
                        contentDescription = null,
                        onClick = onRefresh
                    )
                }
            )
        }
    }
}
