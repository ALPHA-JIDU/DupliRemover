package com.duplicatefinder.cache

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class CachedHashRecord(
    val path: String,
    val size: Long,
    val lastModified: Long,
    val partialHash: String?,
    val fullHash: String?
)

interface HashCache {
    fun get(path: String, size: Long, lastModified: Long): CachedHashRecord?
    fun putPartial(path: String, size: Long, lastModified: Long, partialHash: String)
    fun putFull(path: String, size: Long, lastModified: Long, partialHash: String?, fullHash: String)
    fun beginBatch() {}
    fun flushBatch() {}
    fun remove(path: String)
    fun pruneMissing(existingPaths: Set<String>)
    fun clear()
    fun count(): Int
}

class InMemoryHashCache : HashCache {
    private val entries = LinkedHashMap<String, CachedHashRecord>()

    override fun get(path: String, size: Long, lastModified: Long): CachedHashRecord? {
        val rec = entries[path] ?: return null
        return if (rec.size == size && rec.lastModified == lastModified) rec else null
    }

    override fun putPartial(path: String, size: Long, lastModified: Long, partialHash: String) {
        val existing = get(path, size, lastModified)
        entries[path] = CachedHashRecord(path, size, lastModified, partialHash, existing?.fullHash)
    }

    override fun putFull(
        path: String,
        size: Long,
        lastModified: Long,
        partialHash: String?,
        fullHash: String
    ) {
        val existing = get(path, size, lastModified)
        entries[path] = CachedHashRecord(
            path,
            size,
            lastModified,
            partialHash ?: existing?.partialHash,
            fullHash
        )
    }

    override fun remove(path: String) {
        entries.remove(path)
    }

    override fun pruneMissing(existingPaths: Set<String>) {
        entries.keys.retainAll(existingPaths)
    }

    override fun clear() {
        entries.clear()
    }

    override fun count(): Int = entries.size
}

class SqliteHashCache(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION), HashCache {

    private var inBatch = false
    private var pendingWrites = 0

    companion object {
        private const val DB_NAME = "hash_cache.db"
        private const val DB_VERSION = 1
        private const val BATCH_COMMIT_SIZE = 100
        private const val TABLE = "hashes"
        private const val COL_PATH = "path"
        private const val COL_SIZE = "size"
        private const val COL_MODIFIED = "last_modified"
        private const val COL_PARTIAL = "partial_hash"
        private const val COL_FULL = "full_hash"
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        runCatching { db.enableWriteAheadLogging() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE (
                $COL_PATH TEXT PRIMARY KEY,
                $COL_SIZE INTEGER NOT NULL,
                $COL_MODIFIED INTEGER NOT NULL,
                $COL_PARTIAL TEXT,
                $COL_FULL TEXT
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS $TABLE")
        onCreate(db)
    }

    override fun beginBatch() {
        if (!inBatch) {
            writableDatabase.beginTransactionNonExclusive()
            inBatch = true
            pendingWrites = 0
        }
    }

    override fun flushBatch() {
        if (inBatch) {
            val db = writableDatabase
            try {
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
                inBatch = false
                pendingWrites = 0
            }
        }
    }

    private fun recordBatchWrite() {
        if (!inBatch) return
        pendingWrites++
        if (pendingWrites >= BATCH_COMMIT_SIZE) {
            val db = writableDatabase
            db.setTransactionSuccessful()
            db.endTransaction()
            db.beginTransactionNonExclusive()
            pendingWrites = 0
        }
    }

    override fun get(path: String, size: Long, lastModified: Long): CachedHashRecord? {
        readableDatabase.rawQuery(
            "SELECT $COL_PARTIAL, $COL_FULL FROM $TABLE WHERE $COL_PATH = ? AND $COL_SIZE = ? AND $COL_MODIFIED = ? LIMIT 1",
            arrayOf(path, size.toString(), lastModified.toString())
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val partial = if (cursor.isNull(0)) null else cursor.getString(0)
            val full = if (cursor.isNull(1)) null else cursor.getString(1)
            return CachedHashRecord(path, size, lastModified, partial, full)
        }
    }

    override fun putPartial(path: String, size: Long, lastModified: Long, partialHash: String) {
        val existing = get(path, size, lastModified)
        val values = ContentValues().apply {
            put(COL_PATH, path)
            put(COL_SIZE, size)
            put(COL_MODIFIED, lastModified)
            put(COL_PARTIAL, partialHash)
            put(COL_FULL, existing?.fullHash)
        }
        writableDatabase.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        recordBatchWrite()
    }

    override fun putFull(
        path: String,
        size: Long,
        lastModified: Long,
        partialHash: String?,
        fullHash: String
    ) {
        val existing = get(path, size, lastModified)
        val values = ContentValues().apply {
            put(COL_PATH, path)
            put(COL_SIZE, size)
            put(COL_MODIFIED, lastModified)
            put(COL_PARTIAL, partialHash ?: existing?.partialHash)
            put(COL_FULL, fullHash)
        }
        writableDatabase.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        recordBatchWrite()
    }

    override fun remove(path: String) {
        writableDatabase.delete(TABLE, "$COL_PATH = ?", arrayOf(path))
    }

    override fun pruneMissing(existingPaths: Set<String>) {
        flushBatch()
        val toRemove = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT $COL_PATH FROM $TABLE", null).use { cursor ->
            while (cursor.moveToNext()) {
                val p = cursor.getString(0)
                if (p !in existingPaths) {
                    toRemove.add(p)
                }
            }
        }
        if (toRemove.isEmpty()) return
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            for (path in toRemove) {
                db.delete(TABLE, "$COL_PATH = ?", arrayOf(path))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun clear() {
        flushBatch()
        writableDatabase.delete(TABLE, null, null)
    }

    override fun count(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }
}
