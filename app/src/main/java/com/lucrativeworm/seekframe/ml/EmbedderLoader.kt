package com.lucrativeworm.seekframe.ml

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Loads the EmbeddingGemma 2 the user's model choice points at (Android's or the bundled one), if
 * it is ready. Shared by the UI and the background worker so whichever runs first pays the load
 * cost once per process. When the model changes, indexing pauses for the swap and photos indexed
 * by the old model are queued again: the two spaces don't mix.
 */
@Singleton
class EmbedderLoader @Inject constructor(
    @ApplicationContext context: Context,
    private val models: ModelStore,
    private val embedder: Embedder,
    private val indexer: Indexer,
) {
    private val loading = Mutex()
    private val prefs = context.getSharedPreferences("model_load", Context.MODE_PRIVATE)

    /**
     * A model is being read into memory. The runtimes give no progress of their own, so the UI
     * paces its bar by how long the last load of the same model took ([expectedMs]).
     */
    data class Load(val startedAt: Long, val expectedMs: Long)

    private val _progress = MutableStateFlow<Load?>(null)
    /** Non-null while a model is being loaded. */
    val progress: StateFlow<Load?> = _progress.asStateFlow()

    suspend fun ensureLoaded(): Boolean = loading.withLock {
        val source = models.locate()
        if (source == null) {
            // The chosen model isn't here (yet): don't keep searching with a different one.
            if (embedder.isReady) {
                indexer.stopAndJoin()
                embedder.close()
            }
            return@withLock false
        }
        if (embedder.isReady && embedder.modelId == source.id) return@withLock true
        val key = "ms_${source.id}"
        val started = SystemClock.elapsedRealtime()
        _progress.value = Load(started, prefs.getLong(key, DEFAULT_EXPECTED_MS))
        return@withLock try {
            indexer.stopAndJoin()
            embedder.load(source)
            prefs.edit().putLong(key, SystemClock.elapsedRealtime() - started).apply()
            // Can touch every row in the library: never on the main thread.
            withContext(Dispatchers.IO) { indexer.invalidateOtherModels(source.id) }
            // Whether the model can hear changes how much work there is.
            indexer.refreshCounts()
            true
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.e(TAG, "Could not load EmbeddingGemma 2 (${source.id})", t)
            false
        } finally {
            _progress.value = null
        }
    }

    private companion object {
        const val TAG = "EmbedderLoader"
        /** First load ever (GPU kernels compile once, then come from the cache): a guess. */
        const val DEFAULT_EXPECTED_MS = 6_000L
    }
}
