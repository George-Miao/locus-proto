package dev.miao.locus

import android.database.sqlite.SQLiteDatabase
import androidx.core.database.sqlite.transaction
import java.io.DataInputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

// raw_chunks are the source of truth. chunk_parts attribute normalized cells to a
// precise source byte range. A global union is sharded into DISJOINT fixed-level S2
// tiles. Each shard is normalized independently; adding their exact areas is the area
// of the whole union, even if four full tile siblings could also be written as a parent.
internal object CoverageCache {
    private const val CACHE_VERSION = 1 // Persistence encoding, chunking and continuity rules.
    const val CURRENT_POLICY = "format=$CACHE_VERSION AND geometry=${CoverageGeometry.VERSION} AND filter=${TrackFilter.VERSION}"
    private const val PAGE_CELLS = 4096 // A tile can exceed Android's per-row CursorWindow limit.
    // Each live cover has its own refinement frontier (up to 16K leaves).
    private const val MAX_WORKERS = 4
    val DEFAULT_WORKERS = Runtime.getRuntime().availableProcessors().coerceIn(1, MAX_WORKERS)
    private val geometryDispatcher = Dispatchers.Default.limitedParallelism(MAX_WORKERS)

    fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE coverage_policy (format INTEGER NOT NULL, geometry INTEGER NOT NULL, filter INTEGER NOT NULL, revision INTEGER NOT NULL)")
        db.execSQL("INSERT INTO coverage_policy VALUES (?,?,?,0)", arrayOf(CACHE_VERSION, CoverageGeometry.VERSION, TrackFilter.VERSION))
        db.execSQL("""CREATE TABLE chunk_parts (chunk INTEGER NOT NULL, tile INTEGER NOT NULL, inside BLOB NOT NULL,
            outside BLOB NOT NULL, queued INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(chunk,tile)) WITHOUT ROWID""")
        db.execSQL("CREATE INDEX contributing_chunks ON chunk_parts(tile,queued)")
        db.execSQL("""CREATE TABLE coverage_tiles (tile INTEGER PRIMARY KEY, dirty INTEGER NOT NULL DEFAULT 1,
            rebuild INTEGER NOT NULL DEFAULT 0, lower_m2 REAL NOT NULL DEFAULT 0, upper_m2 REAL NOT NULL DEFAULT 0)""")
        db.execSQL("CREATE INDEX tile_work ON coverage_tiles(tile) WHERE dirty=1")
        db.execSQL("""CREATE TABLE tile_pages (tile INTEGER NOT NULL, page INTEGER NOT NULL, inside BLOB NOT NULL,
            outside BLOB NOT NULL, PRIMARY KEY(tile,page)) WITHOUT ROWID""")
    }

    private fun checkPolicy(db: SQLiteDatabase) {
        db.transaction(exclusive = false) {
            val current = db.rawQuery("SELECT $CURRENT_POLICY FROM coverage_policy", null).use { c ->
                c.moveToFirst(); c.getInt(0) != 0
            }
            if (!current) {
                db.execSQL("DELETE FROM chunk_parts")
                db.execSQL("DELETE FROM tile_pages")
                db.execSQL("DELETE FROM coverage_tiles")
                db.execSQL("UPDATE raw_chunks SET dirty=1,incoming_ms=NULL,origin_ms=NULL,state=NULL")
                db.execSQL("UPDATE coverage_policy SET format=?,geometry=?,filter=?,revision=revision+1",
                    arrayOf(CACHE_VERSION, CoverageGeometry.VERSION, TrackFilter.VERSION))
            }
        }
    }

    fun changed(db: SQLiteDatabase) = db.execSQL("UPDATE coverage_policy SET revision=revision+1")

    private fun revision(db: SQLiteDatabase): Long = db.rawQuery("SELECT revision FROM coverage_policy", null).use {
        it.moveToFirst(); it.getLong(0)
    }

    private const val NEXT_SOURCE = """(SELECT id FROM sources WHERE name>(SELECT name FROM sources WHERE id=?)
        ORDER BY name LIMIT 1)"""
    private const val FOLLOWING = """coalesce((SELECT id FROM raw_chunks WHERE source=? AND pos>? ORDER BY pos LIMIT 1),
        (SELECT id FROM raw_chunks WHERE pos=0 AND source=$NEXT_SOURCE))"""

    fun invalidateNextSource(db: SQLiteDatabase, source: Long) =
        db.execSQL("UPDATE raw_chunks SET dirty=1 WHERE pos=0 AND source=$NEXT_SOURCE", arrayOf(source))

    fun invalidateFollowing(db: SQLiteDatabase, source: Long, pos: Long) =
        db.execSQL("UPDATE raw_chunks SET dirty=1 WHERE id=$FOLLOWING", arrayOf(source, pos, source))

    fun removeParts(db: SQLiteDatabase, chunk: Long) {
        val merged = "SELECT tile FROM chunk_parts WHERE chunk=? AND queued=0"
        db.execSQL("DELETE FROM tile_pages WHERE tile IN ($merged)", arrayOf(chunk))
        db.execSQL("UPDATE coverage_tiles SET dirty=1,rebuild=1,lower_m2=0,upper_m2=0 WHERE tile IN ($merged)", arrayOf(chunk))
        db.execSQL("DELETE FROM chunk_parts WHERE chunk=?", arrayOf(chunk))
    }

    fun cutDependencies(db: SQLiteDatabase, start: Long, end: Long, owner: CoroutineContext) {
        // A later chunk may still own the incoming edge or stationary anchor of
        // a deleted fix. Evict those derived positions in the deletion transaction,
        // not when someone next opens the estimate.
        val lo = start.toString()
        val hi = end.toString()
        val ids = db.rawQuery("""SELECT id FROM raw_chunks WHERE
            (incoming_ms>=? AND incoming_ms<?) OR (origin_ms>=? AND origin_ms<?)
            OR (incoming_ms<? AND first_ms>=?) OR (first_ms<? AND incoming_ms>=?)""",
            arrayOf(lo, hi, lo, hi, hi, lo, hi, lo)).use { c ->
            LongArray(c.count) { c.moveToNext(); c.getLong(0) }
        }
        for (id in ids) {
            owner.ensureActive()
            removeParts(db, id)
            db.execSQL("UPDATE raw_chunks SET dirty=1,incoming_ms=NULL,origin_ms=NULL,state=NULL WHERE id=?", arrayOf(id))
        }
    }

    private data class Job(
        val id: Long, val source: Long, val pos: Long, val bytes: ByteArray, val oldState: ByteArray?, val firstMs: Long?,
    )

    private class Filtered(
        val job: Job, val seed: TrackFilterState, val state: TrackFilterState, private val paths: List<List<TrackPoint>>,
    ) {
        val checkpoint = encodeState(state)
        val stateChanged = !checkpoint.contentEquals(job.oldState)

        fun cover(owner: CoroutineContext): Map<Long, CellBounds> = if (paths.isEmpty()) emptyMap()
            else CoverageGeometry.byTile(CoverageGeometry.cover(paths) { owner.ensureActive() })
    }

    private const val DIRTY_ORDER = " ORDER BY sort_name,source,pos LIMIT 1"

    private fun chunk(db: SQLiteDatabase, where: String, vararg args: String): Job? =
        db.rawQuery("SELECT id,source,pos,frames,state,first_ms FROM raw_chunks WHERE $where", args).use { c ->
            if (c.moveToFirst()) Job(c.getLong(0), c.getLong(1), c.getLong(2), c.getBlob(3),
                if (c.isNull(4)) null else c.getBlob(4), c.longOrNull(5)) else null
        }

    suspend fun area(db: SQLiteDatabase, workers: Int): Pair<Double, Double> {
        require(workers in 1..MAX_WORKERS)
        checkPolicy(db)
        val owner = currentCoroutineContext()
        while (true) {
            owner.ensureActive()
            step(db, workers, owner)?.let { return it }
            yield()
        }
    }

    private suspend fun step(db: SQLiteDatabase, workers: Int, owner: CoroutineContext): Pair<Double, Double>? {
        val before = revision(db)
        val first = chunk(db, "dirty=1$DIRTY_ORDER")
        if (first != null) {
            val batch = prepareBatch(db, first, workers, owner)
            val parts = withContext(geometryDispatcher) {
                if (batch.size == 1) listOf(batch.first().cover(coroutineContext))
                else batch.map { async { it.cover(coroutineContext) } }.awaitAll()
            }
            commitBatch(db, before, batch, parts, owner)
            return null
        }
        val tile = db.rawQuery("SELECT tile,rebuild FROM coverage_tiles WHERE dirty=1 LIMIT 1", null).use { c ->
            if (c.moveToFirst()) c.getLong(0) to (c.getInt(1) != 0) else null
        }
        if (tile != null) {
            mergeTile(db, before, tile.first, tile.second, owner)
            return null
        }
        // Atomic across other VisitStore instances too: don't report old sums if an
        // import/deletion committed between the two work-list reads and this query.
        return db.rawQuery("""SELECT coalesce(sum(lower_m2),0),coalesce(sum(upper_m2),0),
            (SELECT revision FROM coverage_policy) FROM coverage_tiles""", null).use { c ->
            c.moveToFirst()
            if (c.getLong(2) == before) c.getDouble(0) to c.getDouble(1) else null
        }
    }

    private fun prepareBatch(db: SQLiteDatabase, first: Job, workers: Int, owner: CoroutineContext): List<Filtered> {
        val batch = ArrayList<Filtered>(workers)
        val excluded = DeletedTimes.load(db)
        var job = first
        while (true) {
            owner.ensureActive()
            val filtered = filter(job, prior(db, job, batch.lastOrNull()), excluded)
            batch.add(filtered)
            if (batch.size == workers) break
            // An altered checkpoint dirties its direct successor *before* any later
            // queued work. Follow that dependency even when the DB still calls it clean.
            val successor = if (filtered.stateChanged) chunk(db, "id=$FOLLOWING",
                job.source.toString(), job.pos.toString(), job.source.toString()) else null
            job = successor ?: chunk(db, """dirty=1 AND (sort_name,source,pos)>
                (SELECT sort_name,source,pos FROM raw_chunks WHERE id=?)$DIRTY_ORDER""", job.id.toString()) ?: break
        }
        return batch
    }

    private fun prior(db: SQLiteDatabase, job: Job, pending: Filtered?): TrackFilterState {
        // Never cross a missing/deleted byte range. Between files, only a known full
        // board-segment rollover is a candidate; the track filter must still agree on
        // quality, physical motion, UTC and receiver time before it emits an edge.
        val same = job.pos != 0L
        if (same && pending != null && pending.job.source == job.source &&
            pending.job.pos + pending.job.bytes.size == job.pos) return pending.state
        if (!same && job.firstMs == null) return TrackFilterState() // iTOW alone cannot date two files.
        val sql = if (same) "SELECT pos+length(frames),id,state FROM raw_chunks WHERE source=? AND pos<? ORDER BY pos DESC LIMIT 1"
            else """SELECT pos+length(frames),id,state FROM raw_chunks WHERE source=(SELECT id FROM sources WHERE
                name<(SELECT name FROM sources WHERE id=?) ORDER BY name DESC LIMIT 1) ORDER BY pos DESC LIMIT 1"""
        val args = if (same) arrayOf(job.source.toString(), job.pos.toString()) else arrayOf(job.source.toString())
        return db.rawQuery(sql, args).use { c ->
            val contiguousEnd = if (same) job.pos else Segment.CAPACITY
            if (!c.moveToFirst() || c.getLong(0) != contiguousEnd) return@use TrackFilterState()
            val state = when {
                pending != null && c.getLong(1) == pending.job.id -> pending.state
                c.isNull(2) -> return@use TrackFilterState()
                else -> decodeState(c.getBlob(2))
            }
            if (same || state.previous?.utcMs != null) state else TrackFilterState()
        }
    }

    private fun filter(job: Job, seed: TrackFilterState, excluded: DeletedTimes): Filtered {
        var filter = TrackFilter(seed)
        val frames = ArrayList<CoverageFix>(job.bytes.size / NavPvt.SIZE)
        val paths = ArrayList<List<TrackPoint>>()
        var previousTime = seed.previous?.utcMs
        val input = DataInputStream(job.bytes.inputStream())
        val decoder = NavPvt()
        for (i in job.bytes.indices step NavPvt.SIZE) {
            decoder.read(input, job.pos + i)
            val fix = decoder.coverageFix()
            if (excluded.cuts(previousTime, fix.utcMs)) {
                if (frames.isNotEmpty()) paths.addAll(filter.accept(frames))
                frames.clear()
                filter = TrackFilter()
            }
            frames.add(fix) // A rejected record is still an input: it must break the path.
            previousTime = fix.utcMs
        }
        paths.addAll(filter.accept(frames))
        return Filtered(job, seed, filter.state, paths)
    }

    private fun commitBatch(
        db: SQLiteDatabase, before: Long, batch: List<Filtered>, parts: List<Map<Long, CellBounds>>, owner: CoroutineContext,
    ) {
        // No SQLite transaction or import lock is held while S2 runs. A concurrent
        // import, deletion, or other coverage writer invalidates the entire batch.
        db.transaction(exclusive = false) {
            if (revision(db) != before) return@transaction
            for (i in batch.indices) {
                owner.ensureActive()
                val item = batch[i]
                removeParts(db, item.job.id)
                for ((tile, bounds) in parts[i]) {
                    db.execSQL("INSERT INTO coverage_tiles(tile) VALUES (?) ON CONFLICT(tile) DO UPDATE SET dirty=1", arrayOf(tile))
                    db.execSQL("INSERT INTO chunk_parts(chunk,tile,inside,outside) VALUES (?,?,?,?)",
                        arrayOf(item.job.id, tile, packCells(bounds.inside), packCells(bounds.outside)))
                }
                db.execSQL("UPDATE raw_chunks SET dirty=0,incoming_ms=?,origin_ms=?,state=? WHERE id=?",
                    arrayOf(item.seed.previous?.utcMs, item.seed.anchor?.utcMs, item.checkpoint, item.job.id))
            }
            // Intermediate changed checkpoints already had their successors prepared.
            val tail = batch.last()
            if (tail.stateChanged) invalidateFollowing(db, tail.job.source, tail.job.pos)
            changed(db)
            owner.ensureActive()
        }
    }

    private fun mergeTile(db: SQLiteDatabase, before: Long, tile: Long, rebuild: Boolean, owner: CoroutineContext) {
        val union = TileUnion()
        fun collect(sql: String) {
            db.rawQuery(sql, arrayOf(tile.toString())).use { c ->
                while (c.moveToNext()) {
                    owner.ensureActive()
                    union.add(CellBounds(unpackCells(c.getBlob(0)), unpackCells(c.getBlob(1))))
                }
            }
        }
        // Append-only imports merge just the queued contributions with the existing
        // normalized shard. Replacements/deletions replay surviving contributors only
        // in the touched tiles; no subtraction can erase a different visit.
        if (!rebuild) collect("SELECT inside,outside FROM tile_pages WHERE tile=? ORDER BY page")
        collect("SELECT inside,outside FROM chunk_parts WHERE tile=?" + if (rebuild) "" else " AND queued=1")
        val bounds = union.finish()
        val count = maxOf(bounds.inside.size, bounds.outside.size)
        val area = if (count == 0) 0.0 to 0.0 else CoverageGeometry.area(bounds)
        owner.ensureActive()
        db.transaction(exclusive = false) {
            if (revision(db) == before) {
                db.execSQL("DELETE FROM tile_pages WHERE tile=?", arrayOf(tile))
                if (count == 0) db.execSQL("DELETE FROM coverage_tiles WHERE tile=?", arrayOf(tile))
                else {
                    for (offset in 0 until count step PAGE_CELLS) {
                        owner.ensureActive()
                        db.execSQL("INSERT INTO tile_pages(tile,page,inside,outside) VALUES (?,?,?,?)", arrayOf(tile,
                            offset / PAGE_CELLS, packCells(bounds.inside, offset, PAGE_CELLS), packCells(bounds.outside, offset, PAGE_CELLS)))
                    }
                    db.execSQL("UPDATE chunk_parts SET queued=0 WHERE tile=? AND queued=1", arrayOf(tile))
                    db.execSQL("UPDATE coverage_tiles SET dirty=0,rebuild=0,lower_m2=?,upper_m2=? WHERE tile=?",
                        arrayOf<Any>(area.first, area.second, tile))
                }
                changed(db)
            }
        }
    }

    // Pairwise merges bound intermediate memory for many repeated visits to one tile;
    // unlike a left fold they don't copy an ever-growing union once per contributor.
    private class TileUnion {
        private val levels = ArrayList<CellBounds?>()

        fun add(part: CellBounds) {
            var carry = part
            for (i in levels.indices) {
                val other = levels[i]
                if (other == null) {
                    levels[i] = carry
                    return
                }
                carry = CoverageGeometry.union(listOf(other, carry))
                levels[i] = null
            }
            levels.add(carry)
        }

        fun finish(): CellBounds {
            val parts = levels.filterNotNull()
            return when (parts.size) {
                0 -> CellBounds(longArrayOf(), longArrayOf())
                1 -> parts.first()
                else -> CoverageGeometry.union(parts)
            }
        }
    }
}
