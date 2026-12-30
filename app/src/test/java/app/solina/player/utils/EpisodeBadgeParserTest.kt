package app.solina.player.utils

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class EpisodeBadgeParserTest {

    @Test
    fun parsesStandardSeasonEpisode() {
        assertThat(EpisodeBadgeParser.badgeText("The.Body.S01E08.720p.10bit.WEB-DL"))
            .isEqualTo("S01 E08")
        assertThat(EpisodeBadgeParser.badgeText("Show S12E103 finale")).isEqualTo("S12 E103")
        assertThat(EpisodeBadgeParser.badgeText("Show.S00E01.Special")).isEqualTo("S00 E01")
    }

    @Test
    fun parsesLooseVariants() {
        assertThat(EpisodeBadgeParser.badgeText("show s1e8.mkv")).isEqualTo("S01 E08")
        assertThat(EpisodeBadgeParser.badgeText("Show S01 E08")).isEqualTo("S01 E08")
        assertThat(EpisodeBadgeParser.badgeText("Show_S02-E03_1080p")).isEqualTo("S02 E03")
        assertThat(EpisodeBadgeParser.badgeText("Show Season 1 Episode 8")).isEqualTo("S01 E08")
        assertThat(EpisodeBadgeParser.badgeText("Show season.2.episode.10")).isEqualTo("S02 E10")
    }

    @Test
    fun parsesCrossPattern() {
        assertThat(EpisodeBadgeParser.badgeText("Show 1x08 The Episode")).isEqualTo("S01 E08")
        assertThat(EpisodeBadgeParser.badgeText("Show.12x103.mkv")).isEqualTo("S12 E103")
    }

    @Test
    fun parsesDoubleEpisode() {
        assertThat(EpisodeBadgeParser.badgeText("Show.S01E08E09.720p")).isEqualTo("S01 E08-09")
    }

    @Test
    fun rejectsYearsResolutionsAndDates() {
        assertThat(EpisodeBadgeParser.badgeText("Death.Before.Dawn.2026.720p.WEB-DL")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("Movie 1920x1080 BluRay")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("Movie 1280x720")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("Show 2024.01.08")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("Show 2024-12-30")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("Concert 1080p 10bit")).isNull()
    }

    @Test
    fun rejectsBareOrGluedNumbers() {
        assertThat(EpisodeBadgeParser.badgeText("Episode 8")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("Show E08")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("Show EP08")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("XS01E08")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("Show S2024E08")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("Show 3x8")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("Camera video")).isNull()
    }

    @Test
    fun rejectsImplausibleSeasonOrEpisode() {
        assertThat(EpisodeBadgeParser.badgeText("Show S99E01")).isNull()
        assertThat(EpisodeBadgeParser.badgeText("Show S01E00")).isNull()
    }
}
