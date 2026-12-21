package app.solina.player.data.media

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.*
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*

@UnstableApi
internal object ClipExporter {
    suspend fun export(context: Context, source: Uri, target: Uri, start: Long, end: Long) {
        require(source != target && start >= 0 && end > start)
        val item = MediaItem.Builder().setUri(source).setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder().setStartPositionMs(start).setEndPositionMs(end).build()
        ).build()
        val file = File.createTempFile("clip-", ".mp4", context.cacheDir)
        try {
            withContext(Dispatchers.Main.immediate) {
                val transformer = Transformer.Builder(context).build()
                try {
                    suspendCancellableCoroutine<Unit> { continuation ->
                        transformer.addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                continuation.resume(Unit)
                            }
                            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                continuation.resumeWithException(exportException)
                            }
                        })
                        transformer.start(EditedMediaItem.Builder(item).build(), file.absolutePath)
                    }
                } finally {
                    transformer.cancel()
                }
            }
            withContext(Dispatchers.IO) {
                check(file.length() > 0)
                checkNotNull(context.contentResolver.openOutputStream(target, "wt")).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                }
            }
        } finally {
            file.delete()
        }
    }
}
