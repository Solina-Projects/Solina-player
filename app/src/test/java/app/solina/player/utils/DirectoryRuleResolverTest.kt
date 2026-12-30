package app.solina.player.utils

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectoryRuleResolverTest {

    @Test
    fun excludeThenIncludePath_pathBecomesVisibleAgain() {
        val targetPath = "/storage/emulated/0/Music"

        val excluded = DirectoryRuleResolver(allowed = emptySet(), blocked = setOf(targetPath))
        assertTrue(excluded.isBlocked(targetPath))

        val includedAgain = DirectoryRuleResolver(allowed = emptySet(), blocked = emptySet())
        assertFalse(includedAgain.isBlocked(targetPath))
    }

    @Test
    fun includeThenExcludePath_pathBecomesHidden() {
        val targetPath = "/storage/emulated/0/Music"

        val included = DirectoryRuleResolver(allowed = emptySet(), blocked = emptySet())
        assertFalse(included.isBlocked(targetPath))

        val excluded = DirectoryRuleResolver(allowed = emptySet(), blocked = setOf(targetPath))
        assertTrue(excluded.isBlocked(targetPath))
    }

    @Test
    fun nestedAllow_insideBlockedParent_isRespected() {
        val resolver = DirectoryRuleResolver(
            allowed = setOf("/storage/emulated/0/Music/Favorites"),
            blocked = setOf("/storage/emulated/0/Music")
        )

        assertTrue(resolver.isBlocked("/storage/emulated/0/Music"))
        assertTrue(resolver.isBlocked("/storage/emulated/0/Music/Albums"))
        assertFalse(resolver.isBlocked("/storage/emulated/0/Music/Favorites"))
        assertFalse(resolver.isBlocked("/storage/emulated/0/Music/Favorites/Chill"))
    }

    @Test
    fun siblingPath_outsideBlockedTree_staysVisible() {
        val resolver = DirectoryRuleResolver(
            allowed = emptySet(),
            blocked = setOf("/storage/emulated/0/Music")
        )

        assertFalse(resolver.isBlocked("/storage/emulated/0/Podcasts"))
    }

    @Test
    fun siblingPrefixWithoutSlashBoundary_staysVisible() {
        val resolver = DirectoryRuleResolver(allowed = emptySet(), blocked = setOf("/Music"))

        assertFalse(resolver.isBlocked("/Music2"))
        assertTrue(resolver.isBlocked("/Music/x"))
    }

    @Test
    fun matchingIsCaseInsensitiveAndAllowedWinsTies() {
        val resolver = DirectoryRuleResolver(
            allowed = setOf("/music/favorites"),
            blocked = setOf("/MUSIC")
        )

        assertTrue(resolver.isBlocked("/Music/Albums"))
        assertFalse(resolver.isBlocked("/MUSIC/FAVORITES/x"))

        val tie = DirectoryRuleResolver(allowed = setOf("/Music"), blocked = setOf("/Music"))
        assertFalse(tie.isBlocked("/Music/x"))
    }

    @Test
    fun trailingSlashAndBlankRoots_normalizeAway() {
        val resolver = DirectoryRuleResolver(
            allowed = emptySet(),
            blocked = setOf("/Music/", "  ")
        )

        assertTrue(resolver.isBlocked("/Music"))
        assertFalse(resolver.isBlocked("/Other"))
    }

    @Test
    fun batchClassification_matchesSingleCallsInOrder() {
        val resolver = DirectoryRuleResolver(
            allowed = setOf("/Music/Favorites"),
            blocked = setOf("/Music")
        )
        val paths = listOf("/Music", "/Music/Favorites/x", "/Podcasts", "/Music/Albums")

        assertEquals(
            listOf(true, false, false, true),
            resolver.isBlockedBatch(paths)
        )
        assertEquals(
            paths.map { resolver.isBlocked(it) },
            resolver.isBlockedBatch(paths)
        )
    }
}
