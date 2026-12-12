package com.sahra4ever

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

val watchCache = ConcurrentHashMap<String, Triple<String, Long, String>>()
val negativeCache = ConcurrentHashMap<String, Long>()
val inflight = ConcurrentHashMap<String, CompletableDeferred<ResolveOutcome>>()

private const val NEGATIVE_TTL_MS = 45_000L
private const val SWEEP_INTERVAL_MS = 10L * 60L * 1000L

val staleFallbacks = AtomicLong(0)
val removedTotal = AtomicLong(0)
@Volatile var lastSweepTs: Long = 0L

private val sweeperStarted = AtomicBoolean(false)
private val sweepScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

data class ResolveOutcome(
    val json: String,
    val cacheStatus: String,
    val cacheAgeSec: Long,
    val upstreamMs: Long
)

private fun ttlForKind(kind: String): Long =
    if (kind == "play") 6L * 3_600_000L else 600_000L

fun sweepExpiredCaches(): Int {
    val now = System.currentTimeMillis()
    var removed = 0

    val watchIt = watchCache.entries.iterator()
    while (watchIt.hasNext()) {
        val entry = watchIt.next()
        if (now - entry.value.second >= ttlForKind(entry.value.third)) {
            watchIt.remove()
            removed++
        }
    }

    val negIt = negativeCache.entries.iterator()
    while (negIt.hasNext()) {
        val entry = negIt.next()
        if (now - entry.value >= NEGATIVE_TTL_MS) {
            negIt.remove()
            removed++
        }
    }

    removed += sweepAnslayerCaches(now)
    lastSweepTs = now
    if (removed > 0) removedTotal.addAndGet(removed.toLong())
    return removed
}

fun ensureCacheSweeperStarted() {
    if (sweeperStarted.compareAndSet(false, true)) {
        sweepScope.launch {
            while (true) {
                delay(SWEEP_INTERVAL_MS)
                runCatching { sweepExpiredCaches() }
            }
        }
    }
}

private val sourceSemaphores = mapOf(
    "arabseed" to Semaphore(6),
    "mycima" to Semaphore(6),
    "topcinema" to Semaphore(6),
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
    "topcinema" to SourceStats(),
    "qisat" to SourceStats(),
    "anslayer" to SourceStats()
)

suspend fun singleFlightResolve(
    key: String,
    statSource: String,
    refresh: Boolean,
    failureJson: String,
    block: suspend () -> Pair<String, String>?
): ResolveOutcome {
    ensureCacheSweeperStarted()
    val now = System.currentTimeMillis()

    if (!refresh) {
        watchCache[key]?.let { (json, ts, kind) ->
            if (now - ts < ttlForKind(kind)) {
                statsMap[statSource]?.hits?.incrementAndGet()
                return ResolveOutcome(
                    json = json,
                    cacheStatus = "HIT",
                    cacheAgeSec = ((now - ts) / 1000L).coerceAtLeast(0L),
                    upstreamMs = 0L
                )
            }
        }
        negativeCache[key]?.let { ts ->
            if (now - ts < NEGATIVE_TTL_MS) {
                statsMap[statSource]?.negative?.incrementAndGet()
                return ResolveOutcome(
                    json = failureJson,
                    cacheStatus = "HIT",
                    cacheAgeSec = ((now - ts) / 1000L).coerceAtLeast(0L),
                    upstreamMs = 0L
                )
            }
        }
        val myDeferred = CompletableDeferred<ResolveOutcome>()
        val existing = inflight.putIfAbsent(key, myDeferred)
        if (existing != null) {
            statsMap[statSource]?.inflightWaits?.incrementAndGet()
            val waitStart = System.currentTimeMillis()
            val awaited = existing.await()
            val waitMs = System.currentTimeMillis() - waitStart
            return ResolveOutcome(
                json = awaited.json,
                cacheStatus = "COALESCED",
                cacheAgeSec = awaited.cacheAgeSec,
                upstreamMs = waitMs
            )
        }
        statsMap[statSource]?.misses?.incrementAndGet()
        val startMs = System.currentTimeMillis()
        try {
            val res = block()
            val elapsedMs = System.currentTimeMillis() - startMs
            if (res != null) {
                val (json, kind) = res
                watchCache[key] = Triple(json, System.currentTimeMillis(), kind)
                negativeCache.remove(key)
                val outcome = ResolveOutcome(json, "MISS", 0L, elapsedMs)
                myDeferred.complete(outcome)
                return outcome
            } else {
                val stale = watchCache[key]
                if (stale != null) {
                    staleFallbacks.incrementAndGet()
                    val ageSec = ((System.currentTimeMillis() - stale.second) / 1000L).coerceAtLeast(0L)
                    val outcome = ResolveOutcome(stale.first, "STALE_FALLBACK", ageSec, elapsedMs)
                    myDeferred.complete(outcome)
                    return outcome
                }
                negativeCache[key] = System.currentTimeMillis()
                val outcome = ResolveOutcome(failureJson, "MISS", 0L, elapsedMs)
                myDeferred.complete(outcome)
                return outcome
            }
        } catch (e: Throwable) {
            val elapsedMs = System.currentTimeMillis() - startMs
            val stale = watchCache[key]
            if (stale != null) {
                staleFallbacks.incrementAndGet()
                val ageSec = ((System.currentTimeMillis() - stale.second) / 1000L).coerceAtLeast(0L)
                val outcome = ResolveOutcome(stale.first, "STALE_FALLBACK", ageSec, elapsedMs)
                myDeferred.complete(outcome)
                return outcome
            }
            myDeferred.completeExceptionally(e)
            throw e
        } finally {
            inflight.remove(key, myDeferred)
        }
    } else {
        statsMap[statSource]?.refreshes?.incrementAndGet()
        val myDeferred = CompletableDeferred<ResolveOutcome>()
        inflight[key] = myDeferred
        val startMs = System.currentTimeMillis()
        try {
            val res = block()
            val elapsedMs = System.currentTimeMillis() - startMs
            if (res != null) {
                val (json, kind) = res
                watchCache[key] = Triple(json, System.currentTimeMillis(), kind)
                negativeCache.remove(key)
                val outcome = ResolveOutcome(json, "MISS", 0L, elapsedMs)
                myDeferred.complete(outcome)
                return outcome
            } else {
                val outcome = ResolveOutcome(failureJson, "MISS", 0L, elapsedMs)
                myDeferred.complete(outcome)
                return outcome
            }
        } catch (e: Throwable) {
            myDeferred.completeExceptionally(e)
            throw e
        } finally {
            inflight.remove(key, myDeferred)
        }
    }
}
