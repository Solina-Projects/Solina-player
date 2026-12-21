package app.solina.player.presentation.components

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.solina.player.R
import app.solina.player.data.model.Song
import app.solina.player.presentation.utils.PortableQueue
import kotlinx.coroutines.*

@Composable
internal fun QueueTransfer(queue: List<Song>, library: List<Song>, preview: (List<Song>) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun perform(action: suspend () -> Unit) {
        busy = true
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(context, R.string.study_queue_fail, Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) perform {
            withContext(Dispatchers.IO) {
                val data = PortableQueue.encode(queue)
                checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(data) }
            }
            Toast.makeText(context, R.string.study_written, Toast.LENGTH_SHORT).show()
        }
    }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform {
            val (tracks, missing) = withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openInputStream(uri)).use { PortableQueue.match(it, library) }
            }
            if (missing > 0) Toast.makeText(context, context.getString(R.string.study_missing, missing), Toast.LENGTH_LONG).show()
            if (tracks.isNotEmpty()) preview(tracks)
        }
    }
    FlowRow {
        TextButton(enabled = !busy && queue.isNotEmpty(), onClick = { save.launch("Solina-queue.json") }) {
            Text(stringResource(R.string.study_save_queue))
        }
        TextButton(enabled = !busy, onClick = { load.launch(arrayOf("application/json", "text/plain")) }) {
            Text(stringResource(R.string.study_load_queue))
        }
    }
}
