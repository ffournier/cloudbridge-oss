// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.db

import android.content.ContentResolver
import android.content.ContextWrapper
import android.database.CharArrayBuffer
import android.database.ContentObserver
import android.database.Cursor
import android.database.DataSetObserver
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteTransactionListener
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteProgram
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.SupportSQLiteStatement
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.SQLException
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Runs the REAL Room runtime (generated DAOs, InvalidationTracker, room-paging's LimitOffsetPagingSource, room-ktx
 * `withTransaction`) on the JVM, over an in-memory SQLite database driven by sqlite-jdbc. Only the bottom layer, the
 * framework `SupportSQLiteOpenHelper`, is replaced; everything Room does above it (SQL, triggers, invalidation,
 * transactions on its transaction thread) is the production code path.
 *
 * One JDBC connection serves every thread, guarded by a reentrant lock that a transaction holds from begin to end, as
 * Android's single primary connection does for writers. Android's nested-transaction semantics apply: an inner
 * transaction that ends without `setTransactionSuccessful` rolls the whole transaction back.
 */
internal object JdbcRoom {

    class Handle(val db: CloudBridgeDatabase, private val executors: List<ExecutorService>) : AutoCloseable {
        override fun close() {
            // Stop Room's threads first: a page write still running after the test must not hold the connection.
            executors.forEach { it.shutdownNow() }
            executors.forEach { it.awaitTermination(5, TimeUnit.SECONDS) }
            db.close()
        }
    }

    /** A fresh in-memory [CloudBridgeDatabase] at the current schema version. */
    fun open(): Handle {
        val query = Executors.newFixedThreadPool(4) { r -> Thread(r, "room-query").apply { isDaemon = true } }
        val transaction = Executors.newSingleThreadExecutor { r -> Thread(r, "room-tx").apply { isDaemon = true } }
        // ContextWrapper(null): Room keeps the context only for features this harness doesn't use (multi-instance
        // invalidation, prepackaged databases, automatic journal mode).
        val db = Room.inMemoryDatabaseBuilder(ContextWrapper(null), CloudBridgeDatabase::class.java)
            .openHelperFactory(Factory)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .setQueryExecutor(query)
            .setTransactionExecutor(transaction)
            // Room's main-thread check reads Looper.getMainLooper(), which the JVM stubs return as null.
            .allowMainThreadQueries()
            .build()
        db.openHelper.writableDatabase // create the schema now, on the calling thread
        return Handle(db, listOf(query, transaction))
    }

    object Factory : SupportSQLiteOpenHelper.Factory {
        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
            Helper(configuration.callback)
    }

    private class Helper(private val callback: SupportSQLiteOpenHelper.Callback) : SupportSQLiteOpenHelper {
        @Volatile private var database: JdbcDatabase? = null

        override val databaseName: String? = null
        override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
        override val readableDatabase: SupportSQLiteDatabase get() = writableDatabase

        @Volatile private var closed = false

        override val writableDatabase: SupportSQLiteDatabase
            get() = database ?: open()

        @Synchronized
        private fun open(): SupportSQLiteDatabase {
                check(!closed) { "database closed" }
                database?.let { return it }
                val db = JdbcDatabase(DriverManager.getConnection("jdbc:sqlite::memory:"))
                callback.onConfigure(db)
                val current = db.version
                if (current != callback.version) {
                    db.beginTransaction()
                    try {
                        if (current == 0) callback.onCreate(db) else callback.onUpgrade(db, current, callback.version)
                        db.version = callback.version
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
                callback.onOpen(db)
                database = db
                return db
            }

        override fun close() {
            closed = true
            database?.close()
        }
    }

    /** Thrown for UNIQUE / PRIMARY KEY violations, with the message Room's upsert adapter inspects. */
    class ConstraintException(private val text: String) : SQLiteConstraintException() {
        override val message: String get() = text
    }

    private fun translate(e: SQLException): RuntimeException {
        val msg = e.message ?: "sqlite error"
        return if (msg.contains("CONSTRAINT", ignoreCase = true)) {
            val code = when {
                msg.contains("PRIMARYKEY", ignoreCase = true) || msg.contains("PRIMARY KEY", ignoreCase = true) -> "1555"
                msg.contains("UNIQUE", ignoreCase = true) -> "2067"
                else -> "19"
            }
            ConstraintException("$msg (code $code)")
        } else {
            IllegalStateException(msg, e)
        }
    }

    private class Binds : SupportSQLiteProgram {
        val values = HashMap<Int, Any?>()
        override fun bindNull(index: Int) { values[index] = null }
        override fun bindLong(index: Int, value: Long) { values[index] = value }
        override fun bindDouble(index: Int, value: Double) { values[index] = value }
        override fun bindString(index: Int, value: String) { values[index] = value }
        override fun bindBlob(index: Int, value: ByteArray) { values[index] = value }
        override fun clearBindings() = values.clear()
        override fun close() = Unit

        fun applyTo(ps: PreparedStatement) {
            values.forEach { (i, v) -> if (v == null) ps.setNull(i, java.sql.Types.NULL) else ps.setObject(i, v) }
        }
    }

    private class JdbcDatabase(private val conn: Connection) : SupportSQLiteDatabase {
        private val lock = ReentrantLock()
        private var depth = 0
        private val successful = ArrayDeque<Boolean>()
        private var failed = false
        @Volatile private var open = true

        fun <T> locked(block: () -> T): T = lock.withLock {
            try {
                block()
            } catch (e: SQLException) {
                throw translate(e)
            }
        }

        override fun compileStatement(sql: String): SupportSQLiteStatement = JdbcStatement(this, conn, sql)

        override fun beginTransaction() {
            lock.lock()
            try {
                if (depth == 0) {
                    conn.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                    failed = false
                }
                depth++
                successful.addLast(false)
            } catch (e: SQLException) {
                lock.unlock()
                throw translate(e)
            }
        }

        override fun beginTransactionNonExclusive() = beginTransaction()
        override fun beginTransactionWithListener(transactionListener: SQLiteTransactionListener) = beginTransaction()
        override fun beginTransactionWithListenerNonExclusive(transactionListener: SQLiteTransactionListener) = beginTransaction()

        override fun endTransaction() {
            check(lock.isHeldByCurrentThread && depth > 0) { "no transaction on this thread" }
            try {
                if (!successful.removeLast()) failed = true
                depth--
                if (depth == 0) {
                    conn.createStatement().use { it.execute(if (failed) "ROLLBACK" else "COMMIT") }
                }
            } catch (e: SQLException) {
                throw translate(e)
            } finally {
                lock.unlock()
            }
        }

        override fun setTransactionSuccessful() {
            check(lock.isHeldByCurrentThread && depth > 0) { "no transaction on this thread" }
            successful.removeLast()
            successful.addLast(true)
        }

        override fun inTransaction(): Boolean = lock.isHeldByCurrentThread && depth > 0
        override val isDbLockedByCurrentThread: Boolean get() = lock.isHeldByCurrentThread
        override fun yieldIfContendedSafely(): Boolean = false
        override fun yieldIfContendedSafely(sleepAfterYieldDelayMillis: Long): Boolean = false

        override var version: Int
            get() = locked { conn.createStatement().use { st -> st.executeQuery("PRAGMA user_version").use { it.next(); it.getInt(1) } } }
            set(value) = locked { conn.createStatement().use { it.execute("PRAGMA user_version = $value") } }

        override val maximumSize: Long get() = Long.MAX_VALUE
        override fun setMaximumSize(numBytes: Long): Long = Long.MAX_VALUE
        override var pageSize: Long
            get() = 4096
            set(_) = Unit

        override fun query(query: String): Cursor = query(query, emptyArray())

        override fun query(query: String, bindArgs: Array<out Any?>): Cursor = locked {
            conn.prepareStatement(query).use { ps ->
                bindArgs.forEachIndexed { i, v -> if (v == null) ps.setNull(i + 1, java.sql.Types.NULL) else ps.setObject(i + 1, v) }
                execute(ps)
            }
        }

        override fun query(query: SupportSQLiteQuery): Cursor = locked {
            val binds = Binds()
            query.bindTo(binds)
            conn.prepareStatement(query.sql).use { ps ->
                binds.applyTo(ps)
                execute(ps)
            }
        }

        override fun query(query: SupportSQLiteQuery, cancellationSignal: CancellationSignal?): Cursor = query(query)

        private fun execute(ps: PreparedStatement): Cursor {
            val hasResult = ps.execute()
            if (!hasResult) return ListCursor(emptyArray(), emptyList())
            return ps.resultSet.use { rs ->
                val md = rs.metaData
                val names = Array(md.columnCount) { md.getColumnLabel(it + 1) }
                val rows = ArrayList<Array<Any?>>()
                while (rs.next()) rows += Array(names.size) { rs.getObject(it + 1) }
                ListCursor(names, rows)
            }
        }

        override fun insert(table: String, conflictAlgorithm: Int, values: android.content.ContentValues): Long =
            throw UnsupportedOperationException("ContentValues insert is not used by Room-generated code")

        override fun delete(table: String, whereClause: String?, whereArgs: Array<out Any?>?): Int = locked {
            conn.prepareStatement("DELETE FROM $table" + (whereClause?.let { " WHERE $it" } ?: "")).use { ps ->
                whereArgs?.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
                ps.executeUpdate()
            }
        }

        override fun update(
            table: String, conflictAlgorithm: Int, values: android.content.ContentValues, whereClause: String?, whereArgs: Array<out Any?>?,
        ): Int = throw UnsupportedOperationException("ContentValues update is not used by Room-generated code")

        override fun execSQL(sql: String) = locked { conn.createStatement().use { it.execute(sql) }; Unit }

        override fun execSQL(sql: String, bindArgs: Array<out Any?>) = locked {
            conn.prepareStatement(sql).use { ps ->
                bindArgs.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
                ps.execute()
            }
            Unit
        }

        override val isReadOnly: Boolean get() = false
        override val isOpen: Boolean get() = open
        override fun needUpgrade(newVersion: Int): Boolean = version < newVersion
        override val path: String? get() = null
        override fun setLocale(locale: Locale) = Unit
        override fun setMaxSqlCacheSize(cacheSize: Int) = Unit
        override fun setForeignKeyConstraintsEnabled(enabled: Boolean) = execSQL("PRAGMA foreign_keys = ${if (enabled) "ON" else "OFF"}")
        override fun enableWriteAheadLogging(): Boolean = false
        override fun disableWriteAheadLogging() = Unit
        override val isWriteAheadLoggingEnabled: Boolean get() = false
        override val attachedDbs: List<android.util.Pair<String, String>>? get() = null
        override val isDatabaseIntegrityOk: Boolean get() = true

        override fun close() {
            open = false
            // A transaction abandoned by a stopped thread may still hold the lock: close the connection regardless.
            val locked = lock.tryLock(2, TimeUnit.SECONDS)
            try {
                conn.close()
            } finally {
                if (locked) lock.unlock()
            }
        }
    }

    private class JdbcStatement(private val db: JdbcDatabase, private val conn: Connection, private val sql: String) :
        SupportSQLiteStatement {
        private val binds = Binds()

        override fun bindNull(index: Int) = binds.bindNull(index)
        override fun bindLong(index: Int, value: Long) = binds.bindLong(index, value)
        override fun bindDouble(index: Int, value: Double) = binds.bindDouble(index, value)
        override fun bindString(index: Int, value: String) = binds.bindString(index, value)
        override fun bindBlob(index: Int, value: ByteArray) = binds.bindBlob(index, value)
        override fun clearBindings() = binds.clearBindings()
        override fun close() = Unit

        override fun execute() = db.locked { prepared { it.execute() }; Unit }

        override fun executeUpdateDelete(): Int = db.locked { prepared { it.executeUpdate() } }

        override fun executeInsert(): Long = db.locked {
            val changed = prepared { it.executeUpdate() }
            if (changed == 0) {
                -1L
            } else {
                conn.createStatement().use { st -> st.executeQuery("SELECT last_insert_rowid()").use { it.next(); it.getLong(1) } }
            }
        }

        override fun simpleQueryForLong(): Long = db.locked { prepared { ps -> ps.executeQuery().use { it.next(); it.getLong(1) } } }

        override fun simpleQueryForString(): String? = db.locked { prepared { ps -> ps.executeQuery().use { if (it.next()) it.getString(1) else null } } }

        private fun <T> prepared(block: (PreparedStatement) -> T): T = conn.prepareStatement(sql).use { ps ->
            binds.applyTo(ps)
            block(ps)
        }
    }

    /** A fully materialized result set. */
    private class ListCursor(private val names: Array<String>, private val rows: List<Array<Any?>>) : Cursor {
        private var pos = -1
        private var closed = false

        override fun getCount(): Int = rows.size
        override fun getPosition(): Int = pos
        override fun move(offset: Int): Boolean = moveToPosition(pos + offset)
        override fun moveToPosition(position: Int): Boolean {
            pos = position.coerceIn(-1, rows.size)
            return pos in rows.indices
        }
        override fun moveToFirst(): Boolean = moveToPosition(0)
        override fun moveToLast(): Boolean = moveToPosition(rows.size - 1)
        override fun moveToNext(): Boolean = moveToPosition(pos + 1)
        override fun moveToPrevious(): Boolean = moveToPosition(pos - 1)
        override fun isFirst(): Boolean = pos == 0 && rows.isNotEmpty()
        override fun isLast(): Boolean = pos == rows.size - 1 && rows.isNotEmpty()
        override fun isBeforeFirst(): Boolean = rows.isEmpty() || pos == -1
        override fun isAfterLast(): Boolean = rows.isEmpty() || pos == rows.size
        override fun getColumnIndex(columnName: String): Int = names.indexOfFirst { it.equals(columnName, ignoreCase = true) }
        override fun getColumnIndexOrThrow(columnName: String): Int =
            getColumnIndex(columnName).takeIf { it >= 0 } ?: throw IllegalArgumentException("no column $columnName")
        override fun getColumnName(columnIndex: Int): String = names[columnIndex]
        override fun getColumnNames(): Array<String> = names
        override fun getColumnCount(): Int = names.size

        private fun value(i: Int): Any? = rows[pos][i]
        override fun getBlob(columnIndex: Int): ByteArray? = value(columnIndex) as ByteArray?
        override fun getString(columnIndex: Int): String? = value(columnIndex)?.toString()
        override fun copyStringToBuffer(columnIndex: Int, buffer: CharArrayBuffer?) = throw UnsupportedOperationException()
        override fun getShort(columnIndex: Int): Short = getLong(columnIndex).toShort()
        override fun getInt(columnIndex: Int): Int = getLong(columnIndex).toInt()
        override fun getLong(columnIndex: Int): Long = when (val v = value(columnIndex)) {
            null -> 0L
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: 0L
            else -> 0L
        }
        override fun getFloat(columnIndex: Int): Float = getDouble(columnIndex).toFloat()
        override fun getDouble(columnIndex: Int): Double = when (val v = value(columnIndex)) {
            null -> 0.0
            is Number -> v.toDouble()
            is String -> v.toDoubleOrNull() ?: 0.0
            else -> 0.0
        }
        override fun getType(columnIndex: Int): Int = when (value(columnIndex)) {
            null -> Cursor.FIELD_TYPE_NULL
            is Int, is Long, is Short, is Byte -> Cursor.FIELD_TYPE_INTEGER
            is Float, is Double -> Cursor.FIELD_TYPE_FLOAT
            is ByteArray -> Cursor.FIELD_TYPE_BLOB
            else -> Cursor.FIELD_TYPE_STRING
        }
        override fun isNull(columnIndex: Int): Boolean = value(columnIndex) == null
        @Deprecated("Deprecated in Java") override fun deactivate() = Unit
        @Deprecated("Deprecated in Java") override fun requery(): Boolean = false
        override fun close() { closed = true }
        override fun isClosed(): Boolean = closed
        override fun registerContentObserver(observer: ContentObserver?) = Unit
        override fun unregisterContentObserver(observer: ContentObserver?) = Unit
        override fun registerDataSetObserver(observer: DataSetObserver?) = Unit
        override fun unregisterDataSetObserver(observer: DataSetObserver?) = Unit
        override fun setNotificationUri(cr: ContentResolver?, uri: Uri?) = Unit
        override fun getNotificationUri(): Uri? = null
        override fun getWantsAllOnMoveCalls(): Boolean = false
        override fun setExtras(extras: Bundle?) = Unit
        override fun getExtras(): Bundle? = null
        override fun respond(extras: Bundle?): Bundle? = null
    }
}
