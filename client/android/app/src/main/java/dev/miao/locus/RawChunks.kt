package dev.miao.locus

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.DataInputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

// These limits bound both raw I/O and one geometry job. Absolute byte windows and UTC
// buckets do not depend on the size of a USB transfer. Unknown UTC is its own bucket.
private const val BUCKET_MS = 30_000L
private const val CHUNK_BYTES = 150 * NavPvt.SIZE

internal fun createHistory(db: SQLiteDatabase) {
    db.execSQL("CREATE INDEX fixes_utc ON fixes(utc) WHERE utc IS NOT NULL")
    db.execSQL("CREATE INDEX unmeasured_sources ON sources(id) WHERE needs_raw=1")
    db.execSQL("CREATE TABLE deleted_times (start_ms INTEGER PRIMARY KEY, end_ms INTEGER NOT NULL)")
    db.execSQL("""CREATE TABLE raw_chunks (id INTEGER PRIMARY KEY, source INTEGER NOT NULL, pos INTEGER NOT NULL,
        sort_name TEXT NOT NULL, bucket INTEGER, first_ms INTEGER, last_ms INTEGER, frames BLOB NOT NULL,
        dirty INTEGER NOT NULL DEFAULT 1, incoming_ms INTEGER, origin_ms INTEGER, state BLOB, UNIQUE(source,pos))""")
    db.execSQL("CREATE INDEX chunk_times ON raw_chunks(bucket,first_ms,last_ms) WHERE bucket IS NOT NULL")
    // Immutable source sort key lets a years-long archive seek straight to the
    // first dirty chunk; a suffix import never has to walk every older source.
    db.execSQL("CREATE INDEX chunk_work ON raw_chunks(sort_name,source,pos) WHERE dirty=1")
    CoverageCache.create(db)
}

internal fun Cursor.longOrNull(column: Int): Long? = if (isNull(column)) null else getLong(column)

// Deleting local history never rewinds a board checkpoint. Keep only the UTC intervals
// (not the removed positions) so a later prefix verification/new overlapping file cannot
// restore a deleted observation, and even a cut *between* two fixes breaks their edge.
internal class DeletedTimes private constructor(private val starts: LongArray, private val ends: LongArray) {
    private fun atOrBefore(time: Long): Int {
        val i = starts.binarySearch(time)
        return if (i >= 0) i else -i - 2
    }

    fun contains(time: Long): Boolean {
        val i = atOrBefore(time)
        return i >= 0 && ends[i] > time
    }

    fun cuts(a: Long?, b: Long?): Boolean {
        if (a == null || b == null) return false
        val i = atOrBefore(maxOf(a, b))
        return i >= 0 && ends[i] > minOf(a, b)
    }

    companion object {
        fun load(db: SQLiteDatabase): DeletedTimes = db.rawQuery(
            "SELECT start_ms,end_ms FROM deleted_times ORDER BY start_ms", null,
        ).use { c ->
            val starts = LongArray(c.count)
            val ends = LongArray(starts.size)
            while (c.moveToNext()) {
                starts[c.position] = c.getLong(0)
                ends[c.position] = c.getLong(1)
            }
            DeletedTimes(starts, ends)
        }

        fun add(db: SQLiteDatabase, start: Long, end: Long) {
            val overlaps = "start_ms<=? AND end_ms>=?"
            val (left, right) = db.rawQuery("SELECT min(start_ms),max(end_ms) FROM deleted_times WHERE $overlaps",
                arrayOf(end.toString(), start.toString())).use { c ->
                c.moveToFirst()
                minOf(start, c.longOrNull(0) ?: start) to maxOf(end, c.longOrNull(1) ?: end)
            }
            db.execSQL("DELETE FROM deleted_times WHERE $overlaps", arrayOf(end, start))
            db.execSQL("INSERT INTO deleted_times VALUES (?,?)", arrayOf(left, right))
        }
    }
}

internal class RawChunks(private val db: SQLiteDatabase, private val source: Long, start: Long) {
    private val buffer = ByteArray(CHUNK_BYTES)
    private var size = 0
    private var pos = 0L
    private var first: Long? = null
    private var last: Long? = null
    private var bucket: Long? = null
    private var changed = false

    init {
        // An append can complete the final partially imported chunk. Never bridge a
        // locally deleted byte range or move its original source offset.
        if (start % CHUNK_BYTES != 0L) {
            db.rawQuery("""SELECT pos,first_ms,last_ms,bucket,frames FROM raw_chunks WHERE source=?
                AND pos>=? AND pos<? ORDER BY pos DESC LIMIT 1""",
                arrayOf(source.toString(), (start - start % CHUNK_BYTES).toString(), start.toString())).use { c ->
                if (c.moveToFirst()) {
                    val bytes = c.getBlob(4)
                    if (c.getLong(0) + bytes.size == start) {
                        pos = c.getLong(0)
                        first = c.longOrNull(1)
                        last = c.longOrNull(2)
                        bucket = c.longOrNull(3)
                        bytes.copyInto(buffer)
                        size = bytes.size
                    }
                }
            }
        }
    }

    fun append(at: Long, utc: Long?, frame: NavPvt) {
        val window = utc?.let { Math.floorDiv(it, BUCKET_MS) }
        if (size != 0 && (at != pos + size || at / CHUNK_BYTES != pos / CHUNK_BYTES ||
                window != bucket || (utc != null && utc < checkNotNull(last)))) {
            finish()
        }
        if (size == 0) {
            pos = at
            first = utc
            bucket = window
        }
        frame.copyTo(buffer, size)
        size += NavPvt.SIZE
        last = utc
        changed = true
    }

    fun finish() {
        if (changed) {
            // Preserve a partial chunk's id and previous filter checkpoint. The cache
            // replaces this contribution, not its neighbors' observations of this place.
            db.execSQL("""INSERT INTO raw_chunks(source,pos,bucket,first_ms,last_ms,frames,sort_name)
                VALUES (?,?,?,?,?,?,coalesce((SELECT name FROM sources WHERE id=?),''))
                ON CONFLICT(source,pos) DO UPDATE SET last_ms=excluded.last_ms,frames=excluded.frames,dirty=1""",
                arrayOf(source, pos, bucket, first, last, if (size == buffer.size) buffer else buffer.copyOf(size), source))
        }
        size = 0
        changed = false
    }

    companion object {
        // Caller owns the deletion transaction. Snapshot only rowids, not an entire
        // date range of raw bytes. Completely covered chunks need no decode or copy.
        fun delete(db: SQLiteDatabase, start: Long, end: Long, owner: CoroutineContext) {
            val ids = db.rawQuery("""SELECT id FROM raw_chunks WHERE bucket BETWEEN ? AND ?
                AND first_ms<? AND last_ms>=?""", arrayOf(Math.floorDiv(start, BUCKET_MS).toString(),
                Math.floorDiv(end - 1, BUCKET_MS).toString(), end.toString(), start.toString())).use { c ->
                LongArray(c.count) { c.moveToNext(); c.getLong(0) }
            }
            val frame = NavPvt()
            for (id in ids) {
                owner.ensureActive()
                val (source, pos, bytes) = db.rawQuery("""SELECT source,pos,
                    CASE WHEN first_ms>=? AND last_ms<? THEN NULL ELSE frames END FROM raw_chunks WHERE id=?""",
                    arrayOf(start.toString(), end.toString(), id.toString())).use { c ->
                    check(c.moveToFirst())
                    Triple(c.getLong(0), c.getLong(1), if (c.isNull(2)) null else c.getBlob(2))
                }
                CoverageCache.invalidateFollowing(db, source, pos)
                CoverageCache.removeParts(db, id)
                db.execSQL("DELETE FROM raw_chunks WHERE id=?", arrayOf(id))
                if (bytes != null) {
                    val kept = RawChunks(db, source, start = 0)
                    val input = DataInputStream(bytes.inputStream())
                    for (i in bytes.indices step NavPvt.SIZE) {
                        frame.read(input, pos + i)
                        val utc = checkNotNull(frame.utcMs)
                        if (utc < start || utc >= end) kept.append(pos + i, utc, frame)
                    }
                    kept.finish()
                }
            }
            // A seam need not have a fix *in* the cut. Refilter it even when both of its
            // raw chunks are completely outside the selected time window.
            CoverageCache.cutDependencies(db, start, end, owner)
        }
    }
}
