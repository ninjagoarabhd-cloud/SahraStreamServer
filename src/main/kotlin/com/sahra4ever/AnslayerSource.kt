package com.sahra4ever

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max

private val ANSLAYER_SEEDS = listOf("https://anslayer.com", "https://a-reslayer.com")
private const val ANSLAYER_BASE_TTL_MS = 10L * 60L * 1000L
private const val ANSLAYER_ALIAS_TTL_MS = 7L * 24L * 60L * 60L * 1000L
private const val TMDB_API_KEY = "26097366152d7131fde0f53b80ee37de"

@Volatile private var cachedAnslayerBase: String? = null
@Volatile private var cachedAnslayerBaseTs: Long = 0L

private val ANSLAYER_OVERRIDES: Map<String, String> = emptyMap()
private val ANSLAYER_SEASON_OVERRIDES: Map<String, List<String>> = emptyMap()

private data class AnslayerSeasonEntry(
    val id: String,
    val name: String,
    val maxEpisode: Int,
    val minEpisodeId: Long
)

private data class AnslayerSeriesBridge(
    val orderedEntries: List<AnslayerSeasonEntry>,
    val ts: Long
)

private data class TmdbSeasonInfo(
    val seasonNumber: Int,
    val name: String,
    val airDate: String
)

private data class TmdbAnimeInfo(
    val variants: List<String>,
    val seasons: List<TmdbSeasonInfo>,
    val ts: Long
)

private val anslayerBridgeCache = ConcurrentHashMap<String, AnslayerSeriesBridge>()
private val anslayerTmdbCache = ConcurrentHashMap<String, TmdbAnimeInfo>()

fun sweepAnslayerCaches(now: Long): Int {
    var removed = 0
    val bridgeIt = anslayerBridgeCache.entries.iterator()
    while (bridgeIt.hasNext()) {
        if (now - bridgeIt.next().value.ts >= ANSLAYER_ALIAS_TTL_MS) {
            bridgeIt.remove()
            removed++
        }
    }
    val tmdbIt = anslayerTmdbCache.entries.iterator()
    while (tmdbIt.hasNext()) {
        if (now - tmdbIt.next().value.ts >= ANSLAYER_ALIAS_TTL_MS) {
            tmdbIt.remove()
            removed++
        }
    }
    return removed
}

fun anslayerCacheSizes(): Pair<Int, Int> =
    anslayerBridgeCache.size to anslayerTmdbCache.size

suspend fun resolveAnslayerBase(): String {
    val cached = cachedAnslayerBase
    val now = System.currentTimeMillis()
    if (cached != null && now - cachedAnslayerBaseTs < ANSLAYER_BASE_TTL_MS) {
        return cached
    }
    val cid = "android-app2"
    val csec = "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd"
    var lastError: String? = null
    for (seed in ANSLAYER_SEEDS) {
        try {
            val resp = httpClient.get("$seed/anime/public/google.php") {
                header("Client-Id", cid)
                header("Client-Secret", csec)
                header("User-Agent", UA)
            }
            if (resp.status.value == 200) {
                val body = resp.bodyAsText().trim()
                if (body.isNotEmpty()) {
                    val u = resp.request.url
                    val defaultPort = u.protocol.defaultPort
                    val portPart = if (u.specifiedPort != 0 && u.specifiedPort != defaultPort) ":${u.specifiedPort}" else ""
                    val origin = "${u.protocol.name}://${u.host}$portPart"
                    cachedAnslayerBase = origin
                    cachedAnslayerBaseTs = System.currentTimeMillis()
                    return origin
                }
            }
            lastError = "HTTP ${resp.status.value} @ $seed"
        } catch (e: Exception) {
            lastError = e.message ?: "error @ $seed"
        }
    }
    throw IllegalStateException("ANSLAYER_NO_LIVE_BASE: ${lastError ?: "all seeds failed"}")
}

private fun anslayerMirrorUrls(liveBase: String, n: String): List<String> = buildList {
    add("$liveBase/la/public/api/f2?n=$n")
    add("$liveBase/la/public/api/f?n=$n")
    for (seed in ANSLAYER_SEEDS) {
        if (seed != liveBase) {
            add("$seed/la/public/api/f?n=$n")
            add("$seed/la/public/api/f2?n=$n")
        }
    }
}.distinct()

private fun sanitizeStreamUrl(url: String): String =
    url.trim().trimEnd { it == '&' || it == '?' }

private fun cleanAnslayerQuery(raw: String): String {
    val cleaned = raw
        .replace(Regex("""\([^)]*\)|\[[^\]]*]"""), " ")
        .replace(Regex("""\b(?:season|s)\s*\d+\b""", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("""الموسم\s+(?:\d+|الأول|الثاني|الثالث|الرابع|الخامس|السادس|السابع|الثامن|التاسع|العاشر)"""), " ")
        .replace(Regex("""\b(?:19|20)\d{2}\b"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()
    return cleaned.ifBlank { raw.trim() }
}

private fun anslayerTokenOverlap(a: String, b: String): Double {
    val t1 = a.split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotBlank() }.toSet()
    val t2 = b.split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotBlank() }.toSet()
    if (t1.isEmpty() || t2.isEmpty()) return 0.0
    val inter = t1.intersect(t2).size.toDouble()
    return inter / max(t1.size, t2.size).toDouble()
}

private fun anslayerMatchScore(query: String, candidate: String): Double {
    val q = normalizeTitle(cleanAnslayerQuery(query))
    val c = normalizeTitle(cleanAnslayerQuery(candidate))
    if (q.isEmpty() || c.isEmpty()) return 0.0
    if (q == c) return 1.0
    if (q.length >= 3 && c.length >= 3 && (q.contains(c) || c.contains(q))) return 0.9
    if (jaroWinkler(q, c) >= 0.85) return 0.85
    if (anslayerTokenOverlap(q, c) >= 0.6) return 0.8
    return 0.0
}

fun ansEncryptToken(seed: String): String {
    val sha1 = "44D8B79265DDBB9C887320F64521A76D72F6D7D4"
    val keyBytes = (seed.take(10) + sha1.take(22)).take(16).toByteArray(Charsets.UTF_8)
    val plain = "{\"uhy\":\"com.anslayer\",\"dma\":47,\"mvd\":\"1.5.10\",\"vko\":\"$sha1\"}"
    val cipher = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding")
    cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(keyBytes, "AES"))
    return Base64.getEncoder().encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
}

fun ansDecryptStreams(body: String): List<String> {
    val env = Base64.getDecoder().decode(body.trim())
    if (env.size <= 66) return emptyList()
    val salt = env.copyOfRange(2, 10)
    val iv = env.copyOfRange(18, 34)
    val ct = env.copyOfRange(34, env.size - 32)
    val spec = javax.crypto.spec.PBEKeySpec("android-app9>E>VBa=X%;[5BX~=Q~K".toCharArray(), salt, 10000, 256)
    val key = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
    val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(iv))
    val json = String(cipher.doFinal(ct), Charsets.UTF_8)
    return Regex(""""file"\s*:\s*"([^"]+)"""").findAll(json).map { it.groupValues[1].replace("\\/", "/") }.toList()
}

private fun unescapeJsonStr(s: String): String =
    s.replace("\\/", "/").replace("\\\"", "\"").replace("\\u0026", "&").replace("\\\\", "\\")

private fun parseTmdbSeasons(tvJson: String): List<TmdbSeasonInfo> {
    val seasonsStart = tvJson.indexOf("\"seasons\"")
    if (seasonsStart < 0) return emptyList()
    val arrStart = tvJson.indexOf('[', seasonsStart)
    if (arrStart < 0) return emptyList()
    var depth = 0
    var arrEnd = -1
    for (i in arrStart until tvJson.length) {
        when (tvJson[i]) {
            '[' -> depth++
            ']' -> {
                depth--
                if (depth == 0) {
                    arrEnd = i
                    break
                }
            }
        }
    }
    if (arrEnd <= arrStart) return emptyList()
    val arrSlice = tvJson.substring(arrStart, arrEnd + 1)
    val objRegex = Regex("""\{[^{}]*}""")
    return objRegex.findAll(arrSlice).mapNotNull { m ->
        val obj = m.value
        val sNum = Regex(""""season_number"\s*:\s*(\d+)""").find(obj)?.groupValues?.get(1)?.toIntOrNull()
            ?: return@mapNotNull null
        if (sNum <= 0) return@mapNotNull null
        val sName = Regex(""""name"\s*:\s*"([^"]*)"""").find(obj)?.groupValues?.get(1)?.let(::unescapeJsonStr).orEmpty()
        val airDate = Regex(""""air_date"\s*:\s*"([^"]*)"""").find(obj)?.groupValues?.get(1).orEmpty()
        TmdbSeasonInfo(sNum, sName, airDate)
    }.sortedWith(compareBy<TmdbSeasonInfo> { it.seasonNumber }.thenBy { it.airDate }).toList()
}

private suspend fun fetchTmdbAnimeInfo(cleanedQuery: String, aliasKey: String): TmdbAnimeInfo? {
    val now = System.currentTimeMillis()
    anslayerTmdbCache[aliasKey]?.let { cached ->
        if (now - cached.ts < ANSLAYER_ALIAS_TTL_MS) return cached
    }
    val enc = urlEncode(cleanedQuery)
    val searchJson = runCatching {
        httpClient.get("https://api.themoviedb.org/3/search/multi?api_key=$TMDB_API_KEY&query=$enc&language=en-US") {
            header("Accept", "application/json"); header("User-Agent", UA)
        }.bodyAsText()
    }.getOrNull().orEmpty()
    if (searchJson.isBlank()) return null

    val idMatches = Regex(""""id"\s*:\s*(\d+)""").findAll(searchJson).toList()
    val typeMatches = Regex(""""media_type"\s*:\s*"([^"]+)"""").findAll(searchJson).toList()
    var pickedId: String? = null
    var pickedType = "tv"
    for (i in idMatches.indices) {
        val t = typeMatches.getOrNull(i)?.groupValues?.get(1) ?: continue
        if (t == "tv" || t == "movie") {
            pickedId = idMatches[i].groupValues[1]
            pickedType = t
            if (t == "tv") break
        }
    }
    if (pickedId == null) return null

    val enDetails = runCatching {
        httpClient.get("https://api.themoviedb.org/3/$pickedType/$pickedId?api_key=$TMDB_API_KEY&language=en-US") {
            header("Accept", "application/json"); header("User-Agent", UA)
        }.bodyAsText()
    }.getOrNull().orEmpty()
    val arDetails = runCatching {
        httpClient.get("https://api.themoviedb.org/3/$pickedType/$pickedId?api_key=$TMDB_API_KEY&language=ar-SA") {
            header("Accept", "application/json"); header("User-Agent", UA)
        }.bodyAsText()
    }.getOrNull().orEmpty()

    val origName = Regex(""""original_(?:name|title)"\s*:\s*"([^"]+)"""").find(enDetails)?.groupValues?.get(1)?.let(::unescapeJsonStr)
    val enName = Regex(""""(?:name|title)"\s*:\s*"([^"]+)"""").find(enDetails)?.groupValues?.get(1)?.let(::unescapeJsonStr)
    val arName = Regex(""""(?:name|title)"\s*:\s*"([^"]+)"""").find(arDetails)?.groupValues?.get(1)?.let(::unescapeJsonStr)

    val variants = listOfNotNull(origName, arName, enName)
        .map { cleanAnslayerQuery(it) }
        .filter { it.isNotBlank() }
        .distinct()
    val seasons = if (pickedType == "tv" && enDetails.isNotBlank()) parseTmdbSeasons(enDetails) else emptyList()
    val info = TmdbAnimeInfo(variants, seasons, now)
    if (aliasKey.isNotBlank()) anslayerTmdbCache[aliasKey] = info
    return info
}

private fun extractExplicitSeasonNumber(name: String): Int? {
    Regex("""\b(?:season|s)\s*(\d+)\b""", RegexOption.IGNORE_CASE).find(name)
        ?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
    Regex("""\b(\d+)(?:st|nd|rd|th)\s+season\b""", RegexOption.IGNORE_CASE).find(name)
        ?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
    val arWords = mapOf(
        "الأول" to 1, "الاول" to 1, "الثاني" to 2, "الثالث" to 3, "الرابع" to 4,
        "الخامس" to 5, "السادس" to 6, "السابع" to 7, "الثامن" to 8, "التاسع" to 9, "العاشر" to 10
    )
    Regex("""الموسم\s+(\S+)""").find(name)?.groupValues?.get(1)?.let { tok ->
        tok.toIntOrNull()?.let { return it }
        arWords[tok]?.let { return it }
    }
    return null
}

private fun orderSiblingsWithTmdb(
    entriesWithMeta: List<AnslayerSeasonEntry>,
    primaryId: String,
    tmdbSeasons: List<TmdbSeasonInfo>
): List<AnslayerSeasonEntry> {
    if (tmdbSeasons.isEmpty()) {
        val primaryEntry = entriesWithMeta.firstOrNull { it.id == primaryId }
        val otherEntries = entriesWithMeta.filter { it.id != primaryId }.sortedBy { it.minEpisodeId }
        return if (primaryEntry != null) listOf(primaryEntry) + otherEntries else otherEntries
    }

    val baseTitleNorm = entriesWithMeta.firstOrNull { it.id == primaryId }?.name
        ?.let { normalizeTitle(cleanAnslayerQuery(it)) }.orEmpty()

    val indexed = entriesWithMeta.map { entry ->
        val explicitNum = extractExplicitSeasonNumber(entry.name)
        val candNorm = normalizeTitle(cleanAnslayerQuery(entry.name))
        val subTitle = if (baseTitleNorm.isNotBlank() && candNorm.startsWith(baseTitleNorm)) {
            candNorm.removePrefix(baseTitleNorm).trim(':', '-', ' ')
        } else ""

        var matchedIdx = Int.MAX_VALUE
        if (entry.id == primaryId && (explicitNum == null || explicitNum == 1)) {
            val s1Idx = tmdbSeasons.indexOfFirst { it.seasonNumber == 1 }
            matchedIdx = if (s1Idx >= 0) s1Idx else 0
        } else if (explicitNum != null) {
            val idx = tmdbSeasons.indexOfFirst { it.seasonNumber == explicitNum }
            if (idx >= 0) matchedIdx = idx
        }

        if (matchedIdx == Int.MAX_VALUE) {
            for ((idx, ts) in tmdbSeasons.withIndex()) {
                if (ts.name.isBlank()) continue
                val directScore = anslayerMatchScore(entry.name, ts.name)
                val subScore = if (subTitle.isNotBlank()) anslayerMatchScore(subTitle, ts.name) else 0.0
                if (max(directScore, subScore) >= 0.85) {
                    matchedIdx = idx
                    break
                }
            }
        }

        if (matchedIdx == Int.MAX_VALUE && entry.name.contains("final", ignoreCase = true)) {
            val finalIdx = tmdbSeasons.indexOfLast { it.name.contains("final", ignoreCase = true) }
            if (finalIdx >= 0) {
                matchedIdx = finalIdx
            } else if (tmdbSeasons.isNotEmpty()) {
                matchedIdx = tmdbSeasons.lastIndex
            }
        }

        entry to matchedIdx
    }

    return indexed
        .sortedWith(compareBy<Pair<AnslayerSeasonEntry, Int>> { it.second }.thenBy { it.first.minEpisodeId })
        .map { it.first }
}

private suspend fun fetchAnslayerCandidates(api: String, cleanedQuery: String): List<Pair<String, String>> {
    val cid = "android-app2"
    val csec = "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd"
    val jsonParam = urlEncode("{\"list_type\":\"anime_list\",\"anime_name\":\"$cleanedQuery\",\"limit\":30}")
    val searchBody = runCatching {
        httpClient.get("$api/animes/get-published-animes?json=$jsonParam") {
            header("Client-Id", cid); header("Client-Secret", csec)
            header("Accept", "application/json"); header("User-Agent", UA)
        }.bodyAsText()
    }.getOrNull().orEmpty()
    if (searchBody.isBlank()) return emptyList()
    val ids = Regex(""""anime_id"\s*:\s*"?(\d+)"?""").findAll(searchBody).map { it.groupValues[1] }.toList()
    val names = Regex(""""anime_name"\s*:\s*"([^"]*)"""").findAll(searchBody).map { it.groupValues[1] }.toList()
    return ids.zip(names)
}

private suspend fun fetchAnslayerDetails(api: String, cid: String, csec: String, id: String): String =
    runCatching {
        httpClient.get("$api/anime/get-anime-details?anime_id=$id&fetch_episodes=Yes&more_info=Yes") {
            header("Client-Id", cid); header("Client-Secret", csec)
            header("Accept", "application/json"); header("User-Agent", UA)
        }.bodyAsText()
    }.getOrNull().orEmpty()

private fun extractMinEpisodeId(detailsBody: String): Long =
    Regex(""""episode_id"\s*:\s*"?(\d+)"?""").findAll(detailsBody)
        .mapNotNull { it.groupValues[1].toLongOrNull() }
        .minOrNull() ?: Long.MAX_VALUE

private fun parseAnslayerEpisodes(detailsBody: String): List<Pair<Int?, List<Pair<String, String>>>> {
    val epIdMatches = Regex(""""episode_id"\s*:""").findAll(detailsBody).toList()
    if (epIdMatches.isNotEmpty()) {
        val byId = epIdMatches.mapIndexedNotNull { idx, match ->
            val start = match.range.first
            val end = if (idx + 1 < epIdMatches.size) epIdMatches[idx + 1].range.first else detailsBody.length
            val chunk = detailsBody.substring(start, end)
            val num = Regex(""""episode_number"\s*:\s*"?(\d+)"?""").find(chunk)?.groupValues?.get(1)?.toIntOrNull()
                ?: return@mapIndexedNotNull null
            val serverNames = Regex(""""episode_server_name"\s*:\s*"([^"]*)"""").findAll(chunk)
                .map { it.groupValues[1] }.toList()
            val serverUrls = Regex(""""episode_url"\s*:\s*"([^"]+)"""").findAll(chunk).map {
                it.groupValues[1].replace("\\/", "/").replace("\\u0026", "&").replace("\\\\", "\\")
            }.toList()
            val pairs = serverNames.zip(serverUrls)
            if (pairs.isEmpty()) null else (num as Int?) to pairs
        }
        if (byId.isNotEmpty()) return byId
    }

    val epPos = Regex(""""episode_number"\s*:\s*"?(\d+)"?""").findAll(detailsBody)
        .map { it.range.first to it.groupValues[1].toIntOrNull() }.toList()
    val serverPos = Regex(""""episode_server_name"\s*:\s*"([^"]*)"""").findAll(detailsBody)
        .map { it.range.first to it.groupValues[1] }.toList()
    val urlPos = Regex(""""episode_url"\s*:\s*"([^"]+)"""").findAll(detailsBody).map {
        it.range.first to it.groupValues[1].replace("\\/", "/").replace("\\u0026", "&").replace("\\\\", "\\")
    }.toList()
    val servers = serverPos.zip(urlPos).map { (sp, up) -> sp.first to (sp.second to up.second) }
    return epPos.mapIndexed { i, (pos, num) ->
        val end = if (i + 1 < epPos.size) epPos[i + 1].first else detailsBody.length
        num to servers.filter { it.first in pos until end }.map { it.second }
    }.filter { it.second.isNotEmpty() }
}

private fun isMovieOrFilm(name: String): Boolean =
    name.contains("movie", ignoreCase = true) ||
        name.contains("film", ignoreCase = true) ||
        name.contains("فيلم")

private suspend fun buildAnslayerBridgeForQuery(
    api: String,
    cid: String,
    csec: String,
    searchQuery: String,
    cacheKey: String,
    tmdbSeasonsProvider: suspend () -> List<TmdbSeasonInfo>
): Pair<AnslayerSeriesBridge, Map<String, String>>? {
    val now = System.currentTimeMillis()
    val detailsMemo = mutableMapOf<String, String>()

    val overrideId = ANSLAYER_OVERRIDES[searchQuery] ?: ANSLAYER_OVERRIDES[cacheKey]
    val pairs = fetchAnslayerCandidates(api, searchQuery)
    val primaryId = overrideId ?: pairs
        .map { it to anslayerMatchScore(searchQuery, it.second) }
        .filter { it.second >= 0.85 }
        .maxByOrNull { it.second }
        ?.first?.first
        ?: return null

    val primaryName = pairs.firstOrNull { it.first == primaryId }?.second ?: searchQuery
    val baseNorm = normalizeTitle(cleanAnslayerQuery(primaryName))
    val queryNorm = normalizeTitle(cleanAnslayerQuery(searchQuery))

    val siblingPairs = buildList {
        add(primaryId to primaryName)
        for ((candId, candName) in pairs) {
            if (candId == primaryId) continue
            if (isMovieOrFilm(candName)) continue
            val score = anslayerMatchScore(searchQuery, candName)
            val candNorm = normalizeTitle(cleanAnslayerQuery(candName))
            val prefixPass = candNorm.startsWith(baseNorm) || candNorm.startsWith(queryNorm)
            if (prefixPass && score >= 0.6) {
                add(candId to candName)
            }
        }
    }.distinctBy { it.first }

    val entriesWithMeta = siblingPairs.mapNotNull { (sibId, sibName) ->
        val dBody = fetchAnslayerDetails(api, cid, csec, sibId)
        if (dBody.isBlank()) return@mapNotNull null
        detailsMemo[sibId] = dBody
        val eps = parseAnslayerEpisodes(dBody)
        val maxEp = eps.mapNotNull { it.first }.maxOrNull() ?: 0
        val minEpId = extractMinEpisodeId(dBody)
        AnslayerSeasonEntry(sibId, sibName, maxEp, minEpId)
    }
    if (entriesWithMeta.isEmpty()) return null

    val tmdbSeasons = if (entriesWithMeta.size > 1) tmdbSeasonsProvider() else emptyList()
    val safeEntries = entriesWithMeta.filter {
        it.id == primaryId || normalizeTitle(cleanAnslayerQuery(it.name)).startsWith(baseNorm)
    }
    val ordered = orderSiblingsWithTmdb(safeEntries, primaryId, tmdbSeasons)
    val bridge = AnslayerSeriesBridge(ordered, now)
    if (cacheKey.isNotBlank()) anslayerBridgeCache[cacheKey] = bridge
    return bridge to detailsMemo
}

private suspend fun resolveAnslayerBridge(
    api: String,
    cid: String,
    csec: String,
    cleanedQuery: String,
    aliasKey: String
): Pair<AnslayerSeriesBridge, Map<String, String>>? {
    val now = System.currentTimeMillis()
    val detailsMemo = mutableMapOf<String, String>()

    val overrideSeasonIds = ANSLAYER_SEASON_OVERRIDES[cleanedQuery] ?: ANSLAYER_SEASON_OVERRIDES[aliasKey]
    if (!overrideSeasonIds.isNullOrEmpty()) {
        val entries = overrideSeasonIds.map { sid ->
            val dBody = fetchAnslayerDetails(api, cid, csec, sid).also { if (it.isNotBlank()) detailsMemo[sid] = it }
            val maxEp = if (dBody.isNotBlank()) parseAnslayerEpisodes(dBody).mapNotNull { it.first }.maxOrNull() ?: 0 else 0
            val minEpId = if (dBody.isNotBlank()) extractMinEpisodeId(dBody) else Long.MAX_VALUE
            AnslayerSeasonEntry(sid, cleanedQuery, maxEp, minEpId)
        }
        val bridge = AnslayerSeriesBridge(entries, now)
        if (aliasKey.isNotBlank()) anslayerBridgeCache[aliasKey] = bridge
        return bridge to detailsMemo
    }

    anslayerBridgeCache[aliasKey]?.let { cached ->
        if (now - cached.ts < ANSLAYER_ALIAS_TTL_MS && cached.orderedEntries.isNotEmpty()) {
            return cached to detailsMemo
        }
    }

    var cachedTmdbInfo: TmdbAnimeInfo? = null
    suspend fun getTmdbSeasons(): List<TmdbSeasonInfo> {
        val info = cachedTmdbInfo ?: fetchTmdbAnimeInfo(cleanedQuery, aliasKey).also { cachedTmdbInfo = it }
        return info?.seasons.orEmpty()
    }

    buildAnslayerBridgeForQuery(api, cid, csec, cleanedQuery, aliasKey, ::getTmdbSeasons)?.let {
        return it
    }

    val tmdbInfo = cachedTmdbInfo ?: fetchTmdbAnimeInfo(cleanedQuery, aliasKey).also { cachedTmdbInfo = it }
    if (tmdbInfo != null) {
        for (variant in tmdbInfo.variants) {
            if (normalizeTitle(variant) == aliasKey) continue
            buildAnslayerBridgeForQuery(api, cid, csec, variant, aliasKey, ::getTmdbSeasons)?.let {
                return it
            }
        }
    }
    return null
}

suspend fun debugAnimeSlayerMatch(query: String): String {
    val cleaned = cleanAnslayerQuery(query)
    val base = resolveAnslayerBase()
    val api = "$base/anime/public"
    val pairs = if (cleaned.isBlank()) emptyList() else fetchAnslayerCandidates(api, cleaned)
    val scored = pairs
        .map { (id, name) -> Triple(id, name, anslayerMatchScore(cleaned, name)) }
        .sortedByDescending { it.third }
        .take(8)
    val pickedId = scored.firstOrNull { it.third >= 0.8 }?.first
    val topJson = scored.joinToString(",") { (_, name, score) ->
        "{\"name\":\"${jsonEscape(name)}\",\"score\":$score}"
    }
    val pickedJson = pickedId?.let { "\"${jsonEscape(it)}\"" } ?: "null"
    return "{\"query\":\"${jsonEscape(cleaned)}\",\"top\":[$topJson],\"pickedId\":$pickedJson}"
}

suspend fun resolveAnimeSlayer(
    query: String,
    episode: Int? = null,
    season: Int? = null,
    seasonCounts: List<Int> = emptyList()
): Map<String, String>? {
    val base = resolveAnslayerBase()
    val api = "$base/anime/public"
    val cid = "android-app2"; val csec = "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd"
    val cleanedQuery = cleanAnslayerQuery(query)
    val aliasKey = normalizeTitle(cleanedQuery)

    val (bridge, detailsMemo) = resolveAnslayerBridge(api, cid, csec, cleanedQuery, aliasKey) ?: return null
    val ordered = bridge.orderedEntries
    if (ordered.isEmpty()) return null

    val reqSeason = (season ?: 1).coerceAtLeast(1)
    val reqEp = episode ?: 1
    val primaryCount = ordered.first().maxEpisode

    val targetEntry: AnslayerSeasonEntry?
    val localEp: Int
    if (ordered.size == 1 && reqSeason > 1 && seasonCounts.size >= reqSeason - 1) {
        val candidateEp = seasonCounts.take(reqSeason - 1).sum() + reqEp
        if (candidateEp <= ordered.first().maxEpisode) {
            targetEntry = ordered.first()
            localEp = candidateEp
        } else {
            targetEntry = null
            localEp = reqEp
        }
    } else if (reqSeason == 1 && primaryCount > 0 && reqEp > primaryCount) {
        var remaining = reqEp
        var picked: AnslayerSeasonEntry? = null
        var pickedEp = reqEp
        for (entry in ordered) {
            if (entry.maxEpisode <= 0) continue
            if (remaining <= entry.maxEpisode) {
                picked = entry
                pickedEp = remaining
                break
            }
            remaining -= entry.maxEpisode
        }
        targetEntry = picked
        localEp = pickedEp
    } else {
        targetEntry = ordered.getOrNull(reqSeason - 1)
        localEp = reqEp
    }

    if (targetEntry == null) return null

    val detailsBody = detailsMemo[targetEntry.id] ?: fetchAnslayerDetails(api, cid, csec, targetEntry.id)
    if (detailsBody.isBlank()) return null

    val episodes = parseAnslayerEpisodes(detailsBody)
    val firstEp = (if (episode != null) episodes.firstOrNull { it.first == localEp } else episodes.firstOrNull())
        ?.second ?: return null

    for ((sName, sUrl) in firstEp.sortedByDescending { it.first == "cdn" }) {
        if (sName == "cdn" || sUrl.contains("vq.php") || sUrl.contains("v-qs.php")) {
            val f = Regex("[?&]f=([^&]+)").find(sUrl)?.groupValues?.get(1) ?: continue
            val e = Regex("[?&]e=([^&]+)").find(sUrl)?.groupValues?.get(1) ?: continue
            val seed = runCatching {
                httpClient.get("$api/google.php") { header("Client-Id", cid); header("Client-Secret", csec); header("User-Agent", UA) }.bodyAsText().trim()
            }.getOrNull().orEmpty()
            if (seed.isBlank()) continue
            val b64 = runCatching { ansEncryptToken(seed) }.getOrNull() ?: continue
            val inf = "{\"a\":\"$b64\",\"b\":\"$seed\"}"
            val respBody = runCatching {
                httpClient.post("$api/v-qs.php") {
                    header("Client-Id", cid); header("Client-Secret", csec); header("User-Agent", UA)
                    header("Content-Type", "application/x-www-form-urlencoded")
                    setBody("f=" + urlEncode(f) + "&e=" + urlEncode(e) + "&inf=" + urlEncode(inf))
                }.bodyAsText()
            }.getOrNull().orEmpty()
            val files = runCatching { ansDecryptStreams(respBody) }.getOrNull().orEmpty()
            val orderedFiles = (
                files.filter { it.contains("hh.mp4") || it.contains("/h.mp4") } +
                    files.filter { it.contains("s.mp4") } +
                    files
                ).map { sanitizeStreamUrl(it) }.filter { it.isNotBlank() }.distinct().take(4)

            if (orderedFiles.isNotEmpty()) {
                val alts = orderedFiles.drop(1)
                val altsJson = "[" + alts.joinToString(",") { "\"${jsonEscape(it)}\"" } + "]"
                return resultMap("anslayer", "video", orderedFiles.first(), "").toMutableMap().apply {
                    this["alts"] = altsJson
                }
            }
        } else {
            val n = Regex("[?&]n=([^&]+)").find(sUrl)?.groupValues?.get(1) ?: continue
            for (mu in anslayerMirrorUrls(base, n)) {
                val arr = runCatching { httpClient.get(mu) { header("User-Agent", UA) }.bodyAsText() }.getOrNull().orEmpty()
                if (arr.isBlank() || arr == "[]") continue
                val urls = Regex(""""(https?://[^"]+)"""").findAll(arr).map { it.groupValues[1].replace("\\/", "/") }.toList()
                for (u in urls) resolveStaticHost(u, mu, "anslayer")?.let { res ->
                    return res.toMutableMap().apply { this["url"] = sanitizeStreamUrl(this["url"].orEmpty()) }
                }
            }
        }
    }
    return null
}
