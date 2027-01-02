package com.sahra4ever

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val DEFAULT_DYNAMIC_ROW_TITLE = ""
private const val DEFAULT_DYNAMIC_ROW_IDS = ""
private const val DYNAMIC_ROW_CACHE_TTL_MS = 3_600_000L
private const val ANIME_RELATIONS_CACHE_TTL_MS = 21_600_000L
private const val ANIME_RELATIONS_CACHE_MAX_SIZE = 500
private const val VERIFIED_HOME_INTERVAL_MS = 21_600_000L // 6 ساعات
private const val VERIFIED_HOME_MAX_ITEMS = 20
private const val VERIFIED_HOME_ITEM_DELAY_MS = 2_000L // راحة ثانيتين بين كل عمل
private const val VERIFIED_HOME_INITIAL_DELAY_MS = 15_000L // بدء هادئ بعد تشغيل السيرفر

@Serializable
data class QualityItem(
    val label: String,
    val url: String,
    val headers: Map<String, String>
)

@Serializable
data class V2Response(
    val qualities: List<QualityItem>,
    val playUrl: String? = null,
    val embedUrl: String? = null,
    val headers: Map<String, String>? = null
)

@Serializable
private data class V2WorkerProvider(
    val id: String,
    val label: String,
    val url: String,
    val enabled: Boolean,
    @SerialName("check_on_device") val checkOnDevice: Boolean
)

private val v2Json = Json { encodeDefaults = false }

private const val V2_TOPCINEMA_SOURCE = "topcinema"
private const val V2_DEFAULT_TMDB_API_KEY = "26097366152d7131fde0f53b80ee37de"

private fun v2TmdbApiKey(): String =
    System.getenv("TMDB_API_KEY")?.trim()?.takeIf { it.isNotBlank() } ?: V2_DEFAULT_TMDB_API_KEY

private val v2WorkerProviders = listOf(
    V2WorkerProvider(
        id = "topcinema",
        label = "توب سينما",
        url = "https://sahrastreamserver.onrender.com/api/v2/resolve?source=topcinema",
        enabled = true,
        checkOnDevice = true
    )
)

private var dynamicRowCacheKey: String? = null
private var dynamicRowCacheJson: String? = null
private var dynamicRowCacheTs: Long = 0L

private val animeRelationsCache = ConcurrentHashMap<String, Pair<Long, String>>()
private val animeRelationsInflight = ConcurrentHashMap<String, CompletableDeferred<String>>()

private val verifiedHomeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val verifiedHomeStarted = AtomicBoolean(false)
@Volatile private var verifiedHomeCacheJson: String = "{\"ready\":false,\"updatedAt\":0,\"items\":[]}"
@Volatile private var verifiedHomeLastRunTs: Long = 0L

private fun isFutureIsoDate(dateStr: String?): Boolean {
    if (dateStr.isNullOrBlank()) return false
    val trimmed = dateStr.trim().take(10)
    if (!Regex("""^\d{4}-\d{2}-\d{2}$""").matches(trimmed)) return false
    val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    return trimmed > today
}

private suspend fun refreshVerifiedHomeOnce() {
    val url = "https://api.themoviedb.org/3/trending/all/week?api_key=26097366152d7131fde0f53b80ee37de&language=en-US&page=1"
    val resp = httpClient.get(url) { header("Accept", "application/json") }
    if (resp.status.value != 200) return

    val root = Json.parseToJsonElement(resp.bodyAsText()).jsonObject
    val results = root["results"]?.jsonArray ?: return

    data class VerifiedCandidate(
        val id: Int,
        val mediaType: String,
        val title: String,
        val posterPath: String,
        val backdropPath: String,
        val voteAverage: Double
    )

    val candidates = results.mapNotNull { elem ->
        val obj = runCatching { elem.jsonObject }.getOrNull() ?: return@mapNotNull null
        val mediaType = obj["media_type"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        if (mediaType != "movie" && mediaType != "tv") return@mapNotNull null
        val id = obj["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
        if (id <= 0) return@mapNotNull null
        val posterPath = obj["poster_path"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() && it != "null" }
            ?: return@mapNotNull null
        val date = obj["release_date"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
            ?: obj["first_air_date"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
        if (isFutureIsoDate(date)) return@mapNotNull null
        val itemTitle = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
            ?: obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
            ?: ""
        if (itemTitle.isBlank()) return@mapNotNull null
        val backdropPath = obj["backdrop_path"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() && it != "null" }
            ?: ""
        val voteAverage = obj["vote_average"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        VerifiedCandidate(id, mediaType, itemTitle, posterPath, backdropPath, voteAverage)
    }.take(VERIFIED_HOME_MAX_ITEMS)

    val verifiedItems = mutableListOf<String>()
    for ((index, c) in candidates.withIndex()) {
        if (index > 0) delay(VERIFIED_HOME_ITEM_DELAY_MS)
        runCatching {
            val cacheKey = "${c.title}|s=1|ep=1"
            val seasonArg = if (c.mediaType == "tv") 1 else null
            val epArg = if (c.mediaType == "tv") 1 else null
            val outcome = singleFlightResolve(
                key = cacheKey,
                statSource = "arabseed",
                refresh = false,
                failureJson = "{\"success\":false}"
            ) {
                val arabJson = runCatching {
                    semaphoreFor("arabseed").withPermit {
                        resolveArabSeedWatch(c.title, seasonArg, epArg)
                    }
                }.getOrNull()

                if (arabJson != null) {
                    arabJson to "play"
                } else {
                    val topRes = runCatching {
                        semaphoreFor("topcinema").withPermit {
                            resolveTopCinema(c.title, seasonArg, epArg)
                        }
                    }.getOrNull()
                    if (topRes == null) null else {
                        val kind = topRes["kind"] ?: "m3u8"
                        "{\"success\":true,\"source\":\"topcinema\",\"kind\":\"$kind\",\"m3u8\":\"${jsonEscape(topRes["url"]!!)}\",\"referer\":\"${jsonEscape(topRes["referer"]!!)}\",\"altServers\":[]}" to kind
                    }
                }
            }
            if (outcome.json.contains("\"success\":true")) {
                verifiedItems.add(
                    "{\"id\":${c.id},\"mediaType\":\"${jsonEscape(c.mediaType)}\",\"title\":\"${jsonEscape(c.title)}\",\"posterPath\":\"${jsonEscape(c.posterPath)}\",\"backdropPath\":\"${jsonEscape(c.backdropPath)}\",\"voteAverage\":${c.voteAverage}}"
                )
            }
        }
    }

    val nowTs = System.currentTimeMillis()
    verifiedHomeCacheJson = "{\"ready\":true,\"updatedAt\":$nowTs,\"items\":[${verifiedItems.joinToString(",")}]}"
    verifiedHomeLastRunTs = nowTs
    println("[VERIFIED_HOME] checked=${candidates.size} verified=${verifiedItems.size}")
}

private fun ensureVerifiedHomeStarted() {
    if (!verifiedHomeStarted.compareAndSet(false, true)) return
    verifiedHomeScope.launch {
        delay(VERIFIED_HOME_INITIAL_DELAY_MS)
        while (true) {
            runCatching { refreshVerifiedHomeOnce() }
            delay(VERIFIED_HOME_INTERVAL_MS)
        }
    }
}

private suspend fun respondWithResolveHeaders(call: ApplicationCall, outcome: ResolveOutcome) {
    call.response.header("X-Cache", outcome.cacheStatus)
    call.response.header("X-Cache-Age", outcome.cacheAgeSec.toString())
    call.response.header("X-Upstream-Ms", outcome.upstreamMs.toString())
    println("[RESOLVE] path=${call.request.local.uri} cache=${outcome.cacheStatus} age=${outcome.cacheAgeSec}s upstream=${outcome.upstreamMs}ms")
    call.respondText(outcome.json, ContentType.Application.Json)
}

private suspend fun resolveArabSeedWatch(
    name: String,
    season: Int?,
    ep: Int?,
    onStage: (String) -> Unit = {}
): String? {
    onStage("search")
    val base = resolveFinalBase()
    val searchHtml = arabSeedGet("$base/?s=" + name.trim().replace(" ", "+"), "$base/")
    val allCands = Jsoup.parse(searchHtml, base).select("a[href]").mapNotNull { a ->
        val href = a.absUrl("href"); val txt = a.text()
        if (!(href.startsWith(base) && href.removePrefix(base).trim('/').isNotEmpty() &&
            !href.contains("/category/") && !href.contains("/home") &&
            !href.contains("/page/") && !href.contains("/tag/") &&
            txt.contains(name, true))) null else txt to href
    }
    val seasonWords = listOf("", "الاول", "الثاني", "الثالث", "الرابع", "الخامس", "السادس", "السابع", "الثامن", "التاسع", "العاشر")
    val seasonWord = seasonWords.getOrNull(season ?: 0).orEmpty()
    var movieUrl: String? = null
    if (ep != null) {
        movieUrl = allCands.firstOrNull { (_, h) ->
            val hd = runCatching { URLDecoder.decode(h, "UTF-8") }.getOrDefault(h)
                .replace("أ", "ا").replace("إ", "ا").replace("آ", "ا")
            hd.contains("الحلقة-$ep") && (seasonWord.isEmpty() || hd.contains(seasonWord))
        }?.second
    }
    if (movieUrl == null) {
        val seriesCands = allCands.filter { (_, h) ->
            val hd = runCatching { URLDecoder.decode(h, "UTF-8") }.getOrDefault(h)
            hd.contains("مسلسل") && !hd.contains("فيلم")
        }
        val pool = if (ep != null) seriesCands.ifEmpty { allCands } else allCands
        movieUrl = pool.firstOrNull()?.second
    }
    val current = movieUrl
    if (current != null && ep != null) {
        runCatching {
            onStage("series")
            val epHtml = arabSeedGet(current, "$base/")
            val sDoc = Jsoup.parse(epHtml, current)
            val seasonEls = sDoc.select("li.season-item[data-season]")
            var foundByAjax = false
            if (seasonEls.isNotEmpty()) {
                val seasonId = if (season != null) {
                    seasonEls.firstOrNull { el ->
                        val t = el.text().replace("أ", "ا").replace("إ", "ا").replace("آ", "ا")
                        (seasonWord.isNotEmpty() && t.contains(seasonWord)) ||
                            Regex("""\b$season\b""").containsMatchIn(t)
                    }?.attr("data-season")
                } else {
                    (sDoc.selectFirst("li.season-item.selected[data-season]") ?: seasonEls.firstOrNull())?.attr("data-season")
                }
                val ajaxAction = Regex("""action=([A-Za-z0-9_-]+)&season=""").find(epHtml)?.groupValues?.get(1)
                    ?: Regex("""action["']?\s*[:=]\s*["']([A-Za-z0-9_-]*episodes[A-Za-z0-9_-]*)["']""", RegexOption.IGNORE_CASE)
                        .find(epHtml)?.groupValues?.get(1)
                if (!seasonId.isNullOrBlank() && !ajaxAction.isNullOrBlank()) {
                    onStage("ajax")
                    suspend fun fetchAjaxPage(page: Int): Pair<Boolean, String?> {
                        val ajaxBody = runCatching {
                            arabSeedPost("$base/wp-admin/admin-ajax.php", "action=$ajaxAction&season=$seasonId&page=$page", current)
                        }.getOrNull().orEmpty()
                        if (ajaxBody.isBlank() || ajaxBody == "0" || ajaxBody == "-1") return false to null
                        val epAnchors = Jsoup.parse(ajaxBody, base).select("a[href]")
                        if (epAnchors.isEmpty()) return false to null
                        val match = epAnchors.map { a ->
                            val href = a.absUrl("href"); val txt = a.text()
                            val hd = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
                            val num = Regex("""(?:الحلقة|حلقة|episode|ep)[-\s]*(\d+)""", RegexOption.IGNORE_CASE).find(hd)?.groupValues?.get(1)?.toIntOrNull()
                                ?: Regex("""(?:الحلقة|حلقة|episode|ep)[-\s]*(\d+)""", RegexOption.IGNORE_CASE).find(txt)?.groupValues?.get(1)?.toIntOrNull()
                            num to href
                        }.firstOrNull { it.first == ep }?.second
                        return true to match
                    }

                    val (hasMore1, match1) = fetchAjaxPage(1)
                    if (match1 != null) {
                        movieUrl = match1
                        foundByAjax = true
                    } else if (hasMore1) {
                        for (batch in listOf(2..5, 6..10, 11..15)) {
                            val batchResults = coroutineScope {
                                batch.map { page -> async { fetchAjaxPage(page) } }.awaitAll()
                            }
                            val found = batchResults.firstOrNull { it.second != null }?.second
                            if (found != null) {
                                movieUrl = found
                                foundByAjax = true
                                break
                            }
                            if (batchResults.any { !it.first }) break
                        }
                    }
                }
            }
            if (!foundByAjax) {
                val epLink = sDoc.select("a[href]").map { a ->
                    val href = a.absUrl("href"); val txt = a.text()
                    val hd = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
                    val num = Regex("""(?:الحلقة|حلقة|episode|ep)[-\s]*(\d+)""", RegexOption.IGNORE_CASE).find(txt)?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""(?:الحلقة|حلقة|episode|ep)[-\s]*(\d+)""", RegexOption.IGNORE_CASE).find(hd)?.groupValues?.get(1)?.toIntOrNull()
                    num to href
                }.firstOrNull { it.first == ep && it.second != current }?.second
                if (epLink != null) movieUrl = epLink
            }
        }
    }
    val finalUrl = movieUrl ?: return null
    onStage("watch")
    val guess = finalUrl.trimEnd('/') + "/watch"
    var watchUrl = guess
    var watchDoc: Document? = try {
        val d = Jsoup.parse(arabSeedGet(guess, finalUrl), guess)
        if (d.selectFirst("iframe#videoIframe") != null) d else null
    } catch (_: Exception) { null }
    if (watchDoc == null) {
        val movieHtml = arabSeedGet(finalUrl, "$base/")
        watchUrl = Jsoup.parse(movieHtml, finalUrl).selectFirst("a.watch__btn")?.absUrl("href") ?: guess
        watchDoc = Jsoup.parse(arabSeedGet(watchUrl, finalUrl), watchUrl)
    }
    val playUrl = watchDoc.selectFirst("iframe#videoIframe")?.absUrl("src") ?: return null
    onStage("play")
    val altServers = watchDoc.select("#watch li[data-link]").mapNotNull { it.attr("data-link").takeIf { s -> s.isNotBlank() } }
    return "{\"success\":true,\"source\":\"arabseed\",\"kind\":\"play\",\"base\":\"" + jsonEscape(base) + "\",\"playUrl\":\"" + jsonEscape(playUrl) + "\",\"referer\":\"https://govid.live/\",\"altServers\":[" +
        altServers.joinToString(",") { "\"" + jsonEscape(it) + "\"" } + "]}"
}

private suspend fun fetchV2TmdbTitles(id: Int, type: String): List<String> {
    val keys = if (type == "tv") listOf("name", "original_name") else listOf("title", "original_title")
    val url = "https://api.themoviedb.org/3/$type/$id?api_key=${v2TmdbApiKey()}&language=ar"
    val body = runCatching {
        val resp = httpClient.get(url) { header("Accept", "application/json") }
        if (resp.status.value != 200) "" else resp.bodyAsText()
    }.getOrDefault("")
    if (body.isBlank()) return emptyList()
    val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
    return keys.mapNotNull { key ->
        obj[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() && it != "null" }
    }.distinct()
}

private fun v2QualityLabel(resolved: Map<String, String>, url: String): String {
    resolved["label"]?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
    resolved["quality"]?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
    val lowerUrl = url.lowercase()
    Regex("""(?:^|[^0-9])(2160p|1440p|1080p|720p|480p|360p)(?:[^0-9]|$)""")
        .find(lowerUrl)?.groupValues?.getOrNull(1)?.let { return it }
    val host = runCatching { URI(url).host }.getOrNull()?.removePrefix("www.")?.trim()
    if (!host.isNullOrBlank()) return host
    return resolved["kind"]?.trim()?.takeIf { it.isNotBlank() } ?: "Auto"
}

private fun v2QualityRank(label: String): Int {
    val l = label.lowercase()
    return when {
        l.contains("2160") || l.contains("4k") -> 2160
        l.contains("1440") -> 1440
        l.contains("1080") || l.contains("fullhd") || l.contains("full hd") -> 1080
        Regex("""(?:^|[^0-9])720p?(?:[^0-9]|$)""").containsMatchIn(l) -> 720
        Regex("""(?:^|[^0-9])480p?(?:[^0-9]|$)""").containsMatchIn(l) -> 480
        Regex("""(?:^|[^0-9])360p?(?:[^0-9]|$)""").containsMatchIn(l) -> 360
        else -> 0
    }
}

private fun sortV2Qualities(items: List<QualityItem>): List<QualityItem> =
    items.sortedWith(
        compareByDescending<QualityItem> { v2QualityRank(it.label) }
            .thenBy { it.label.lowercase() }
    )

private suspend fun resolveV2TopCinema(
    id: Int,
    type: String,
    season: Int?,
    episode: Int?
): V2Response {
    val titles = fetchV2TmdbTitles(id, type)
    for (title in titles) {
        val resolved = semaphoreFor(V2_TOPCINEMA_SOURCE).withPermit {
            resolveTopCinema(title, season, episode)
        } ?: continue

        val rootHeaders = LinkedHashMap<String, String>()
        val cookie = resolved["cookies"]?.trim().orEmpty()
            .ifBlank { resolved["cookie"]?.trim().orEmpty() }
        if (cookie.isNotBlank()) rootHeaders["Cookie"] = cookie
        val rootHeadersOrNull = rootHeaders.takeIf { it.isNotEmpty() }

        val url = resolved["url"].orEmpty().trim()
        if (url.isBlank()) {
            val playUrl = resolved["playUrl"]?.trim()?.takeIf { it.isNotBlank() }
            val embedUrl = resolved["embedUrl"]?.trim()?.takeIf { it.isNotBlank() }
            if (playUrl != null || embedUrl != null) {
                return V2Response(
                    qualities = emptyList(),
                    playUrl = playUrl,
                    embedUrl = embedUrl,
                    headers = rootHeadersOrNull
                )
            }
            continue
        }

        val referer = resolved["referer"].orEmpty().trim()
        val itemHeaders = LinkedHashMap<String, String>()
        if (referer.isNotBlank()) itemHeaders["Referer"] = referer
        val item = QualityItem(
            label = v2QualityLabel(resolved, url),
            url = url,
            headers = itemHeaders
        )
        return V2Response(
            qualities = sortV2Qualities(listOf(item)),
            headers = rootHeadersOrNull
        )
    }
    return V2Response(qualities = emptyList())
}

fun Routing.registerApiRoutes() {
    ensureVerifiedHomeStarted()
    registerTitleMatchRoute()
    get("/") { call.respondText("Sahra4Ever Server Running 🚀\nCurrent base: $BASE") }

    get("/api/v2/resolve") {
        val query = call.request.queryParameters
        val source = query["source"]?.trim().orEmpty()
        if (source.isBlank()) {
            call.respondText(
                text = "{\"error\":\"MISSING_PARAM\",\"param\":\"source\"}",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.BadRequest
            )
            return@get
        }
        val provider = v2WorkerProviders.firstOrNull { it.enabled && it.id == source }
        if (provider == null) {
            call.respondText(
                text = "{\"error\":\"UNSUPPORTED_SOURCE\",\"param\":\"source\"}",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.BadRequest
            )
            return@get
        }

        val id = query["id"]?.trim()?.toIntOrNull()
        if (id == null || id <= 0) {
            call.respondText(
                text = "{\"error\":\"MISSING_PARAM\",\"param\":\"id\"}",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.BadRequest
            )
            return@get
        }

        val type = query["type"]?.trim()?.lowercase().orEmpty()
        if (type != "movie" && type != "tv") {
            call.respondText(
                text = "{\"error\":\"MISSING_PARAM\",\"param\":\"type\"}",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.BadRequest
            )
            return@get
        }

        val seasonRaw = query["season"]?.trim()
        val season = if (seasonRaw.isNullOrEmpty()) null else seasonRaw.toIntOrNull()
        if (!seasonRaw.isNullOrEmpty() && season == null) {
            call.respondText(
                text = "{\"error\":\"MISSING_PARAM\",\"param\":\"season\"}",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.BadRequest
            )
            return@get
        }

        val episodeRaw = query["episode"]?.trim()
        val episode = if (episodeRaw.isNullOrEmpty()) null else episodeRaw.toIntOrNull()
        if (!episodeRaw.isNullOrEmpty() && episode == null) {
            call.respondText(
                text = "{\"error\":\"MISSING_PARAM\",\"param\":\"episode\"}",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.BadRequest
            )
            return@get
        }

        val effectiveSeason = if (type == "tv") season else null
        val effectiveEpisode = if (type == "tv") episode else null

        val cacheKey = "v2|${provider.id}|$id|$type|s=$effectiveSeason|e=$effectiveEpisode"
        val failureJson = v2Json.encodeToString(V2Response(qualities = emptyList()))
        try {
            val outcome = singleFlightResolveV2(
                key = cacheKey,
                statSource = provider.id,
                failureJson = failureJson
            ) {
                val response = resolveV2TopCinema(
                    id = id,
                    type = type,
                    season = effectiveSeason,
                    episode = effectiveEpisode
                )
                if (response.qualities.isEmpty() &&
                    response.playUrl.isNullOrBlank() &&
                    response.embedUrl.isNullOrBlank()
                ) {
                    null
                } else {
                    v2Json.encodeToString(response)
                }
            }
            val json = outcome.json
            call.response.header("X-Cache", outcome.cacheStatus)
            call.response.header("X-Cache-Age", outcome.cacheAgeSec.toString())
            call.response.header("X-Upstream-Ms", outcome.upstreamMs.toString())
            println("[RESOLVE-V2] source=${provider.id} bytes=${json.toByteArray(Charsets.UTF_8).size}")
            call.respondText(json, ContentType.Application.Json)
        } catch (e: Exception) {
            val json = failureJson
            call.response.header("X-Cache", "ERROR")
            call.response.header("X-Cache-Age", "0")
            call.response.header("X-Upstream-Ms", "0")
            println("[RESOLVE-V2] source=${provider.id} bytes=${json.toByteArray(Charsets.UTF_8).size}")
            call.respondText(json, ContentType.Application.Json)
        }
    }

    get("/api/home-verified") {
        ensureVerifiedHomeStarted()
        val status = if (verifiedHomeLastRunTs > 0L) "HIT" else "WARMING"
        call.response.header("X-Cache", status)
        call.respondText(verifiedHomeCacheJson, ContentType.Application.Json)
    }

    get("/api/anime-relations") {
        val name = call.request.queryParameters["name"].orEmpty()
        if (name.isBlank()) { call.respondText("{\"items\":[]}", ContentType.Application.Json); return@get }

        val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
        val key = name.trim().lowercase()
        val now = System.currentTimeMillis()

        if (!refresh) {
            val cached = animeRelationsCache[key]
            if (cached != null && (now - cached.first) < ANIME_RELATIONS_CACHE_TTL_MS) {
                call.response.header("X-Cache", "HIT")
                call.respondText(cached.second, ContentType.Application.Json)
                return@get
            }
        }

        val newDeferred = CompletableDeferred<String>()
        val existingInflight = animeRelationsInflight.putIfAbsent(key, newDeferred)
        if (existingInflight != null) {
            val coalescedJson = runCatching { existingInflight.await() }.getOrDefault("{\"items\":[]}")
            call.response.header("X-Cache", "COALESCED")
            call.respondText(coalescedJson, ContentType.Application.Json)
            return@get
        }

        try {
            val fetchedJson = runCatching { resolveAnimeRelationsJson(name) }.getOrNull()
            val finalJson = fetchedJson?.takeIf { it.isNotBlank() } ?: "{\"items\":[]}"
            if (fetchedJson != null && Regex(""""items"\s*:\s*\[\s*\{""").containsMatchIn(fetchedJson)) {
                if (animeRelationsCache.size >= ANIME_RELATIONS_CACHE_MAX_SIZE) {
                    val evictNow = System.currentTimeMillis()
                    animeRelationsCache.entries.removeIf { (evictNow - it.value.first) >= ANIME_RELATIONS_CACHE_TTL_MS }
                    if (animeRelationsCache.size >= ANIME_RELATIONS_CACHE_MAX_SIZE) {
                        val toRemove = animeRelationsCache.size - ANIME_RELATIONS_CACHE_MAX_SIZE + 1
                        animeRelationsCache.keys.take(toRemove).forEach { animeRelationsCache.remove(it) }
                    }
                }
                animeRelationsCache[key] = System.currentTimeMillis() to finalJson
            }
            newDeferred.complete(finalJson)
            call.response.header("X-Cache", "MISS")
            call.respondText(finalJson, ContentType.Application.Json)
        } catch (_: Throwable) {
            if (!newDeferred.isCompleted) newDeferred.complete("{\"items\":[]}")
            call.respondText("{\"items\":[]}", ContentType.Application.Json)
        } finally {
            if (!newDeferred.isCompleted) newDeferred.complete("{\"items\":[]}")
            animeRelationsInflight.remove(key, newDeferred)
        }
    }

    get("/api/home-dynamic") {
        val title = System.getenv("DYNAMIC_ROW_TITLE")?.trim().takeIf { !it.isNullOrBlank() } ?: DEFAULT_DYNAMIC_ROW_TITLE
        val idsRaw = System.getenv("DYNAMIC_ROW_IDS")?.trim().takeIf { !it.isNullOrBlank() } ?: DEFAULT_DYNAMIC_ROW_IDS
        val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
        val emptyJson = "{\"enabled\":false,\"title\":\"\",\"items\":[]}"

        if (title.isBlank() || idsRaw.isBlank()) {
            call.respondText(emptyJson, ContentType.Application.Json)
            return@get
        }

        val cacheKey = "$title|$idsRaw"
        val now = System.currentTimeMillis()
        if (!refresh && dynamicRowCacheKey == cacheKey && dynamicRowCacheJson != null && (now - dynamicRowCacheTs) < DYNAMIC_ROW_CACHE_TTL_MS) {
            call.respondText(dynamicRowCacheJson!!, ContentType.Application.Json)
            return@get
        }

        val entries = idsRaw.split(",")
            .mapNotNull { raw ->
                val token = raw.trim()
                if (token.isEmpty()) return@mapNotNull null
                val parts = token.split(":", limit = 2)
                val (mediaType, idStr) = if (parts.size == 2) {
                    val mt = parts[0].trim().lowercase().let { if (it == "tv") "tv" else "movie" }
                    mt to parts[1].trim()
                } else {
                    "movie" to token
                }
                val id = idStr.toIntOrNull() ?: return@mapNotNull null
                mediaType to id
            }
            .distinct()
            .take(30)

        if (entries.isEmpty()) {
            call.respondText(emptyJson, ContentType.Application.Json)
            return@get
        }

        val items = coroutineScope {
            entries.map { (mediaType, id) ->
                async {
                    runCatching {
                        val url = "https://api.themoviedb.org/3/$mediaType/$id?api_key=26097366152d7131fde0f53b80ee37de&language=en-US"
                        val resp = httpClient.get(url) { header("Accept", "application/json") }
                        if (resp.status.value != 200) return@runCatching null
                        val obj = Json.parseToJsonElement(resp.bodyAsText()).jsonObject
                        val posterPath = obj["poster_path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
                            ?: return@runCatching null
                        val itemTitle = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
                            ?: obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
                            ?: ""
                        val backdropPath = obj["backdrop_path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
                            ?: ""
                        val voteAverage = obj["vote_average"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                        "{\"id\":$id,\"mediaType\":\"${jsonEscape(mediaType)}\",\"title\":\"${jsonEscape(itemTitle)}\",\"posterPath\":\"${jsonEscape(posterPath)}\",\"backdropPath\":\"${jsonEscape(backdropPath)}\",\"voteAverage\":$voteAverage}"
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }

        val resultJson = if (items.isEmpty()) {
            emptyJson
        } else {
            "{\"enabled\":true,\"title\":\"${jsonEscape(title)}\",\"items\":[${items.joinToString(",")}]}"
        }
        dynamicRowCacheKey = cacheKey
        dynamicRowCacheJson = resultJson
        dynamicRowCacheTs = System.currentTimeMillis()
        call.respondText(resultJson, ContentType.Application.Json)
    }

    get("/api/resolve") {
        try {
            val base = resolveFinalBase()
            call.respondText("{\"currentBase\":\"$base\"}", ContentType.Application.Json)
        } catch (e: Exception) {
            call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/debug-cache") {
        ensureCacheSweeperStarted()
        val (bridgeSize, aliasSize) = anslayerCacheSizes()
        val json = "{" +
            "\"sizes\":{\"watchCache\":${watchCache.size},\"negativeCache\":${negativeCache.size},\"bridge\":$bridgeSize,\"alias\":$aliasSize}," +
            "\"lastSweep\":$lastSweepTs," +
            "\"removedTotal\":${removedTotal.get()}," +
            "\"staleFallbacks\":${staleFallbacks.get()}" +
            "}"
        call.respondText(json, ContentType.Application.Json)
    }

    get("/api/debug-anslayer-bridge") {
        val name = call.request.queryParameters["name"].orEmpty()
        if (name.isBlank()) {
            call.respondText("{\"error\":\"MISSING_NAME\"}", ContentType.Application.Json)
            return@get
        }
        val season = call.request.queryParameters["season"]?.toIntOrNull()
        val episode = call.request.queryParameters["episode"]?.toIntOrNull()
        try {
            call.respondText(debugAnimeSlayerBridge(name, season, episode), ContentType.Application.Json)
        } catch (e: Exception) {
            call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/debug-arabseed-eps") {
        val name = call.request.queryParameters["name"] ?: "Breaking Bad"
        try {
            val base = resolveFinalBase()
            val searchHtml = fetchHtml("$base/?s=" + name.trim().replace(" ", "+"), "$base/")
            val allCands = Jsoup.parse(searchHtml, base).select("a[href]").mapNotNull { a ->
                val href = a.absUrl("href"); val txt = a.text()
                if (!(href.startsWith(base) && href.removePrefix(base).trim('/').isNotEmpty() &&
                    !href.contains("/category/") && !href.contains("/home") &&
                    !href.contains("/page/") && !href.contains("/tag/") &&
                    txt.contains(name, true))) null else txt to href
            }
            val seriesCands = allCands.filter { (_, h) ->
                val hd = runCatching { URLDecoder.decode(h, "UTF-8") }.getOrDefault(h)
                hd.contains("مسلسل") && !hd.contains("فيلم")
            }
            val movieUrl = (seriesCands.ifEmpty { allCands }).firstOrNull()?.second
            if (movieUrl == null) { call.respondText("{\"error\":\"NO_SERIES_PAGE\"}", ContentType.Application.Json); return@get }
            val doc = Jsoup.parse(fetchHtml(movieUrl, "$base/"), movieUrl)
            val anchors = doc.select("a[href]").mapNotNull { a ->
                val href = a.absUrl("href")
                val txt = a.text().trim()
                val hd = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
                if (href == movieUrl) null else "\"${jsonEscape(hd.take(120))} | ${jsonEscape(txt.take(40))}\""
            }.take(60)
            call.respondText("{\"seriesPage\":\"${jsonEscape(movieUrl)}\",\"anchors\":[" + anchors.joinToString(",") + "]}", ContentType.Application.Json)
        } catch (e: Exception) {
            call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/debug-arabseed-structure") {
        val name = call.request.queryParameters["name"] ?: "Breaking Bad"
        try {
            val base = resolveFinalBase()
            val searchUrl = "$base/?s=" + name.trim().replace(" ", "+")
            val searchHtml = fetchHtml(searchUrl, "$base/")
            val searchCands = Jsoup.parse(searchHtml, base).select("a[href]").mapNotNull { a ->
                val href = a.absUrl("href"); val txt = a.text().trim()
                if (href.startsWith(base) && href.removePrefix(base).trim('/').isNotEmpty() &&
                    !href.contains("/category/") && !href.contains("/home") &&
                    !href.contains("/page/") && !href.contains("/tag/") &&
                    txt.contains(name, true)
                ) txt to href else null
            }.distinctBy { it.second }

            val searchLinks = searchCands.take(25).map { (txt, href) ->
                val hd = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
                "\"${jsonEscape(hd.take(140))} | ${jsonEscape(txt.take(50))}\""
            }

            val target = searchCands.firstOrNull { (_, h) ->
                val hd = runCatching { URLDecoder.decode(h, "UTF-8") }.getOrDefault(h)
                hd.contains("مسلسل") && !hd.contains("فيلم")
            }?.second ?: searchCands.firstOrNull()?.second

            if (target == null) {
                call.respondText("{\"error\":\"NO_TARGET\",\"searchLinks\":[${searchLinks.joinToString(",")}]}", ContentType.Application.Json)
                return@get
            }

            val epHtml = fetchHtml(target, "$base/")
            val doc = Jsoup.parse(epHtml, target)

            val seriesOrSeasonLinks = doc.select("a[href]").mapNotNull { a ->
                val href = a.absUrl("href"); val txt = a.text().trim()
                val hd = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
                val interesting = hd.contains("/selary/") || hd.contains("/series/") ||
                    hd.contains("الموسم") || hd.contains("الحلقة") ||
                    txt.contains("الموسم") || txt.contains("الحلقة") || txt.contains("جميع") ||
                    a.parents().any { p ->
                        val cls = p.className().lowercase()
                        cls.contains("bread") || cls.contains("season") || cls.contains("episode") || cls.contains("list")
                    }
                if (href != target && interesting) {
                    "\"${jsonEscape(hd.take(140))} | ${jsonEscape(txt.take(50))}\""
                } else null
            }.distinct().take(40)

            val seasonAndEpElements = doc.select(
                "[class*=season],[class*=Season],[class*=episode],[class*=Episode]," +
                    "[id*=season],[id*=episode],[data-season],[data-post],[data-id],select"
            ).take(30).map { el ->
                val info = "${el.tagName()}#${el.id()}.${el.className()} " +
                    "data-id=${el.attr("data-id")} data-post=${el.attr("data-post")} data-season=${el.attr("data-season")} " +
                    "| ${el.text().trim().take(80)}"
                "\"${jsonEscape(info)}\""
            }

            val scriptHints = doc.select("script").map { it.data() }.flatMap { js ->
                Regex("""(?:admin-ajax\.php|action\s*[:=]\s*['"][^'"]+['"]|data-season|seasons|episodes)[^\n;]{0,120}""", RegexOption.IGNORE_CASE)
                    .findAll(js).map { it.value.trim() }.toList()
            }.distinct().take(20).map { "\"${jsonEscape(it)}\"" }

            val targetDec = runCatching { URLDecoder.decode(target, "UTF-8") }.getOrDefault(target)
            call.respondText(
                "{" +
                    "\"base\":\"${jsonEscape(base)}\"," +
                    "\"target\":\"${jsonEscape(targetDec)}\"," +
                    "\"searchLinks\":[${searchLinks.joinToString(",")}]," +
                    "\"seriesOrSeasonLinks\":[${seriesOrSeasonLinks.joinToString(",")}]," +
                    "\"seasonAndEpElements\":[${seasonAndEpElements.joinToString(",")}]," +
                    "\"scriptHints\":[${scriptHints.joinToString(",")}]" +
                    "}",
                ContentType.Application.Json
            )
        } catch (e: Exception) {
            call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/debug-qisat") {
        val name = call.request.queryParameters["name"] ?: "شراب التوت"
        try {
            val bases = qisatBases()
            val mainUrl = bases.firstOrNull() ?: resolveQisatBase()
            val searchHtml = fetchHtml("$mainUrl/?s=${urlEncode(name)}", mainUrl)
            val target = pickBestMatchUrl(name, posterSearchCandidates(Jsoup.parse(searchHtml, mainUrl), mainUrl))
            if (target == null) { call.respondText("{\"error\":\"NO_TARGET\"}", ContentType.Application.Json); return@get }
            val sDoc = Jsoup.parse(fetchHtml(target, mainUrl), target)
            val epUrl = sDoc.select("a[href*='/watch/episodes/'], a[href*='/episodes/'], a[href*='/episode/'], a[href*='/watch/']")
                .map { absUrl(target, it.attr("href")) }.distinct().firstOrNull { it != target && !it.contains("/tvshows/") }
            if (epUrl == null) { call.respondText("{\"error\":\"NO_EPISODE_LINK\"}", ContentType.Application.Json); return@get }

            val epResp = scrapeClient.get(epUrl) { header("User-Agent", UA); header("Referer", target) }
            val epHtml = epResp.bodyAsText()
            val epStatus = epResp.status.value
            val epDoc = Jsoup.parse(epHtml, epUrl)
            val seeUrl = if (epUrl.endsWith("/see/")) epUrl else epUrl.trimEnd('/') + "/see/"
            val seeHtml = runCatching { fetchHtml(seeUrl, epUrl) }.getOrNull().orEmpty()
            val seeDoc = Jsoup.parse(seeHtml, seeUrl)

            val dataAttrs = (epDoc.select("[data-post],[data-nume],[data-type]") + seeDoc.select("[data-post],[data-nume],[data-type]"))
                .map { it.outerHtml().take(220) }.take(15)
            val seeServers = seeDoc.select("a,button,li,div").filter { el ->
                val t = el.text().trim()
                t.contains("Vdesk", true) || t.contains("Cdnplus", true) || t.contains("Vidspeed", true) || t.contains("Anafast", true)
            }.take(8).map { it.outerHtml().take(220) }

            val themeEmbedBase = Regex("""cl_theme\s*=\s*\{\s*"embed"\s*:\s*"([^"]+)"""").find(epHtml)?.groupValues?.get(1)
                ?.replace("\\/", "/") ?: (mainUrl.trimEnd('/') + "/")
            val builtEmbeds = mutableListOf<String>()
            (epDoc.select("[data-post]") + seeDoc.select("[data-post]")).forEach { el ->
                val post = el.attr("data-post").trim(); val nume = el.attr("data-nume").trim()
                val type = el.attr("data-type").trim().lowercase()
                if (post.isNotEmpty() && nume.isNotEmpty()) {
                    val tail = if (type == "tv" || type == "serie" || type == "series") "2" else "1"
                    builtEmbeds.add(themeEmbedBase.trimEnd('/') + "/embed/" + nume + "/" + post + "/" + tail + "/")
                } else if (post.isNotEmpty()) builtEmbeds.add(themeEmbedBase.trimEnd('/') + "/embed/" + post + "/")
            }
            val probeUrl = builtEmbeds.firstOrNull() ?: seeUrl
            val embResp = runCatching { scrapeClient.get(probeUrl) { header("User-Agent", UA); header("Referer", epUrl) } }.getOrNull()
            val embStatus = embResp?.status?.value ?: -1
            val embHtml = embResp?.bodyAsText().orEmpty()
            val embIframes = Jsoup.parse(embHtml, probeUrl).select("iframe[src]").map { it.absUrl("src") }.take(8)

            call.respondText("{" +
                "\"activeBase\":\"${jsonEscape(mainUrl)}\"," +
                "\"allBases\":[" + bases.joinToString(",") { "\"${jsonEscape(it)}\"" } + "]," +
                "\"target\":\"${jsonEscape(target)}\"," +
                "\"epUrl\":\"${jsonEscape(epUrl)}\",\"epStatus\":$epStatus," +
                "\"seeUrl\":\"${jsonEscape(seeUrl)}\",\"seeLen\":${seeHtml.length}," +
                "\"themeEmbedBase\":\"${jsonEscape(themeEmbedBase)}\"," +
                "\"dataAttrs\":[" + dataAttrs.joinToString(",") { "\"${jsonEscape(it)}\"" } + "]," +
                "\"seeServers\":[" + seeServers.joinToString(",") { "\"${jsonEscape(it)}\"" } + "]," +
                "\"builtEmbeds\":[" + builtEmbeds.take(6).joinToString(",") { "\"${jsonEscape(it)}\"" } + "]," +
                "\"probeUrl\":\"${jsonEscape(probeUrl)}\",\"embStatus\":$embStatus,\"embLen\":${embHtml.length}," +
                "\"embIframes\":[" + embIframes.joinToString(",") { "\"${jsonEscape(it.take(140))}\"" } + "]," +
                "\"rawHead\":\"${jsonEscape(embHtml.take(1200))}\"" +
                "}", ContentType.Application.Json)
        } catch (e: Exception) {
            call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/debug-anslayer-match") {
        val name = call.request.queryParameters["name"].orEmpty()
        if (name.isBlank()) {
            call.respondText("{\"error\":\"MISSING_NAME\"}", ContentType.Application.Json)
            return@get
        }
        try {
            call.respondText(debugAnimeSlayerMatch(name), ContentType.Application.Json)
        } catch (e: Exception) {
            call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/debug-anslayer") {
        val name = call.request.queryParameters["name"] ?: "Naruto"
        val api = "https://anslayer.com/anime/public"
        try {
            val jsonParam = URLEncoder.encode("{\"list_type\":\"anime_list\",\"anime_name\":\"$name\",\"limit\":30}", "UTF-8")
            val searchResp = runCatching {
                httpClient.get("$api/animes/get-published-animes?json=$jsonParam") {
                    header("Client-Id", "android-app2")
                    header("Client-Secret", "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd")
                    header("Accept", "application/json")
                    header("User-Agent", UA)
                }
            }.getOrNull()
            val searchStatus = searchResp?.status?.value ?: -1
            val searchBody = searchResp?.bodyAsText().orEmpty()
            val ids = Regex(""""anime_id"\s*:\s*"?(\d+)"?""").findAll(searchBody).map { it.groupValues[1] }.take(3).toList()
                .ifEmpty { Regex(""""id"\s*:\s*"?(\d+)"?""").findAll(searchBody).map { it.groupValues[1] }.take(3).toList() }
            val names = Regex(""""anime_name"\s*:\s*"([^"]*)"""").findAll(searchBody).map { it.groupValues[1] }.take(3).toList()

            var detailsStatus = -1; var detailsLen = 0
            var epUrls = listOf<String>(); var serverNames = listOf<String>()
            var nParam: String? = null
            if (ids.isNotEmpty()) {
                val dResp = runCatching {
                    httpClient.get("$api/anime/get-anime-details?anime_id=${ids.first()}&fetch_episodes=Yes&more_info=Yes") {
                        header("Client-Id", "android-app2")
                        header("Client-Secret", "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd")
                        header("Accept", "application/json")
                        header("User-Agent", UA)
                    }
                }.getOrNull()
                detailsStatus = dResp?.status?.value ?: -1
                val detailsBody = dResp?.bodyAsText().orEmpty()
                detailsLen = detailsBody.length
                epUrls = Regex(""""episode_url"\s*:\s*"([^"]+)"""").findAll(detailsBody).map {
                    it.groupValues[1]
                        .replace("\\/", "/")
                        .replace("\\u0026", "&")
                        .replace("\\\\", "\\")
                }.take(6).toList()
                serverNames = Regex(""""episode_server_name"\s*:\s*"([^"]*)"""").findAll(detailsBody).map { it.groupValues[1] }.take(6).toList()
                val firstUrl = epUrls.firstOrNull()
                if (firstUrl != null) {
                    nParam = Regex("[?&]n=([^&]+)").find(firstUrl)?.groupValues?.get(1)
                    if (nParam == null) {
                        val f = Regex("[?&]f=([^&]+)").find(firstUrl)?.groupValues?.get(1)
                        val e = Regex("[?&]e=([^&]+)").find(firstUrl)?.groupValues?.get(1)
                        if (f != null && e != null) nParam = f + "\\" + e.substringBefore("|")
                    }
                }
            }

            var mirrorStatus = -1; var mirrorLen = 0; var mirrorUrl = ""; var mirrorHead = ""
            if (nParam != null) {
                for (u in listOf(
                    "https://anslayer.com/la/public/api/f2?n=$nParam",
                    "https://anslayer.com/la/public/api/f?n=$nParam",
                    "https://a-reslayer.com/la/public/api/f?n=$nParam",
                    "https://a-reslayer.com/la/public/api/f2?n=$nParam"
                )) {
                    val r = runCatching { httpClient.get(u) { header("User-Agent", UA) } }.getOrNull() ?: continue
                    val b = r.bodyAsText()
                    mirrorStatus = r.status.value; mirrorUrl = u; mirrorLen = b.length; mirrorHead = b.take(400)
                    if (b.isNotBlank() && b != "[]" && b != "null") break
                }
            }

            val seedResp = runCatching {
                httpClient.get("$api/google.php") {
                    header("Client-Id", "android-app2")
                    header("Client-Secret", "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd")
                    header("User-Agent", UA)
                }
            }.getOrNull()
            val seedStatus = seedResp?.status?.value ?: -1
            val seedBody = seedResp?.bodyAsText().orEmpty()

            call.respondText("{" +
                "\"searchStatus\":$searchStatus,\"searchLen\":${searchBody.length}," +
                "\"ids\":[" + ids.joinToString(",") + "]," +
                "\"names\":[" + names.joinToString(",") { "\"${jsonEscape(it.take(50))}\"" } + "]," +
                "\"detailsStatus\":$detailsStatus,\"detailsLen\":$detailsLen," +
                "\"serverNames\":[" + serverNames.joinToString(",") { "\"${jsonEscape(it)}\"" } + "]," +
                "\"epUrls\":[" + epUrls.joinToString(",") { "\"${jsonEscape(it.take(140))}\"" } + "]," +
                "\"nParam\":" + (if (nParam != null) "\"${jsonEscape(nParam.take(80))}\"" else "null") + "," +
                "\"mirrorUrl\":\"${jsonEscape(mirrorUrl)}\",\"mirrorStatus\":$mirrorStatus,\"mirrorLen\":$mirrorLen," +
                "\"mirrorHead\":\"${jsonEscape(mirrorHead)}\"," +
                "\"seedStatus\":$seedStatus,\"seedLen\":${seedBody.length}," +
                "\"seedHead\":\"${jsonEscape(seedBody.take(60))}\"" +
                "}", ContentType.Application.Json)
        } catch (e: Exception) {
            call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/debug-host") {
        val url = call.request.queryParameters["url"]
        if (url.isNullOrBlank()) { call.respondText("{\"error\":\"no url\"}", ContentType.Application.Json); return@get }
        try {
            val page = fetchHtml(url, url)
            val unpacked = unpackPacker(page) ?: page
            val block = Regex("var links=\\{([\\s\\S]*?)\\};").find(unpacked)?.groupValues?.get(1)
            fun lv(n: String) = block?.let { Regex("\"$n\":\"([^\"]*)\"").find(it)?.groupValues?.get(1) }
            val hls4 = lv("hls4"); val hls2 = lv("hls2"); val hls3 = lv("hls3")
            val fileM3u8 = Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").find(unpacked)?.groupValues?.get(1)
            val wurl = Regex("""wurl\s*=\s*["']([^"']+)["']""").find(unpacked)?.groupValues?.get(1)
            val anyM3u8 = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(unpacked)?.groupValues?.get(0)
            val json = "{" +
                "\"len\":${page.length}," +
                "\"hasPacker\":${unpackPacker(page) != null}," +
                "\"unpackedLen\":${unpacked.length}," +
                "\"hls4\":" + (if (hls4 != null) "\"${jsonEscape(hls4.take(120))}\"" else "null") + "," +
                "\"hls2\":" + (if (hls2 != null) "\"${jsonEscape(hls2.take(120))}\"" else "null") + "," +
                "\"hls3\":" + (if (hls3 != null) "\"${jsonEscape(hls3.take(120))}\"" else "null") + "," +
                "\"fileM3u8\":" + (if (fileM3u8 != null) "\"${jsonEscape(fileM3u8.take(120))}\"" else "null") + "," +
                "\"wurl\":" + (if (wurl != null) "\"${jsonEscape(wurl.take(120))}\"" else "null") + "," +
                "\"anyM3u8\":" + (if (anyM3u8 != null) "\"${jsonEscape(anyM3u8.take(120))}\"" else "null") + "," +
                "\"preview\":\"${jsonEscape(unpacked.take(250))}\"" +
                "}"
            call.respondText(json, ContentType.Application.Json)
        } catch (e: Exception) {
            call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/debug-anslayer-stream") {
        val name = call.request.queryParameters["name"] ?: "Boruto"
        val api = "https://anslayer.com/anime/public"
        val cid = "android-app2"; val csec = "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd"
        try {
            val jsonParam = URLEncoder.encode("{\"list_type\":\"anime_list\",\"anime_name\":\"$name\",\"limit\":30}", "UTF-8")
            val searchBody = runCatching {
                httpClient.get("$api/animes/get-published-animes?json=$jsonParam") {
                    header("Client-Id", cid); header("Client-Secret", csec)
                    header("Accept", "application/json"); header("User-Agent", UA)
                }.bodyAsText()
            }.getOrNull().orEmpty()
            val id = Regex(""""anime_id"\s*:\s*"?(\d+)"?""").find(searchBody)?.groupValues?.get(1)
            if (id == null) { call.respondText("{\"error\":\"NO_ID\",\"searchLen\":${searchBody.length}}", ContentType.Application.Json); return@get }
            val detailsBody = runCatching {
                httpClient.get("$api/anime/get-anime-details?anime_id=$id&fetch_episodes=Yes&more_info=Yes") {
                    header("Client-Id", cid); header("Client-Secret", csec)
                    header("Accept", "application/json"); header("User-Agent", UA)
                }.bodyAsText()
            }.getOrNull().orEmpty()
            val epPos = Regex(""""episode_number"\s*:\s*"?(\d+)"?""").findAll(detailsBody).map { it.range.first }.toList()
            val serverPos = Regex(""""episode_server_name"\s*:\s*"([^"]*)"""").findAll(detailsBody).map { it.range.first to it.groupValues[1] }.toList()
            val urlPos = Regex(""""episode_url"\s*:\s*"([^"]+)"""").findAll(detailsBody).map {
                it.range.first to it.groupValues[1].replace("\\/", "/").replace("\\u0026", "&").replace("\\\\", "\\")
            }.toList()
            val servers = serverPos.zip(urlPos).map { (sp, up) -> sp.first to (sp.second to up.second) }
            val firstEp = epPos.firstOrNull()?.let { pos ->
                val end = if (epPos.size > 1) epPos[1] else detailsBody.length
                servers.filter { it.first in pos until end }.map { it.second }
            }.orEmpty()
            val stages = mutableListOf<String>()
            stages.add("id=$id epServers=${firstEp.size}")
            stages.add("epKeys=" + Regex(""""([A-Za-z_]*(?:episode|Episode|number|num)[A-Za-z_]*)"\s*:""").findAll(detailsBody)
                .map { it.groupValues[1] }.distinct().take(15).joinToString("|"))
            stages.add("arrayKeys=" + Regex(""""([A-Za-z_]+)"\s*:\s*\[""").findAll(detailsBody)
                .map { it.groupValues[1] }.distinct().take(20).joinToString("|"))
            val idx = detailsBody.indexOf("episode_url")
            if (idx >= 0) stages.add("slice=" + detailsBody.substring(maxOf(0, idx - 300), minOf(detailsBody.length, idx + 400)).replace("\n", " "))
            for ((sName, sUrl) in firstEp.take(4)) {
                if (sName == "cdn" || sUrl.contains("vq.php") || sUrl.contains("v-qs.php")) {
                    val f = Regex("[?&]f=([^&]+)").find(sUrl)?.groupValues?.get(1)
                    val e = Regex("[?&]e=([^&]+)").find(sUrl)?.groupValues?.get(1)
                    val seed = runCatching {
                        httpClient.get("$api/google.php") { header("Client-Id", cid); header("Client-Secret", csec); header("User-Agent", UA) }.bodyAsText().trim()
                    }.getOrNull().orEmpty()
                    stages.add("A: f=${f?.take(30)} e=${e?.take(20)} seedLen=${seed.length} seed=${seed.take(20)}")
                    if (f != null && e != null && seed.isNotBlank()) {
                        val b64 = runCatching { ansEncryptToken(seed) }.getOrNull()
                        stages.add("A: encrypt=${if (b64 != null) "ok len=${b64.length}" else "FAIL"}")
                        if (b64 != null) {
                            val inf = "{\"a\":\"$b64\",\"b\":\"$seed\"}"
                            val resp = runCatching {
                                httpClient.post("$api/v-qs.php") {
                                    header("Client-Id", cid); header("Client-Secret", csec); header("User-Agent", UA)
                                    header("Content-Type", "application/x-www-form-urlencoded")
                                    setBody("f=" + urlEncode(f) + "&e=" + urlEncode(e) + "&inf=" + urlEncode(inf))
                                }
                            }.getOrNull()
                            val body = resp?.bodyAsText().orEmpty()
                            stages.add("A: vqs status=${resp?.status?.value} len=${body.length} head=${body.take(100).replace("\n", " ")}")
                            val dec = runCatching { ansDecryptStreams(body) }
                            stages.add("A: decrypt=${dec.getOrNull()?.size ?: ("FAIL " + (dec.exceptionOrNull()?.message ?: ""))} first=${dec.getOrNull()?.firstOrNull()?.take(120)}")
                        }
                    }
                } else {
                    val n = Regex("[?&]n=([^&]+)").find(sUrl)?.groupValues?.get(1)
                    stages.add("B: n=${n?.take(40)}")
                    if (n != null) {
                        for (mu in listOf(
                            "https://anslayer.com/la/public/api/f2?n=$n",
                            "https://anslayer.com/la/public/api/f?n=$n",
                            "https://a-reslayer.com/la/public/api/f?n=$n",
                            "https://a-reslayer.com/la/public/api/f2?n=$n"
                        )) {
                            val arr = runCatching { httpClient.get(mu) { header("User-Agent", UA) }.bodyAsText() }.getOrNull().orEmpty()
                            if (arr.isBlank() || arr == "[]") continue
                            val urls = Regex(""""(https?://[^"]+)"""").findAll(arr).map { it.groupValues[1].replace("\\/", "/") }.take(4).toList()
                            for (u in urls) {
                                val host = runCatching { URI(u).host }.getOrNull() ?: "?"
                                val page = runCatching { fetchHtml(u, mu) }.getOrNull()
                                val m3u8 = page?.let {
                                    Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(it)?.value
                                        ?: Regex("""file\s*:\s*["']([^"']+)["']""").find(it)?.groupValues?.get(1)
                                }
                                stages.add("B: $host len=${page?.length ?: -1} m3u8=${m3u8?.take(90) ?: "null"}")
                            }
                            break
                        }
                    }
                }
            }
            call.respondText("{\"stages\":[" + stages.joinToString(",") { "\"${jsonEscape(it.take(220))}\"" } + "]}", ContentType.Application.Json)
        } catch (e: Exception) {
            call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/test-topcinema") {
        val gateways = listOf(
            "https://topcinema.film",
            "https://web8.topcinema.cam",
            "https://topcinema.chat",
            "https://topcinema.plus",
            "https://topcima.online"
        )

        val probes = coroutineScope {
            gateways.map { g ->
                async {
                    try {
                        val resp = scrapeClient.get("$g/") {
                            header("User-Agent", UA)
                            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                            header("Accept-Language", "ar,en-US;q=0.7,en;q=0.3")
                            header("Referer", "$g/")
                        }
                        val status = resp.status.value
                        val finalUrl = resp.request.url.toString()
                        val body = resp.bodyAsText()
                        val challenge = isRealChallenge(body)
                        val hasItems = body.contains("Small--Box") || body.contains("Posts--List")
                        val json = "{\"gateway\":\"${jsonEscape(g)}\",\"status\":$status,\"finalUrl\":\"${jsonEscape(finalUrl)}\",\"len\":${body.length},\"challenge\":$challenge,\"hasItems\":$hasItems}"
                        Triple(status == 200 && !challenge, finalUrl, json)
                    } catch (e: Exception) {
                        val json = "{\"gateway\":\"${jsonEscape(g)}\",\"status\":-1,\"finalUrl\":\"\",\"len\":0,\"challenge\":false,\"hasItems\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}"
                        Triple(false, "", json)
                    }
                }
            }.awaitAll()
        }

        val firstSuccessUrl = probes.firstOrNull { it.first }?.second
        val activeBase = if (!firstSuccessUrl.isNullOrBlank()) {
            runCatching {
                val u = URI(firstSuccessUrl)
                val portPart = if (u.port != -1 && ((u.scheme == "http" && u.port != 80) || (u.scheme == "https" && u.port != 443))) ":${u.port}" else ""
                "${u.scheme}://${u.host}$portPart"
            }.getOrNull()
        } else null

        var wpJsonSearchJson = "null"
        var htmlSearchJson = "null"

        if (!activeBase.isNullOrBlank()) {
            wpJsonSearchJson = try {
                val wpResp = scrapeClient.get("$activeBase/wp-json/wp/v2/posts?search=Breaking%20Bad&per_page=3") {
                    header("User-Agent", UA)
                    header("Accept", "application/json,text/html,*/*;q=0.8")
                    header("Accept-Language", "ar,en-US;q=0.7,en;q=0.3")
                    header("Referer", "$activeBase/")
                }
                val wpBody = wpResp.bodyAsText()
                val startsWithBracket = wpBody.trim().startsWith("[")
                "{\"status\":${wpResp.status.value},\"len\":${wpBody.length},\"startsWithBracket\":$startsWithBracket}"
            } catch (e: Exception) {
                "{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}"
            }

            htmlSearchJson = try {
                val htmlResp = scrapeClient.get("$activeBase/search/?query=Breaking%20Bad&type=all") {
                    header("User-Agent", UA)
                    header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    header("Accept-Language", "ar,en-US;q=0.7,en;q=0.3")
                    header("Referer", "$activeBase/")
                }
                val htmlBody = htmlResp.bodyAsText()
                val itemsCount = Jsoup.parse(htmlBody, activeBase).select(".Posts--List .Small--Box").size
                "{\"status\":${htmlResp.status.value},\"len\":${htmlBody.length},\"itemsCount\":$itemsCount}"
            } catch (e: Exception) {
                "{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}"
            }
        }

        val gatewaysJson = probes.joinToString(",") { it.third }
        val activeBaseJson = if (activeBase != null) "\"${jsonEscape(activeBase)}\"" else "null"
        call.respondText(
            "{\"gateways\":[$gatewaysJson],\"activeBase\":$activeBaseJson,\"wpJsonSearch\":$wpJsonSearchJson,\"htmlSearch\":$htmlSearchJson}",
            ContentType.Application.Json
        )
    }

    get("/api/debug-topcinema") {
        val name = call.request.queryParameters["name"] ?: "Breaking Bad"
        val season = call.request.queryParameters["season"]?.toIntOrNull()
        val episode = call.request.queryParameters["episode"]?.toIntOrNull()
        try {
            call.respondText(debugTopCinema(name, season, episode), ContentType.Application.Json)
        } catch (e: Exception) {
            call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/topcinema") {
        val name = call.request.queryParameters["name"] ?: "Inception"
        val season = call.request.queryParameters["season"]?.toIntOrNull()
        val ep = call.request.queryParameters["episode"]?.toIntOrNull()
        val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
        val key = "topcinema|$name|s=${season ?: 1}|ep=${ep ?: 1}"
        try {
            val outcome = singleFlightResolve(
                key = key,
                statSource = "topcinema",
                refresh = refresh,
                failureJson = "{\"success\":false,\"error\":\"TOPCINEMA_NO_LINK\"}"
            ) {
                val r = semaphoreFor("topcinema").withPermit { resolveTopCinema(name, season, ep) }
                if (r == null) null else {
                    val kind = r["kind"] ?: "m3u8"
                    "{\"success\":true,\"source\":\"topcinema\",\"kind\":\"$kind\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}" to kind
                }
            }
            respondWithResolveHeaders(call, outcome)
        } catch (e: Exception) {
            call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/anslayer") {
        val name = call.request.queryParameters["name"] ?: "Naruto"
        val ep = call.request.queryParameters["episode"]?.toIntOrNull()
        val season = call.request.queryParameters["season"]?.toIntOrNull()
        val seasonCounts = call.request.queryParameters["counts"]
            ?.split(",")?.mapNotNull { it.trim().toIntOrNull() }?.filter { it > 0 }.orEmpty()
        val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
        val key = "anslayer|$name|s=${season ?: 1}|ep=${ep ?: 1}"
        try {
            val outcome = singleFlightResolve(
                key = key,
                statSource = "anslayer",
                refresh = refresh,
                failureJson = "{\"success\":false,\"error\":\"ANSLAYER_NO_LINK\"}"
            ) {
                val r = semaphoreFor("anslayer").withPermit { resolveAnimeSlayer(name, ep, season, seasonCounts) }
                if (r == null) null else {
                    val kind = r["kind"] ?: "video"
                    val altsJson = r["alts"]
                    val altsPart = if (!altsJson.isNullOrBlank() && altsJson != "[]") ",\"alts\":$altsJson" else ""
                    "{\"success\":true,\"source\":\"${r["source"]}\",\"kind\":\"$kind\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"$altsPart}" to kind
                }
            }
            respondWithResolveHeaders(call, outcome)
        } catch (e: Exception) { call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json) }
    }

    get("/api/qisat") {
        val name = call.request.queryParameters["name"] ?: "عثمان"
        val ep = call.request.queryParameters["episode"]?.toIntOrNull()
        val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
        val key = "qisat|$name|ep=${ep ?: 1}"
        try {
            val outcome = singleFlightResolve(
                key = key,
                statSource = "qisat",
                refresh = refresh,
                failureJson = "{\"success\":false,\"error\":\"QISAT_NO_LINK\"}"
            ) {
                val r = semaphoreFor("qisat").withPermit { resolveQisatTv(name, ep) }
                if (r == null) null else {
                    val kind = r["kind"] ?: "m3u8"
                    "{\"success\":true,\"source\":\"${r["source"]}\",\"kind\":\"$kind\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}" to kind
                }
            }
            respondWithResolveHeaders(call, outcome)
        } catch (e: Exception) { call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json) }
    }

    get("/api/anime") {
        val name = call.request.queryParameters["name"] ?: "Naruto"
        val ep = call.request.queryParameters["episode"]?.toIntOrNull()
        val season = call.request.queryParameters["season"]?.toIntOrNull()
        val seasonCounts = call.request.queryParameters["counts"]
            ?.split(",")?.mapNotNull { it.trim().toIntOrNull() }?.filter { it > 0 }.orEmpty()
        val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
        val key = "anime|$name|s=${season ?: 1}|ep=${ep ?: 1}"
        try {
            val outcome = singleFlightResolve(
                key = key,
                statSource = "anslayer",
                refresh = refresh,
                failureJson = "{\"success\":false,\"error\":\"ANIME_NO_LINK\"}"
            ) {
                val r = try { semaphoreFor("anslayer").withPermit { resolveAnimeSlayer(name, ep, season, seasonCounts) } } catch (_: Exception) { null }
                if (r == null) null else {
                    val kind = r["kind"] ?: "video"
                    val altsJson = r["alts"]
                    val altsPart = if (!altsJson.isNullOrBlank() && altsJson != "[]") ",\"alts\":$altsJson" else ""
                    "{\"success\":true,\"source\":\"${r["source"]}\",\"kind\":\"$kind\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"$altsPart}" to kind
                }
            }
            respondWithResolveHeaders(call, outcome)
        } catch (e: Exception) {
            call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/turkish") {
        val name = call.request.queryParameters["name"] ?: "عثمان"
        val season = call.request.queryParameters["season"]?.toIntOrNull()
        val ep = call.request.queryParameters["episode"]?.toIntOrNull()
        val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
        val key = "turkish|$name|s=${season ?: 1}|ep=${ep ?: 1}"
        try {
            val outcome = singleFlightResolve(
                key = key,
                statSource = "qisat",
                refresh = refresh,
                failureJson = "{\"success\":false,\"error\":\"TURKISH_NO_LINK\"}"
            ) {
                val qisatRes = runCatching { semaphoreFor("qisat").withPermit { resolveQisatTv(name, ep) } }.getOrNull()
                if (qisatRes != null) {
                    val kind = qisatRes["kind"] ?: "m3u8"
                    return@singleFlightResolve "{\"success\":true,\"source\":\"${qisatRes["source"]}\",\"kind\":\"$kind\",\"m3u8\":\"${jsonEscape(qisatRes["url"]!!)}\",\"referer\":\"${jsonEscape(qisatRes["referer"]!!)}\"}" to kind
                }

                val arabJson = runCatching { semaphoreFor("arabseed").withPermit { resolveArabSeedWatch(name, season, ep) } }.getOrNull()
                if (arabJson != null) {
                    return@singleFlightResolve arabJson to "play"
                }

                val topRes = runCatching { semaphoreFor("topcinema").withPermit { resolveTopCinema(name, season, ep) } }.getOrNull()
                if (topRes != null) {
                    val kind = topRes["kind"] ?: "m3u8"
                    return@singleFlightResolve "{\"success\":true,\"source\":\"topcinema\",\"kind\":\"$kind\",\"m3u8\":\"${jsonEscape(topRes["url"]!!)}\",\"referer\":\"${jsonEscape(topRes["referer"]!!)}\",\"altServers\":[]}" to kind
                }

                null
            }
            respondWithResolveHeaders(call, outcome)
        } catch (e: Exception) { call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json) }
    }

    get("/api/debug-search") {
        val name = call.request.queryParameters["name"] ?: "Inception"
        try {
            val base = resolveFinalBase()
            val searchUrl = "$base/?s=" + name.trim().replace(" ", "+")
            val (status, finalAndHtml) = arabSeedFetch(searchUrl, "$base/")
            val html = finalAndHtml.second
            val doc = Jsoup.parse(html, base)
            val allLinks = doc.select("a[href]").take(50).map { a ->
                val href = a.absUrl("href"); val txt = a.text().take(80); "$href | $txt"
            }
            val containsQuery = html.lowercase().contains(name.lowercase())
            val movieUrl = findMovieLink(doc, name, base)
            val json = "{" +
                "\"status\":$status," +
                "\"finalBase\":\"${jsonEscape(base)}\"," +
                "\"searchUrl\":\"${jsonEscape(searchUrl)}\"," +
                "\"htmlLen\":${html.length}," +
                "\"containsQuery\":$containsQuery," +
                "\"linksCount\":${allLinks.size}," +
                "\"sampleLinks\":[${allLinks.joinToString(",") { "\"${jsonEscape(it)}\"" }}]," +
                "\"foundMovie\":" + (if (movieUrl != null) "\"${jsonEscape(movieUrl)}\"" else "null") +
                "}"
            call.respondText(json, ContentType.Application.Json)
        } catch (e: Exception) {
            call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }

    get("/api/watch") {
        val name = call.request.queryParameters["name"] ?: "Inception"
        val force = call.request.queryParameters["source"]
        val ep = call.request.queryParameters["episode"]?.toIntOrNull()
        val season = call.request.queryParameters["season"]?.toIntOrNull()
        val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
        val cacheKey = (if (force == null) name else "$name@$force") + "|s=" + (season ?: 1) + "|ep=" + (ep ?: 1)
        val statSource = if (force == "topcinema") "topcinema" else "arabseed"
        var lastStage = if (force == "topcinema") "topcinema-base" else "search"

        try {
            val outcome = singleFlightResolve(
                key = cacheKey,
                statSource = statSource,
                refresh = refresh,
                failureJson = "{\"success\":false,\"error\":\"ALL_SOURCES_FAILED\"}"
            ) {
                val arabJson: String? = if (force == "topcinema") null else try {
                    semaphoreFor("arabseed").withPermit {
                        resolveArabSeedWatch(name, season, ep) { lastStage = it }
                    }
                } catch (_: Exception) { null }

                if (arabJson != null) {
                    arabJson to "play"
                } else if (force == "arabseed") {
                    null
                } else {
                    try {
                        lastStage = "topcinema-base"
                        semaphoreFor("topcinema").withPermit {
                            val r = resolveTopCinema(name, season, ep)
                            if (r == null) null else {
                                val kind = r["kind"] ?: "m3u8"
                                "{\"success\":true,\"source\":\"topcinema\",\"kind\":\"$kind\",\"m3u8\":\"" + jsonEscape(r["url"]!!) + "\",\"referer\":\"" + jsonEscape(r["referer"]!!) + "\",\"altServers\":[]}" to kind
                            }
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            val finalOutcome = if (!outcome.json.contains("\"success\":true") && !outcome.json.contains("\"stage\"")) {
                outcome.copy(json = "{\"success\":false,\"error\":\"ALL_SOURCES_FAILED\",\"stage\":\"${jsonEscape(lastStage)}\"}")
            } else {
                outcome
            }
            respondWithResolveHeaders(call, finalOutcome)
        } catch (e: Exception) {
            call.respondText(
                "{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\",\"stage\":\"${jsonEscape(lastStage)}\"}",
                ContentType.Application.Json
            )
        }
    }

    get("/api/stats") {
        val body = statsMap.entries.joinToString(",") { (src, st) ->
            "\"$src\":{\"hits\":${st.hits.get()},\"misses\":${st.misses.get()},\"negative\":${st.negative.get()},\"inflightWaits\":${st.inflightWaits.get()},\"refreshes\":${st.refreshes.get()}}"
        }
        call.respondText("{$body}", ContentType.Application.Json)
    }

    get("/api/extract") {
        val name = call.request.queryParameters["name"] ?: "Inception"
        try {
            val base = resolveFinalBase()
            val searchHtml = arabSeedGet("$base/?s=" + name.trim().replace(" ", "+"), "$base/")
            val movieUrl = findMovieLink(Jsoup.parse(searchHtml, base), name, base)
            if (movieUrl == null) { call.respondText("{\"step\":\"search\",\"error\":\"NO_MOVIE_LINK\",\"base\":\"$base\"}", ContentType.Application.Json); return@get }
            val movieHtml = arabSeedGet(movieUrl, "$base/")
            val watchUrl = Jsoup.parse(movieHtml, movieUrl).selectFirst("a.watch__btn")?.absUrl("href")
                ?: (movieUrl.trimEnd('/') + "/watch")
            val watchHtml = arabSeedGet(watchUrl, movieUrl)
            val watchDoc = Jsoup.parse(watchHtml, watchUrl)
            val playUrl = watchDoc.selectFirst("iframe#videoIframe")?.absUrl("src")
            if (playUrl == null) { call.respondText("{\"step\":\"watch\",\"error\":\"NO_IFRAME\"}", ContentType.Application.Json); return@get }
            val altServers = watchDoc.select("#watch li[data-link]").mapNotNull { it.attr("data-link").takeIf { s -> s.isNotBlank() } }
            val playHtml = fetchHtml(playUrl, watchUrl)
            val eUrl = Jsoup.parse(playHtml, playUrl).select("iframe[src]").map { it.absUrl("src") }.firstOrNull { it.contains("/e/") }
            if (eUrl == null) { call.respondText("{\"step\":\"play\",\"error\":\"NO_E_IFRAME\"}", ContentType.Application.Json); return@get }
            val eHtml = fetchHtml(eUrl, playUrl)
            val hex = Regex("""const\s+Mohix\s*=\s*"([0-9a-fA-F]+)"""").find(eHtml)?.groupValues?.get(1)
            if (hex == null) { call.respondText("{\"step\":\"e\",\"error\":\"NO_HEX\"}", ContentType.Application.Json); return@get }
            val m3u8 = hexToUrl(hex)
            val testResp = scrapeClient.get(m3u8) { header("Referer", "https://govid.live/") }
            val testBody = testResp.bodyAsText()
            val isPlaylist = testBody.trimStart().startsWith("#EXTM3U")
            val json = "{" +
                "\"success\":true," +
                "\"base\":\"${jsonEscape(base)}\"," +
                "\"m3u8\":\"${jsonEscape(m3u8)}\"," +
                "\"altServers\":[${altServers.joinToString(",") { "\"" + jsonEscape(it) + "\"" }}]," +
                "\"m3u8Test\":{\"code\":${testResp.status.value},\"isPlaylist\":$isPlaylist,\"preview\":\"${jsonEscape(testBody.take(150))}\"}" +
                "}"
            call.respondText(json, ContentType.Application.Json)
        } catch (e: Exception) {
            call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
        }
    }
}
