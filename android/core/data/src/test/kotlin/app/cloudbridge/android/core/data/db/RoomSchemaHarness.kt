// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.db

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * JVM stand-in for Room's `MigrationTestHelper`: builds a real SQLite database from an exported Room
 * schema (`schemas/<db>/<version>.json`) with sqlite-jdbc, and reads a live database back into the same shape that
 * Room's own validation (`TableInfo`) compares: columns (name, affinity, NOT NULL, default, primary-key position)
 * and indices (name, uniqueness, columns).
 */
internal object RoomSchemaHarness {
    private const val DB_DIR = "app.cloudbridge.android.core.data.db.CloudBridgeDatabase"

    fun schemaFile(version: Int): File {
        val root = System.getProperty("cloudbridge.roomSchemas") ?: "schemas"
        return File(File(root, DB_DIR), "$version.json")
    }

    fun load(version: Int): ExportedSchema {
        val db = Json.parseToJsonElement(schemaFile(version).readText()).jsonObject.getValue("database").jsonObject
        val entities = db.getValue("entities").jsonArray.map { e ->
            val o = e.jsonObject
            val table = o.str("tableName")
            val pk = o.getValue("primaryKey").jsonObject.getValue("columnNames").jsonArray.map { it.jsonPrimitive.content }
            Table(
                name = table,
                createSql = o.str("createSql").replace("\${TABLE_NAME}", table),
                columns = o.getValue("fields").jsonArray.map { f ->
                    val fo = f.jsonObject
                    val name = fo.str("columnName")
                    Column(
                        name = name,
                        affinity = fo.str("affinity"),
                        notNull = fo["notNull"]?.jsonPrimitive?.booleanOrNull ?: false,
                        defaultValue = fo["defaultValue"]?.jsonPrimitive?.contentOrNull,
                        pkPosition = pk.indexOf(name) + 1,
                    )
                }.sortedBy { it.name },
                indices = (o["indices"]?.jsonArray ?: emptyList()).map { i ->
                    val io = i.jsonObject
                    Index(
                        name = io.str("name"),
                        unique = io.getValue("unique").jsonPrimitive.boolean,
                        columns = io.getValue("columnNames").jsonArray.map { it.jsonPrimitive.content },
                        createSql = io.str("createSql").replace("\${TABLE_NAME}", table),
                    )
                }.sortedBy { it.name },
            )
        }
        val setup = db["setupQueries"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
        return ExportedSchema(db.getValue("version").jsonPrimitive.int, entities.sortedBy { it.name }, setup)
    }

    /** A fresh database (file in [dir]) exactly as Room would create it at [version]. */
    fun create(dir: File, version: Int): Connection {
        val conn = DriverManager.getConnection("jdbc:sqlite:" + File(dir, "v$version-${System.nanoTime()}.db").absolutePath)
        val schema = load(version)
        conn.createStatement().use { st ->
            schema.tables.forEach { t ->
                st.execute(t.createSql)
                t.indices.forEach { st.execute(it.createSql) }
            }
            schema.setupQueries.forEach(st::execute)
        }
        return conn
    }

    /** Applies a migration step the way Room does: all statements in one transaction. */
    fun migrate(conn: Connection, statements: List<String>) {
        conn.autoCommit = false
        try {
            conn.createStatement().use { st -> statements.forEach(st::execute) }
            conn.commit()
        } catch (e: Throwable) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    /** The live schema, read through PRAGMAs, normalised like Room's `TableInfo`. */
    fun read(conn: Connection): List<Table> {
        val tables = conn.query(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name NOT IN ('room_master_table', 'android_metadata')",
        ).map { it.getValue("name") as String }
        return tables.map { t ->
            val cols = conn.query("PRAGMA table_info(`$t`)").map { r ->
                Column(
                    name = r.getValue("name") as String,
                    affinity = affinityOf(r["type"] as String?),
                    notNull = (r.getValue("notnull") as Number).toInt() != 0,
                    defaultValue = r["dflt_value"] as String?,
                    pkPosition = (r.getValue("pk") as Number).toInt(),
                )
            }.sortedBy { it.name }
            val indices = conn.query("PRAGMA index_list(`$t`)")
                .filter { (it["origin"] as String?) == "c" } // created indices only, not PRIMARY KEY / UNIQUE autoindices
                .map { r ->
                    val name = r.getValue("name") as String
                    Index(
                        name = name,
                        unique = (r.getValue("unique") as Number).toInt() != 0,
                        columns = conn.query("PRAGMA index_info(`$name`)")
                            .sortedBy { (it.getValue("seqno") as Number).toInt() }
                            .map { it.getValue("name") as String },
                        createSql = "",
                    )
                }.sortedBy { it.name }
            Table(t, "", cols, indices)
        }.sortedBy { it.name }
    }

    /** SQLite's type-affinity rules, as Room's `TableInfo` applies them. */
    private fun affinityOf(type: String?): String {
        val t = type?.uppercase() ?: return "BLOB"
        return when {
            "INT" in t -> "INTEGER"
            "CHAR" in t || "CLOB" in t || "TEXT" in t -> "TEXT"
            "BLOB" in t || t.isEmpty() -> "BLOB"
            "REAL" in t || "FLOA" in t || "DOUB" in t -> "REAL"
            else -> "NUMERIC"
        }
    }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    data class ExportedSchema(val version: Int, val tables: List<Table>, val setupQueries: List<String>) {
        fun table(name: String): Table = tables.first { it.name == name }
    }

    data class Table(val name: String, val createSql: String, val columns: List<Column>, val indices: List<Index>) {
        /** What Room's validation compares (no SQL text). */
        fun shape(): Pair<List<Column>, List<Pair<String, Pair<Boolean, List<String>>>>> =
            columns to indices.map { it.name to (it.unique to it.columns) }
    }

    data class Column(val name: String, val affinity: String, val notNull: Boolean, val defaultValue: String?, val pkPosition: Int)

    data class Index(val name: String, val unique: Boolean, val columns: List<String>, val createSql: String)
}

/** Rows as column → value maps, in result order. */
internal fun Connection.query(sql: String, vararg args: Any?): List<Map<String, Any?>> =
    prepareStatement(sql).use { ps ->
        args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
        ps.executeQuery().use { rs ->
            val md = rs.metaData
            buildList {
                while (rs.next()) add((1..md.columnCount).associate { md.getColumnLabel(it) to rs.getObject(it) })
            }
        }
    }

internal fun Connection.exec(sql: String, vararg args: Any?): Int =
    prepareStatement(sql).use { ps ->
        args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
        ps.executeUpdate()
    }
