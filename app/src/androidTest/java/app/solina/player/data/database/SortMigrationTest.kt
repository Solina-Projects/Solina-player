package app.solina.player.data.database

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solina.player.utils.NaturalSort
import com.google.common.truth.Truth.assertThat
import java.io.IOException
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SortMigrationTest {

    @get:Rule
    val migrationHelper = MigrationTestHelper(
        instrumentation = InstrumentationRegistry.getInstrumentation(),
        databaseClass = SolinaPlayerDatabase::class.java,
    )

    @Test
    @Throws(IOException::class)
    fun migrationFromSixToSevenBackfillsSortKeysAndPreservesRows() {
        migrationHelper.createDatabase(DATABASE_NAME, 6).apply {
            execSQL(
                "INSERT INTO songs (id, title, artist_name, artist_id, album_name, album_id, " +
                    "content_uri_string, duration, file_path, parent_directory_path) VALUES " +
                    "(1, 'Track 10', 'يوسف', 1, 'Album', 1, 'content://1', 1000, " +
                    "'/music/Track 10.mp3', '/music')"
            )
            execSQL(
                "INSERT INTO albums (id, title, artist_name, artist_id, song_count, " +
                    "date_added, year) VALUES (1, 'Album', 'يوسف', 1, 1, 100, 2001)"
            )
            execSQL(
                "INSERT INTO artists (id, name, track_count) VALUES (1, 'يوسف', 1)"
            )
            execSQL(
                "INSERT INTO favorites (songId, isFavorite, timestamp) VALUES (1, 1, 123)"
            )
            close()
        }

        migrationHelper.runMigrationsAndValidate(
            name = DATABASE_NAME,
            version = 7,
            validateDroppedTables = true,
            MIGRATION_6_7,
        ).use { database ->
            assertThat(database.singleString("SELECT title_sort_key FROM songs WHERE id = 1"))
                .isEqualTo(NaturalSort.key("Track 10"))
            assertThat(database.singleString("SELECT artist_sort_key FROM songs WHERE id = 1"))
                .isEqualTo(NaturalSort.key("یوسف"))
            assertThat(database.singleString("SELECT title_search_text FROM songs WHERE id = 1"))
                .isEqualTo("track 10")
            // Size is unknown (0) until the next sync backfills it from MediaStore.
            assertThat(database.singleLong("SELECT size_bytes FROM songs WHERE id = 1"))
                .isEqualTo(0L)
            assertThat(database.singleString("SELECT title_sort_key FROM albums WHERE id = 1"))
                .isEqualTo(NaturalSort.key("Album"))
            assertThat(database.singleString("SELECT name_sort_key FROM artists WHERE id = 1"))
                .isEqualTo(NaturalSort.key("یوسف"))
            assertThat(database.singleLong("SELECT timestamp FROM favorites WHERE songId = 1"))
                .isEqualTo(123L)
        }
    }

    private fun SupportSQLiteDatabase.singleString(sql: String): String =
        query(sql).use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            cursor.getString(0)
        }

    private fun SupportSQLiteDatabase.singleLong(sql: String): Long =
        query(sql).use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            cursor.getLong(0)
        }

    private companion object {
        const val DATABASE_NAME = "sort-migration-test"
    }
}
