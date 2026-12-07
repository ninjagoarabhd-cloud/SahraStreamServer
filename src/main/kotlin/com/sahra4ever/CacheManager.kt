package com.sahra4ever

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

val watchCache = ConcurrentHashMap<String, Triple<String, Long, String>>()
val negativeCache = ConcurrentHashMap<String, Long>()
val inflight = ConcurrentHashMap<String, CompletableDeferred<String>>()

private const val NEGATIVE_TTL_MS = 45_000L

private fun ttlForKind(kind: String): Long =
    if (kind == "play") 6L * 3_600_000L else 600_000L

private val sourceSemaphores = mapOf(
    "arabseed" to Semaphore(6),
    "mycima" to Semaphore(6),
    "qisat" to Semaphore(6),
    "anslayer" to Semaphore(6)
)

fun semaphoreFor(source: String): Semaphore =
    sourceSemaphores[source] ?: Semaphore(6)

class SourceStats {
    val hits = AtomicLong(0)
    val misses = AtomicLong(0)
    val negative = AtomicLong(0)
    val inflightWaits = AtomicLong(0)
    val refreshes = AtomicLong(0)
}

val statsMap = mapOf(
    "arabseed" to SourceStats(),
    "mycima" to SourceStats(),
    "qisat" to SourceStats(),
    "anslayer" to SourceStats()
)

suspend fun singleFlightResolve(
    key: String,
    statSource: String,
    refresh: Boolean,
    failureJson: String,
    block: suspend () -> Pair<String, String>?
): String {
    val now = System.currentTimeMillis()
    if (!refresh) {
        watchCache[key]?.let { (json, ts, kind) ->
            if (now - ts < ttlForKind(kind)) {
                statsMap[statSource]?.hits?.incrementAndGet()
                return json
            }
        }
        negativeCache[key]?.let { ts ->
            if (now - ts < NEGATIVE_TTL_MS) {
                statsMap[statSource]?.negative?.incrementAndGet()
                return failureJson
            }
        }
        val myDeferred = CompletableDeferred<String>()
        val existing = inflight.putIfAbsent(key, myDeferred)
        if (existing != null) {
            statsMap[statSource]?.inflightWaits?.incrementAndGet()
            return existing.await()
        }
        statsMap[statSource]?.misses?.incrementAndGet()
        try {
            val res = block()
            if (res != null) {
                val (json, kind) = res
                watchCache[key] = Triple(json, System.currentTimeMillis(), kind)
                negativeCache.remove(key)
                myDeferred.complete(json)
                return json
            } else {
                negativeCache[key] = System.currentTimeMillis()
                myDeferred.complete(failureJson)
                return failureJson
            }
        } catch (e: Throwable) {
            myDeferred.completeExceptionally(e)
            throw e
        } finally {
            inflight.remove(key, myDeferred)
        }
    } else {
        statsMap[statSource]?.refreshes?.incrementAndGet()
        val myDeferred = CompletableDeferred<String>()
        inflight[key] = myDeferred
        try {
            val res = block()
            if (res != null) {
                val (json, kind) = res
                watchCache[key] = Triple(json, System.currentTimeMillis(), kind)
                negativeCache.remove(key)
                myDeferred.complete(json)
                return json
            } else {
                myDeferred.complete(failureJson)
                return failureJson
            }
        } catch (e: Throwable) {
            myDeferred.completeExceptionally(e)
            throw e
        } finally {
            inflight.remove(key, myDeferred)
        }
    }
}
