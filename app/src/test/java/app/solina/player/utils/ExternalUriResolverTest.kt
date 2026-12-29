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

    /**
     * Regression test for the Telegram Plus "Permission Denial" bug.
     *
     * Telegram grants read access for the exact FileProvider URI it sends,
     * with %20/%5B-style escapes. Screen.VideoPlayer.createRoute Uri.encode()s
     * it for the route and Navigation percent-decodes the argument once, back
     * to the original string. The player must use that string unchanged: the
     * old extra URLDecoder.decode turned %20 into a literal space, the URI no
     * longer matched the grant, and Android denied access.
     *
     * Uri.encode/decode are Android stubs in JVM tests, so this mirrors their
     * percent-codec semantics for the characters involved.
     */
    @Test
    fun videoRouteRoundTrip_playerInputEqualsGrantedTelegramUri() {
        val grantedUri =
            "content://org.telegram.plus.provider/media/Android/data/org.telegram.plus" +
                "/files/Telegram/Telegram%20Files/" +
                "%5B%40AniPlus%5D%20Nozomanu%20Fushi%20no%20Boukensha%20-%201%20%5B480p%5D.mkv"

        val route = "video_player/" + percentEncode(grantedUri)
        val navigationArgument = percentDecode(route.removePrefix("video_player/"))

        // What VideoPlayerScreen now passes to the player: the argument as-is.
        assertEquals(grantedUri, navigationArgument)

        // The old double-decode mangled it — this is what broke the grant.
        val doubleDecoded = java.net.URLDecoder.decode(navigationArgument, "UTF-8")
        assertFalse(doubleDecoded == grantedUri)
        assertTrue(doubleDecoded.contains("Telegram Files"))
    }

    private fun percentEncode(value: String): String = buildString {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt().toChar()
            if (c.isLetterOrDigit() || c in "-_.~") append(c)
            else append('%').append("%02X".format(byte.toInt() and 0xFF))
        }
    }

    private fun percentDecode(value: String): String {
        val bytes = mutableListOf<Byte>()
        var i = 0
        while (i < value.length) {
            if (value[i] == '%' && i + 2 < value.length) {
                bytes += value.substring(i + 1, i + 3).toInt(16).toByte()
                i += 3
            } else {
                value[i].toString().toByteArray(Charsets.UTF_8).forEach { bytes += it }
                i++
            }
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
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
