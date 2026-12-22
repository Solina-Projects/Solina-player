package app.solina.player.vault

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

@UnstableApi
private class VaultSource(private val store: VaultStore, private val id: String) : BaseDataSource(false) {
    private var channel: SeekableByteChannel? = null
    private var remaining = 0L
    private var location: Uri? = null

    override fun getUri(): Uri? = location

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        try {
            val stream = store.open(id)
            channel = stream
            val available = stream.size() - dataSpec.position
            if (available < 0) throw IOException()
            stream.position(dataSpec.position)
            remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else minOf(available, dataSpec.length)
            location = dataSpec.uri
            transferStarted(dataSpec)
            return remaining
        } catch (e: Exception) {
            close()
            throw IOException("Private media unavailable", e)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val size = minOf(length.toLong(), remaining).toInt()
        val n = checkNotNull(channel).read(ByteBuffer.wrap(buffer, offset, size))
        if (n <= 0) throw IOException("Incomplete private media")
        bytesTransferred(n)
        remaining -= n
        return n
    }

    override fun close() {
        try {
            channel?.close()
        } finally {
            channel = null
            if (location != null) transferEnded()
            location = null
        }
    }
}

@UnstableApi
@Composable
internal fun VaultPlayback(store: VaultStore, id: String, modifier: Modifier, onFailure: () -> Unit) {
    val context = LocalContext.current
    val player = remember(store, id) { ExoPlayer.Builder(context).build() }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(player, owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) player.stop()
        }
        owner.lifecycle.addObserver(observer)
        val factory = DataSource.Factory { VaultSource(store, id) }
        val source = ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri("vault:///media"))
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { onFailure() }
        })
        player.setAudioAttributes(AudioAttributes.DEFAULT, true)
        player.setHandleAudioBecomingNoisy(true)
        player.setMediaSource(source)
        player.prepare()
        player.play()
        onDispose {
            owner.lifecycle.removeObserver(observer)
            player.release()
        }
    }
    AndroidView(factory = { PlayerView(it) }, modifier = modifier, update = { it.player = player })
}
