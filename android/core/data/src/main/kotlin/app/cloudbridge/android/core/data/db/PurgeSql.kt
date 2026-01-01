// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.db

/**
 * Every SQL statement of the §5b purge, in one place. The DAOs use these constants in their `@Query` annotations,
 * and `PurgeCoverageInvariantTest` runs the very same statements against the exported Room schema, so the purge that
 * ships and the purge that is tested can never drift apart.
 *
 * Purge rule: every column of the Room schema that holds an asset id (`id` of `assets`, any `asset_id` or
 * `*_asset_id`, any `cover_id`) is listed in [COVERED_COLUMNS] with the statement that removes it, or in [EXEMPT]
 * with the reason it is kept. A new entity that holds an asset id fails the invariant test until it is covered.
 */
object PurgeSql {
    const val DELETE_MEMBERS = "DELETE FROM list_members WHERE asset_id IN (:ids)"
    const val DELETE_ASSETS = "DELETE FROM assets WHERE id IN (:ids)"
    const val DROP_ALBUM_COVERS = "UPDATE albums SET cover_id = NULL WHERE cover_id IN (:ids)"
    const val DROP_MONTH_COVERS = "UPDATE months SET cover_id = NULL WHERE cover_id IN (:ids)"
    const val DELETE_DETAILS = "DELETE FROM asset_details WHERE asset_id IN (:ids)"

    /** Per-id purge, in the order `RoomPhotoRowStore.deleteAssets` runs it (one transaction). */
    val PER_ID: List<String> = listOf(DELETE_MEMBERS, DELETE_ASSETS, DROP_ALBUM_COVERS, DROP_MONTH_COVERS, DELETE_DETAILS)

    const val CLEAR_MEMBERS = "DELETE FROM list_members"
    const val CLEAR_REMOTE_KEYS = "DELETE FROM list_remote_keys"
    const val CLEAR_ASSETS = "DELETE FROM assets"
    const val CLEAR_ALBUMS = "DELETE FROM albums"
    const val CLEAR_MONTHS = "DELETE FROM months"
    const val CLEAR_DETAILS = "DELETE FROM asset_details"

    /** Full photo wipe (reset, unpair, startup wipe), in the order `RoomPhotoRowStore.deleteAllPhotoRows` runs it. */
    val ALL: List<String> = listOf(CLEAR_MEMBERS, CLEAR_REMOTE_KEYS, CLEAR_ASSETS, CLEAR_ALBUMS, CLEAR_MONTHS, CLEAR_DETAILS)

    /** Rows across every photo table: zero means the wipe is verified (NEW-3). The backup queue is not a photo table. */
    const val PHOTO_ROW_COUNT =
        """SELECT (SELECT COUNT(*) FROM assets) + (SELECT COUNT(*) FROM list_members) + (SELECT COUNT(*) FROM list_remote_keys)
           + (SELECT COUNT(*) FROM albums) + (SELECT COUNT(*) FROM months) + (SELECT COUNT(*) FROM asset_details)"""

    /** Photo tables counted by [PHOTO_ROW_COUNT] and cleared by [ALL]. */
    val PHOTO_TABLES: Set<String> = setOf("assets", "list_members", "list_remote_keys", "albums", "months", "asset_details")

    /** `table.column` → the per-id statement that removes or nulls it. */
    val COVERED_COLUMNS: Map<String, String> = mapOf(
        "assets.id" to DELETE_ASSETS,
        "list_members.asset_id" to DELETE_MEMBERS,
        "albums.cover_id" to DROP_ALBUM_COVERS,
        "months.cover_id" to DROP_MONTH_COVERS,
        "asset_details.asset_id" to DELETE_DETAILS,
    )

    /**
     * Asset-id columns deliberately kept by the purge, with the reason. `uploads.photos_asset_id` is this phone's own
     * backup history: the id of the asset its upload created in Apple Photos. It holds no hub content, is never used to
     * render anything, and the purge never touches the backup queue (docs/ANDROID.md, "Backup").
     */
    val EXEMPT: Map<String, String> = mapOf(
        "uploads.photos_asset_id" to "backup history of this phone; never rendered; the purge never touches the backup queue",
    )

    /** True for a column name that holds an asset id under the purge naming rule. */
    fun isAssetIdColumn(table: String, column: String): Boolean =
        (table == "assets" && column == "id") || column == "asset_id" || column.endsWith("_asset_id") || column == "cover_id"
}
