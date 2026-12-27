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
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(24.dp)
        ) {
            when {
                !hasVideoAccess -> {
                    Text(
                        text = stringResource(R.string.video_permission_needed_title),
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.video_permission_needed_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onRequestVideoAccess) {
                        Text(stringResource(R.string.video_grant_access))
                    }
                }

                rawVideoCount > 0 && hiddenFolderCount > 0 -> {
                    Text(
                        text = stringResource(R.string.video_hidden_folders_title),
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.video_hidden_folders_subtitle, rawVideoCount),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onShowAllFolders) {
                        Text(stringResource(R.string.video_show_all_folders))
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onManageHiddenFolders) {
                        Text(stringResource(R.string.video_manage_folder_visibility))
                    }
                }

                !videosLoaded -> {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.video_loading_library),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }

                else -> {
                    Text(
                        text = stringResource(R.string.video_no_videos_title),
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.video_no_videos_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    OutlinedButton(onClick = onRefresh) {
                        Text(stringResource(R.string.video_refresh_library))
                    }
                }
            }
        }
    }
}
