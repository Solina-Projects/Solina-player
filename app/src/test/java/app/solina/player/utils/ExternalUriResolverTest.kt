package app.solina.player.utils

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExternalUriResolverTest {

    private val telegramPlusUri =
        "content://org.telegram.plus.provider/media/Android/data/org.telegram.plus" +
            "/files/Telegram/Telegram Files/[@AniPlus] Nozomanu Fushi no Boukensha - 1 [480p].mkv"

    @Test
    fun deriveFileCandidates_telegramPlusUri_mapsMediaRootToExternalStorage() {
        val candidates = ExternalUriResolver.deriveFileCandidates(
            telegramPlusUri, "/storage/emulated/0"
        )
        assertEquals(
            listOf(
                "/storage/emulated/0/Android/data/org.telegram.plus/files/Telegram" +
                    "/Telegram Files/[@AniPlus] Nozomanu Fushi no Boukensha - 1 [480p].mkv"
            ),
            candidates
        )
    }

    @Test
    fun displayNameFromUriString_telegramPlusUri_extractsFileName() {
        assertEquals(
            "[@AniPlus] Nozomanu Fushi no Boukensha - 1 [480p].mkv",
            ExternalUriResolver.displayNameFromUriString(telegramPlusUri)
        )
    }

    @Test
    fun displayNameFromUriString_encodedName_isDecoded() {
        assertEquals(
            "my video #1.mp4",
            ExternalUriResolver.displayNameFromUriString(
                "content://com.example.provider/media/Download/my%20video%20%231.mp4"
            )
        )
        assertNull(ExternalUriResolver.displayNameFromUriString("content://host/"))
    }

    @Test
    fun deriveFileCandidates_commonFileProviderRoots() {
        assertEquals(
            listOf("/storage/emulated/0/Download/a.mp4"),
            ExternalUriResolver.deriveFileCandidates(
                "content://com.example.fileprovider/external_files/Download/a.mp4",
                "/storage/emulated/0"
            )
        )
        assertEquals(
            listOf("/storage/emulated/0/Movies/a.mp4"),
            ExternalUriResolver.deriveFileCandidates(
                "content://com.example.fileprovider/root/storage/emulated/0/Movies/a.mp4",
                "/storage/emulated/0"
            )
        )
        assertEquals(
            listOf("/storage/emulated/0/Android/media/com.example/a.mp4"),
            ExternalUriResolver.deriveFileCandidates(
                "content://com.example.provider/Android/media/com.example/a.mp4",
                "/storage/emulated/0"
            )
        )
    }

    @Test
    fun deriveFileCandidates_unknownOrTraversal_returnsEmpty() {
        assertTrue(
            ExternalUriResolver.deriveFileCandidates(
                "content://com.example.provider/12345", "/storage/emulated/0"
            ).isEmpty()
        )
        assertTrue(
            ExternalUriResolver.deriveFileCandidates(
                "content://com.example.provider/media/../secret.mp4",
                "/storage/emulated/0"
            ).isEmpty()
        )
    }

    @Test
    fun isPermissionDeniedMessage_telegramPlusError_detected() {
        val message = "Unexpected SecurityException: Permission Denial: reading " +
            "androidx.core.content.FileProvider uri " + telegramPlusUri +
            " from pid=12536, uid=10468 requires the provider be exported, " +
            "or grantUriPermission()"
        assertTrue(ExternalUriResolver.isPermissionDeniedMessage(message))
        assertFalse(
            ExternalUriResolver.isPermissionDeniedMessage(
                "Decoder init failed: c2.qti.avc.decoder"
            )
        )
        assertFalse(ExternalUriResolver.isPermissionDeniedMessage(null))
        assertFalse(ExternalUriResolver.isPermissionDeniedMessage(""))
    }

    @Test
    fun isPermissionDeniedError_walksCauseChain() {
        val wrapped = RuntimeException(
            "Source error",
            SecurityException("Permission Denial: reading uri")
        )
        assertTrue(ExternalUriResolver.isPermissionDeniedError(wrapped))
        assertTrue(
            ExternalUriResolver.isPermissionDeniedError(
                RuntimeException("Permission denied")
            )
        )
        assertFalse(
            ExternalUriResolver.isPermissionDeniedError(
                RuntimeException("Unsupported format")
            )
        )
        assertFalse(ExternalUriResolver.isPermissionDeniedError(null))
    }
}
