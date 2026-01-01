// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Room migrations. Rules:
 * - Every step is additive and lossless: no table is dropped or rebuilt, so the backup queue (`uploads`, the phone's
 *   backup history) and the cached library survive every upgrade.
 * - No destructive fallback is configured. A missing step is a crash in testing, never a silent wipe on a phone.
 * - Each step is plain SQL in [MigrationSteps], so the JVM test (`RoomMigrationTest`) runs exactly the statements
 *   that ship against a database built from the exported schema of the previous version, and compares the result
 *   with the exported schema of the next one. The instrumented `RoomMigrationInstrumentedTest` runs the same steps
 *   through Room's `MigrationTestHelper`.
 * - Any new column or table that holds an asset id must also be added to [PurgeSql] (see its rule).
 */
object MigrationSteps {
    /**
     * v1 → v2 (viewer details, Live Photos, bursts):
     * - `assets` gains the optional viewer fields `has_live_video`, `playback_style`, `burst_id`;
     * - `albums` gains `smart_type` (§3a);
     * - new `asset_details`: the offline copy of the asset detail for the info panel;
     * - every cached list is marked stale (`refreshed_at_ms = 0`) so the next visit refetches it and fills the new
     *   columns. Nothing is deleted: offline browsing keeps working with the cached rows until then.
     */
    val V1_TO_V2: List<String> = listOf(
        "ALTER TABLE `assets` ADD COLUMN `has_live_video` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `assets` ADD COLUMN `playback_style` TEXT",
        "ALTER TABLE `assets` ADD COLUMN `burst_id` TEXT",
        "ALTER TABLE `albums` ADD COLUMN `smart_type` TEXT",
        "CREATE TABLE IF NOT EXISTS `asset_details` (`asset_id` TEXT NOT NULL, `json` TEXT NOT NULL, " +
            "`fetched_at_ms` INTEGER NOT NULL, PRIMARY KEY(`asset_id`))",
        "UPDATE `list_remote_keys` SET `refreshed_at_ms` = 0",
    )

    /** `from` version → statements to reach `from + 1`. */
    val ALL: Map<Int, List<String>> = mapOf(1 to V1_TO_V2)
}

private class SqlMigration(from: Int, private val statements: List<String>) : Migration(from, from + 1) {
    override fun migrate(db: SupportSQLiteDatabase) {
        statements.forEach(db::execSQL)
    }
}

/** Every migration, in order, for `Room.databaseBuilder(...).addMigrations(*ALL_MIGRATIONS)`. */
val ALL_MIGRATIONS: Array<Migration> =
    MigrationSteps.ALL.toSortedMap().map { (from, sql) -> SqlMigration(from, sql) }.toTypedArray<Migration>()
