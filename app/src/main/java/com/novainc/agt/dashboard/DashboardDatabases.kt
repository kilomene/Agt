package com.novainc.agt.dashboard

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * The Databases section (dashboard redesign, reference
 * build, 2026-12-08): a read only window into the SQLite
 * databases the phone's own apps keep, in the places the
 * Storage section covers (deployment workdirs and the app
 * files roots). The section has no write path at all: the
 * files are found by a bounded scan, opened through the
 * Android SQLite APIs in read only mode behind the
 * [DatabaseReader] seam, browsed a bounded page at a time,
 * and queried only through a single SELECT statement that
 * [SelectGuard] has accepted. The Android reading sits
 * behind the seam; the pages and the server tests drive
 * fakes, and the guard is pure logic with its own tests.
 */

/** One database file the scan found: the storage root it
 * sits under, its root relative path, its size, and the
 * label of what owns it (a deployment's name, or the root's
 * own label for the shared roots). */
data class DatabaseFileView(
    val rootKey: String,
    val path: String,
    val sizeBytes: Long,
    val ownerLabel: String
)

/** One bounded page of rows: the column names, the rows as
 * display strings (a null reads "(null)" and a blob reads
 * "(binary, N bytes)", decided at the reader where the
 * value's real type is known), the page number, and
 * whether a further page exists. */
data class DatabaseRowsView(
    val columns: List<String>,
    val rows: List<List<String>>,
    val page: Int,
    val hasMore: Boolean
)

/** The outcome of one guarded query: the rows, or the
 * refusal in plain words. */
data class DatabaseQueryResult(
    val view: DatabaseRowsView?,
    val error: String?
)

/** The Databases section's read seam, in the DashboardData
 * style: every method answers null when the database or
 * the table is not there, never a guess. */
interface DatabaseReader {
    /** The user tables of one database, or null when the
     * file cannot be opened as a database. */
    fun tables(rootKey: String, path: String): List<String>?

    /** One bounded page of one table's rows. */
    fun rows(
        rootKey: String, path: String, table: String, page: Int
    ): DatabaseRowsView?

    /** One guarded SELECT against one database. The guard
     * runs here as well as in the server, so no caller can
     * reach the reader with an unguarded statement. */
    fun query(rootKey: String, path: String, sql: String): DatabaseQueryResult
}

/**
 * The query box's guard, pure: a statement runs only when
 * it is a single SELECT and nothing else. String literals
 * and quoted identifiers are blanked before scanning, so a
 * word inside a value is never mistaken for a keyword and
 * a keyword cannot hide inside one; comments are refused
 * outright, because a comment is the other place a keyword
 * hides. The connection the statement lands on is read
 * only as well, so this guard is the second of two walls,
 * and the one whose rules can be pinned by unit tests.
 */
object SelectGuard {

    private val WRITE_WORDS = setOf(
        "insert", "update", "delete", "drop", "alter", "create",
        "replace", "pragma", "attach", "detach", "vacuum", "reindex",
        "truncate", "grant", "revoke", "begin", "commit", "rollback",
        "savepoint", "release", "analyze", "with"
    )

    /** Null when [sql] may run; the refusal otherwise. */
    fun validate(sql: String): String? {
        val trimmed = sql.trim()
        if (trimmed.isEmpty()) return "The query is empty."
        val scanned = blankQuoted(trimmed)
            ?: return "The query has an unterminated quote."
        if (scanned.contains("--") || scanned.contains("/*")) {
            return "Comments are not allowed in a dashboard query."
        }
        val body = scanned.trim().removeSuffix(";").trim()
        if (body.contains(';')) return "One statement only."
        val first = body.takeWhile { it.isLetter() }.lowercase()
        if (first != "select") return "Only SELECT statements run here."
        val words = body.split(Regex("[^A-Za-z]+"))
            .map { it.lowercase() }
            .filter { it.isNotEmpty() }
        val bad = words.firstOrNull { it in WRITE_WORDS }
        if (bad != null) {
            return "That statement is not a read: it names $bad."
        }
        return null
    }

    /** The statement with every quoted run (single quoted
     * strings with '' escapes, double quoted and backtick
     * quoted identifiers) replaced by spaces, or null when
     * a quote never closes. */
    private fun blankQuoted(sql: String): String? {
        val out = StringBuilder()
        var i = 0
        while (i < sql.length) {
            val c = sql[i]
            if (c == '\'' || c == '"' || c == '`') {
                var j = i + 1
                var closed = false
                while (j < sql.length) {
                    if (sql[j] == c) {
                        if (c == '\'' && j + 1 < sql.length && sql[j + 1] == '\'') {
                            j += 2
                            continue
                        }
                        closed = true
                        break
                    }
                    j++
                }
                if (!closed) return null
                out.append(' ')
                i = j + 1
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }
}

/**
 * The scan for database files: every storage root the
 * explorer covers, walked to a bounded depth and count,
 * keeping files whose names end in a database suffix. The
 * walk is containment checked against each root exactly as
 * the storage reader checks its own listings.
 */
class DatabaseScanner(
    private val storage: DashboardStorageReader
) {
    fun scan(): List<DatabaseFileView> {
        val out = mutableListOf<DatabaseFileView>()
        for (root in storage.roots()) {
            val dir = storage.dirForKey(root.key) ?: continue
            if (!dir.isDirectory) continue
            val base = dir.canonicalFile
            var walked = 0
            try {
                dir.walkTopDown().maxDepth(MAX_DEPTH).forEach { file ->
                    if (file == dir || walked >= MAX_FILES_PER_ROOT) {
                        return@forEach
                    }
                    if (!file.isFile) return@forEach
                    val name = file.name.lowercase()
                    if (SUFFIXES.none { name.endsWith(it) }) return@forEach
                    val canonical = file.canonicalFile
                    if (!canonical.path.startsWith(base.path + File.separator)) {
                        return@forEach
                    }
                    walked++
                    out += DatabaseFileView(
                        rootKey = root.key,
                        path = canonical.path
                            .removePrefix(base.path + File.separator),
                        sizeBytes = file.length(),
                        ownerLabel = root.label
                    )
                }
            } catch (e: Exception) {
                // A root that fails mid walk answers what
                // was found, never an error.
            }
        }
        return out.sortedWith(compareBy({ it.ownerLabel }, { it.path }))
    }

    companion object {
        const val MAX_DEPTH = 6
        const val MAX_FILES_PER_ROOT = 200
        val SUFFIXES = listOf(".db", ".sqlite", ".sqlite3")
    }
}

/**
 * The production reader: the Android SQLite APIs, opened
 * read only, behind the seam. A file that is not a
 * database, a table that is not in the database, and a
 * query the guard refuses all answer plainly rather than
 * throwing into the server.
 */
class AndroidDatabaseReader(
    private val fileFor: (rootKey: String, path: String) -> File?
) : DatabaseReader {

    override fun tables(rootKey: String, path: String): List<String>? {
        val file = fileFor(rootKey, path) ?: return null
        return withDatabase(file) { db ->
            val out = mutableListOf<String>()
            db.rawQuery(
                "SELECT name FROM sqlite_master WHERE type = 'table' " +
                    "AND name NOT LIKE 'sqlite_%' ORDER BY name",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    cursor.getString(0)?.let { out += it }
                }
            }
            out
        }
    }

    override fun rows(
        rootKey: String, path: String, table: String, page: Int
    ): DatabaseRowsView? {
        val file = fileFor(rootKey, path) ?: return null
        val tables = tables(rootKey, path) ?: return null
        if (table !in tables) return null
        val cleanPage = if (page < 0) 0 else page
        return withDatabase(file) { db ->
            val quoted = "\"" + table.replace("\"", "\"\"") + "\""
            db.rawQuery(
                "SELECT * FROM $quoted LIMIT ? OFFSET ?",
                arrayOf(
                    (PAGE_SIZE + 1).toString(),
                    (cleanPage * PAGE_SIZE).toString()
                )
            ).use { cursor ->
                readRows(cursor, cleanPage, PAGE_SIZE)
            }
        }
    }

    override fun query(
        rootKey: String, path: String, sql: String
    ): DatabaseQueryResult {
        SelectGuard.validate(sql)?.let { return DatabaseQueryResult(null, it) }
        val file = fileFor(rootKey, path)
            ?: return DatabaseQueryResult(null, "That database is not there.")
        val view = try {
            withDatabase(file) { db ->
                db.rawQuery(sql.trim(), null).use { cursor ->
                    readRows(cursor, 0, QUERY_CAP)
                }
            }
        } catch (e: Exception) {
            return DatabaseQueryResult(
                null, "The query failed: ${e.message ?: "unknown error"}"
            )
        }
        return if (view == null) {
            DatabaseQueryResult(null, "That file is not a readable database.")
        } else {
            DatabaseQueryResult(view, null)
        }
    }

    /** Read at most [cap] rows off a cursor, looking one
     * row further to learn whether more exist. */
    private fun readRows(
        cursor: Cursor, page: Int, cap: Int
    ): DatabaseRowsView {
        val columns = (0 until cursor.columnCount).map {
            cursor.getColumnName(it) ?: ""
        }
        val rows = mutableListOf<List<String>>()
        var hasMore = false
        while (cursor.moveToNext()) {
            if (rows.size >= cap) {
                hasMore = true
                break
            }
            rows += (0 until cursor.columnCount).map { i ->
                cellText(cursor, i)
            }
        }
        return DatabaseRowsView(columns, rows, page, hasMore)
    }

    /** One cell as display text, by its real type: a null
     * and a blob are named as what they are, never dressed
     * as empty strings or raw bytes. */
    private fun cellText(cursor: Cursor, index: Int): String =
        when (cursor.getType(index)) {
            Cursor.FIELD_TYPE_NULL -> "(null)"
            Cursor.FIELD_TYPE_BLOB -> {
                val size = try {
                    cursor.getBlob(index)?.size ?: 0
                } catch (e: Exception) {
                    0
                }
                "(binary, $size bytes)"
            }
            Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index).toString()
            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index).toString()
            else -> cursor.getString(index) ?: "(null)"
        }

    /** Open read only, run, and close, whatever happens. A
     * file SQLite refuses reads as null, not an error. */
    private fun <T> withDatabase(file: File, block: (SQLiteDatabase) -> T): T? {
        if (!file.isFile) return null
        var db: SQLiteDatabase? = null
        return try {
            db = SQLiteDatabase.openDatabase(
                file.path, null, SQLiteDatabase.OPEN_READONLY
            )
            block(db)
        } catch (e: Exception) {
            null
        } finally {
            try {
                db?.close()
            } catch (e: Exception) {
                // Closing a refused open is nothing.
            }
        }
    }

    companion object {
        const val PAGE_SIZE = 25
        const val QUERY_CAP = 100
    }
}
