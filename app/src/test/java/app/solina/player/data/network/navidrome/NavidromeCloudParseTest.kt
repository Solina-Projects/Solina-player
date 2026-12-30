package app.solina.player.data.network.navidrome

import app.solina.player.data.navidrome.model.NavidromeSong
import app.solina.player.data.rust.CoreEngines
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Golden-fixture tests for the Rust Navidrome response parser, run through
 * the JVM bridge against the host-built native library. These replace the
 * old org.json parser tests; the fixtures and expectations are the same,
 * now fed as raw response bodies.
 */
class NavidromeCloudParseTest {

    private fun songBody(created: String?, extra: String = ""): String {
        val createdField = if (created != null) ""","created":"$created"""" else ""
        return """
            {"subsonic-response":{"status":"ok","album":{"song":[
                {"id":"song-1","title":"Track","artist":"Artist","album":"Album",
                 "duration":180$createdField$extra}
            ]}}}
        """.trimIndent()
    }

    private fun parseSong(body: String): NavidromeSong {
        val outcome = CoreEngines.navidromeAlbumSongs(body)
        assertThat(outcome).isInstanceOf(CoreEngines.NavidromeOutcome.Ok::class.java)
        return (outcome as CoreEngines.NavidromeOutcome.Ok<CoreEngines.CloudPage<NavidromeSong>>)
            .value.items.single()
    }

    @Test
    fun `song created timestamp is parsed to epoch millis`() {
        val parsed = parseSong(songBody("2024-03-15T10:20:30.123Z"))

        assertThat(parsed.created).isEqualTo(1_710_498_030_123L)
    }

    @Test
    fun `song created timestamp with nanosecond precision is parsed`() {
        val parsed = parseSong(songBody("2024-03-15T10:20:30.123456789Z"))

        assertThat(parsed.created).isEqualTo(1_710_498_030_123L)
    }

    @Test
    fun `song without created timestamp reports zero`() {
        assertThat(parseSong(songBody(null)).created).isEqualTo(0L)
        assertThat(parseSong(songBody("not-a-date")).created).isEqualTo(0L)
    }

    @Test
    fun `song disc and track numbers are parsed`() {
        val parsed = parseSong(songBody(null, ""","track":1,"discNumber":2"""))

        assertThat(parsed.discNumber).isEqualTo(2)
        assertThat(parsed.trackNumber).isEqualTo(1)
    }

    @Test
    fun `OpenSubsonic genres lists win over the single legacy genre`() {
        val extra = ""","genre":"House","genres":[{"name":"House"},{"name":"Electronic"}]"""
        assertThat(parseSong(songBody(null, extra)).genre).isEqualTo("House; Electronic")

        val albumOutcome = CoreEngines.navidromeAlbums(
            """
            {"subsonic-response":{"status":"ok","albumList2":{"album":[
                {"id":"album-1","name":"Album","artist":"Artist"$extra}
            ]}}}
            """.trimIndent()
        )
        val album = (albumOutcome as CoreEngines.NavidromeOutcome.Ok<
            CoreEngines.CloudPage<app.solina.player.data.navidrome.model.NavidromeAlbum>>)
            .value.items.single()
        assertThat(album.genre).isEqualTo("House; Electronic")
    }

    @Test
    fun `servers without a genres list fall back to the legacy genre`() {
        assertThat(parseSong(songBody(null, ""","genre":"Jazz"""")).genre).isEqualTo("Jazz")
        assertThat(
            parseSong(songBody(null, ""","genre":"Jazz","genres":[]""")).genre
        ).isEqualTo("Jazz")
        assertThat(parseSong(songBody(null)).genre).isNull()
    }

    @Test
    fun `failed status surfaces the server error code`() {
        val outcome = CoreEngines.navidromeStatus(
            """{"subsonic-response":{"status":"failed","error":{"code":41,"message":"Token auth not supported"}}}"""
        )

        assertThat(outcome).isInstanceOf(CoreEngines.NavidromeOutcome.ApiError::class.java)
        val error = outcome as CoreEngines.NavidromeOutcome.ApiError
        assertThat(error.code).isEqualTo(41)
        assertThat(error.message).isEqualTo("Token auth not supported")
    }

    @Test
    fun `invalid bodies are rejected, never an empty success`() {
        for (body in listOf("", "not json", "[]", "{}", """{"subsonic-response":"ok"}""")) {
            assertThat(CoreEngines.navidromePlaylists(body))
                .isEqualTo(CoreEngines.NavidromeOutcome.Invalid)
        }
        // A valid envelope with no container stays an empty page.
        val outcome = CoreEngines.navidromePlaylists(
            """{"subsonic-response":{"status":"ok"}}"""
        )
        val page = (outcome as CoreEngines.NavidromeOutcome.Ok<
            CoreEngines.CloudPage<app.solina.player.data.navidrome.model.NavidromePlaylist>>).value
        assertThat(page.items).isEmpty()
        assertThat(page.rawCount).isEqualTo(0)
    }

    @Test
    fun `wrong-typed fields coerce like org json`() {
        val parsed = parseSong(
            """
            {"subsonic-response":{"status":"ok","album":{"song":[
                {"id":42,"title":null,"artist":true,"duration":"180.9",
                 "track":"3","bitRate":0,"genre":null}
            ]}}}
            """.trimIndent()
        )

        assertThat(parsed.id).isEqualTo("42")
        assertThat(parsed.title).isEqualTo("null")
        assertThat(parsed.artist).isEqualTo("true")
        assertThat(parsed.duration).isEqualTo(180_000L)
        assertThat(parsed.trackNumber).isEqualTo(3)
        assertThat(parsed.bitRate).isNull()
        assertThat(parsed.genre).isEqualTo("null")
    }
}
