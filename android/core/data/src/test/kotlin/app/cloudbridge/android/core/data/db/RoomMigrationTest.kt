// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.sql.Connection

/**
 * Every Room upgrade is lossless and lands exactly on the exported schema of the next version.
 * The database is created from the exported v1 schema (what the app on the phone has today), filled with synthetic
 * rows in every table, migrated with the statements that ship ([MigrationSteps]), then compared with the exported
 * schema of the target version the way Room's own validation would compare it.
 */
class RoomMigrationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun everyVersionHasAnExportedSchema_andEveryStepHasAMigration() {
        for (v in 1..CloudBridgeDatabase.VERSION) {
            assertTrue("schema $v exported", RoomSchemaHarness.schemaFile(v).isFile)
            assertEquals(v, RoomSchemaHarness.load(v).version)
        }
        for (from in 1 until CloudBridgeDatabase.VERSION) {
            assertNotNull("migration $from -> ${from + 1}", MigrationSteps.ALL[from])
        }
        assertEquals("no migration beyond the current version", CloudBridgeDatabase.VERSION - 1, MigrationSteps.ALL.size)
        assertEquals(
            (1 until CloudBridgeDatabase.VERSION).map { it to it + 1 },
            ALL_MIGRATIONS.map { it.startVersion to it.endVersion },
        )
    }

    @Test
    fun migrationsFromEveryOldVersion_reachTheCurrentExportedSchema() {
        val target = RoomSchemaHarness.load(CloudBridgeDatabase.VERSION)
        for (start in 1 until CloudBridgeDatabase.VERSION) {
            RoomSchemaHarness.create(tmp.root, start).use { conn ->
                for (from in start until CloudBridgeDatabase.VERSION) RoomSchemaHarness.migrate(conn, MigrationSteps.ALL.getValue(from))
                assertSchema(target, conn)
            }
        }
    }

    @Test
    fun v1ToV2_keepsEveryRow_ofEveryTable_includingTheBackupHistory() {
        RoomSchemaHarness.create(tmp.root, 1).use { conn ->
            SyntheticRows.seedV1(conn)
            val before = SyntheticRows.v1Tables.associateWith { conn.dump(it) }

            RoomSchemaHarness.migrate(conn, MigrationSteps.V1_TO_V2)

            for ((table, rows) in before) {
                val after = conn.dump(table)
                assertEquals("$table row count", rows.size, after.size)
                rows.zip(after).forEach { (old, new) ->
                    for ((col, value) in old) {
                        if (table == "list_remote_keys" && col == "refreshed_at_ms") continue // deliberately reset
                        assertEquals("$table.$col kept", value, new[col])
                    }
                }
            }
            // New columns take their defaults; cached lists are marked stale (refetched on the next visit), not dropped.
            conn.dump("assets").forEach { r ->
                assertEquals(0, (r["has_live_video"] as Number).toInt())
                assertEquals(null, r["playback_style"])
                assertEquals(null, r["burst_id"])
            }
            assertTrue(conn.dump("albums").all { it["smart_type"] == null })
            assertTrue(conn.dump("list_remote_keys").all { (it["refreshed_at_ms"] as Number).toLong() == 0L })
            assertEquals(0, conn.dump("asset_details").size)
            // The migrated database accepts v2 rows.
            conn.exec(
                "INSERT INTO asset_details (asset_id, json, fetched_at_ms) VALUES (?, ?, ?)",
                SyntheticRows.ID_A, "{\"id\":\"${SyntheticRows.ID_A}\"}", 1L,
            )
            conn.exec("UPDATE assets SET has_live_video = 1, playback_style = 'live_photo' WHERE id = ?", SyntheticRows.ID_A)
            assertSchema(RoomSchemaHarness.load(2), conn)
        }
    }

    @Test
    fun aFailingStepRollsBack_andLeavesTheV1DatabaseUntouched() {
        RoomSchemaHarness.create(tmp.root, 1).use { conn ->
            SyntheticRows.seedV1(conn)
            val before = SyntheticRows.v1Tables.associateWith { conn.dump(it) }
            try {
                RoomSchemaHarness.migrate(conn, MigrationSteps.V1_TO_V2 + "SELECT * FROM no_such_table")
                fail("the broken step must throw")
            } catch (_: java.sql.SQLException) {
            }
            assertSchema(RoomSchemaHarness.load(1), conn)
            for ((table, rows) in before) assertEquals(table, rows, conn.dump(table))
        }
    }

    private fun assertSchema(expected: RoomSchemaHarness.ExportedSchema, conn: Connection) {
        val live = RoomSchemaHarness.read(conn)
        assertEquals("tables", expected.tables.map { it.name }, live.map { it.name })
        expected.tables.zip(live).forEach { (e, l) -> assertEquals("table ${e.name}", e.shape(), l.shape()) }
    }
}

internal fun Connection.dump(table: String): List<Map<String, Any?>> {
    val pk = RoomSchemaHarness.read(this).first { it.name == table }.columns.filter { it.pkPosition > 0 }
        .sortedBy { it.pkPosition }.joinToString(", ") { "`${it.name}`" }
    return query("SELECT * FROM `$table` ORDER BY $pk")
}

/** Synthetic library and backup rows (no real ids, names or places). */
internal object SyntheticRows {
    // Shaped like hub asset ids (26 chars of base32) but made up.
    const val ID_A = "aaaaaaaaaaaaaaaaaaaaaaaaaa"
    const val ID_B = "bbbbbbbbbbbbbbbbbbbbbbbbbb"
    const val ID_C = "cccccccccccccccccccccccccc"

    val v1Tables = listOf("assets", "list_members", "list_remote_keys", "albums", "months", "uploads")

    fun seedV1(c: Connection) {
        for ((i, id) in listOf(ID_A, ID_B, ID_C).withIndex()) {
            c.exec(
                """INSERT INTO assets (id, created_at, created_at_ms, media_type, subtypes, width, height, duration_s,
                   favorite, has_thumb, original_cached) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                id, "2026-11-0${i + 1}T10:00:00Z", 1_793_000_000_000L + i, if (i == 2) "video" else "image",
                if (i == 0) "live,hdr" else "", 4032, 3024, if (i == 2) 12.5 else null, i % 2, 1, 0,
            )
            c.exec("INSERT INTO list_members (list_key, asset_id) VALUES (?, ?)", "filter:all", id)
        }
        c.exec("INSERT INTO list_members (list_key, asset_id) VALUES (?, ?)", "album:alb1:all", ID_B)
        c.exec("INSERT INTO list_remote_keys (list_key, next_cursor, end_reached, refreshed_at_ms) VALUES (?, ?, ?, ?)", "filter:all", "cur-1", 0, 1_793_000_100_000L)
        c.exec("INSERT INTO list_remote_keys (list_key, next_cursor, end_reached, refreshed_at_ms) VALUES (?, ?, ?, ?)", "album:alb1:all", null, 1, 1_793_000_200_000L)
        c.exec("INSERT INTO albums (id, title, kind, parent_id, count, cover_id, position) VALUES (?, ?, ?, ?, ?, ?, ?)", "alb1", "Synthetic trip", "album", "fold1", 1, ID_B, 0)
        c.exec("INSERT INTO albums (id, title, kind, parent_id, count, cover_id, position) VALUES (?, ?, ?, ?, ?, ?, ?)", "fold1", "Synthetic folder", "folder", null, 0, null, 1)
        c.exec("INSERT INTO months (year, month, count, cover_id) VALUES (?, ?, ?, ?)", 2026, 11, 3, ID_A)
        c.exec(
            """INSERT INTO uploads (content_uri, media_store_id, display_name, mime, media_type, size_bytes, captured_at_ms,
               relative_path, sha256, upload_id, received_bytes, state, error, attempts, next_attempt_at_ms, photos_asset_id,
               created_at_ms, updated_at_ms, confirmed_at_ms, modified_at_ms, generation, sha_retries)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            "content://media/external/images/media/101", 101L, "IMG_0001.jpg", "image/jpeg", "image", 2_000_000L, 1_793_000_000_000L,
            "DCIM/Camera/", "ab".repeat(32), "up-1", 2_000_000L, "asset_confirmed", null, 1, 0L, ID_C,
            1_793_000_000_000L, 1_793_000_500_000L, 1_793_000_500_000L, 1_793_000_000_000L, 7L, 0,
        )
        c.exec(
            """INSERT INTO uploads (content_uri, media_store_id, display_name, mime, media_type, size_bytes, captured_at_ms,
               relative_path, received_bytes, state, attempts, next_attempt_at_ms, created_at_ms, updated_at_ms,
               modified_at_ms, sha_retries)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            "content://media/external/video/media/102", 102L, "VID_0002.mp4", "video/mp4", "video", 90_000_000L, 1_793_000_100_000L,
            "DCIM/Camera/", 0L, "queued", 0, 0L, 1_793_000_100_000L, 1_793_000_100_000L, 0L, 0,
        )
    }
}
