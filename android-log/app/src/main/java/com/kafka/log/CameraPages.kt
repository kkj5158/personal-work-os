package com.kafka.log

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Main-thread access only. Jobs and recent metadata belong to one open composer. */
internal class CameraPages(
    private val scope: CoroutineScope,
    private val load: suspend (CameraSource) -> CameraPage,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val latest = mutableMapOf<CameraSource, Pair<Long, CameraPage>>()
    private val pending = mutableMapOf<CameraSource, Deferred<Result<CameraPage>>>()

    fun recent(source: CameraSource, age: Long = 30_000L): CameraPage? =
        latest[source]?.takeIf { now() - it.first < age }?.second

    suspend fun first(source: CameraSource): CameraPage {
        recent(source, 2_000L)?.let { return it }
        val job = pending.getOrPut(source) {
            scope.async {
                try {
                    Result.success(load(source))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }
        return try {
            job.await().getOrThrow().also { latest[source] = now() to it }
        } catch (e: Exception) {
            if (e !is CancellationException) latest.remove(source)
            throw e
        } finally {
            if (job.isCompleted && pending[source] === job) pending.remove(source)
        }
    }

    fun warm() {
        CameraSource.entries.forEach { source ->
            scope.launch {
                delay(if (source == CameraSource.DAILY) 200L else 450L)
                try {
                    first(source)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // An explicit opening retries a failed prefetch.
                }
            }
        }
    }
}
