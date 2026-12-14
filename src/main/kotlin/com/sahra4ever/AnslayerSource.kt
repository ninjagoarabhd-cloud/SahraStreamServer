package com.sahra4ever

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

private val ANSLAYER_SEEDS = listOf("https://anslayer.com", "https://a-reslayer.com")
private const val ANSLAYER_BASE_TTL_MS = 10L * 60L * 1000L
private const val ANSLAYER_ALIAS_TTL_MS = 7L * 24L * 60L * 60L * 1000L
private const val ANIME_RELATIONS_TTL_MS = 24L * 60L * 60L * 1000L
private const val TMDB_API_KEY = "26097366152d7131fde0f53b80ee37de"
private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"

@Volatile private var cachedAnslayerBase: String? = null
@Volatile private var cachedAnslayerBaseTs: Long = 0L

private val ANSLAYER_OVERRIDES: Map<String, String> = emptyMap()
private val ANSLAYER_SEASON_OVERRIDES: Map<String, List<String>> = emptyMap()

private data class AnslayerSeasonEntry(
    val id: String,
    val name: String,
    val maxEpisode: Int,
    val minEpisodeId: Long,
    val seasonIdx: Int = Int.MAX_VALUE
)

private data class AnslayerSeriesBridge(
    val orderedEntries: List<AnslayerSeasonEntry>,
    val ts: Long,
    val primaryId: String = orderedEntries.firstOrNull()?.id.orEmpty(),
    val primaryName: String = orderedEntries.firstOrNull()?.name.orEmpty(),
    val variants: List<String> = emptyList()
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

data class AniListAnimeInfo(
    val id: Int,
    val variants: List<String>,
    val firstSequelId: Int?,
    val firstSequelTitles: List<String>,
    val ts: Long
)

private data class SeasonPickResult(
    val entry: AnslayerSeasonEntry?,
    val localEp: Int,
    val mode: String
)

private val anslayerBridgeCache = ConcurrentHashMap<String, AnslayerSeriesBridge>()
private val anslayerTmdbCache = ConcurrentHashMap<String, TmdbAnimeInfo>()
private val anslayerAniListCache = ConcurrentHashMap<String, AniListAnimeInfo>()
private val anslayerSequelChainCache = ConcurrentHashMap<Int, List<List<String>>>()
private val animeRelationsCache = ConcurrentHashMap<String, Pair<String, Long>>()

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
    val aniIt = anslayerAniListCache.entries.iterator()
    while (aniIt.hasNext()) {
        if (now - aniIt.next().value.ts >= ANSLAYER_ALIAS_TTL_MS) {
            aniIt.remove()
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

private fun extractFirstSequelFromMedia(mediaObj: kotlinx.serialization.json.JsonObject): Pair<Int?, List<String>> {
    val edges = mediaObj["relations"]?.jsonObject?.get("edges")?.jsonArray ?: return null to emptyList()
    for (edgeEl in edges) {
        val edge = runCatching { edgeEl.jsonObject }.getOrNull() ?: continue
        val relType = edge["relationType"]?.jsonPrimitive?.contentOrNull ?: continue
        if (relType != "SEQUEL") continue
        val node = edge["node"]?.jsonObject ?: continue
        val type = node["type"]?.jsonPrimitive?.contentOrNull
        val format = node["format"]?.jsonPrimitive?.contentOrNull
        if (type != "ANIME" || format == "MOVIE") continue
        val seqId = node["id"]?.jsonPrimitive?.intOrNull ?: continue
        val titleObj = node["title"]?.jsonObject
        val seqTitles = listOfNotNull(
            titleObj?.get("romaji")?.jsonPrimitive?.contentOrNull,
            titleObj?.get("english")?.jsonPrimitive?.contentOrNull,
            titleObj?.get("native")?.jsonPrimitive?.contentOrNull
        ).map { cleanAnslayerQuery(it) }.filter { it.isNotBlank() }.distinct()
        return seqId to seqTitles
    }
    return null to emptyList()
}

private suspend fun fetchAniListAnimeInfo(cleanedQuery: String, aliasKey: String): AniListAnimeInfo? {
    val now = System.currentTimeMillis()
    anslayerAniListCache[aliasKey]?.let { cached ->
        if (now - cached.ts < ANSLAYER_ALIAS_TTL_MS) return cached
    }
    val gql = """
        query (${'$'}search: String) {
          Media(search: ${'$'}search, type: ANIME) {
            id
            title { romaji english native }
            synonyms
            relations {
              edges {
                relationType
                node {
                  id
                  type
                  format
                  title { romaji english native }
                }
              }
            }
          }
        }
    """.trimIndent()
    val payload = buildJsonObject {
        put("query", gql)
        putJsonObject("variables") {
            put("search", cleanedQuery)
        }
    }.toString()

    val respBody = runCatching {
        httpClient.post(ANILIST_GRAPHQL_URL) {
            header("Content-Type", "application/json")
            header("Accept", "application/json")
            header("User-Agent", UA)
            setBody(payload)
        }.bodyAsText()
    }.getOrNull().orEmpty()
    if (respBody.isBlank()) return null

    val mediaObj = runCatching {
        Json.parseToJsonElement(respBody).jsonObject["data"]?.jsonObject?.get("Media")?.jsonObject
    }.getOrNull() ?: return null

    val id = mediaObj["id"]?.jsonPrimitive?.intOrNull ?: return null
    val titleObj = mediaObj["title"]?.jsonObject
    val baseTitles = listOfNotNull(
        titleObj?.get("romaji")?.jsonPrimitive?.contentOrNull,
        titleObj?.get("english")?.jsonPrimitive?.contentOrNull,
        titleObj?.get("native")?.jsonPrimitive?.contentOrNull
    )
    val synonyms = mediaObj["synonyms"]?.jsonArray?.mapNotNull {
        runCatching { it.jsonPrimitive.contentOrNull }.getOrNull()
    }.orEmpty()

    val variants = (baseTitles + synonyms)
        .map { cleanAnslayerQuery(it) }
        .filter { it.isNotBlank() }
        .distinct()

    val (firstSequelId, firstSequelTitles) = extractFirstSequelFromMedia(mediaObj)
    val info = AniListAnimeInfo(
        id = id,
        variants = variants,
        firstSequelId = firstSequelId,
        firstSequelTitles = firstSequelTitles,
        ts = now
    )
    if (aliasKey.isNotBlank()) anslayerAniListCache[aliasKey] = info
    return info
}

private suspend fun fetchAniListSequelChain(
    startId: Int,
    firstSequelId: Int?,
    firstSequelTitles: List<String>,
    maxSteps: Int = 4
): List<List<String>> {
    anslayerSequelChainCache[startId]?.let { return it }
    val chain = mutableListOf<List<String>>()
    if (firstSequelId == null) {
        anslayerSequelChainCache[startId] = chain
        return chain
    }
    if (firstSequelTitles.isNotEmpty()) {
        chain.add(firstSequelTitles)
    }

    val gql = """
        query (${'$'}id: Int) {
          Media(id: ${'$'}id, type: ANIME) {
            id
            relations {
              edges {
                relationType
                node {
                  id
                  type
                  format
                  title { romaji english native }
                }
              }
            }
          }
        }
    """.trimIndent()

    val visited = mutableSetOf(startId, firstSequelId)
    var currentId: Int = firstSequelId
    while (chain.size < maxSteps) {
        val payload = buildJsonObject {
            put("query", gql)
            putJsonObject("variables") {
                put("id", currentId)
            }
        }.toString()
        val respBody = runCatching {
            httpClient.post(ANILIST_GRAPHQL_URL) {
                header("Content-Type", "application/json")
                header("Accept", "application/json")
                header("User-Agent", UA)
                setBody(payload)
            }.bodyAsText()
        }.getOrNull().orEmpty()
        if (respBody.isBlank()) break
        val mediaObj = runCatching {
            Json.parseToJsonElement(respBody).jsonObject["data"]?.jsonObject?.get("Media")?.jsonObject
        }.getOrNull() ?: break
        val (nextId, nextTitles) = extractFirstSequelFromMedia(mediaObj)
        if (nextId == null || !visited.add(nextId) || nextTitles.isEmpty()) break
        chain.add(nextTitles)
        currentId = nextId
    }

    anslayerSequelChainCache[startId] = chain
    return chain
}

suspend fun resolveAnimeRelationsJson(query: String): String {
    val cleaned = cleanAnslayerQuery(query)
    if (cleaned.isBlank()) return "{\"items\":[]}"
    val cacheKey = normalizeTitle(cleaned)
    val now = System.currentTimeMillis()
    animeRelationsCache[cacheKey]?.let { (cachedJson, ts) ->
        if (now - ts < ANIME_RELATIONS_TTL_MS) return cachedJson
    }

    val gql = """
        query (${'$'}search: String) {
          Media(search: ${'$'}search, type: ANIME) {
            relations {
              edges {
                relationType
                node {
                  id
                  type
                  format
                  title { romaji english native }
                  coverImage { large }
                }
              }
            }
          }
        }
    """.trimIndent()

    val payload = buildJsonObject {
        put("query", gql)
        putJsonObject("variables") {
            put("search", cleaned)
        }
    }.toString()

    val respBody = runCatching {
        httpClient.post(ANILIST_GRAPHQL_URL) {
            header("Content-Type", "application/json")
            header("Accept", "application/json")
            header("User-Agent", UA)
            setBody(payload)
        }.bodyAsText()
    }.getOrNull().orEmpty()
    if (respBody.isBlank()) return "{\"items\":[]}"

    val edges = runCatching {
        Json.parseToJsonElement(respBody).jsonObject["data"]?.jsonObject
            ?.get("Media")?.jsonObject
            ?.get("relations")?.jsonObject
            ?.get("edges")?.jsonArray
    }.getOrNull() ?: return "{\"items\":[]}"

    val allowedRelations = setOf("PREQUEL", "SEQUEL", "SIDE_STORY", "SPIN_OFF")
    val allowedFormats = setOf("MOVIE", "OVA", "SPECIAL")

    data class RelCandidate(
        val relationType: String,
        val format: String,
        val title: String,
        val coverLarge: String,
        val label: String
    )

    val candidates = edges.mapNotNull { edgeEl ->
        val edge = runCatching { edgeEl.jsonObject }.getOrNull() ?: return@mapNotNull null
        val relType = edge["relationType"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val node = edge["node"]?.jsonObject ?: return@mapNotNull null
        val nodeType = node["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (nodeType != "ANIME") return@mapNotNull null
        val format = node["format"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (relType !in allowedRelations && format !in allowedFormats) return@mapNotNull null
        val titleObj = node["title"]?.jsonObject
        val relTitle = titleObj?.get("english")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: titleObj?.get("romaji")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: titleObj?.get("native")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        val coverLarge = node["coverImage"]?.jsonObject?.get("large")?.jsonPrimitive?.contentOrNull.orEmpty()
        val label = when {
            format == "MOVIE" -> "فيلم"
            format == "OVA" -> "أوفا"
            format == "SPECIAL" -> "خاص"
            relType == "PREQUEL" -> "السابق"
            relType == "SEQUEL" -> "التالي"
            relType == "SIDE_STORY" -> "قصة جانبية"
            else -> "مرتبط"
        }
        RelCandidate(relType, format, relTitle, coverLarge, label)
    }.take(8)

    if (candidates.isEmpty()) return "{\"items\":[]}"

    val resolvedItems = coroutineScope {
        candidates.map { cand ->
            async {
                runCatching {
                    val matched = matchSourceTitleDetailed(cand.title, "anime")
                    val tmdbId = matched.tmdbId ?: return@runCatching null
                    val preferredType = if (cand.format == "MOVIE") "movie" else "tv"
                    val fallbackType = if (preferredType == "movie") "tv" else "movie"

                    suspend fun fetchTmdbDetails(mt: String): kotlinx.serialization.json.JsonObject? {
                        val r = httpClient.get("https://api.themoviedb.org/3/$mt/$tmdbId?api_key=$TMDB_API_KEY&language=en-US") {
                            header("Accept", "application/json"); header("User-Agent", UA)
                        }
                        if (r.status.value != 200) return null
                        return runCatching { Json.parseToJsonElement(r.bodyAsText()).jsonObject }.getOrNull()
                    }

                    var finalType = preferredType
                    var tmdbObj = fetchTmdbDetails(preferredType)
                    if (tmdbObj == null) {
                        tmdbObj = fetchTmdbDetails(fallbackType)
                        if (tmdbObj != null) finalType = fallbackType
                    }

                    val posterPath = tmdbObj?.get("poster_path")?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.isNotBlank() && it != "null" }
                    val posterUrl = if (posterPath != null) {
                        "https://image.tmdb.org/t/p/w500$posterPath"
                    } else {
                        cand.coverLarge
                    }
                    if (posterUrl.isBlank()) return@runCatching null

                    val displayTitle = tmdbObj?.get("title")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: tmdbObj?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: cand.title

                    val itemJson = "{\"id\":$tmdbId,\"mediaType\":\"${jsonEscape(finalType)}\",\"title\":\"${jsonEscape(displayTitle)}\",\"posterUrl\":\"${jsonEscape(posterUrl)}\",\"relationLabel\":\"${jsonEscape(cand.label)}\"}"
                    "${finalType}_$tmdbId" to itemJson
                }.getOrNull()
            }
        }.awaitAll().filterNotNull().distinctBy { it.first }.map { it.second }
    }

    val resultJson = "{\"items\":[${resolvedItems.joinToString(",")}]}"
    if (cacheKey.isNotBlank()) {
        animeRelationsCache[cacheKey] = resultJson to System.currentTimeMillis()
    }
    return resultJson
}

private fun parseTmdbSeasons(tvJson: String): List<TmdbSeasonInfo> {
    val root = runCatching { Json.parseToJsonElement(tvJson).jsonObject }.getOrNull() ?: return emptyList()
    val seasonsArr = root["seasons"]?.jsonArray ?: return emptyList()
    return seasonsArr.mapNotNull { el ->
        val obj = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
        val sNum = obj["season_number"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
        if (sNum <= 0) return@mapNotNull null
        val sName = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val airDate = obj["air_date"]?.jsonPrimitive?.contentOrNull.orEmpty()
        TmdbSeasonInfo(sNum, sName, airDate)
    }.sortedWith(compareBy<TmdbSeasonInfo> { it.seasonNumber }.thenBy { it.airDate })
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

    val searchRoot = runCatching { Json.parseToJsonElement(searchJson).jsonObject }.getOrNull() ?: return null
    val results = searchRoot["results"]?.jsonArray ?: return null
    var pickedId: String? = null
    var pickedType = "tv"
    for (el in results) {
        val item = runCatching { el.jsonObject }.getOrNull() ?: continue
        val t = item["media_type"]?.jsonPrimitive?.contentOrNull ?: continue
        val idVal = item["id"]?.jsonPrimitive?.intOrNull ?: continue
        if (t == "tv" || t == "movie") {
            pickedId = idVal.toString()
            pickedType = t
            if (t == "tv") break
        }
    }
    if (pickedId == null) return null

    val (enDetails, arDetails) = coroutineScope {
        val enDef = async {
            runCatching {
                httpClient.get("https://api.themoviedb.org/3/$pickedType/$pickedId?api_key=$TMDB_API_KEY&language=en-US") {
                    header("Accept", "application/json"); header("User-Agent", UA)
                }.bodyAsText()
            }.getOrNull().orEmpty()
        }
        val arDef = async {
            runCatching {
                httpClient.get("https://api.themoviedb.org/3/$pickedType/$pickedId?api_key=$TMDB_API_KEY&language=ar-SA") {
                    header("Accept", "application/json"); header("User-Agent", UA)
                }.bodyAsText()
            }.getOrNull().orEmpty()
        }
        enDef.await() to arDef.await()
    }

    val enObj = if (enDetails.isNotBlank()) runCatching { Json.parseToJsonElement(enDetails).jsonObject }.getOrNull() else null
    val arObj = if (arDetails.isNotBlank()) runCatching { Json.parseToJsonElement(arDetails).jsonObject }.getOrNull() else null

    val origName = enObj?.get("original_name")?.jsonPrimitive?.contentOrNull
        ?: enObj?.get("original_title")?.jsonPrimitive?.contentOrNull
    val enName = enObj?.get("name")?.jsonPrimitive?.contentOrNull
        ?: enObj?.get("title")?.jsonPrimitive?.contentOrNull
    val arName = arObj?.get("name")?.jsonPrimitive?.contentOrNull
        ?: arObj?.get("title")?.jsonPrimitive?.contentOrNull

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
        val baseOrdered = if (primaryEntry != null) listOf(primaryEntry) + otherEntries else otherEntries
        return baseOrdered.mapIndexed { idx, entry -> entry.copy(seasonIdx = idx) }
    }

    val baseTitleNorm = entriesWithMeta.firstOrNull { it.id == primaryId }?.name
        ?.let { normalizeTitle(cleanAnslayerQuery(it)) }.orEmpty()

    val finalNoExplicit = entriesWithMeta.filter { entry ->
        extractExplicitSeasonNumber(entry.name) == null &&
            entry.name.contains("final", ignoreCase = true)
    }.sortedBy { it.minEpisodeId }

    val k = min(finalNoExplicit.size, tmdbSeasons.size)
    val finalStartIdx = tmdbSeasons.size - k
    val finalIdxById = mutableMapOf<String, Int>()
    for (i in 0 until k) {
        finalIdxById[finalNoExplicit[i].id] = finalStartIdx + i
    }

    val indexed = entriesWithMeta.map { entry ->
        val explicitNum = extractExplicitSeasonNumber(entry.name)
        val candNorm = normalizeTitle(cleanAnslayerQuery(entry.name))
        val subTitle = if (baseTitleNorm.isNotBlank() && candNorm.startsWith(baseTitleNorm)) {
            candNorm.removePrefix(baseTitleNorm).trim(':', '-', ' ')
        } else ""

        var matchedIdx = finalIdxById[entry.id] ?: Int.MAX_VALUE
        if (matchedIdx == Int.MAX_VALUE) {
            if (entry.id == primaryId && (explicitNum == null || explicitNum == 1)) {
                val s1Idx = tmdbSeasons.indexOfFirst { it.seasonNumber == 1 }
                matchedIdx = if (s1Idx >= 0) s1Idx else 0
            } else if (explicitNum != null) {
                val idx = tmdbSeasons.indexOfFirst { it.seasonNumber == explicitNum }
                if (idx >= 0) matchedIdx = idx
            }
        }

        if (matchedIdx == Int.MAX_VALUE && !(explicitNum == null && entry.name.contains("final", ignoreCase = true))) {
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

        entry.copy(seasonIdx = matchedIdx)
    }

    val usedIdx = indexed.mapNotNull { entry ->
        entry.seasonIdx.takeIf { it != Int.MAX_VALUE }
    }.toMutableSet()
    var nextIdx = 1

    return indexed
        .sortedWith(compareBy<AnslayerSeasonEntry> { it.seasonIdx }.thenBy { it.minEpisodeId })
        .map { entry ->
            if (entry.seasonIdx != Int.MAX_VALUE) {
                entry
            } else {
                while (usedIdx.contains(nextIdx)) nextIdx++
                usedIdx.add(nextIdx)
                entry.copy(seasonIdx = nextIdx++)
            }
        }
        .sortedWith(compareBy<AnslayerSeasonEntry> { it.seasonIdx }.thenBy { it.minEpisodeId })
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
    variants: List<String>,
    tmdbSeasonsProvider: suspend () -> List<TmdbSeasonInfo>
): Pair<AnslayerSeriesBridge, Map<String, String>>? {
    val now = System.currentTimeMillis()
    val detailsMemo = ConcurrentHashMap<String, String>()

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

    val entriesWithMeta = coroutineScope {
        siblingPairs.map { (sibId, sibName) ->
            async {
                val dBody = fetchAnslayerDetails(api, cid, csec, sibId)
                if (dBody.isBlank()) return@async null
                detailsMemo[sibId] = dBody
                val eps = parseAnslayerEpisodes(dBody)
                val maxEp = eps.mapNotNull { it.first }.maxOrNull() ?: 0
                val minEpId = extractMinEpisodeId(dBody)
                AnslayerSeasonEntry(sibId, sibName, maxEp, minEpId)
            }
        }.awaitAll().filterNotNull()
    }
    if (entriesWithMeta.isEmpty()) return null

    val tmdbSeasons = if (entriesWithMeta.size > 1) tmdbSeasonsProvider() else emptyList()
    val safeEntries = entriesWithMeta.filter {
        it.id == primaryId || normalizeTitle(cleanAnslayerQuery(it.name)).startsWith(baseNorm)
    }
    val ordered = orderSiblingsWithTmdb(safeEntries, primaryId, tmdbSeasons)
    val bridge = AnslayerSeriesBridge(
        orderedEntries = ordered,
        ts = now,
        primaryId = primaryId,
        primaryName = primaryName,
        variants = variants
    )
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
        val entries = overrideSeasonIds.mapIndexed { idx, sid ->
            val dBody = fetchAnslayerDetails(api, cid, csec, sid).also { if (it.isNotBlank()) detailsMemo[sid] = it }
            val maxEp = if (dBody.isNotBlank()) parseAnslayerEpisodes(dBody).mapNotNull { it.first }.maxOrNull() ?: 0 else 0
            val minEpId = if (dBody.isNotBlank()) extractMinEpisodeId(dBody) else Long.MAX_VALUE
            AnslayerSeasonEntry(sid, cleanedQuery, maxEp, minEpId, seasonIdx = idx)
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

    buildAnslayerBridgeForQuery(api, cid, csec, cleanedQuery, aliasKey, emptyList(), ::getTmdbSeasons)?.let {
        return it
    }

    val (aniInfo, tmdbInfo) = coroutineScope {
        val aniDef = async { fetchAniListAnimeInfo(cleanedQuery, aliasKey) }
        val tmdbDef = async { cachedTmdbInfo ?: fetchTmdbAnimeInfo(cleanedQuery, aliasKey) }
        aniDef.await() to tmdbDef.await()
    }
    cachedTmdbInfo = tmdbInfo

    val combinedVariants = ((aniInfo?.variants.orEmpty()) + (tmdbInfo?.variants.orEmpty())).distinct()
    val triedNorms = mutableSetOf(aliasKey)
    for (variant in combinedVariants) {
        val normVar = normalizeTitle(variant)
        if (!triedNorms.add(normVar)) continue
        val built = buildAnslayerBridgeForQuery(api, cid, csec, variant, aliasKey, combinedVariants, ::getTmdbSeasons)
        if (built != null) {
            val (bridge, _) = built
            if (anslayerMatchScore(variant, bridge.primaryName) >= 0.85) {
                return built
            } else {
                anslayerBridgeCache.remove(aliasKey)
            }
        }
    }
    return null
}

private fun pickSeasonEntry(
    ordered: List<AnslayerSeasonEntry>,
    reqSeason: Int,
    reqEp: Int,
    seasonCounts: List<Int>
): SeasonPickResult {
    if (ordered.isEmpty()) return SeasonPickResult(null, reqEp, "none")

    val group = ordered.filter { it.seasonIdx == reqSeason - 1 }
    if (group.isNotEmpty()) {
        var remaining = reqEp
        for (entry in group) {
            if (entry.maxEpisode <= 0) continue
            if (remaining <= entry.maxEpisode) {
                return SeasonPickResult(entry, remaining, "group_cumulative")
            }
            remaining -= entry.maxEpisode
        }
    }

    if (ordered.size == 1 && reqSeason > 1 && seasonCounts.size >= reqSeason - 1) {
        val candidateEp = seasonCounts.take(reqSeason - 1).sum() + reqEp
        if (candidateEp <= ordered.first().maxEpisode) {
            return SeasonPickResult(ordered.first(), candidateEp, "reverse_counts")
        }
        return SeasonPickResult(null, reqEp, "none")
    }

    val primaryCount = ordered.first().maxEpisode
    if (reqSeason == 1 && primaryCount > 0 && reqEp > primaryCount) {
        var remaining = reqEp
        for (entry in ordered) {
            if (entry.maxEpisode <= 0) continue
            if (remaining <= entry.maxEpisode) {
                return SeasonPickResult(entry, remaining, "merged_s1")
            }
            remaining -= entry.maxEpisode
        }
        return SeasonPickResult(null, reqEp, "none")
    }

    val direct = ordered.firstOrNull { it.seasonIdx == reqSeason - 1 }
    return if (direct != null) {
        SeasonPickResult(direct, reqEp, "direct_season_idx")
    } else {
        SeasonPickResult(null, reqEp, "none")
    }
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

suspend fun debugAnimeSlayerBridge(query: String, season: Int? = null, episode: Int? = null): String {
    val cleaned = cleanAnslayerQuery(query)
    val aliasKey = normalizeTitle(cleaned)
    val base = resolveAnslayerBase()
    val api = "$base/anime/public"
    val cid = "android-app2"
    val csec = "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd"

    val resolved = resolveAnslayerBridge(api, cid, csec, cleaned, aliasKey)
    val tmdbVariants = anslayerTmdbCache[aliasKey]?.variants
        ?: resolved?.first?.variants
        ?: emptyList()
    val anilistVariants = anslayerAniListCache[aliasKey]?.variants.orEmpty()
    val anilistVariantsJson = anilistVariants.joinToString(",") { "\"${jsonEscape(it)}\"" }

    if (resolved == null) {
        val variantsJson = tmdbVariants.joinToString(",") { "\"${jsonEscape(it)}\"" }
        return "{\"query\":\"${jsonEscape(cleaned)}\",\"variants\":[$variantsJson],\"anilistVariants\":[$anilistVariantsJson],\"primaryId\":null,\"ordered\":[],\"pickedName\":null,\"localEp\":null,\"mode\":\"none\"}"
    }

    val bridge = resolved.first
    val reqSeason = (season ?: 1).coerceAtLeast(1)
    val reqEp = episode ?: 1
    val pick = pickSeasonEntry(bridge.orderedEntries, reqSeason, reqEp, emptyList())

    val variantsJson = (if (tmdbVariants.isNotEmpty()) tmdbVariants else bridge.variants)
        .joinToString(",") { "\"${jsonEscape(it)}\"" }
    val primaryIdJson = if (bridge.primaryId.isNotBlank()) "\"${jsonEscape(bridge.primaryId)}\"" else "null"
    val orderedJson = bridge.orderedEntries.joinToString(",") { e ->
        "{\"name\":\"${jsonEscape(e.name)}\",\"seasonIdx\":${e.seasonIdx},\"maxEpisode\":${e.maxEpisode}}"
    }
    val pickedNameJson = pick.entry?.name?.let { "\"${jsonEscape(it)}\"" } ?: "null"
    val localEpJson = if (pick.entry != null) pick.localEp.toString() else "null"

    return "{" +
        "\"query\":\"${jsonEscape(cleaned)}\"," +
        "\"variants\":[$variantsJson]," +
        "\"anilistVariants\":[$anilistVariantsJson]," +
        "\"primaryId\":$primaryIdJson," +
        "\"ordered\":[$orderedJson]," +
        "\"pickedName\":$pickedNameJson," +
        "\"localEp\":$localEpJson," +
        "\"mode\":\"${jsonEscape(pick.mode)}\"" +
        "}"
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

    val (bridge, detailsMemoInitial) = resolveAnslayerBridge(api, cid, csec, cleanedQuery, aliasKey) ?: return null
    var detailsMemo = detailsMemoInitial
    val ordered = bridge.orderedEntries
    if (ordered.isEmpty()) return null

    val reqSeason = (season ?: 1).coerceAtLeast(1)
    val reqEp = episode ?: 1
    var pick = pickSeasonEntry(ordered, reqSeason, reqEp, seasonCounts)
    var targetEntry = pick.entry
    var localEp = pick.localEp

    if (targetEntry == null && reqSeason > 1) {
        val seasonCacheKey = "$aliasKey|s=$reqSeason"
        val now = System.currentTimeMillis()
        val cachedSeasonBridge = anslayerBridgeCache[seasonCacheKey]?.takeIf {
            now - it.ts < ANSLAYER_ALIAS_TTL_MS && it.orderedEntries.isNotEmpty()
        }
        if (cachedSeasonBridge != null) {
            targetEntry = cachedSeasonBridge.orderedEntries.firstOrNull()
            localEp = reqEp
        } else {
            val aniInfo = anslayerAniListCache[aliasKey] ?: fetchAniListAnimeInfo(cleanedQuery, aliasKey)
            if (aniInfo != null) {
                val chain = fetchAniListSequelChain(
                    startId = aniInfo.id,
                    firstSequelId = aniInfo.firstSequelId,
                    firstSequelTitles = aniInfo.firstSequelTitles
                )
                val seasonTitles = chain.getOrNull(reqSeason - 2).orEmpty()
                for (sTitle in seasonTitles) {
                    val built = buildAnslayerBridgeForQuery(
                        api = api,
                        cid = cid,
                        csec = csec,
                        searchQuery = sTitle,
                        cacheKey = seasonCacheKey,
                        variants = seasonTitles,
                        tmdbSeasonsProvider = { emptyList() }
                    )
                    if (built != null) {
                        val (sBridge, sMemo) = built
                        if (anslayerMatchScore(sTitle, sBridge.primaryName) >= 0.85) {
                            targetEntry = sBridge.orderedEntries.firstOrNull()
                            detailsMemo = sMemo
                            localEp = reqEp
                            break
                        } else {
                            anslayerBridgeCache.remove(seasonCacheKey)
                        }
                    }
                }
            }
        }
    }

    val finalEntry = targetEntry ?: return null
    val detailsBody = detailsMemo[finalEntry.id] ?: fetchAnslayerDetails(api, cid, csec, finalEntry.id)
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
