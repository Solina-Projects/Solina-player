package app.solina.player.data.network.jellyfin

import app.solina.player.data.jellyfin.model.JellyfinAlbum
import app.solina.player.data.jellyfin.model.JellyfinArtist
import app.solina.player.data.jellyfin.model.JellyfinCredentials
import app.solina.player.data.jellyfin.model.JellyfinLibrary
import app.solina.player.data.jellyfin.model.JellyfinPlaylist
import app.solina.player.data.jellyfin.model.JellyfinSong
import app.solina.player.data.rust.CoreEngines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Jellyfin API client.
 *
 * Implements the Jellyfin REST API with token-based authentication.
 * API Reference: https://api.jellyfin.org/
 */
@Singleton
class JellyfinApiService @Inject constructor(
    baseOkHttpClient: OkHttpClient
) {

    companion object {
        private const val TAG = "JellyfinApi"
        private const val CLIENT_NAME = "SolinaPlayer"
        private const val CLIENT_VERSION = "1.0"
        private const val DEVICE_NAME = "Android"
        private const val DEVICE_ID = "SolinaPlayer-Android"
    }

    @Volatile
    private var credentials: JellyfinCredentials? = null

    private val okHttpClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    fun setCredentials(credentials: JellyfinCredentials) {
        this.credentials = credentials
        Timber.d("$TAG: Credentials set for server: ${credentials.normalizedServerUrl}, user: ${credentials.username}")
    }

    fun clearCredentials() {
        this.credentials = null
        Timber.d("$TAG: Credentials cleared")
    }

    fun hasCredentials(): Boolean = credentials?.hasToken == true

    fun getServerUrl(): String? = credentials?.normalizedServerUrl

    fun getAuthorizationHeader(): String? = credentials?.let { buildAuthorizationHeader() }

    private fun buildAuthorizationHeader(): String {
        val cred = credentials
        val tokenPart = if (cred?.accessToken != null) ", Token=\"${cred.accessToken}\"" else ""
        return "MediaBrowser Client=\"$CLIENT_NAME\", Device=\"$DEVICE_NAME\", DeviceId=\"$DEVICE_ID\", Version=\"$CLIENT_VERSION\"$tokenPart"
    }

    /**
     * Authenticate with username and password. Returns access token and user ID.
     */
    suspend fun authenticateByName(serverUrl: String, username: String, password: String): Result<Pair<String, String>> {
        return withContext(Dispatchers.IO) {
            try {
                val url = "${serverUrl.trimEnd('/')}/Users/AuthenticateByName"

                val body = JSONObject().apply {
                    put("Username", username)
                    put("Pw", password)
                }.toString().toRequestBody("application/json".toMediaType())

                val authHeader = "MediaBrowser Client=\"$CLIENT_NAME\", Device=\"$DEVICE_NAME\", DeviceId=\"$DEVICE_ID\", Version=\"$CLIENT_VERSION\""

                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", authHeader)
                    .header("Content-Type", "application/json")
                    .post(body)
                    .build()

                okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(Exception("HTTP ${response.code}: ${response.message}"))
                    }

                    val responseBody = response.body.string()
                    val json = JSONObject(responseBody)
                    val accessToken = json.optString("AccessToken", "")
                    val userId = json.optJSONObject("User")?.optString("Id", "") ?: ""

                    if (accessToken.isBlank() || userId.isBlank()) {
                        return@withContext Result.failure(Exception("Invalid authentication response"))
                    }

                    Timber.d("$TAG: Authentication successful for user $username")
                    Result.success(Pair(accessToken, userId))
                }
            } catch (e: Exception) {
                Timber.e(e, "$TAG: Authentication failed")
                Result.failure(e)
            }
        }
    }

    private suspend fun request(path: String, params: Map<String, String> = emptyMap()): Result<String> {
        return withContext(Dispatchers.IO) {
            try {
                val cred = credentials ?: throw IllegalStateException("No credentials configured")
                val baseUrl = "${cred.normalizedServerUrl}$path"

                val urlBuilder = baseUrl.toHttpUrl().newBuilder()
                params.forEach { (key, value) ->
                    urlBuilder.addQueryParameter(key, value)
                }

                val request = Request.Builder()
                    .url(urlBuilder.build())
                    .header("Authorization", buildAuthorizationHeader())
                    .header("Accept", "application/json")
                    .get()
                    .build()

                Timber.d("$TAG: >>> GET $path")

                okHttpClient.newCall(request).execute().use { response ->
                    val code = response.code
                    val body = response.body.string()

                    if (!response.isSuccessful) {
                        Timber.w("$TAG: <<< HTTP $code for $path")
                        return@withContext Result.failure(Exception("HTTP $code: ${response.message}"))
                    }

                    Timber.d("$TAG: <<< HTTP $code for $path, body length: ${body.length}")
                    Result.success(body)
                }
            } catch (e: Exception) {
                Timber.e(e, "$TAG: !!! FAILED GET $path")
                Result.failure(e)
            }
        }
    }

    /**
     * Parse a data-endpoint response body in the Rust engine. Only the raw
     * body crosses; the access token, user id and Authorization header stay
     * in Kotlin, the authenticateByName body is never sent here, and raw
     * bodies are never logged. A Rust rejection is a failure, never an
     * empty-list success, because sync deletes library songs absent from a
     * successful fetch.
     */
    private suspend fun <T> requestParsed(
        path: String,
        params: Map<String, String> = emptyMap(),
        parse: (String) -> T?
    ): Result<T> {
        return request(path, params).fold(
            onSuccess = { raw ->
                parse(raw)?.let { Result.success(it) }
                    ?: Result.failure(Exception("Invalid response"))
            },
            onFailure = { Result.failure(it) }
        )
    }

    suspend fun ping(): Result<Boolean> {
        return request("/System/Ping").map { true }
    }

    /**
     * Get the user's media libraries (views), e.g. Music, Movies, Shows.
     */
    suspend fun getUserViews(): Result<List<JellyfinLibrary>> {
        val cred = credentials ?: return Result.failure(Exception("No credentials"))
        return requestParsed("/Users/${cred.userId}/Views", parse = CoreEngines::jellyfinLibraries)
    }

    /**
     * Get all music items (songs) from the user's library.
     */
    suspend fun getMusicItems(
        startIndex: Int = 0,
        limit: Int = 500,
        parentId: String? = null
    ): Result<CoreEngines.CloudPage<JellyfinSong>> {
        val cred = credentials ?: return Result.failure(Exception("No credentials"))
        val params = mutableMapOf(
            "IncludeItemTypes" to "Audio",
            "Recursive" to "true",
            "Fields" to "MediaSources,Genres,Studios,Path",
            "StartIndex" to startIndex.toString(),
            "Limit" to limit.toString(),
            "SortBy" to "SortName",
            "SortOrder" to "Ascending"
        )
        parentId?.let { params["ParentId"] = it }

        return requestParsed("/Users/${cred.userId}/Items", params, CoreEngines::jellyfinSongs)
    }

    /**
     * Get all albums from the user's library.
     */
    suspend fun getAlbums(
        startIndex: Int = 0,
        limit: Int = 500
    ): Result<CoreEngines.CloudPage<JellyfinAlbum>> {
        val cred = credentials ?: return Result.failure(Exception("No credentials"))
        val params = mapOf(
            "IncludeItemTypes" to "MusicAlbum",
            "Recursive" to "true",
            "Fields" to "PrimaryImageAspectRatio,Genres",
            "StartIndex" to startIndex.toString(),
            "Limit" to limit.toString(),
            "SortBy" to "SortName",
            "SortOrder" to "Ascending"
        )

        return requestParsed("/Users/${cred.userId}/Items", params, CoreEngines::jellyfinAlbums)
    }

    /**
     * Get songs in a specific album.
     */
    suspend fun getAlbumItems(albumId: String): Result<List<JellyfinSong>> {
        val cred = credentials ?: return Result.failure(Exception("No credentials"))
        val params = mapOf(
            "ParentId" to albumId,
            "IncludeItemTypes" to "Audio",
            "Fields" to "MediaSources,Genres,Path",
            "SortBy" to "ParentIndexNumber,IndexNumber,SortName",
            "SortOrder" to "Ascending"
        )

        return requestParsed("/Users/${cred.userId}/Items", params, CoreEngines::jellyfinSongs)
            .map { it.items }
    }

    /**
     * Get all artists from the user's library.
     */
    suspend fun getArtists(): Result<List<JellyfinArtist>> {
        val cred = credentials ?: return Result.failure(Exception("No credentials"))
        val params = mapOf(
            "Fields" to "PrimaryImageAspectRatio",
            "UserId" to cred.userId!!
        )

        return requestParsed("/Artists", params, CoreEngines::jellyfinArtists)
    }

    /**
     * Get the user's audio playlists.
     *
     * The request deliberately omits `MediaTypes=Audio`: since Jellyfin 10.10 playlists can hold
     * mixed content, so audio playlists are frequently reported with an empty or `Unknown`
     * MediaType and a server-side filter would drop them. Non-audio playlists are rejected
     * client-side instead.
     */
    suspend fun getPlaylists(): Result<CoreEngines.CloudPage<JellyfinPlaylist>> {
        val cred = credentials ?: return Result.failure(Exception("No credentials"))
        val params = mapOf(
            "IncludeItemTypes" to "Playlist",
            "Recursive" to "true",
            "Fields" to "ChildCount"
        )

        return requestParsed("/Users/${cred.userId}/Items", params, CoreEngines::jellyfinPlaylists)
    }

    /**
     * Get the tracks of a playlist. Non-audio children of a mixed-content playlist are skipped.
     */
    suspend fun getPlaylistItems(
        playlistId: String
    ): Result<CoreEngines.CloudPage<JellyfinSong>> {
        val cred = credentials ?: return Result.failure(Exception("No credentials"))
        val params = mapOf(
            "Fields" to "MediaSources,Genres,Path",
            "UserId" to cred.userId!!
        )

        return requestParsed(
            "/Playlists/$playlistId/Items",
            params,
            CoreEngines::jellyfinPlaylistSongs
        )
    }

    suspend fun searchSongs(query: String, limit: Int = 30): Result<List<JellyfinSong>> {
        val cred = credentials ?: return Result.failure(Exception("No credentials"))
        val params = mapOf(
            "SearchTerm" to query,
            "IncludeItemTypes" to "Audio",
            "Recursive" to "true",
            "Fields" to "MediaSources,Genres,Path",
            "Limit" to limit.toString()
        )

        return requestParsed("/Users/${cred.userId}/Items", params, CoreEngines::jellyfinSongs)
            .map { it.items }
    }

    /**
     * Build a streaming URL for a song.
     */
    fun getStreamUrl(itemId: String, maxBitRate: Int = 0): String {
        val cred = credentials ?: throw IllegalStateException("No credentials configured")

        val urlBuilder = "${cred.normalizedServerUrl}/Audio/$itemId/universal".toHttpUrl().newBuilder()
            .addQueryParameter("UserId", cred.userId)
            .addQueryParameter("DeviceId", DEVICE_ID)
            .addQueryParameter("Container", "mp3,flac,m4a,ogg,wav,aac,opus,webm")
            .addQueryParameter("AudioCodec", "mp3,flac,aac,opus")

        if (maxBitRate > 0) {
            urlBuilder.addQueryParameter("MaxStreamingBitrate", (maxBitRate * 1000).toString())
        }

        return urlBuilder.build().toString()
    }

    /**
     * Build a cover art (primary image) URL for an item.
     */
    fun getImageUrl(itemId: String, imageType: String = "Primary", maxWidth: Int = 500): String {
        val cred = credentials ?: throw IllegalStateException("No credentials configured")
        return "${cred.normalizedServerUrl}/Items/$itemId/Images/$imageType" +
                "?maxWidth=$maxWidth&quality=90"
    }

    suspend fun getLyrics(itemId: String): Result<String> {
        credentials ?: return Result.failure(Exception("No credentials"))
        return requestParsed("/Audio/$itemId/Lyrics", parse = CoreEngines::jellyfinLyrics)
    }
}
