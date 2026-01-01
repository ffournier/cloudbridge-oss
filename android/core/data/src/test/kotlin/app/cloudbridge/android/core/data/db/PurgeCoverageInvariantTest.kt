// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.db

import app.cloudbridge.android.core.data.db.SyntheticRows.ID_A
import app.cloudbridge.android.core.data.db.SyntheticRows.ID_B
import app.cloudbridge.android.core.data.db.SyntheticRows.ID_C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.sql.Connection

/**
 * Purge invariant (Android): every Room column that holds an asset id is covered by the AssetPurger, or explicitly
 * exempted with a reason. Introspects the exported schema of the current version, so a new entity holding an asset id
 * fails here until it is covered; then proves behaviourally, with the very SQL the DAOs run ([PurgeSql]), that after
 * a purge the id survives in no TEXT column of any photo table (which also catches an id stored under another name
 * or inside JSON).
 */
class PurgeCoverageInvariantTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val schema = RoomSchemaHarness.load(CloudBridgeDatabase.VERSION)

    private fun assetIdColumns(): Set<String> = schema.tables.flatMap { t ->
        t.columns.filter { PurgeSql.isAssetIdColumn(t.name, it.name) }.map { "${t.name}.${it.name}" }
    }.toSet()

    @Test
    fun everyAssetIdColumn_isCoveredOrExempt_andNothingStaleIsListed() {
        val found = assetIdColumns()
        val uncovered = found - PurgeSql.COVERED_COLUMNS.keys - PurgeSql.EXEMPT.keys
        assertTrue("asset-id columns with no purge statement: $uncovered", uncovered.isEmpty())
        val stale = (PurgeSql.COVERED_COLUMNS.keys + PurgeSql.EXEMPT.keys) - found
        assertTrue("coverage entries for columns that no longer exist: $stale", stale.isEmpty())
        assertTrue("a column is either covered or exempt", (PurgeSql.COVERED_COLUMNS.keys intersect PurgeSql.EXEMPT.keys).isEmpty())
        PurgeSql.COVERED_COLUMNS.forEach { (col, sql) ->
            assertTrue("$col's statement runs in the per-id purge", sql in PurgeSql.PER_ID)
            assertTrue("$col's statement names its table", "FROM ${col.substringBefore('.')} " in "$sql " || "UPDATE ${col.substringBefore('.')} " in sql)
        }
    }

    @Test
    fun everyTableExceptTheBackupQueue_isAPhotoTable_wipedAndCounted() {
        val tables = schema.tables.map { it.name }.toSet()
        assertEquals("photo tables = every table but the backup queue", tables - "uploads", PurgeSql.PHOTO_TABLES)
        for (t in PurgeSql.PHOTO_TABLES) {
            assertTrue("$t is cleared by the full wipe", PurgeSql.ALL.any { it == "DELETE FROM $t" })
            assertTrue("$t is counted by the wipe check", "FROM $t)" in PurgeSql.PHOTO_ROW_COUNT)
        }
    }

    @Test
    fun afterAPurge_theIdIsInNoTextColumnOfAnyPhotoTable_andOtherRowsSurvive() {
        RoomSchemaHarness.create(tmp.root, CloudBridgeDatabase.VERSION).use { c ->
            seedCurrent(c)
            assertTrue("seeded: the id is present before the purge", occurrences(c, ID_B).isNotEmpty())

            c.autoCommit = false
            PurgeSql.PER_ID.forEach { sql -> c.exec(sql.replace("(:ids)", "(?)"), ID_B) }
            c.commit()
            c.autoCommit = true

            assertEquals("left after the purge", emptyList<String>(), occurrences(c, ID_B))
            // Unrelated assets keep their rows; covers of other assets are untouched.
            assertEquals(listOf(ID_A, ID_C), c.query("SELECT id FROM assets ORDER BY id").map { it["id"] })
            assertEquals(listOf(ID_A), c.query("SELECT asset_id FROM asset_details").map { it["asset_id"] })
            assertEquals(ID_A, c.query("SELECT cover_id FROM months WHERE month = 11").single()["cover_id"])
            assertEquals("the month row stays, without its cover", null, c.query("SELECT cover_id FROM months WHERE month = 10").single()["cover_id"])
            assertEquals("the album row stays, without its cover", null, c.query("SELECT cover_id FROM albums WHERE id = 'alb1'").single()["cover_id"])
            assertEquals("backup history is never touched", 2, c.query("SELECT COUNT(*) AS n FROM uploads").single()["n"].asInt())
        }
    }

    @Test
    fun theFullWipe_emptiesEveryPhotoTable_andKeepsTheBackupQueue() {
        RoomSchemaHarness.create(tmp.root, CloudBridgeDatabase.VERSION).use { c ->
            seedCurrent(c)
            assertTrue(c.query(PurgeSql.PHOTO_ROW_COUNT).single().values.single().asInt() > 0)
            PurgeSql.ALL.forEach { c.exec(it) }
            assertEquals(0, c.query(PurgeSql.PHOTO_ROW_COUNT).single().values.single().asInt())
            for (id in listOf(ID_A, ID_B)) assertEquals(emptyList<String>(), occurrences(c, id))
            assertEquals(2, c.query("SELECT COUNT(*) AS n FROM uploads").single()["n"].asInt())
        }
    }

    @Test
    fun theSeedCoversEveryTable_soANewEntityMustBeSeededHere() {
        RoomSchemaHarness.create(tmp.root, CloudBridgeDatabase.VERSION).use { c ->
            seedCurrent(c)
            val empty = schema.tables.map { it.name }.filter { c.query("SELECT COUNT(*) AS n FROM `$it`").single()["n"].asInt() == 0 }
            assertTrue("seed realistic rows for: $empty", empty.isEmpty())
            assertFalse(occurrences(c, ID_A).isEmpty())
        }
    }

    /** Realistic current-version data: ID_B is referenced from every photo table, including inside detail JSON. */
    private fun seedCurrent(c: Connection) {
        SyntheticRows.seedV1(c)
        c.exec("UPDATE albums SET cover_id = ? WHERE id = 'alb1'", ID_B)
        c.exec("UPDATE months SET cover_id = ?", ID_A)
        c.exec("INSERT INTO months (year, month, count, cover_id) VALUES (2026, 10, 1, ?)", ID_B)
        c.exec("UPDATE assets SET has_live_video = 1, playback_style = 'live_photo', burst_id = 'burst-1' WHERE id = ?", ID_B)
        for (id in listOf(ID_A, ID_B)) {
            c.exec(
                "INSERT INTO asset_details (asset_id, json, fetched_at_ms) VALUES (?, ?, ?)",
                id, """{"id":"$id","filename":"IMG_9999.HEIC","location":{"lat":1.0,"lon":2.0},"album_ids":["alb1"]}""", 1L,
            )
        }
    }

    /** `table.column` of every TEXT value containing [id], outside the exempt columns. */
    private fun occurrences(c: Connection, id: String): List<String> = schema.tables.flatMap { t ->
        t.columns.filter { it.affinity == "TEXT" && "${t.name}.${it.name}" !in PurgeSql.EXEMPT }.flatMap { col ->
            c.query("SELECT COUNT(*) AS n FROM `${t.name}` WHERE instr(`${col.name}`, ?) > 0", id)
                .single()["n"].asInt().let { n -> if (n > 0) listOf("${t.name}.${col.name}") else emptyList() }
        }
    }

    private fun Any?.asInt(): Int = (this as Number).toInt()
}
