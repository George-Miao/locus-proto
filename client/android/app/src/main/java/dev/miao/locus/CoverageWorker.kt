package dev.miao.locus

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker.Result as WorkResult
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class CoverageWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = SyncedVisits.get(applicationContext).calculate(id)
}

// The map, USB link and WorkManager have independent lifetimes. Only the real,
// app-private database is process-owned; a ViewModel must never close it under a worker.
internal class SyncedVisits private constructor(private val context: Context) {
    val store = VisitStore(context)
    private val area = MutableStateFlow<CoverageState>(CoverageState.Updating)
    val coverage = area.asStateFlow()

    private val publication = Mutex()
    private var writers = 0
    private var request: UUID? = null
    private val computation = Mutex()

    // Like the store, the startup handoff outlives the Activity that requested it.
    fun recover() {
        CoroutineScope(Dispatchers.IO).launch {
            publication.withLock { if (writers == 0) reconcile() }
        }
    }

    // Import is a batch of independently committed segments. Reconcile even if a
    // later transfer fails, the cable detaches, or the caller is cancelled at commit.
    suspend fun changing(write: suspend () -> Unit) = withContext(Dispatchers.IO) {
        publication.withLock {
            writers++
            area.value = CoverageState.Updating
        }
        try {
            write()
        } finally {
            withContext(NonCancellable) {
                publication.withLock {
                    writers--
                    reconcile()
                }
            }
        }
    }

    // Called under publication. A read never starts geometry. Persist a new request
    // if dirty: KEEP could lose a commit between the old worker's final read and exit.
    private suspend fun reconcile() {
        try {
            val cached = store.cachedCoverage()
            if (cached != null) {
                request = null
                if (writers == 0) area.value = cached
            } else {
                area.value = CoverageState.Updating
                val next = OneTimeWorkRequestBuilder<CoverageWorker>().build()
                request = next.id
                WorkManager.getInstance(context).enqueueUniqueWork(
                    "synced-visit-coverage", ExistingWorkPolicy.REPLACE, next,
                ).await()
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failed(e) }
    }

    // REPLACE can deliver a successor while an interrupted worker is unwinding.
    // Never overlap geometry; completed SQLite checkpoints survive either stop.
    suspend fun calculate(id: UUID): WorkResult = computation.withLock {
        val current = publication.withLock {
            if (request == null) request = id // WorkManager may have restarted the process.
            request == id
        }
        if (!current) return@withLock WorkResult.success()
        try {
            store.coverageArea()
            val stillDirty = publication.withLock {
                // A writer or replacement owns the next check. Otherwise only publish
                // a fresh snapshot, never the result of work that raced a deletion.
                if (writers != 0 || request != id) false else {
                    val cached = store.cachedCoverage()
                    area.value = cached ?: CoverageState.Updating
                    if (cached != null) request = null
                    cached == null
                }
            }
            if (stillDirty) WorkResult.retry() else WorkResult.success()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            publication.withLock { if (writers == 0 && request == id) failed(e) }
            WorkResult.failure() // Retry a calculation error on a new input or startup, not in a loop.
        }
    }

    private fun failed(error: Exception) {
        Log.e("CoverageWorker", "Cannot update explored area", error)
        area.value = CoverageState.Failed("Cannot update explored area.")
    }

    companion object {
        private var instance: SyncedVisits? = null

        @Synchronized fun get(context: Context): SyncedVisits =
            instance ?: SyncedVisits(context.applicationContext).also { instance = it }
    }
}
