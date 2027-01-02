package com.sahra4ever

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

val watchCache = ConcurrentHashMap<String, Triple<String, Long, String>>()
val negativeCache = ConcurrentHashMap<String, Long>()
val inflight = ConcurrentHashMap<String, CompletableDeferred<ResolveOutcome>>()

private val v2Cache = ConcurrentHashMap<String, Pair<String, Long>>()
private val v2NegativeCache = ConcurrentHashMap<String, Long>()

fun v2CacheSizes(): Pair<Int, Int> = v2Cache.size to v2NegativeCache.size

private const val NEGATIVE_TTL_MS = 45_000L
private const val V2_CACHE_TTL_MS = 300_000L
private const val SWEEP_INTERVAL_MS = 5L * 60L * 1000L
private const val MAX_WATCH_CACHE_SIZE = 2_000
private const val MAX_NEGATIVE_CACHE_SIZE = 2_000
private const val COALESCE_WAIT_TIMEOUT_MS = 25_000L
private const val REFRESH_COOLDOWN_MS = 30_000L

private val lastRefreshTs = ConcurrentHashMap<String, Long>()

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

private fun <K, V> trimMapToLimit(
    map: ConcurrentHashMap<K, V>,
    maxSize: Int,
    timestampOf: (V) -> Long
): Int {
    val excess = map.size - maxSize
    if (excess <= 0) return 0
    val keysToRemove = map.entries
        .sortedBy { timestampOf(it.value) }
        .take(excess)
        .map { it.key }
    var removed = 0
    for (k in keysToRemove) {
        if (map.remove(k) != null) removed++
    }
    return removed
}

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
    removed += trimMapToLimit(watchCache, MAX_WATCH_CACHE_SIZE) { it.second }

    val negIt = negativeCache.entries.iterator()
    while (negIt.hasNext()) {
        val entry = negIt.next()
        if (now - entry.value >= NEGATIVE_TTL_MS) {
            negIt.remove()
            removed++
        }
    }
    removed += trimMapToLimit(negativeCache, MAX_NEGATIVE_CACHE_SIZE) { it }

    val v2It = v2Cache.entries.iterator()
    while (v2It.hasNext()) {
        val entry = v2It.next()
        if (now - entry.value.second >= V2_CACHE_TTL_MS) {
            v2It.remove()
            removed++
        }
    }
    removed += trimMapToLimit(v2Cache, MAX_WATCH_CACHE_SIZE) { it.second }

    val v2NegIt = v2NegativeCache.entries.iterator()
    while (v2NegIt.hasNext()) {
        val entry = v2NegIt.next()
        if (now - entry.value >= NEGATIVE_TTL_MS) {
            v2NegIt.remove()
            removed++
        }
    }
    removed += trimMapToLimit(v2NegativeCache, MAX_NEGATIVE_CACHE_SIZE) { it }

    val refIt = lastRefreshTs.entries.iterator()
    while (refIt.hasNext()) {
        if (now - refIt.next().value >= REFRESH_COOLDOWN_MS) {
            refIt.remove()
            removed++
        }
    }

    removed += sweepAnslayerCaches(now)
    removed += sweepMatchCache(now)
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

private val sourceSemaphores = ConcurrentHashMap<String, Semaphore>().apply {
    put("arabseed", Semaphore(6))
    put("topcinema", Semaphore(6))
    put("qisat", Semaphore(6))
    put("anslayer", Semaphore(6))
}

fun semaphoreFor(source: String): Semaphore =
    sourceSemaphores.computeIfAbsent(source) { Semaphore(6) }

class SourceStats {
    val hits = AtomicLong(0)
    val misses = AtomicLong(0)
    val negative = AtomicLong(0)
    val inflightWaits = AtomicLong(0)
    val refreshes = AtomicLong(0)
}

val statsMap = mapOf(
    "arabseed" to SourceStats(),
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

    val allowRefresh = if (refresh) {
        val last = lastRefreshTs[key] ?: 0L
        if (now - last >= REFRESH_COOLDOWN_MS) {
            lastRefreshTs[key] = now
            true
        } else {
            false
        }
    } else {
        false
    }

    if (!allowRefresh) {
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
    } else {
        statsMap[statSource]?.refreshes?.incrementAndGet()
    }

    val myDeferred = CompletableDeferred<ResolveOutcome>()
    val existing = inflight.putIfAbsent(key, myDeferred)
    if (existing != null) {
        statsMap[statSource]?.inflightWaits?.incrementAndGet()
        val waitStart = System.currentTimeMillis()
        val awaited = withTimeoutOrNull(COALESCE_WAIT_TIMEOUT_MS) { existing.await() }
        val waitMs = System.currentTimeMillis() - waitStart
        if (awaited != null) {
            return ResolveOutcome(
                json = awaited.json,
                cacheStatus = "COALESCED",
                cacheAgeSec = awaited.cacheAgeSec,
                upstreamMs = waitMs
            )
        }
        val stale = watchCache[key]
        if (stale != null) {
            staleFallbacks.incrementAndGet()
            val ageSec = ((System.currentTimeMillis() - stale.second) / 1000L).coerceAtLeast(0L)
            return ResolveOutcome(stale.first, "STALE_FALLBACK", ageSec, waitMs)
        }
        return ResolveOutcome(failureJson, "TIMEOUT", 0L, waitMs)
    }

    if (!allowRefresh) {
        statsMap[statSource]?.misses?.incrementAndGet()
    }
    val startMs = System.currentTimeMillis()
    try {
        val res = block()
        val elapsedMs = System.currentTimeMillis() - startMs
        if (res != null) {
            val (json, kind) = res
            if (watchCache.size >= MAX_WATCH_CACHE_SIZE) {
                trimMapToLimit(watchCache, MAX_WATCH_CACHE_SIZE - 1) { it.second }
            }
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
            if (negativeCache.size >= MAX_NEGATIVE_CACHE_SIZE) {
                trimMapToLimit(negativeCache, MAX_NEGATIVE_CACHE_SIZE - 1) { it }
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
}

suspend fun singleFlightResolveV2(
    key: String,
    statSource: String,
    failureJson: String,
    block: suspend () -> String?
): ResolveOutcome {
    ensureCacheSweeperStarted()
    val now = System.currentTimeMillis()

    v2Cache[key]?.let { (json, ts) ->
        if (now - ts < V2_CACHE_TTL_MS) {
            statsMap[statSource]?.hits?.incrementAndGet()
            return ResolveOutcome(
                json = json,
                cacheStatus = "HIT",
                cacheAgeSec = ((now - ts) / 1000L).coerceAtLeast(0L),
                upstreamMs = 0L
            )
        }
    }
    v2NegativeCache[key]?.let { ts ->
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
        val awaited = withTimeoutOrNull(COALESCE_WAIT_TIMEOUT_MS) { existing.await() }
        val waitMs = System.currentTimeMillis() - waitStart
        if (awaited != null) {
            return ResolveOutcome(
                json = awaited.json,
                cacheStatus = "COALESCED",
                cacheAgeSec = awaited.cacheAgeSec,
                upstreamMs = waitMs
            )
        }
        return ResolveOutcome(failureJson, "TIMEOUT", 0L, waitMs)
    }

    statsMap[statSource]?.misses?.incrementAndGet()
    val startMs = System.currentTimeMillis()
    try {
        val json = block()
        val elapsedMs = System.currentTimeMillis() - startMs
        if (!json.isNullOrBlank()) {
            if (v2Cache.size >= MAX_WATCH_CACHE_SIZE) {
                trimMapToLimit(v2Cache, MAX_WATCH_CACHE_SIZE - 1) { it.second }
            }
            v2Cache[key] = json to System.currentTimeMillis()
            v2NegativeCache.remove(key)
            val outcome = ResolveOutcome(json, "MISS", 0L, elapsedMs)
            myDeferred.complete(outcome)
            return outcome
        } else {
            if (v2NegativeCache.size >= MAX_NEGATIVE_CACHE_SIZE) {
                trimMapToLimit(v2NegativeCache, MAX_NEGATIVE_CACHE_SIZE - 1) { it }
            }
            v2NegativeCache[key] = System.currentTimeMillis()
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
