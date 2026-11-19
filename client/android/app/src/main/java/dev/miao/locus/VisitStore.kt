package dev.miao.locus

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class Visit(val lat: Double, val lon: Double)

private const val E7 = 10_000_000.0
private const val INDEX_FIXES = "CREATE INDEX fixes_location ON fixes(lat,lon)"
private const val INDEX_NAMES = "CREATE UNIQUE INDEX source_names ON sources(name)"

// Private to this app. All synchronous reads and listing comparisons belong on an IO thread.
internal class VisitStore(context: Context, dbName: String? = "visits.db") : Closeable {
    private val helper = object : SQLiteOpenHelper(context.applicationContext, dbName, null, 4) {
        override fun onCreate(db: SQLiteDatabase) {
            // A source rowid groups fixes locally. Only a non-null UTC filename is a sync key.
            db.execSQL("""CREATE TABLE sources (id INTEGER PRIMARY KEY, bytes INTEGER NOT NULL,
                conflict INTEGER NOT NULL DEFAULT 0, name TEXT, needs_raw INTEGER NOT NULL DEFAULT 0)""")
            db.execSQL(INDEX_NAMES)
            db.execSQL("""CREATE TABLE fixes (source INTEGER NOT NULL, pos INTEGER NOT NULL, tow INTEGER NOT NULL,
                lat INTEGER NOT NULL, lon INTEGER NOT NULL, utc INTEGER, PRIMARY KEY(source, pos)) WITHOUT ROWID""")
            db.execSQL(INDEX_FIXES)
            createHistory(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
            check(old in 1..3 && new == 4) { "Unsupported visit database upgrade: $old to $new" }
            if (old < 3) {
                if (old == 1) {
                    db.execSQL("DROP TABLE edges") // Derived paths only.
                    db.execSQL(INDEX_FIXES)
                }
                db.execSQL("ALTER TABLE sessions RENAME TO sources")
                db.execSQL("ALTER TABLE sources ADD COLUMN name TEXT")
                db.execSQL(INDEX_NAMES)
                db.execSQL("ALTER TABLE fixes RENAME COLUMN session TO source")
            }
            // Neither iTOW nor a filename contains a per-fix UTC epoch, hAcc or speed.
            // Keep these dots as-is. Only named sources can ever prove a matching prefix.
            db.execSQL("ALTER TABLE sources ADD COLUMN needs_raw INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE sources SET needs_raw=1 WHERE bytes>0")
            db.execSQL("ALTER TABLE fixes ADD COLUMN utc INTEGER")
            createHistory(db)
        }
    }.apply { setWriteAheadLoggingEnabled(true) }
    private val imports = Mutex()
    private var staging = ByteArray(0) // Reused only under imports.

    // Offsets for the next device transfer. A v3 named source needs a full verified
    // reread; its original (larger) byte checkpoint remains authoritative for conflicts.
    fun savedSizes(): Map<String, Long> = buildMap {
        helper.readableDatabase.rawQuery("SELECT name, CASE WHEN needs_raw=1 THEN 0 ELSE bytes END FROM sources WHERE name IS NOT NULL", null).use { c ->
            while (c.moveToNext()) put(c.getString(0), c.getLong(1))
        }
    }

    // Quarantine a name seen to shrink, even if the user dismisses the prompt and
    // its segment later grows beyond the saved size. The board does not identify the card.
    fun conflictsIn(segments: List<Segment>, saved: Map<String, Long>): Set<String> {
        val db = helper.writableDatabase
        val shorter = segments.filter { segment -> saved[segment.name]?.let { it == 0L || it > segment.size } == true }
        if (shorter.isNotEmpty()) db.transaction(exclusive = false) {
            for (segment in shorter) markShorter(db, segment)
        }
        return buildSet {
            db.rawQuery("SELECT name FROM sources WHERE name IS NOT NULL AND conflict=1", null).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0)
                    if (segments.binarySearchBy(name) { it.name } >= 0) add(name)
                }
            }
        }
    }

    // Timestamps sort after the unnamed historical sources, which retain their old order.
    fun latest(): Visit? = helper.readableDatabase.rawQuery(
        """SELECT lat,lon FROM fixes WHERE source=(
            SELECT id FROM sources WHERE EXISTS (SELECT 1 FROM fixes WHERE source=sources.id)
            ORDER BY name DESC,id DESC LIMIT 1
        ) ORDER BY pos DESC LIMIT 1""", null,
    ).use { if (it.moveToFirst()) Visit(it.getInt(0) / E7, it.getInt(1) / E7) else null }

    // No zoom sampling or DISTINCT: even repeated fixes at one location are separate observations.
    inline fun forEachFix(area: MapViewport, emit: (lat: Double, lon: Double) -> Unit) {
        val longitude = if (area.west <= area.east) "lon BETWEEN ? AND ?" else "(lon >= ? OR lon <= ?)"
        val bounds = arrayOf(minE7(area.south), maxE7(area.north), minE7(area.west), maxE7(area.east))
        helper.readableDatabase.rawQuery(
            "SELECT lat,lon FROM fixes WHERE lat BETWEEN ? AND ? AND $longitude", bounds,
        ).use { c ->
            while (c.moveToNext()) emit(c.getInt(0) / E7, c.getInt(1) / E7)
        }
    }

    // Keep fixes exactly on a viewport edge despite rounding during degree conversion.
    private fun minE7(degrees: Double) = kotlin.math.ceil(Math.nextDown(degrees * E7)).toLong().toString()
    private fun maxE7(degrees: Double) = kotlin.math.floor(Math.nextUp(degrees * E7)).toLong().toString()

    suspend fun importSegment(segment: Segment, download: suspend (offset: Long, sink: OutputStream) -> Unit) =
        withContext(Dispatchers.IO) {
            imports.withLock {
                val db = helper.writableDatabase
                val previous = marker(db, segment.name)
                val saved = previous?.bytes ?: 0L
                val start = if (previous?.needsRaw == true) 0L else saved
                if (segment.size < saved) markShorter(db, segment)
                if (segment.size < saved || previous?.conflict == true) {
                    throw IOException("${segment.name} conflicts with the saved segment. Its saved positions were kept.")
                }
                if (previous != null && !previous.needsRaw && saved == segment.size) return@withLock

                // A suspending port read cannot own a thread-local SQLite transaction.
                // Stage only the suffix, in a buffer bounded by one physical segment.
                val length = (segment.size - start).toInt()
                if (length > staging.size) staging = ByteArray(Segment.CAPACITY.toInt())
                val suffix = SegmentSuffix(staging, length)
                download(start, suffix)
                val frames = suffix.frames()
                val owner = currentCoroutineContext()
                owner.ensureActive()
                try {
                    db.transaction(exclusive = false) {
                        if (marker(db, segment.name) != previous) {
                            throw IOException("Segment changed during transfer. Refresh the device list.")
                        }
                        val source = previous?.source ?: addSource(db, segment.name, segment.size)
                        val verifyEnd = if (previous?.needsRaw == true) saved else 0L
                        ingest(db, source, start, segment.size, frames, owner, verifyEnd)
                        db.execSQL("UPDATE sources SET bytes=?,needs_raw=0 WHERE id=?", arrayOf(segment.size, source))
                        // Inserting an older file can change which source precedes an existing one.
                        CoverageCache.invalidateNextSource(db, source)
                        CoverageCache.changed(db)
                        owner.ensureActive()
                    }
                } catch (e: ChangedPrefix) {
                    // The failed transfer rolled back in full, including all old dots.
                    db.execSQL("UPDATE sources SET conflict=1 WHERE name=? AND needs_raw=1", arrayOf(segment.name))
                    throw e
                }
            }
        }

    private fun addSource(db: SQLiteDatabase, name: String, size: Long): Long =
        db.compileStatement("INSERT INTO sources(name,bytes) VALUES (?,?)").use {
            it.bindString(1, name)
            it.bindLong(2, size)
            it.executeInsert()
        }

    private fun ingest(
        db: SQLiteDatabase, source: Long, start: Long, end: Long, frames: DataInputStream,
        owner: CoroutineContext, verifyEnd: Long,
    ) {
        val excluded = DeletedTimes.load(db)
        val legacy = if (verifyEnd == 0L) null else db.rawQuery(
            "SELECT pos,tow,lat,lon FROM fixes WHERE source=? AND pos<? ORDER BY pos",
            arrayOf(source.toString(), verifyEnd.toString()),
        )
        legacy.use { old ->
            old?.moveToFirst()
            val frame = NavPvt()
            val raw = RawChunks(db, source, start)
            db.compileStatement("INSERT INTO fixes(source,pos,tow,lat,lon,utc) VALUES (?,?,?,?,?,?)").use { insert ->
                insert.bindLong(1, source)
                var pos = start
                while (pos < end) {
                    owner.ensureActive()
                    val dot = frame.read(frames, pos)
                    val utc = frame.utcMs
                    val omit = utc != null && excluded.contains(utc)
                    if (pos < verifyEnd) {
                        checkLegacyDot(checkNotNull(old), pos, frame, dot)
                        if (dot && omit) db.execSQL("DELETE FROM fixes WHERE source=? AND pos=?", arrayOf(source, pos))
                        else if (dot && utc != null) db.execSQL("UPDATE fixes SET utc=? WHERE source=? AND pos=?", arrayOf(utc, source, pos))
                    } else if (dot && !omit) {
                        insert.bindLong(2, pos)
                        insert.bindLong(3, frame.tow)
                        insert.bindLong(4, frame.lat.toLong())
                        insert.bindLong(5, frame.lon.toLong())
                        if (utc == null) insert.bindNull(6) else insert.bindLong(6, utc)
                        insert.execute()
                    }
                    if (!omit) raw.append(pos, utc, frame)
                    pos += NavPvt.SIZE
                }
                if (old != null && !old.isAfterLast) throw ChangedPrefix()
                raw.finish()
            }
        }
    }

    private class ChangedPrefix : IOException("This segment does not match its saved positions. Original history was kept.")

    private fun checkLegacyDot(old: Cursor, pos: Long, frame: NavPvt, dot: Boolean) {
        val hadDot = !old.isAfterLast && old.getLong(0) == pos
        if (hadDot != dot) throw ChangedPrefix()
        if (hadDot) {
            if (old.getLong(1) != frame.tow || old.getInt(2) != frame.lat || old.getInt(3) != frame.lon) throw ChangedPrefix()
            old.moveToNext()
        }
    }

    // One SQLite snapshot: never expose partial tile sums, an old policy's totals,
    // or a legacy flag from a different import. A dirty read performs no geometry.
    suspend fun cachedCoverage(): CoverageState.Ready? = withContext(Dispatchers.IO) {
        helper.readableDatabase.rawQuery("""SELECT total(lower_m2), total(upper_m2),
            EXISTS(SELECT 1 FROM sources WHERE needs_raw=1 AND EXISTS(SELECT 1 FROM fixes WHERE source=sources.id))
            FROM coverage_policy LEFT JOIN coverage_tiles ON 1
            WHERE ${CoverageCache.CURRENT_POLICY}
            AND NOT EXISTS(SELECT 1 FROM raw_chunks WHERE dirty=1)
            AND NOT EXISTS(SELECT 1 FROM coverage_tiles WHERE dirty=1)
            GROUP BY coverage_policy.rowid""", null).use { c ->
            if (c.moveToFirst()) CoverageState.Ready(c.getDouble(0) to c.getDouble(1), c.getInt(2) != 0) else null
        }
    }

    // SQLite's revision check protects each commit; USB transfers and deletion do
    // not have to wait for the S2 workers. Never return a partially refreshed sum.
    suspend fun coverageArea(workers: Int = CoverageCache.DEFAULT_WORKERS): Pair<Double, Double> =
        withContext(Dispatchers.IO) { CoverageCache.area(helper.writableDatabase, workers) }

    suspend fun deleteCoverageInterval(startMs: Long, endMs: Long) = withContext(Dispatchers.IO) {
        require(startMs < endMs) { "End must be after start." }
        val owner = currentCoroutineContext()
        imports.withLock {
            val db = helper.writableDatabase
            db.transaction(exclusive = false) {
                DeletedTimes.add(db, startMs, endMs)
                db.execSQL("DELETE FROM fixes WHERE utc>=? AND utc<?", arrayOf(startMs, endMs))
                RawChunks.delete(db, startMs, endMs, owner)
                CoverageCache.changed(db)
                owner.ensureActive()
            }
        }
    }

    private data class Marker(val source: Long, val bytes: Long, val conflict: Boolean, val needsRaw: Boolean)

    private fun marker(db: SQLiteDatabase, name: String): Marker? = db.rawQuery(
        "SELECT id,bytes,conflict,needs_raw FROM sources WHERE name=?", arrayOf(name),
    ).use { if (it.moveToFirst()) Marker(it.getLong(0), it.getLong(1), it.getInt(2) != 0, it.getInt(3) != 0) else null }

    private fun markShorter(db: SQLiteDatabase, segment: Segment) {
        db.execSQL("UPDATE sources SET conflict=1 WHERE name=? AND bytes>? AND conflict=0", arrayOf<Any>(segment.name, segment.size))
    }

    override fun close() = helper.close()
}

private class SegmentSuffix(private val bytes: ByteArray, private val length: Int) : OutputStream() {
    private var end = 0

    override fun write(data: ByteArray, offset: Int, count: Int) {
        if (count > length - end) tooLong()
        data.copyInto(bytes, end, offset, offset + count)
        end += count
    }

    override fun write(value: Int) {
        if (end == length) tooLong()
        bytes[end++] = value.toByte()
    }

    private fun tooLong(): Nothing = throw IOException("Device sent more than the listed segment size.")

    fun frames(): DataInputStream {
        if (end != length) throw EOFException("Device sent fewer bytes than the listed segment size.")
        return DataInputStream(bytes.inputStream(0, length))
    }
}
