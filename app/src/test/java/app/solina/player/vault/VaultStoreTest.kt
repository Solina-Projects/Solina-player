package app.solina.player.vault

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class VaultStoreTest {
    @TempDir lateinit var root: File
    private val key = ByteArray(32) { it.toByte() }

    @Test fun encryptedCopySeekAndExport() {
        val data = ByteArray(300000) { (it % 213).toByte() }
        val store = VaultStore(root, key)
        runBlocking { store.add("sample.mp4", data.inputStream()) }
        val item = VaultStore(root, key).list().single()
        assertEquals("sample.mp4", item.title)
        val folder = File(root, item.id)
        assertFalse(File(folder, "label").readBytes().contentEquals(item.title.encodeToByteArray()))
        assertFalse(File(folder, "media").readBytes().contentEquals(data))
        store.open(item.id).use { channel ->
            assertEquals(data.size.toLong(), channel.size())
            for (position in listOf(190012, 65510, 0, 299900)) {
                channel.position(position.toLong())
                val bytes = ByteBuffer.allocate(100)
                while (bytes.hasRemaining()) assertTrue(channel.read(bytes) > 0)
                assertArrayEquals(data.copyOfRange(position, position + 100), bytes.array())
            }
        }
        val out = ByteArrayOutputStream()
        runBlocking { store.export(item.id, out) }
        assertArrayEquals(data, out.toByteArray())
        store.remove(item.id)
        assertTrue(store.list().isEmpty())
    }

    @Test fun emptyImportLeavesNoItem() {
        val store = VaultStore(root, key)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { store.add("empty", byteArrayOf().inputStream()) }
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }
}
