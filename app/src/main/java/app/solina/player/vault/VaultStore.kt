package app.solina.player.vault

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.SeekableByteChannel
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class VaultItem(val id: String, val title: String)

internal class VaultStore(private val root: File, key: ByteArray) {
    private val cipher = AesGcmHkdfStreaming(key, "HmacSha256", 32, 65536, 0)
    private fun aad(id: String, part: String) = "solina-v1:$id:$part".encodeToByteArray()
    private fun directory(id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(root, id)
    }

    fun list(): List<VaultItem> = checkNotNull(root.listFiles())
        .filter { it.isDirectory && !it.name.startsWith(".") }
        .sortedByDescending { it.lastModified() }
        .map { dir ->
            val id = dir.name
            val name = File(directory(id), "label")
            require(name.length() in 1L..8192L)
            val title = name.inputStream().use { input ->
                cipher.newDecryptingStream(input, aad(id, "label")).use { it.readBytes().decodeToString() }
            }
            VaultItem(id, title)
        }

    suspend fun add(title: String, source: InputStream) {
        val id = UUID.randomUUID().toString()
        val pending = File(root, ".$id")
        check(pending.mkdir())
        try {
            File(pending, "label").outputStream().use { stream ->
                cipher.newEncryptingStream(stream, aad(id, "label")).use {
                    it.write(title.take(512).encodeToByteArray())
                }
            }
            File(pending, "media").outputStream().use { stream ->
                cipher.newEncryptingStream(stream, aad(id, "media")).use { output ->
                    check(copy(source, output) > 0L)
                }
            }
            currentCoroutineContext().ensureActive()
            check(pending.renameTo(directory(id)))
        } finally {
            if (pending.exists()) pending.deleteRecursively()
        }
    }

    suspend fun export(id: String, output: OutputStream) {
        File(directory(id), "media").inputStream().use { input ->
            cipher.newDecryptingStream(input, aad(id, "media")).use { copy(it, output) }
        }
    }

    private suspend fun copy(input: InputStream, output: OutputStream): Long {
        val buffer = ByteArray(65536)
        var count = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) return count
            check(n > 0)
            currentCoroutineContext().ensureActive()
            output.write(buffer, 0, n)
            count += n
        }
    }

    fun open(id: String): SeekableByteChannel {
        val channel = File(directory(id), "media").inputStream().channel
        return try {
            cipher.newSeekableDecryptingChannel(channel, aad(id, "media"))
        } catch (e: Exception) {
            channel.close()
            throw e
        }
    }

    fun remove(id: String) {
        val trash = File(root, ".$id")
        check(directory(id).renameTo(trash))
        check(trash.deleteRecursively())
    }
}
