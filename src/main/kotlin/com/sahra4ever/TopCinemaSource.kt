package com.sahra4ever

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.IOException
import java.net.URI
import java.net.URLDecoder

val TOPCINEMA_GATEWAYS = listOf(
    "https://topcinema.film",
    "https://topcineema.com",
    "https://topcinema.fan",
    "https://web8.topcinema.cam",
    "https://topcinema.chat"
)

private const val TOPCINEMA_BASE_TTL_MS = 10L * 60L * 1000L

@Volatile private var cachedTopCinemaBase: String? = null
@Volatile private var cachedTopCinemaBaseTs: Long = 0L

private fun invalidateTopCinemaBase() {
    cachedTopCinemaBase = null
    cachedTopCinemaBaseTs = 0L
}

private data class TopCinemaSearchHit(
    val title: String,
    val url: String
)

private fun extractOrigin(url: String): String? = runCatching {
    val u = URI(url)
    val portPart = if (u.port != -1 && ((u.scheme == "http" && u.port != 80) || (u.scheme == "https" && u.port != 443))) {
        ":${u.port}"
    } else {
        ""
    }
    "${u.scheme}://${u.host}$portPart"
}.getOrNull()

private fun decodeTopCinemaEntities(raw: String): String {
    val unescaped = Parser.unescapeEntities(raw, false)
    return unescaped
        .replace("&#8211;", "–")
        .replace("&#038;", "&")
        .replace("&#8217;", "’")
        .trim()
}

private fun decodeUrlSafe(url: String): String =
    runCatching { URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)

private fun isTopCinemaSeriesHint(title: String, url: String): Boolean {
    val dec = decodeUrlSafe(url).lowercase()
    val t = title.lowercase()
    return dec.contains("/series/") || dec.contains("/مسلسل") ||
        dec.contains("/episodes/") || dec.contains("/الحلقة") ||
        t.contains("مسلسل") || t.contains("الموسم") || t.contains("الحلقة") || t.contains("season")
}

private fun isTopCinemaMovieHint(title: String, url: String): Boolean {
    val dec = decodeUrlSafe(url).lowercase()
    val t = title.lowercase()
    return dec.contains("/movies/") || dec.contains("/فيلم") || t.contains("فيلم")
}

private val TOPCINEMA_NOISE_REGEX = Regex(
    """(?:مشاهدة|فيلم|مسلسل|مترجم|مدبلج|اون لاين|كامل|جميع الحلقات|الموسم\s+\S+|الحلقة\s+\S+|انمي|تحميل|\b(?:19|20)\d{2}\b)"""
)

private fun cleanTopCinemaTitle(raw: String): String =
    TOPCINEMA_NOISE_REGEX.replace(raw, " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

private fun pickBestTopCinemaHit(
    query: String,
    hits: List<TopCinemaSearchHit>,
    isSeriesQuery: Boolean
): TopCinemaSearchHit? {
    if (hits.isEmpty()) return null
    val qNorm = normTitle(query)
    val qTokens = query.lowercase().split(Regex("\\s+")).map { normTitle(it) }.filter { it.length >= 2 }

    return hits.mapNotNull { hit ->
        val cNorm = normTitle(cleanTopCinemaTitle(hit.title))
        if (cNorm.isBlank() || hit.url.isBlank()) return@mapNotNull null

        var score = 0
        if (qNorm.isNotEmpty()) {
            when {
                cNorm == qNorm -> score += 200
                cNorm.startsWith(qNorm) -> score += 130
                cNorm.contains(qNorm) -> score += 100
                qNorm.contains(cNorm) && cNorm.length >= 4 -> score += 45
            }
        }
        if (qTokens.isNotEmpty()) {
            val matchedTokens = qTokens.count { cNorm.contains(it) }
            score += matchedTokens * 15
        }

        val seriesHint = isTopCinemaSeriesHint(hit.title, hit.url)
        val movieHint = isTopCinemaMovieHint(hit.title, hit.url)
        if (isSeriesQuery) {
            if (seriesHint) score += 35
            if (movieHint && !seriesHint) score -= 25
        } else {
            if (movieHint) score += 35
            if (seriesHint && !movieHint) score -= 25
        }

        hit to score
    }.maxByOrNull { it.second }?.first
}

private fun extractArabicOrdinalNumber(text: String): Int? {
    val norm = normalizeArabicDigits(text)
        .replace("أ", "ا")
        .replace("إ", "ا")
        .replace("آ", "ا")
        .lowercase()

    val ordinals = listOf(
        1 to listOf("الاول", "اول"),
        2 to listOf("الثاني", "ثاني"),
        3 to listOf("الثالث", "ثالث"),
        4 to listOf("الرابع", "رابع"),
        5 to listOf("الخامس", "خامس"),
        6 to listOf("السادس", "سادس"),
        7 to listOf("السابع", "سابع"),
        8 to listOf("الثامن", "ثامن"),
        9 to listOf("التاسع", "تاسع"),
        10 to listOf("العاشر", "عاشر"),
        11 to listOf("الحادي عشر"),
        12 to listOf("الثاني عشر"),
        13 to listOf("الثالث عشر"),
        14 to listOf("الرابع عشر"),
        15 to listOf("الخامس عشر")
    )
    for ((num, words) in ordinals.reversed()) {
        if (words.any { norm.contains(it) }) return num
    }

    Regex("""(?:الموسم|موسم|season|s)\s*[-:#]*\s*(\d+)""", RegexOption.IGNORE_CASE)
        .find(norm)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }

    return Regex("""\b(\d+)\b""").find(norm)?.groupValues?.get(1)?.toIntOrNull()
}

private fun extractEpisodeNumber(epEl: org.jsoup.nodes.Element, href: String): Int? {
    val epNumText = epEl.selectFirst(".epnum")?.text().orEmpty()
    if (epNumText.isNotBlank()) {
        val normEp = normalizeArabicDigits(epNumText)
        Regex("""(\d+)""").find(normEp)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
    }

    val textNorm = normalizeArabicDigits(epEl.text())
    Regex("""(?:الحلقة|حلقة|episode|ep)\s*[-:#]*\s*(\d+)""", RegexOption.IGNORE_CASE)
        .find(textNorm)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }

    val decHref = normalizeArabicDigits(decodeUrlSafe(href))
    Regex("""(?:الحلقة|حلقة|episode|ep)[-\s/]*(\d+)""", RegexOption.IGNORE_CASE)
        .find(decHref)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }

    return Regex("""\b(\d+)\b""").find(textNorm)?.groupValues?.get(1)?.toIntOrNull()
}

private fun unwrapTopCinemaEmbedUrl(raw: String, baseRef: String): String {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) return ""
    val decodedPlay = if (trimmed.contains("play.php", ignoreCase = true)) {
        val toParam = Regex("""[?&]to=([^&]+)""").find(trimmed)?.groupValues?.get(1)
        if (!toParam.isNullOrBlank()) {
            runCatching { URLDecoder.decode(toParam, "UTF-8") }.getOrDefault(trimmed)
        } else {
            trimmed
        }
    } else {
        trimmed
    }
    return absUrl(baseRef, decodedPlay)
}

private fun isIgnoredEmbedUrl(url: String): Boolean {
    if (url.isBlank()) return true
    val low = url.lowercase()
    return !low.startsWith("http") ||
        low.contains("youtube.com") ||
        low.contains("youtu.be") ||
        low.contains("google.com") ||
        low.contains("googletagmanager.com") ||
        low.contains("facebook.com")
}

private fun isNetworkOrBlockError(e: Throwable): Boolean {
    if (e is IOException) return true
    val msg = e.message.orEmpty().lowercase()
    return msg.contains("403") ||
        msg.contains("429") ||
        msg.contains("502") ||
        msg.contains("503") ||
        msg.contains("504") ||
        msg.contains("cloudflare") ||
        msg.contains("challenge") ||
        msg.contains("blocked") ||
        msg.contains("timeout") ||
        msg.contains("fetch failed") ||
        msg.contains("http ")
}

suspend fun resolveTopCinemaBase(): String {
    val now = System.currentTimeMillis()
    val cached = cachedTopCinemaBase
    if (!cached.isNullOrBlank() && now - cachedTopCinemaBaseTs < TOPCINEMA_BASE_TTL_MS) {
        return cached
    }

    val results = coroutineScope {
        TOPCINEMA_GATEWAYS.map { gateway ->
            async {
                runCatching {
                    val resp = scrapeClient.get("$gateway/") {
                        header("User-Agent", UA)
                        header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                        header("Accept-Language", "ar,en-US;q=0.7,en;q=0.3")
                        header("Referer", "$gateway/")
                    }
                    if (resp.status.value != 200) return@runCatching null
                    val body = resp.bodyAsText()
                    if (body.length < 5000 || isRealChallenge(body)) return@runCatching null
                    val finalUrl = resp.request.url.toString()
                    extractOrigin(finalUrl)
                }.getOrNull()
            }
        }.awaitAll()
    }

    val chosen = results.firstOrNull { !it.isNullOrBlank() }
        ?: throw IllegalStateException("TOPCINEMA_ALL_GATEWAYS_FAILED")

    cachedTopCinemaBase = chosen
    cachedTopCinemaBaseTs = System.currentTimeMillis()
    return chosen
}

private suspend fun searchTopCinemaWpJson(base: String, query: String): List<TopCinemaSearchHit> {
    val url = "$base/wp-json/wp/v2/posts?search=${urlEncode(query)}&per_page=30&_embed"
    val resp = scrapeClient.get(url) {
        header("User-Agent", UA)
        header("Accept", "application/json,text/plain,*/*")
        header("Accept-Language", "ar,en-US;q=0.7,en;q=0.3")
        header("Referer", "$base/")
    }
    val status = resp.status.value
    if (status == 403 || status == 429 || status >= 500) {
        throw IllegalStateException("HTTP $status @ $url")
    }
    if (status != 200) return emptyList()
    val body = resp.bodyAsText().trim()
    if (isRealChallenge(body)) {
        throw IllegalStateException("CLOUDFLARE challenge @ $url")
    }
    if (!body.startsWith("[")) return emptyList()

    val arr = Json.parseToJsonElement(body).jsonArray
    return arr.mapNotNull { el ->
        val obj = el.jsonObject
        val link = obj["link"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rawTitle = obj["title"]?.jsonObject?.get("rendered")?.jsonPrimitive?.contentOrNull.orEmpty()
        val title = decodeTopCinemaEntities(rawTitle)
        if (link.isBlank() || title.isBlank()) null else TopCinemaSearchHit(title, link)
    }
}

private fun parseTopCinemaHtmlHits(html: String, base: String): List<TopCinemaSearchHit> {
    val doc = Jsoup.parse(html, base)
    return doc.select(".Posts--List .Small--Box a, .GridItem a, article a").mapNotNull { a ->
        val href = a.absUrl("href").trim()
        val rawTitle = a.attr("title").ifBlank {
            a.selectFirst("h3, h2, .title, strong")?.text().orEmpty()
        }.ifBlank { a.text() }
        val title = decodeTopCinemaEntities(rawTitle)
        if (href.isBlank() || title.isBlank()) null else TopCinemaSearchHit(title, href)
    }.distinctBy { it.url }
}

private suspend fun searchTopCinemaHtml(base: String, query: String): List<TopCinemaSearchHit> {
    var primaryError: Throwable? = null
    val primaryHtml = try {
        fetchHtml("$base/search/?query=${urlEncode(query)}&type=all", "$base/")
    } catch (e: Throwable) {
        primaryError = e
        ""
    }
    val primaryHits = if (primaryHtml.isNotBlank()) parseTopCinemaHtmlHits(primaryHtml, base) else emptyList()
    if (primaryHits.isNotEmpty()) return primaryHits

    var fallbackError: Throwable? = null
    val fallbackHtml = try {
        fetchHtml("$base/?s=${urlEncode(query)}", "$base/")
    } catch (e: Throwable) {
        fallbackError = e
        ""
    }
    val fallbackHits = if (fallbackHtml.isNotBlank()) parseTopCinemaHtmlHits(fallbackHtml, base) else emptyList()
    if (fallbackHits.isNotEmpty()) return fallbackHits

    val err = fallbackError ?: primaryError
    if (err != null) throw err
    return emptyList()
}

private suspend fun navigateToEpisodePage(
    base: String,
    targetUrl: String,
    season: Int?,
    episode: Int
): String {
    var currentUrl = targetUrl
    var currentDoc = Jsoup.parse(fetchHtml(currentUrl, "$base/"), currentUrl)

    val decTarget = decodeUrlSafe(currentUrl).lowercase()
    if (decTarget.contains("/episodes/") || decTarget.contains("/الحلقة/")) {
        val breadcrumbSeries = currentDoc.select(".breadcrumbs a[href*='/series/'], .breadcrumbs a[href*='/مسلسل/']")
            .firstOrNull()?.absUrl("href")
            ?: currentDoc.select(".breadcrumbs a[href]").firstOrNull { a ->
                val dec = decodeUrlSafe(a.absUrl("href")).lowercase()
                dec.contains("/series/") || dec.contains("/مسلسل/")
            }?.absUrl("href")
        if (!breadcrumbSeries.isNullOrBlank() && breadcrumbSeries != currentUrl) {
            currentUrl = breadcrumbSeries
            currentDoc = Jsoup.parse(fetchHtml(currentUrl, targetUrl), currentUrl)
        }
    }

    val reqSeason = season ?: 1
    val seasonLinks = currentDoc.select("section.allseasonss .Small--Box.Season a")
    if (seasonLinks.isNotEmpty()) {
        val matchedSeasonUrl = seasonLinks.firstOrNull { a ->
            val sText = a.text().ifBlank { a.attr("title") }
            extractArabicOrdinalNumber(sText) == reqSeason ||
                extractArabicOrdinalNumber(decodeUrlSafe(a.absUrl("href"))) == reqSeason
        }?.absUrl("href")
            ?: if (reqSeason == 1) seasonLinks.firstOrNull()?.absUrl("href") else null

        if (!matchedSeasonUrl.isNullOrBlank() && matchedSeasonUrl != currentUrl) {
            val prevUrl = currentUrl
            currentUrl = matchedSeasonUrl
            currentDoc = Jsoup.parse(fetchHtml(currentUrl, prevUrl), currentUrl)
        }
    } else {
        val seasonLis = currentDoc.select(".seasonslist li[data-season]")
        if (seasonLis.isNotEmpty()) {
            val matchedLi = seasonLis.firstOrNull { li ->
                extractArabicOrdinalNumber(li.text()) == reqSeason ||
                    normalizeArabicDigits(li.attr("data-season")).toIntOrNull() == reqSeason
            } ?: seasonLis.firstOrNull()
            val seasonId = matchedLi?.attr("data-season").orEmpty()
            val postId = matchedLi?.attr("data-id").orEmpty()
                .ifBlank { currentDoc.selectFirst("[data-id]")?.attr("data-id").orEmpty() }
            if (seasonId.isNotBlank()) {
                val ajaxHtml = runCatching {
                    scrapeClient.post("$base/wp-content/themes/movies2023/Ajaxat/Single/Episodes.php") {
                        header("User-Agent", UA)
                        header("Referer", currentUrl)
                        header("X-Requested-With", "XMLHttpRequest")
                        header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                        setBody(if (postId.isNotBlank()) "id=$postId&season=$seasonId" else "season=$seasonId")
                    }.bodyAsText()
                }.getOrNull().orEmpty()
                if (ajaxHtml.isNotBlank()) {
                    val ajaxDoc = Jsoup.parse(ajaxHtml, currentUrl)
                    val epFromAjax = ajaxDoc.select(".allepcont .row > a, .EpisodesList .row a, .Small--Box a, a[href]")
                        .firstOrNull { a -> extractEpisodeNumber(a, a.absUrl("href")) == episode }
                        ?.absUrl("href")
                    if (!epFromAjax.isNullOrBlank()) return epFromAjax
                }
            }
        }
    }

    val epAnchors = currentDoc.select(".allepcont .row > a, .EpisodesList .row a, .Small--Box a")
    val matchedEpUrl = epAnchors.firstOrNull { a ->
        extractEpisodeNumber(a, a.absUrl("href")) == episode
    }?.absUrl("href")

    return matchedEpUrl ?: currentUrl
}

private suspend fun collectWatchEmbeds(
    base: String,
    epOrMovieUrl: String,
    watchUrl: String,
    watchDoc: Document
): Pair<Int, List<String>> {
    val embeds = LinkedHashSet<String>()

    // 1) Active iframe
    watchDoc.select(".player--iframe iframe, .WatchIframe iframe, .player-embed iframe").forEach { iframe ->
        val raw = iframe.attr("src").ifBlank { iframe.attr("data-src") }
        val resolved = unwrapTopCinemaEmbedUrl(raw, watchUrl)
        if (!isIgnoredEmbedUrl(resolved)) embeds.add(resolved)
    }

    // 2) Server list items via Ajaxat/Single/Server.php (max 8)
    val ajaxOrigin = extractOrigin(watchUrl) ?: base
    val serverItems = watchDoc.select("li.server--item, .watch--servers--list li").take(8)
    val pagePostId = watchDoc.selectFirst("[data-id], [data-post]")?.let {
        it.attr("data-id").ifBlank { it.attr("data-post") }
    }.orEmpty().ifBlank {
        Regex("""(?:post_id|postId|id)\s*[:=]\s*['"]?(\d+)""").find(watchDoc.html())?.groupValues?.get(1).orEmpty()
    }

    for ((idx, item) in serverItems.withIndex()) {
        val postId = item.attr("data-id").ifBlank { item.attr("data-post") }.ifBlank { pagePostId }
        val serverIndex = item.attr("data-i").ifBlank { item.attr("data-server") }.ifBlank { item.attr("data-index") }
            .ifBlank { idx.toString() }
        if (postId.isBlank()) continue

        val ajaxBody = runCatching {
            scrapeClient.post("$ajaxOrigin/wp-content/themes/movies2023/Ajaxat/Single/Server.php") {
                header("User-Agent", UA)
                header("Referer", watchUrl)
                header("X-Requested-With", "XMLHttpRequest")
                header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                setBody("id=$postId&i=$serverIndex")
            }.bodyAsText()
        }.getOrNull().orEmpty()

        if (ajaxBody.isNotBlank()) {
            val ajaxDoc = Jsoup.parse(ajaxBody, watchUrl)
            ajaxDoc.select("iframe[src], iframe[data-src]").forEach { iframe ->
                val raw = iframe.attr("src").ifBlank { iframe.attr("data-src") }
                val resolved = unwrapTopCinemaEmbedUrl(raw, watchUrl)
                if (!isIgnoredEmbedUrl(resolved)) embeds.add(resolved)
            }
        }
    }

    // 3) Fallback [data-watch], ul#watch > li, and general iframe[src]
    watchDoc.select("[data-watch]").forEach { el ->
        val resolved = unwrapTopCinemaEmbedUrl(el.attr("data-watch"), watchUrl)
        if (!isIgnoredEmbedUrl(resolved)) embeds.add(resolved)
    }
    watchDoc.select("ul#watch > li").forEach { li ->
        val raw = li.attr("data-link").ifBlank { li.attr("data-watch") }.ifBlank { li.attr("data-src") }
        val resolved = unwrapTopCinemaEmbedUrl(raw, watchUrl)
        if (!isIgnoredEmbedUrl(resolved)) embeds.add(resolved)
    }
    watchDoc.select("iframe[src]").forEach { iframe ->
        val resolved = unwrapTopCinemaEmbedUrl(iframe.attr("src"), watchUrl)
        if (!isIgnoredEmbedUrl(resolved)) embeds.add(resolved)
    }

    // 4) Fallback /download/ page if no watch embeds found
    if (embeds.isEmpty()) {
        val downloadUrl = epOrMovieUrl.trimEnd('/') + "/download/"
        val dlHtml = runCatching { fetchHtml(downloadUrl, epOrMovieUrl) }.getOrNull().orEmpty()
        if (dlHtml.isNotBlank()) {
            Jsoup.parse(dlHtml, downloadUrl).select("a.downloadsLink").forEach { a ->
                val resolved = unwrapTopCinemaEmbedUrl(a.absUrl("href"), downloadUrl)
                if (!isIgnoredEmbedUrl(resolved)) embeds.add(resolved)
            }
        }
    }

    return serverItems.size to embeds.toList()
}

private suspend fun resolveTopCinemaWithBase(
    base: String,
    query: String,
    season: Int? = null,
    episode: Int? = null
): Map<String, String>? {
    val isSeries = episode != null
    val qNorm = normTitle(query)

    val wpRes = runCatching { searchTopCinemaWpJson(base, query) }
    val wpHits = wpRes.getOrDefault(emptyList())
    val hasExactishWp = qNorm.isNotEmpty() && wpHits.any {
        normTitle(cleanTopCinemaTitle(it.title)).contains(qNorm)
    }
    val htmlRes = if (wpHits.isEmpty() || !hasExactishWp) {
        runCatching { searchTopCinemaHtml(base, query) }
    } else {
        Result.success(emptyList())
    }
    val htmlHits = htmlRes.getOrDefault(emptyList())

    if (wpRes.isFailure && htmlRes.isFailure) {
        throw (htmlRes.exceptionOrNull() ?: wpRes.exceptionOrNull()!!)
    }

    val hits = (wpHits + htmlHits).distinctBy { it.url }
    val best = pickBestTopCinemaHit(query, hits, isSeries) ?: return null

    val epOrMovieUrl = if (episode != null) {
        navigateToEpisodePage(base, best.url, season, episode)
    } else {
        best.url
    }

    val watchUrl = epOrMovieUrl.trimEnd('/') + "/watch/"
    val watchHtml = fetchHtml(watchUrl, epOrMovieUrl)
    val watchDoc = Jsoup.parse(watchHtml, watchUrl)

    val (_, embedUrls) = collectWatchEmbeds(base, epOrMovieUrl, watchUrl, watchDoc)
    for (embed in embedUrls) {
        val resolved = runCatching { resolveStaticHost(embed, watchUrl, "topcinema") }.getOrNull()
        if (resolved != null && !resolved["url"].isNullOrBlank()) {
            val kind = resolved["kind"] ?: "m3u8"
            val referer = resolved["referer"] ?: watchUrl
            return resultMap("topcinema", kind, resolved["url"]!!, referer)
        }
    }

    return null
}

suspend fun resolveTopCinema(
    query: String,
    season: Int? = null,
    episode: Int? = null
): Map<String, String>? {
    val firstBase = resolveTopCinemaBase()
    return try {
        resolveTopCinemaWithBase(firstBase, query, season, episode)
    } catch (e: Exception) {
        if (!isNetworkOrBlockError(e)) throw e
        invalidateTopCinemaBase()
        val freshBase = resolveTopCinemaBase()
        resolveTopCinemaWithBase(freshBase, query, season, episode)
    }
}

suspend fun debugTopCinema(
    query: String,
    season: Int? = null,
    episode: Int? = null
): String {
    val base = resolveTopCinemaBase()
    val isSeries = episode != null
    val qNorm = normTitle(query)

    val wpHits = runCatching { searchTopCinemaWpJson(base, query) }.getOrDefault(emptyList())
    val hasExactishWp = qNorm.isNotEmpty() && wpHits.any {
        normTitle(cleanTopCinemaTitle(it.title)).contains(qNorm)
    }
    val htmlHits = if (wpHits.isEmpty() || !hasExactishWp) {
        runCatching { searchTopCinemaHtml(base, query) }.getOrDefault(emptyList())
    } else {
        emptyList()
    }
    val hits = (wpHits + htmlHits).distinctBy { it.url }

    val searchMethod = when {
        wpHits.isNotEmpty() && htmlHits.isNotEmpty() -> "wp-json+html"
        wpHits.isNotEmpty() -> "wp-json"
        htmlHits.isNotEmpty() -> "html"
        else -> "none"
    }

    val best = pickBestTopCinemaHit(query, hits, isSeries)
    val targetUrl = best?.url

    var epUrl: String? = null
    var watchUrl: String? = null
    var serversCount = 0
    var embedUrls = emptyList<String>()
    var resolved: Map<String, String>? = null

    if (!targetUrl.isNullOrBlank()) {
        epUrl = if (episode != null) {
            runCatching { navigateToEpisodePage(base, targetUrl, season, episode) }.getOrNull() ?: targetUrl
        } else {
            targetUrl
        }
        watchUrl = epUrl.trimEnd('/') + "/watch/"
        val watchHtml = runCatching { fetchHtml(watchUrl, epUrl) }.getOrNull().orEmpty()
        if (watchHtml.isNotBlank()) {
            val watchDoc = Jsoup.parse(watchHtml, watchUrl)
            val collected = collectWatchEmbeds(base, epUrl, watchUrl, watchDoc)
            serversCount = collected.first
            embedUrls = collected.second
            for (embed in embedUrls) {
                val res = runCatching { resolveStaticHost(embed, watchUrl, "topcinema") }.getOrNull()
                if (res != null && !res["url"].isNullOrBlank()) {
                    resolved = resultMap("topcinema", res["kind"] ?: "m3u8", res["url"]!!, res["referer"] ?: watchUrl)
                    break
                }
            }
        }
    }

    val topHitsJson = hits.take(5).joinToString(",") { "\"${jsonEscape(it.title)}\"" }
    val embedUrlsJson = embedUrls.take(6).joinToString(",") { "\"${jsonEscape(it)}\"" }
    val resolvedJson = if (resolved != null) {
        "{" +
            "\"source\":\"${jsonEscape(resolved["source"].orEmpty())}\"," +
            "\"kind\":\"${jsonEscape(resolved["kind"].orEmpty())}\"," +
            "\"url\":\"${jsonEscape(resolved["url"].orEmpty())}\"," +
            "\"referer\":\"${jsonEscape(resolved["referer"].orEmpty())}\"" +
            "}"
    } else {
        "null"
    }

    return "{" +
        "\"base\":\"${jsonEscape(base)}\"," +
        "\"searchMethod\":\"$searchMethod\"," +
        "\"wpCount\":${wpHits.size}," +
        "\"htmlCount\":${htmlHits.size}," +
        "\"topHits\":[$topHitsJson]," +
        "\"targetUrl\":" + (if (targetUrl != null) "\"${jsonEscape(targetUrl)}\"" else "null") + "," +
        "\"epUrl\":" + (if (epUrl != null) "\"${jsonEscape(epUrl)}\"" else "null") + "," +
        "\"watchUrl\":" + (if (watchUrl != null) "\"${jsonEscape(watchUrl)}\"" else "null") + "," +
        "\"serversCount\":$serversCount," +
        "\"embedUrls\":[$embedUrlsJson]," +
        "\"resolved\":$resolvedJson" +
        "}"
}
