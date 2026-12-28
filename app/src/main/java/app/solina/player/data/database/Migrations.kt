package app.solina.player.data.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import app.solina.player.utils.NaturalSort

/**
 * Returns true if [table] already has a column named [column].
 *
 * Platform Auto Backup can restore a database that reports the right schema version but whose
 * columns have drifted, so migrations guard each `ALTER` with this check instead of assuming a
 * bare `ADD COLUMN` is safe (see the migration notes in CLAUDE.md / CONTRIBUTING).
 */
private fun SupportSQLiteDatabase.hasColumn(table: String, column: String): Boolean {
    query("PRAGMA table_info(`$table`)").use { cursor ->
        val nameIndex = cursor.getColumnIndex("name")
        if (nameIndex < 0) return false
        while (cursor.moveToNext()) {
            if (cursor.getString(nameIndex) == column) return true
        }
    }
    return false
}

private fun SupportSQLiteDatabase.addColumnIfMissing(table: String, column: String, ddl: String) {
    if (!hasColumn(table, column)) {
        execSQL("ALTER TABLE `$table` ADD COLUMN $ddl")
    }
}

/**
 * v1 -> v2: album-artist support for the unified library (issue #8).
 *
 * - `songs.album_artist_id`: id of the *effective* album artist (the song's `album_artist` when
 *   present, otherwise its primary track artist). Source-independent, so the "Group by Album
 *   Artist" Artists tab can collapse on it at runtime without forcing a re-sync.
 * - `navidrome_songs.album_artist` / `jellyfin_songs.album_artist`: carry the server's
 *   album-artist tag through the cloud cache so the unified projection can populate the above.
 *
 * Additive and idempotent — each column is added only when missing. `album_artist_id` is then
 * backfilled to the existing primary artist so the collapsed Artists tab is populated before the
 * next library sync recomputes precise values (e.g. collapsing compilations under one artist).
 */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.addColumnIfMissing("songs", "album_artist_id", "`album_artist_id` INTEGER NOT NULL DEFAULT 0")
        db.addColumnIfMissing("navidrome_songs", "album_artist", "`album_artist` TEXT")
        db.addColumnIfMissing("jellyfin_songs", "album_artist", "`album_artist` TEXT")

        db.execSQL("UPDATE songs SET album_artist_id = artist_id WHERE album_artist_id = 0")

        db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_album_artist_id` ON `songs` (`album_artist_id`)")
    }
}

/**
 * v2 -> v3: opt-in ListenBrainz scrobbling + MusicBrainz identifier storage.
 *
 * - `listenbrainz_pending_listens`: offline scrobble queue. Rows snapshot track metadata at
 *   enqueue time and are deleted on successful submission or permanent rejection.
 * - `songs.mb_recording_id` / `mb_release_id` / `mb_artist_id`: MusicBrainz identifiers, read
 *   from embedded file tags or applied via tag lookup. Scrobbles carry the recording MBID when
 *   known for better server-side matching.
 *
 * Additive and idempotent, per the Auto Backup drift guard above.
 */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
                CREATE TABLE IF NOT EXISTS `listenbrainz_pending_listens` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `listened_at_ms` INTEGER NOT NULL,
                    `track_name` TEXT NOT NULL,
                    `artist_name` TEXT NOT NULL,
                    `release_name` TEXT,
                    `duration_ms` INTEGER,
                    `recording_mbid` TEXT,
                    `source` TEXT NOT NULL,
                    `attempts` INTEGER NOT NULL DEFAULT 0,
                    `created_at_ms` INTEGER NOT NULL
                )
            """.trimIndent()
        )

        db.addColumnIfMissing("songs", "mb_recording_id", "`mb_recording_id` TEXT")
        db.addColumnIfMissing("songs", "mb_release_id", "`mb_release_id` TEXT")
        db.addColumnIfMissing("songs", "mb_artist_id", "`mb_artist_id` TEXT")
    }
}

/**
 * v3 -> v4: audio bookmarks — named position markers inside a track (audiobooks, DJ sets,
 * podcasts), grouped per song on the Bookmarks screen.
 *
 * `audio_bookmarks` snapshots song metadata at save time so a bookmark stays presentable even
 * if the underlying song leaves the library. Additive and idempotent, per the Auto Backup
 * drift guard above.
 */
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
                CREATE TABLE IF NOT EXISTS `audio_bookmarks` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `song_id` TEXT NOT NULL,
                    `song_title` TEXT NOT NULL,
                    `artist_name` TEXT NOT NULL,
                    `album_art_uri` TEXT,
                    `title` TEXT NOT NULL,
                    `timestamp_ms` INTEGER NOT NULL,
                    `created_time` INTEGER NOT NULL
                )
            """.trimIndent()
        )
    }
}

/** v4 -> v5: app-private offline copies of Navidrome and Jellyfin tracks. */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
                CREATE TABLE IF NOT EXISTS `offline_tracks` (
                    `download_id` TEXT NOT NULL,
                    `attempt_id` TEXT NOT NULL,
                    `song_id` TEXT NOT NULL,
                    `source_uri` TEXT NOT NULL,
                    `provider` TEXT NOT NULL,
                    `title` TEXT NOT NULL,
                    `mime_type` TEXT,
                    `local_path` TEXT,
                    `state` TEXT NOT NULL,
                    `bytes_downloaded` INTEGER NOT NULL,
                    `total_bytes` INTEGER,
                    `created_at` INTEGER NOT NULL,
                    `updated_at` INTEGER NOT NULL,
                    `error_message` TEXT,
                    PRIMARY KEY(`download_id`)
                )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_offline_tracks_source_uri` " +
                "ON `offline_tracks` (`source_uri`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_offline_tracks_song_id` " +
                "ON `offline_tracks` (`song_id`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_offline_tracks_state` " +
                "ON `offline_tracks` (`state`)"
        )
    }
}

/**
 * v5 -> v6: playlist positions are unique, while song ids may repeat.
 *
 * M3U playlists can intentionally contain the same track more than once. The previous
 * `(playlist_id, song_id)` primary key silently collapsed those entries during persistence.
 * Existing rows are copied in their current order and assigned dense positions so even legacy
 * databases with duplicate sort values migrate without dropping a song.
 */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS `playlist_songs_v6`")
        db.execSQL(
            """
                CREATE TABLE `playlist_songs_v6` (
                    `playlist_id` TEXT NOT NULL,
                    `song_id` TEXT NOT NULL,
                    `sort_order` INTEGER NOT NULL,
                    PRIMARY KEY(`playlist_id`, `sort_order`)
                )
            """.trimIndent()
        )
        db.execSQL(
            """
                INSERT INTO `playlist_songs_v6` (`playlist_id`, `song_id`, `sort_order`)
                SELECT
                    `playlist_id`,
                    `song_id`,
                    ROW_NUMBER() OVER (
                        PARTITION BY `playlist_id`
                        ORDER BY `sort_order`, `rowid`
                    ) - 1
                FROM `playlist_songs`
            """.trimIndent()
        )
        db.execSQL("DROP TABLE `playlist_songs`")
        db.execSQL("ALTER TABLE `playlist_songs_v6` RENAME TO `playlist_songs`")
        db.execSQL(
            "CREATE INDEX `index_playlist_songs_playlist_id_sort_order` " +
                "ON `playlist_songs` (`playlist_id`, `sort_order`)"
        )
        db.execSQL(
            "CREATE INDEX `index_playlist_songs_song_id` ON `playlist_songs` (`song_id`)"
        )
    }
}


/**
 * v6 -> v7: natural sort keys, normalized search text, and stored file sizes.
 *
 * Every column is additive with a safe default, then existing rows are backfilled in Kotlin so
 * Persian/Arabic titles order by the Persian alphabet immediately after the upgrade, before
 * any rescan. `size_bytes` starts at 0 (unknown, sorted last) for existing rows; the next
 * MediaStore/cloud sync fills it from MediaStore SIZE / the server's size field. No table is
 * dropped or rebuilt, so favorites, playlists, engagements, and lyrics are untouched.
 */
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val songTextColumns = listOf(
            "title_sort_key",
            "artist_sort_key",
            "album_sort_key",
            "album_artist_sort_key",
            "folder_sort_key",
            "file_name_sort_key",
            "title_search_text",
            "artist_search_text"
        )
        db.addColumnIfMissing("songs", "size_bytes", "`size_bytes` INTEGER NOT NULL DEFAULT 0")
        songTextColumns.forEach { column ->
            db.addColumnIfMissing("songs", column, "`$column` TEXT NOT NULL DEFAULT ''")
        }
        listOf(
            "title_sort_key",
            "artist_sort_key",
            "album_artist_sort_key",
            "title_search_text",
            "artist_search_text"
        ).forEach { column ->
            db.addColumnIfMissing("albums", column, "`$column` TEXT NOT NULL DEFAULT ''")
        }
        db.addColumnIfMissing(
            "artists",
            "name_sort_key",
            "`name_sort_key` TEXT NOT NULL DEFAULT ''"
        )
        db.addColumnIfMissing(
            "artists",
            "name_search_text",
            "`name_search_text` TEXT NOT NULL DEFAULT ''"
        )
        db.addColumnIfMissing(
            "navidrome_songs",
            "size_bytes",
            "`size_bytes` INTEGER NOT NULL DEFAULT 0"
        )
        db.addColumnIfMissing(
            "jellyfin_songs",
            "size_bytes",
            "`size_bytes` INTEGER NOT NULL DEFAULT 0"
        )

        backfillSongSortKeys(db)
        backfillAlbumSortKeys(db)
        backfillArtistSortKeys(db)

        listOf(
            "title_sort_key",
            "artist_sort_key",
            "album_sort_key",
            "album_artist_sort_key",
            "folder_sort_key",
            "file_name_sort_key",
            "size_bytes"
        ).forEach { column ->
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_songs_$column` ON `songs` (`$column`)"
            )
        }
        listOf("title_sort_key", "artist_sort_key", "album_artist_sort_key").forEach { column ->
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_albums_$column` ON `albums` (`$column`)"
            )
        }
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_artists_name_sort_key` " +
                "ON `artists` (`name_sort_key`)"
        )
    }

    private fun backfillSongSortKeys(db: SupportSQLiteDatabase) {
        val rows = mutableListOf<Array<Any?>>()
        db.query(
            "SELECT id, title, artist_name, album_name, album_artist, " +
                "parent_directory_path, file_path FROM songs"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val title = cursor.getString(1).orEmpty()
                val artist = cursor.getString(2).orEmpty()
                val album = cursor.getString(3).orEmpty()
                val albumArtist = if (cursor.isNull(4)) null else cursor.getString(4)
                val parent = cursor.getString(5).orEmpty()
                val filePath = cursor.getString(6).orEmpty()
                rows.add(
                    arrayOf(
                        NaturalSort.key(title),
                        NaturalSort.key(artist),
                        NaturalSort.key(album),
                        NaturalSort.albumArtistKey(albumArtist, artist),
                        NaturalSort.folderKey(parent),
                        NaturalSort.fileNameKey(filePath),
                        NaturalSort.searchText(title),
                        NaturalSort.searchText(artist),
                        cursor.getLong(0)
                    )
                )
            }
        }
        rows.forEach { row ->
            db.execSQL(
                "UPDATE songs SET title_sort_key = ?, artist_sort_key = ?, " +
                    "album_sort_key = ?, album_artist_sort_key = ?, folder_sort_key = ?, " +
                    "file_name_sort_key = ?, title_search_text = ?, artist_search_text = ? " +
                    "WHERE id = ?",
                row
            )
        }
    }

    private fun backfillAlbumSortKeys(db: SupportSQLiteDatabase) {
        val rows = mutableListOf<Array<Any?>>()
        db.query("SELECT id, title, artist_name, album_artist FROM albums").use { cursor ->
            while (cursor.moveToNext()) {
                val title = cursor.getString(1).orEmpty()
                val artist = cursor.getString(2).orEmpty()
                val albumArtist = if (cursor.isNull(3)) null else cursor.getString(3)
                rows.add(
                    arrayOf(
                        NaturalSort.key(title),
                        NaturalSort.key(artist),
                        NaturalSort.albumArtistKey(albumArtist, artist),
                        NaturalSort.searchText(title),
                        NaturalSort.searchText(artist),
                        cursor.getLong(0)
                    )
                )
            }
        }
        rows.forEach { row ->
            db.execSQL(
                "UPDATE albums SET title_sort_key = ?, artist_sort_key = ?, " +
                    "album_artist_sort_key = ?, title_search_text = ?, " +
                    "artist_search_text = ? WHERE id = ?",
                row
            )
        }
    }

    private fun backfillArtistSortKeys(db: SupportSQLiteDatabase) {
        val rows = mutableListOf<Array<Any?>>()
        db.query("SELECT id, name FROM artists").use { cursor ->
            while (cursor.moveToNext()) {
                rows.add(
                    arrayOf(
                        NaturalSort.key(cursor.getString(1).orEmpty()),
                        NaturalSort.searchText(cursor.getString(1).orEmpty()),
                        cursor.getLong(0)
                    )
                )
            }
        }
        rows.forEach { row ->
            db.execSQL("UPDATE artists SET name_sort_key = ?, name_search_text = ? WHERE id = ?", row)
        }
    }
}

/**
 * v7 -> v8: genre sort key for the opt-in Genre song sort.
 *
 * Additive column with a safe default, backfilled in Kotlin so Persian/Arabic genre
 * names order by the Persian alphabet (same NaturalSort key as title/artist) instead
 * of SQLite code-point order. Unknown genres get the unknown key and sort last.
 */
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.addColumnIfMissing(
            "songs",
            "genre_sort_key",
            "`genre_sort_key` TEXT NOT NULL DEFAULT ''"
        )
        val rows = mutableListOf<Array<Any?>>()
        db.query("SELECT id, genre FROM songs").use { cursor ->
            while (cursor.moveToNext()) {
                val genre = if (cursor.isNull(1)) null else cursor.getString(1)
                rows.add(arrayOf(NaturalSort.key(genre.orEmpty()), cursor.getLong(0)))
            }
        }
        rows.forEach { row ->
            db.execSQL("UPDATE songs SET genre_sort_key = ? WHERE id = ?", row)
        }
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_songs_genre_sort_key` " +
                "ON `songs` (`genre_sort_key`)"
        )
    }
}
