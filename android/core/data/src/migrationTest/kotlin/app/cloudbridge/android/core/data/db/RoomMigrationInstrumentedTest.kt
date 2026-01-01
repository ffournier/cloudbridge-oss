// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.db

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The same v1 → v2 check as the JVM `RoomMigrationTest`, through Room's own `MigrationTestHelper` on a device
 * runtime (emulator only; never on a personal phone). Synthetic rows only.
 */
@RunWith(AndroidJUnit4::class)
class RoomMigrationInstrumentedTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        CloudBridgeDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun v1ToCurrent_validatesAgainstTheExportedSchema_andKeepsRows() {
        helper.createDatabase(DB, 1).apply {
            execSQL(
                """INSERT INTO assets (id, created_at, created_at_ms, media_type, subtypes, width, height, duration_s,
                   favorite, has_thumb, original_cached) VALUES ('$ID', '2026-11-01T10:00:00Z', 1793000000000, 'image',
                   'live', 4032, 3024, NULL, 0, 1, 0)""",
            )
            execSQL("INSERT INTO list_members (list_key, asset_id) VALUES ('filter:all', '$ID')")
            execSQL(
                """INSERT INTO uploads (content_uri, media_store_id, display_name, mime, media_type, size_bytes,
                   captured_at_ms, relative_path, received_bytes, state, attempts, next_attempt_at_ms, created_at_ms,
                   updated_at_ms, modified_at_ms, sha_retries) VALUES ('content://media/external/images/media/1', 1,
                   'IMG_0001.jpg', 'image/jpeg', 'image', 10, 1, 'DCIM/Camera/', 10, 'asset_confirmed', 1, 0, 1, 1, 0, 0)""",
            )
            close()
        }

        helper.runMigrationsAndValidate(DB, CloudBridgeDatabase.VERSION, true, *ALL_MIGRATIONS).close()

        val db = Room.databaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, CloudBridgeDatabase::class.java, DB)
            .addMigrations(*ALL_MIGRATIONS)
            .build()
        try {
            runBlocking {
                assertEquals(true, db.assetDao().exists(ID))
            }
            db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM uploads WHERE state = 'asset_confirmed'").use {
                it.moveToFirst()
                assertEquals("backup history kept", 1, it.getInt(0))
            }
        } finally {
            db.close()
        }
    }

    private companion object {
        const val DB = "migration-test.db"
        const val ID = "aaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}
