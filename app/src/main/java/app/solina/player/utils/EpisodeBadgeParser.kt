package app.solina.player.utils

/**
 * Confident episode badge parsing for video thumbnails (2026-12-30).
 *
 * Only patterns that unambiguously mean season/episode produce a badge:
 * `S01E08`, `s1e8`, `S01 E08`, `1x08`, `Season 1 Episode 8`, and a
 * double episode `S01E08E09`. Anything else — years, resolutions
 * (`1920x1080`, `720p`), dates, bare episode numbers — returns null so
 * the thumbnail simply shows no badge instead of a wrong guess.
 */
object EpisodeBadgeParser {

    data class Episode(val season: Int, val episode: Int, val episodeEnd: Int? = null) {
        /** Badge text, always Western digits and LTR: `S01 E08`. */
        val badgeText: String
            get() {
                val base = "S${season.toString().padStart(2, '0')} " +
                    "E${episode.toString().padStart(2, '0')}"
                return if (episodeEnd != null && episodeEnd > episode) {
                    "$base-${episodeEnd.toString().padStart(2, '0')}"
                } else {
                    base
                }
            }
    }

    // S01E08 / s1e8 / S01.E08, optional second episode E09. The
    // lookarounds keep it from matching inside a longer alphanumeric
    // token (e.g. a hash or a year glued to the marker).
    private val seasonEpisode = Regex(
        """(?i)(?<![A-Za-z0-9])S(\d{1,2})[ ._-]?E(\d{1,3})(?:[ ._-]?E(\d{1,3}))?(?!\d)"""
    )

    // 1x08 / 12x103. Season is 1-2 digits and must not be part of a
    // longer number, which is what rejects 1920x1080 and 1280x720.
    private val crossPattern = Regex(
        """(?<![A-Za-z0-9])(\d{1,2})x(\d{2,3})(?!\d)"""
    )

    private val spelledOut = Regex(
        """(?i)(?<![A-Za-z])season[ ._-]*(\d{1,2})\b[^A-Za-z0-9]{0,12}episode[ ._-]*(\d{1,3})(?!\d)"""
    )

    fun parse(title: String): Episode? {
        if (title.isBlank()) return null
        seasonEpisode.find(title)?.let { match ->
            val season = match.groupValues[1].toIntOrNull() ?: return@let
            val episode = match.groupValues[2].toIntOrNull() ?: return@let
            val episodeEnd = match.groupValues[3].toIntOrNull()
            if (isPlausible(season, episode)) {
                return Episode(season, episode, episodeEnd?.takeIf { isPlausible(season, it) })
            }
        }
        spelledOut.find(title)?.let { match ->
            val season = match.groupValues[1].toIntOrNull() ?: return@let
            val episode = match.groupValues[2].toIntOrNull() ?: return@let
            if (isPlausible(season, episode)) return Episode(season, episode)
        }
        crossPattern.find(title)?.let { match ->
            val season = match.groupValues[1].toIntOrNull() ?: return@let
            val episode = match.groupValues[2].toIntOrNull() ?: return@let
            if (isPlausible(season, episode)) return Episode(season, episode)
        }
        return null
    }

    fun badgeText(title: String): String? = parse(title)?.badgeText

    private fun isPlausible(season: Int, episode: Int): Boolean =
        season in 0..50 && episode in 1..999
}
