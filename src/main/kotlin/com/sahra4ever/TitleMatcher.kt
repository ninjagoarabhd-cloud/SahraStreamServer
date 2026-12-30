package com.sahra4ever

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

private val TMDB_API_KEY: String = System.getenv("TMDB_API_KEY")
    ?.trim()
    ?.takeIf { it.isNotBlank() }
    ?: "26097366152d7131fde0f53b80ee37de"

private const val MATCH_TTL_MS = 24L * 60 * 60 * 1000L
private const val MAX_MATCH_CACHE_SIZE = 2_000
private const val MATCH_WAIT_TIMEOUT_MS = 12_000L

private val REGEX_PARENS = Regex("""\([^)]*\)|\[[^\]]*]""")
private val REGEX_DIACRITICS = Regex("""[\u064B-\u065F\u0670\u06D6-\u06ED]""")
private val REGEX_SPACES = Regex("""\s+""")
private val REGEX_PREFIX = Regex("""^(?:مسلسل|انمي|فيلم)\s+""")
private val REGEX_SUFFIX = Regex("""\s+(?:الموسم\s+\S+|الحلقه\s+\d+|مترجمه?|مدبلجه?|اون لاين|hd)\b.*$""")
private val REGEX_ID = Regex(""""id"\s*:\s*(\d+)""")
private val jsonFieldRegexCache = ConcurrentHashMap<String, Regex>()

data class TitleMatchInfo(
    val tmdbId: Int?,
    val confidence: Double,
    val titles: List<String>
)

private data class TmdbCandidate(
    val id: Int,
    val mediaType: String,
    val titles: List<String>
)

private val matchCache = ConcurrentHashMap<String, Pair<TitleMatchInfo, Long>>()
private val matchInflight = ConcurrentHashMap<String, CompletableDeferred<TitleMatchInfo>>()

fun sweepMatchCache(now: Long): Int {
    var removed = 0
    val it = matchCache.entries.iterator()
    while (it.hasNext()) {
        if (now - it.next().value.second >= MATCH_TTL_MS) {
            it.remove()
            removed++
        }
    }
    val excess = matchCache.size - MAX_MATCH_CACHE_SIZE
    if (excess > 0) {
        val oldestKeys = matchCache.entries
            .sortedBy { it.value.second }
            .take(excess)
            .map { it.key }
        for (k in oldestKeys) {
            if (matchCache.remove(k) != null) removed++
        }
    }
    return removed
}

private val MANUAL_OVERRIDES: Map<String, Pair<Int, List<String>>> = mapOf(
    "هجوم العمالقه" to (1429 to listOf("هجوم العمالقة", "Attack on Titan")),
    "attack on titan" to (1429 to listOf("Attack on Titan", "هجوم العمالقة")),
    "shingeki no kyojin" to (1429 to listOf("Shingeki no Kyojin", "Attack on Titan")),
    "ناروتو شيبودن" to (31910 to listOf("ناروتو شيبودن", "Naruto Shippuden")),
    "naruto shippuden" to (31910 to listOf("Naruto Shippuden", "ناروتو شيبودن")),
    "ناروتو" to (46260 to listOf("ناروتو", "Naruto")),
    "naruto" to (46260 to listOf("Naruto", "ناروتو"))
)

fun normalizeTitle(s: String): String {
    val noParens = s.replace(REGEX_PARENS, " ")
    val noDiacritics = noParens.replace(REGEX_DIACRITICS, "")
    val unified = noDiacritics
        .replace('أ', 'ا')
        .replace('إ', 'ا')
        .replace('آ', 'ا')
        .replace('ٱ', 'ا')
        .replace('ى', 'ي')
        .replace('ة', 'ه')
    return unified
        .lowercase()
        .replace(REGEX_SPACES, " ")
        .trim()
}

private fun cleanSearchQuery(raw: String): String {
    val norm = normalizeTitle(raw)
    val stripped = norm
        .replace(REGEX_PREFIX, "")
        .replace(REGEX_SUFFIX, "")
        .trim()
    return stripped.ifBlank { norm }
}

fun jaroWinkler(s1: String, s2: String): Double {
    if (s1 == s2) return 1.0
    if (s1.isEmpty() || s2.isEmpty()) return 0.0

    val len1 = s1.length
    val len2 = s2.length
    val matchDistance = max(0, max(len1, len2) / 2 - 1)

    val s1Matches = BooleanArray(len1)
    val s2Matches = BooleanArray(len2)
    var matches = 0

    for (i in 0 until len1) {
        val start = max(0, i - matchDistance)
        val end = min(i + matchDistance + 1, len2)
        for (j in start until end) {
            if (s2Matches[j] || s1[i] != s2[j]) continue
            s1Matches[i] = true
            s2Matches[j] = true
            matches++
            break
        }
    }
    if (matches == 0) return 0.0

    var t = 0
    var k = 0
    for (i in 0 until len1) {
        if (!s1Matches[i]) continue
        while (!s2Matches[k]) k++
        if (s1[i] != s2[k]) t++
        k++
    }

    val m = matches.toDouble()
    val jaro = (m / len1 + m / len2 + (m - t / 2.0) / m) / 3.0

    var prefix = 0
    val maxPrefix = min(4, min(len1, len2))
    while (prefix < maxPrefix && s1[prefix] == s2[prefix]) {
        prefix++
    }
    return jaro + prefix * 0.1 * (1.0 - jaro)
}

private fun extractResultsJsonObjects(body: String): List<String> {
    val idx = body.indexOf("\"results\"")
    if (idx < 0) return emptyList()
    val arrStart = body.indexOf('[', idx)
    if (arrStart < 0) return emptyList()

    val objects = mutableListOf<String>()
    var depth = 0
    var objStart = -1
    var inString = false
    var escaped = false

    for (i in (arrStart + 1) until body.length) {
        val c = body[i]
        if (escaped) {
            escaped = false
            continue
        }
        if (c == '\\' && inString) {
            escaped = true
            continue
        }
        if (c == '"') {
            inString = !inString
            continue
        }
        if (inString) continue
        when (c) {
            '{' -> {
                if (depth == 0) objStart = i
                depth++
            }
            '}' -> {
                depth--
                if (depth == 0 && objStart >= 0) {
                    objects.add(body.substring(objStart, i + 1))
                    objStart = -1
                }
            }
            ']' -> if (depth == 0) break
        }
    }
    return objects
}

private fun jsonStringField(obj: String, key: String): String? {
    val regex = jsonFieldRegexCache.computeIfAbsent(key) {
        Regex(""""$it"\s*:\s*"((?:\\.|[^"\\])*)"""")
    }
    return regex.find(obj)?.groupValues?.get(1)
        ?.replace("\\\"", "\"")
        ?.replace("\\/", "/")
        ?.trim()
        ?.ifBlank { null }
}

private suspend fun searchTmdbCandidates(query: String, language: String): List<TmdbCandidate> {
    val url = "https://api.themoviedb.org/3/search/multi?api_key=$TMDB_API_KEY&query=${urlEncode(query)}&language=$language"
    val body = runCatching {
        httpClient.get(url) {
            header("User-Agent", UA)
            header("Accept", "application/json")
        }.bodyAsText()
    }.getOrNull().orEmpty()
    if (body.isBlank()) return emptyList()

    return extractResultsJsonObjects(body).mapNotNull { obj ->
        val mediaType = jsonStringField(obj, "media_type") ?: return@mapNotNull null
        if (mediaType == "person") return@mapNotNull null
        val id = REGEX_ID.find(obj)?.groupValues?.get(1)?.toIntOrNull()
            ?: return@mapNotNull null
        val titles = listOfNotNull(
            jsonStringField(obj, "title"),
            jsonStringField(obj, "name"),
            jsonStringField(obj, "original_title"),
            jsonStringField(obj, "original_name")
        ).distinct()
        if (titles.isEmpty()) return@mapNotNull null
        TmdbCandidate(id = id, mediaType = mediaType, titles = titles)
    }
}

private fun scoreCandidate(normQuery: String, candidate: TmdbCandidate): Double {
    var best = 0.0
    for (rawTitle in candidate.titles) {
        val normCand = normalizeTitle(rawTitle)
        if (normCand.isEmpty()) continue
        val score = when {
            normQuery == normCand -> 1.0
            normQuery.length >= 4 && normCand.length >= 4 &&
                (normQuery.contains(normCand) || normCand.contains(normQuery)) -> 0.9
            else -> {
                val jw = jaroWinkler(normQuery, normCand)
                if (jw >= 0.85) 0.85 else 0.0
            }
        }
        if (score > best) best = score
    }
    return best
}

suspend fun matchSourceTitleDetailed(sourceTitle: String, sourceCategory: String = ""): TitleMatchInfo {
    val cleaned = cleanSearchQuery(sourceTitle)
    if (cleaned.isBlank()) return TitleMatchInfo(null, 0.0, emptyList())

    val cacheKey = "${sourceCategory.lowercase()}|$cleaned"
    val now = System.currentTimeMillis()
    matchCache[cacheKey]?.let { (cached, ts) ->
        if (now - ts < MATCH_TTL_MS) return cached
    }

    MANUAL_OVERRIDES[cleaned]?.let { (id, titles) ->
        val info = TitleMatchInfo(tmdbId = id, confidence = 1.0, titles = titles)
        matchCache[cacheKey] = info to now
        return info
    }

    val myDeferred = CompletableDeferred<TitleMatchInfo>()
    val existing = matchInflight.putIfAbsent(cacheKey, myDeferred)
    if (existing != null) {
        return withTimeoutOrNull(MATCH_WAIT_TIMEOUT_MS) { existing.await() }
            ?: TitleMatchInfo(null, 0.0, emptyList())
    }

    try {
        val (arCandidates, enCandidates) = coroutineScope {
            val arDef = async { searchTmdbCandidates(cleaned, "ar-SA") }
            val enDef = async { searchTmdbCandidates(cleaned, "en-US") }
            arDef.await() to enDef.await()
        }

        val merged = linkedMapOf<Int, TmdbCandidate>()
        for (c in arCandidates + enCandidates) {
            val prev = merged[c.id]
            if (prev == null) {
                merged[c.id] = c
            } else {
                merged[c.id] = prev.copy(titles = (prev.titles + c.titles).distinct())
            }
        }

        var bestCandidate: TmdbCandidate? = null
        var bestScore = 0.0
        for (cand in merged.values) {
            val score = scoreCandidate(cleaned, cand)
            if (score > bestScore || (score == bestScore && score > 0.0 && cand.mediaType == "tv" && bestCandidate?.mediaType != "tv")) {
                bestScore = score
                bestCandidate = cand
            }
        }

        val result = if (bestCandidate != null && bestScore >= 0.85) {
            TitleMatchInfo(
                tmdbId = bestCandidate.id,
                confidence = bestScore,
                titles = bestCandidate.titles
            )
        } else {
            TitleMatchInfo(tmdbId = null, confidence = 0.0, titles = emptyList())
        }

        if (matchCache.size >= MAX_MATCH_CACHE_SIZE) {
            sweepMatchCache(System.currentTimeMillis())
        }
        matchCache[cacheKey] = result to System.currentTimeMillis()
        myDeferred.complete(result)
        return result
    } catch (e: Throwable) {
        val empty = TitleMatchInfo(null, 0.0, emptyList())
        myDeferred.complete(empty)
        return empty
    } finally {
        matchInflight.remove(cacheKey, myDeferred)
    }
}

suspend fun matchSourceTitleToTmdb(sourceTitle: String, sourceCategory: String): Int? =
    matchSourceTitleDetailed(sourceTitle, sourceCategory).tmdbId

fun Routing.registerTitleMatchRoute() {
    get("/api/match") {
        val title = call.request.queryParameters["title"].orEmpty()
        val category = call.request.queryParameters["category"].orEmpty()
        if (title.isBlank()) {
            call.respondText("{\"error\":\"MISSING_TITLE\"}", ContentType.Application.Json)
            return@get
        }
        val info = matchSourceTitleDetailed(title, category)
        val tmdbJson = info.tmdbId?.toString() ?: "null"
        val titlesJson = info.titles.joinToString(",") { "\"${jsonEscape(it)}\"" }
        call.response.header("Cache-Control", "public, max-age=3600")
        call.respondText(
            "{\"tmdbId\":$tmdbJson,\"confidence\":${info.confidence},\"titles\":[$titlesJson]}",
            ContentType.Application.Json
        )
    }
}
