// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters

class Converters {
    @TypeConverter
    fun stateToWire(state: UploadState): String = state.wire

    @TypeConverter
    fun wireToState(value: String): UploadState = UploadState.fromWire(value) ?: UploadState.QUEUED
}

@Database(
    entities = [
        AssetEntity::class,
        ListMemberEntity::class,
        ListRemoteKeyEntity::class,
        AlbumEntity::class,
        MonthEntity::class,
        UploadEntity::class,
        AssetDetailEntity::class,
    ],
    version = CloudBridgeDatabase.VERSION,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class CloudBridgeDatabase : RoomDatabase() {
    abstract fun assetDao(): AssetDao
    abstract fun albumDao(): AlbumDao
    abstract fun monthDao(): MonthDao
    abstract fun uploadDao(): UploadDao
    abstract fun assetDetailDao(): AssetDetailDao

    companion object {
        /** Schema version. Each bump needs an exported schema (`schemas/`) and a step in [MigrationSteps]. */
        const val VERSION = 2

        /**
         * Final review L4: `PRAGMA secure_delete=ON` zeroes the content of deleted rows instead of leaving it in free
         * pages. The pragma is per connection, so the journal mode is TRUNCATE (one writer connection, no WAL file
         * keeping old pages), and it is applied on every open.
         *
         * Lossless upgrades only: the migrations are registered and there is deliberately no destructive
         * fallback, so the backup history and the cached library are never silently dropped.
         */
        fun build(context: Context): CloudBridgeDatabase =
            Room.databaseBuilder(context, CloudBridgeDatabase::class.java, "cloudbridge.db")
                .addMigrations(*ALL_MIGRATIONS)
                .setJournalMode(JournalMode.TRUNCATE)
                .addCallback(object : Callback() {
                    override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.query("PRAGMA secure_delete=ON").use { it.moveToFirst() }
                    }
                })
                .build()

        /** Rebuilds the file after a full purge or reset, so deleted photo metadata leaves no trace on disk. */
        fun vacuum(db: CloudBridgeDatabase) {
            runCatching { db.openHelper.writableDatabase.execSQL("VACUUM") }
        }
    }
}
