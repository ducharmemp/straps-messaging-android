package straps.message.android

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import straps.message.Inbound
import straps.message.RecordStore
import straps.message.StoredClosure
import straps.message.StoredRecord
import straps.message.StoredSection
import straps.message.StoredThread
import straps.message.StreamPart
import java.io.File

class SqliteRecords(context: Context) : RecordStore, AutoCloseable {
    private val path = file(context)
    @Volatile private var opened: SQLiteDatabase? = null
    private val database get() = checkNotNull(opened) { "Record database not open" }
    private fun lost(problem: String, cause: Exception? = null) =
        IllegalStateException("Record database $problem for existing state; clear app data, then pair each machine again", cause)

    @Synchronized override fun open(create: Boolean) {
        if (opened != null) return
        if (!create && !path.exists()) throw lost("missing")
        val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS or if (path.exists()) 0 else SQLiteDatabase.CREATE_IF_NECESSARY
        val found = try { SQLiteDatabase.openDatabase(path.path, null, flags) { } } catch (error: SQLiteException) { throw lost("unreadable", error) }
        try {
            found.disableWriteAheadLogging()
            found.rawQuery("PRAGMA synchronous = FULL", null).use { it.moveToFirst() }
            val present = found.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            if (!present.containsAll(TABLES.keys)) {
                if (!create || present.any { it in TABLES }) throw lost("incomplete")
                found.beginTransaction()
                try {
                    for ((name, columns) in TABLES) found.execSQL("CREATE TABLE $name($columns)")
                    found.execSQL("CREATE INDEX records_received_at ON records(received_at)")
                    found.setTransactionSuccessful()
                } finally { found.endTransaction() }
            }
            for ((name, columns) in ADDED) found.execSQL("CREATE TABLE IF NOT EXISTS $name($columns)")
        } catch (error: RuntimeException) {
            found.close()
            throw if (error is SQLiteException) lost("unreadable", error) else error
        }
        opened = found
    }

    @Synchronized override fun close() {
        opened?.close()
        opened = null
    }

    fun synchronous(): Long = database.rawQuery("PRAGMA synchronous", null).use { it.moveToFirst(); it.getLong(0) }

    private fun <T> rows(sql: String, vararg arguments: String, read: (Cursor) -> T): List<T> = database.rawQuery(sql, arguments).use { cursor ->
        buildList { while (cursor.moveToNext()) add(read(cursor)) }
    }
    private fun Cursor.text(index: Int): String? = if (isNull(index)) null else getString(index)

    override fun <T> transaction(work: () -> T): T {
        database.beginTransaction()
        try { return work().also { database.setTransactionSuccessful() } } finally { database.endTransaction() }
    }

    override fun records(): List<StoredRecord> = rows("SELECT pair, id, thread, type, at, received_at, raw, outgoing, unread FROM records ORDER BY rowid") {
        StoredRecord(it.getString(0), it.getString(1), it.text(2), it.getString(3), it.getLong(4), it.getLong(5), it.getString(6), it.getInt(7) != 0, it.getInt(8) != 0)
    }

    override fun recordThreads(pair: String): Set<String> =
        rows("SELECT DISTINCT thread FROM records WHERE pair = ? AND thread IS NOT NULL", pair) { it.getString(0) }.toSet()

    override fun insert(record: StoredRecord): Boolean = database.insertWithOnConflict("records", null, ContentValues().apply {
        put("pair", record.pair); put("id", record.id); put("thread", record.thread); put("type", record.type); put("at", record.at)
        put("received_at", record.receivedAt); put("raw", record.raw); put("outgoing", record.outgoing); put("unread", record.unread)
    }, SQLiteDatabase.CONFLICT_IGNORE) != -1L

    override fun markRead(pair: String, ids: Set<String>) = transaction {
        for (id in ids) database.execSQL("UPDATE records SET unread = 0 WHERE pair = ? AND id = ?", arrayOf(pair, id))
    }

    override fun markUnread(pair: String, ids: Set<String>) = transaction {
        for (id in ids) database.execSQL("UPDATE records SET unread = 1 WHERE pair = ? AND id = ?", arrayOf(pair, id))
    }

    override fun markAlerted(pair: String, id: String): Boolean = database.insertWithOnConflict("alerted", null, ContentValues().apply {
        put("pair", pair); put("id", id)
    }, SQLiteDatabase.CONFLICT_IGNORE) != -1L

    override fun deleteReceivedBefore(time: Long, kept: Set<Pair<String, String>>) = transaction {
        rows("SELECT rowid, pair, id FROM records WHERE received_at < ?", time.toString()) { Triple(it.getLong(0), it.getString(1), it.getString(2)) }
            .filter { (it.second to it.third) !in kept }.forEach { database.execSQL("DELETE FROM records WHERE rowid = ?", arrayOf(it.first)) }
        database.execSQL("DELETE FROM alerted WHERE NOT EXISTS (SELECT 1 FROM records WHERE records.pair = alerted.pair AND records.id = alerted.id)")
        database.execSQL("DELETE FROM closed WHERE NOT EXISTS (SELECT 1 FROM records WHERE records.pair = closed.pair AND records.thread = closed.thread)")
    }

    override fun closed(): List<StoredClosure> = rows("SELECT pair, thread, request FROM closed ORDER BY pair, thread, request") {
        StoredClosure(it.getString(0), it.getString(1), it.getString(2))
    }

    override fun close(closure: StoredClosure) = database.execSQL(
        "INSERT OR IGNORE INTO closed(pair, thread, request) VALUES(?, ?, ?)", arrayOf(closure.pair, closure.thread, closure.request))

    override fun skipped(pair: String): Set<String> = rows("SELECT slot_id FROM skipped WHERE pair = ?", pair) { it.getString(0) }.toSet()

    override fun replaceSkipped(pair: String, ids: Set<String>) = transaction {
        database.execSQL("DELETE FROM skipped WHERE pair = ?", arrayOf(pair))
        for (id in ids) database.execSQL("INSERT INTO skipped(pair, slot_id) VALUES(?, ?)", arrayOf(pair, id))
    }

    override fun threads(): List<StoredThread> = rows("SELECT pair, thread, title, parent, status FROM threads ORDER BY pair, thread") {
        StoredThread(it.getString(0), it.getString(1), it.text(2), it.text(3), it.text(4))
    }

    override fun putThread(thread: StoredThread) = database.execSQL(
        "INSERT OR REPLACE INTO threads(pair, thread, title, parent, status) VALUES(?, ?, ?, ?, ?)", arrayOf(thread.pair, thread.thread, thread.title, thread.parent, thread.status))

    override fun deleteThread(pair: String, thread: String) = database.execSQL("DELETE FROM threads WHERE pair = ? AND thread = ?", arrayOf(pair, thread))

    override fun sections(): List<StoredSection> = rows("SELECT pair, name, sent_at, slot, slot_id, raw FROM sections ORDER BY pair, name") {
        StoredSection(it.getString(0), it.getString(1), it.getLong(2), if (it.isNull(3)) null else it.getInt(3), it.text(4), it.text(5))
    }

    override fun putSection(section: StoredSection) = database.execSQL(
        "INSERT OR REPLACE INTO sections(pair, name, sent_at, slot, slot_id, raw) VALUES(?, ?, ?, ?, ?, ?)",
        arrayOf(section.pair, section.name, section.sentAt, section.slot, section.slotId, section.raw))

    override fun parts(pair: String): List<StreamPart> = rows("SELECT stream, part, total, data FROM streams WHERE pair = ? ORDER BY part", pair) {
        StreamPart(it.getString(0), it.getInt(1), it.getInt(2), it.getString(3))
    }

    override fun replaceParts(pair: String, parts: List<StreamPart>) = transaction {
        database.execSQL("DELETE FROM streams WHERE pair = ?", arrayOf(pair))
        for (part in parts) database.execSQL("INSERT INTO streams(pair, stream, part, total, data) VALUES(?, ?, ?, ?, ?)", arrayOf(pair, part.stream, part.part, part.total, part.data))
    }

    override fun inbound(pair: String): Inbound = rows("SELECT seq, batch_ids FROM inbound WHERE pair = ?", pair) {
        Inbound(it.getLong(0), it.getString(1).split(' ').filter(String::isNotEmpty).toSet())
    }.singleOrNull() ?: Inbound(0, emptySet())

    override fun putInbound(pair: String, inbound: Inbound) = database.execSQL(
        "INSERT OR REPLACE INTO inbound(pair, seq, batch_ids) VALUES(?, ?, ?)", arrayOf(pair, inbound.seq, inbound.batchIds.joinToString(" ")))

    override fun pairs(): Set<String> = (TABLES.keys + ADDED.keys).flatMap { table ->
        rows("SELECT DISTINCT pair FROM $table") { it.getString(0) }
    }.toSet()

    override fun deletePair(pair: String) = transaction {
        for (table in TABLES.keys + ADDED.keys) database.execSQL("DELETE FROM $table WHERE pair = ?", arrayOf(pair))
    }

    override var retained: Long
        get() = database.version * 60_000L
        set(value) { database.version = (value / 60_000).toInt() }

    companion object {
        private val TABLES = mapOf(
            "records" to "pair TEXT NOT NULL, id TEXT NOT NULL, thread TEXT, type TEXT NOT NULL, at INTEGER NOT NULL, received_at INTEGER NOT NULL, " +
                "raw TEXT NOT NULL, outgoing INTEGER NOT NULL, unread INTEGER NOT NULL, PRIMARY KEY(pair, id)",
            "threads" to "pair TEXT NOT NULL, thread TEXT NOT NULL, title TEXT, parent TEXT, status TEXT, PRIMARY KEY(pair, thread)",
            "sections" to "pair TEXT NOT NULL, name TEXT NOT NULL, sent_at INTEGER NOT NULL, slot INTEGER, slot_id TEXT, raw TEXT, PRIMARY KEY(pair, name)",
            "streams" to "pair TEXT NOT NULL, stream TEXT NOT NULL, part INTEGER NOT NULL, total INTEGER NOT NULL, data TEXT NOT NULL, PRIMARY KEY(pair, stream, part)",
            "inbound" to "pair TEXT NOT NULL PRIMARY KEY, seq INTEGER NOT NULL, batch_ids TEXT NOT NULL")
        private val ADDED = mapOf(
            "alerted" to "pair TEXT NOT NULL, id TEXT NOT NULL, PRIMARY KEY(pair, id)",
            "closed" to "pair TEXT NOT NULL, thread TEXT NOT NULL, request TEXT NOT NULL, PRIMARY KEY(pair, thread, request)",
            "skipped" to "pair TEXT NOT NULL, slot_id TEXT NOT NULL, PRIMARY KEY(pair, slot_id)")
        fun file(context: Context) = File(context.noBackupFilesDir, "records.db")
        fun delete(context: Context): Boolean = !file(context).exists() || SQLiteDatabase.deleteDatabase(file(context))
    }
}
