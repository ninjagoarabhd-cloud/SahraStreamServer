package com.sahra4ever

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URI
import java.net.URLDecoder

private val QISAT_GATEWAYS = listOf("https://qesset.com", "https://esheeeq.my", "https://3iskk.xyz")

private var cachedQisatBase: Pair<String, Long>? = null
suspend fun resolveQisatBase(): String {
    val now = System.currentTimeMillis()
    cachedQisatBase?.let { (b, ts) -> if (now - ts < 600_000) return b }
    val results = coroutineScope {
        QISAT_GATEWAYS.map { g ->
            async {
                try {
                    val resp = httpClient.get("$g/") { header("User-Agent", UA) }
                    if (resp.status.value != 200) return@async null
                    val body = resp.bodyAsText()
                    if (body.length < 5000 || isRealChallenge(body)) return@async null
                    try { URI(resp.request.url.toString()).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { g }
                } catch (_: Exception) { null }
            }
        }.awaitAll()
    }
    val host = results.firstOrNull { it != null } ?: throw IllegalStateException("QISAT_ALL_GATEWAYS_FAILED")
    cachedQisatBase = host to now
    return host
}

private var cachedQisatBases: Pair<List<String>, Long>? = null
suspend fun qisatBases(): List<String> {
    val now = System.currentTimeMillis()
    cachedQisatBases?.let { (b, ts) -> if (now - ts < 600_000) return b }
    val out = coroutineScope {
        QISAT_GATEWAYS.map { g ->
            async {
                try {
                    val resp = httpClient.get("$g/") { header("User-Agent", UA) }
                    if (resp.status.value != 200) return@async null
                    val body = resp.bodyAsText()
                    if (body.length < 5000 || isRealChallenge(body)) return@async null
                    try { URI(resp.request.url.toString()).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { g }
                } catch (_: Exception) { null }
            }
        }.awaitAll()
    }.filterNotNull().distinct()
    cachedQisatBases = out to now
    return out
}

fun pickBestMatchUrl(query: String, candidates: List<Pair<String, String>>): String? {
    if (candidates.isEmpty()) return null
    val target = normTitle(query)
    return candidates.firstOrNull { normTitle(it.first) == target }?.second
        ?: candidates.firstOrNull {
            val nt = normTitle(it.first)
            nt.contains(target) || target.contains(nt)
        }?.second
}

fun posterSearchCandidates(doc: Document, mainUrl: String): List<Pair<String, String>> {
    val bad = listOf("/category/", "/page/", "/tag/", "/genre/", "/year/", "/status/", "/studio/",
        "/season/", "/type/", "/country/", "/source/", "/version/", "/browse", "/home", "/login", "/register")
    return doc.select("a[href]").mapNotNull { a ->
        val href = absUrl(mainUrl, a.attr("href"))
        if (!href.startsWith("http")) return@mapNotNull null
        if (bad.any { href.contains(it) }) return@mapNotNull null
        val img = a.selectFirst("img")
        val title = img?.attr("alt")?.trim()?.ifEmpty { null }
            ?: a.selectFirst("h1,h2,h3,h4,.title,.anime-card-title,strong")?.text()?.trim()?.ifEmpty { null }
            ?: a.attr("title").trim().ifEmpty { null }
            ?: a.text().trim().ifEmpty { null }
            ?: return@mapNotNull null
        if (img == null && a.text().trim().length < 3) return@mapNotNull null
        title to href
    }.distinctBy { it.second }
}

private fun parseQisatServersJson(jsonArrayOrObj: String): List<Pair<String, String>> {
    val result = mutableListOf<Pair<String, String>>()
    for (m in Regex("""\{[^{}]*\}""").findAll(jsonArrayOrObj)) {
        val obj = m.value
        val name = Regex(""""name"\s*:\s*"([^"]*)"""").find(obj)?.groupValues?.get(1).orEmpty().trim()
        val id = Regex(""""id"\s*:\s*"([^"]*)"""").find(obj)?.groupValues?.get(1).orEmpty().trim()
        if (name.isNotBlank() && id.isNotBlank()) result.add(name to id)
    }
    return result
}

private suspend fun resolveQisatOnBase(mainUrl: String, query: String, episode: Int? = null): Map<String, String>? {
    var targetUrl = if (query.startsWith("http")) query else {
        val searchHtml = fetchHtml("$mainUrl/?s=${urlEncode(query)}", mainUrl)
        val searchDoc = Jsoup.parse(searchHtml, mainUrl)
        val all = posterSearchCandidates(searchDoc, mainUrl)
        val series = all.filter { it.second.contains("/series/") || it.second.contains("/episode/") || it.second.contains("/watch/episodes/") || it.second.contains("/watch/") }
        val candidates = series.ifEmpty { all }
        pickBestMatchUrl(query, candidates) ?: return null
    }
    var doc = Jsoup.parse(fetchHtml(targetUrl, mainUrl), targetUrl)
    val seriesLink = doc.selectFirst("div.singleSeries .info h2 a, a[href*='/series/'], a[href*='/tvshows/']")?.attr("href")
    if (!seriesLink.isNullOrBlank() && !targetUrl.contains("/series/") && !targetUrl.contains("/tvshows/")) {
        val fixed = absUrl(mainUrl, seriesLink)
        runCatching { doc = Jsoup.parse(fetchHtml(fixed, targetUrl), fixed); targetUrl = fixed }
    }

    fun extractEpAnchors(d: Document, currentTarget: String): List<Element> =
        d.select("a[href*='/watch/episodes/'], a[href*='/episodes/'], a[href*='/episode/'], a[href*='/watch/']").filter { a ->
            val h = absUrl(mainUrl, a.attr("href"))
            if (h == currentTarget || h.contains("/tvshows/") || h.contains("/series/") || h.contains("/movies/")) false
            else {
                val t = normalizeArabicDigits(a.text())
                val hd = normalizeArabicDigits(runCatching { URLDecoder.decode(a.attr("href"), "UTF-8") }.getOrDefault(a.attr("href")))
                t.contains("الحلقة") || hd.contains("الحلقة") || hd.contains("episode-") || hd.contains("-episode-") ||
                    Regex("""حلقة\s*\d+""").find(t) != null || Regex("""[-/](\d{1,4})/?$""").find(hd) != null
            }
        }

    fun findEpTarget(anchors: List<Element>): String? {
        if (episode == null) return null
        return anchors.map { a ->
            val hd = normalizeArabicDigits(runCatching { URLDecoder.decode(a.attr("href"), "UTF-8") }.getOrDefault(a.attr("href")))
            val txt = normalizeArabicDigits(a.text())
            val num = Regex("""(?:الحلقة|حلقة|episode|ep)[-\s]*(\d+)""", RegexOption.IGNORE_CASE).find(hd)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""(?:الحلقة|حلقة|episode|ep)[-\s]*(\d+)""", RegexOption.IGNORE_CASE).find(txt)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""[-/](\d{1,4})/?$""").find(hd)?.groupValues?.get(1)?.toIntOrNull()
            num to absUrl(mainUrl, a.attr("href"))
        }.firstOrNull { it.first == episode }?.second
    }

    var epAnchors = extractEpAnchors(doc, targetUrl)
    var epTarget = findEpTarget(epAnchors)
    if (episode != null && epTarget == null && !targetUrl.contains("/series/")) {
        val fallbackSeriesLink = doc.selectFirst("div.singleSeries .info h2 a, a[href*='/series/'], a[href*='/tvshows/']")?.attr("href")
        if (!fallbackSeriesLink.isNullOrBlank()) {
            val fixed = absUrl(mainUrl, fallbackSeriesLink)
            if (fixed != targetUrl) {
                runCatching {
                    doc = Jsoup.parse(fetchHtml(fixed, targetUrl), fixed)
                    targetUrl = fixed
                    epAnchors = extractEpAnchors(doc, targetUrl)
                    epTarget = findEpTarget(epAnchors)
                }
            }
        }
    }

    val isSeries = epAnchors.isNotEmpty() ||
        doc.select("article.postEp, div.postEp, a.ep-item").isNotEmpty() ||
        targetUrl.contains("/series/") || targetUrl.contains("/yeni-show/") || targetUrl.contains("/tvshows/")
    val episodeUrl = if (isSeries) {
        epTarget ?: epAnchors.map { absUrl(mainUrl, it.attr("href")) }.distinct().firstOrNull()
            ?: doc.select("article.postEp a, div.postEp a, a.ep-item").mapNotNull { a ->
                val epHref = absUrl(mainUrl, a.attr("href"))
                if (epHref.isBlank()) return@mapNotNull null
                val epName = (a.selectFirst(".title")?.text()?.trim() ?: a.attr("title").trim())
                val epNum = a.selectFirst(".episodeNum span:last-child")?.text()?.let { normalizeArabicDigits(it) }?.toIntOrNull()
                    ?: Regex("""(?:^|\s)(?:episode|ep|حلقة|الحلقة)\s*(\d+)(?:\s|$)""", RegexOption.IGNORE_CASE)
                        .find(normalizeArabicDigits(epName))?.groupValues?.get(1)?.toIntOrNull()
                epNum to epHref
            }.distinctBy { it.second }.sortedBy { it.first ?: Int.MAX_VALUE }.firstOrNull()?.second
            ?: targetUrl
    } else targetUrl

    val seeUrl = if (episodeUrl.endsWith("/see/")) episodeUrl else episodeUrl.trimEnd('/') + "/see/"
    val (epHtmlRaw, seeHtml) = coroutineScope {
        val epDef = async { runCatching { fetchHtml(episodeUrl, targetUrl) }.getOrNull().orEmpty() }
        val seeDef = if (seeUrl != episodeUrl) async { runCatching { fetchHtml(seeUrl, episodeUrl) }.getOrNull().orEmpty() } else null
        val epRes = epDef.await()
        val seeRes = seeDef?.await() ?: epRes
        epRes to seeRes
    }
    val epDoc = Jsoup.parse(epHtmlRaw, episodeUrl)
    val seeDoc = Jsoup.parse(seeHtml, seeUrl)
    val minePages = listOf(epDoc to episodeUrl, seeDoc to seeUrl)
    val trustedHosts = listOf("cdnplus", "streamwish", "streamruby", "streamhg", "vidoba", "vidspeed", "anafast")

    for ((pg, pgUrl) in minePages) {
        val pageHtml = if (pgUrl == seeUrl) seeHtml else epHtmlRaw
        if (pageHtml.isBlank()) continue
        val themeEmbedBase = Regex("""cl_theme\s*=\s*\{\s*"embed"\s*:\s*"([^"]+)"""").find(pageHtml)?.groupValues?.get(1)
            ?.replace("\\/", "/") ?: (mainUrl.trimEnd('/') + "/")
        val cands = mutableListOf<String>()
        pg.select("ul.serversList li").forEach { el ->
            el.selectFirst("noscript")?.html()?.takeIf { it.isNotBlank() }?.let { noscriptHtml ->
                val nDoc = Jsoup.parse(noscriptHtml, pgUrl)
                nDoc.select("iframe[src]").forEach { f ->
                    val s = absUrl(pgUrl, f.attr("src"))
                    if (s.startsWith("http")) cands.add(s)
                }
            }
            val dataSrc = Parser.unescapeEntities(el.attr("data-src"), false).trim()
            if (dataSrc.startsWith("http")) cands.add(dataSrc)
        }
        pg.select("[data-post]").forEach { el ->
            val post = el.attr("data-post").trim(); val nume = el.attr("data-nume").trim()
            val type = el.attr("data-type").trim().lowercase()
            val tail = if (type == "tv" || type == "serie" || type == "series") "2" else "1"
            if (post.isNotEmpty() && nume.isNotEmpty()) {
                cands.add(themeEmbedBase.trimEnd('/') + "/embed/" + nume + "/" + post + "/" + tail + "/")
                cands.add(themeEmbedBase.trimEnd('/') + "/embed/" + post + "/" + nume + "/" + tail + "/")
            } else if (post.isNotEmpty()) cands.add(themeEmbedBase.trimEnd('/') + "/embed/" + post + "/")
        }
        pg.select("iframe[src]").forEach { f -> val s = f.absUrl("src"); if (s.startsWith("http")) cands.add(s) }
        pg.select("[data-src],[data-embed],[data-link],[data-watch],[data-server]").forEach { el ->
            listOf(
                Parser.unescapeEntities(el.attr("data-src"), false),
                el.attr("data-embed"),
                el.attr("data-link"),
                el.attr("data-watch"),
                el.attr("data-server")
            ).forEach { v -> if (v.trim().startsWith("http")) cands.add(v.trim()) }
        }
        Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").findAll(pageHtml).take(3).forEach { cands.add(it.value) }
        val sortedCands = cands.distinct().sortedBy { url ->
            val u = url.lowercase()
            when {
                trustedHosts.any { u.contains(it) } -> 0
                u.contains("vdesk") -> 2
                else -> 1
            }
        }
        val parallelTrusted = sortedCands.filter { url ->
            val u = url.lowercase()
            trustedHosts.any { u.contains(it) }
        }.take(3)
        if (parallelTrusted.isNotEmpty()) {
            val parallelHits = coroutineScope {
                parallelTrusted.map { c ->
                    async { runCatching { resolveStaticHost(c, pgUrl, "qisat") }.getOrNull() }
                }.awaitAll()
            }
            parallelHits.firstOrNull { it != null }?.let { return it }
        }
        val parallelSet = parallelTrusted.toSet()
        for (c in sortedCands) {
            if (c in parallelSet) continue
            resolveStaticHost(c, pgUrl, "qisat")?.let { return it }
        }
        for (c in sortedCands.take(8)) {
            runCatching {
                val html = fetchHtml(c, pgUrl)
                if (!isRealChallenge(html) && html.length > 200) {
                    val d2 = Jsoup.parse(html, c)
                    val inner = mutableListOf<String>()
                    d2.select("iframe[src]").forEach { f -> val s = f.absUrl("src"); if (s.startsWith("http")) inner.add(s) }
                    d2.select("[data-src],[data-embed],[data-link]").forEach { el ->
                        listOf(el.attr("data-src"), el.attr("data-embed"), el.attr("data-link"))
                            .forEach { v -> if (v.trim().startsWith("http")) inner.add(v.trim()) }
                    }
                    Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(html)?.value?.let { inner.add(it) }
                    Regex("""https?://[^\s"'<>]+\.mp4[^\s"'<>]*""").find(html)?.value?.let { inner.add(it) }
                    for (i2 in inner.distinct()) resolveStaticHost(i2, c, "qisat")?.let { return it }
                }
            }
        }
    }

    val embedUrlFallback = Regex(""""embedUrl"\s*:\s*"([^"]+)"""").find(epHtmlRaw)?.groupValues?.get(1)
        ?: (episodeUrl.trimEnd('/') + "/embed/")
    runCatching {
        val embHtml = fetchHtml(embedUrlFallback, episodeUrl)
        if (!isRealChallenge(embHtml) && embHtml.length > 200) {
            val embDoc = Jsoup.parse(embHtml, embedUrlFallback)
            val embCand = mutableListOf<String>()
            embDoc.select("iframe[src]").forEach { f ->
                val s = f.absUrl("src")
                if (s.startsWith("http")) embCand.add(s)
            }
            embDoc.select("[data-watch],[data-src],[data-link],[data-server],[data-embed]").forEach { el ->
                listOf(el.attr("data-watch"), el.attr("data-src"), el.attr("data-link"), el.attr("data-server"), el.attr("data-embed"))
                    .forEach { v -> if (v.trim().startsWith("http")) embCand.add(v.trim()) }
            }
            Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(embHtml)?.value?.let { embCand.add(it) }
            for (c in embCand.distinct()) {
                resolveStaticHost(c, embedUrlFallback, "qisat")?.let { return it }
            }
        }
    }

    val mainHost = mainUrl.substringAfter("://").substringBefore("/")
    val embeds = mutableListOf<String>()
    epDoc.select("iframe[src]").forEach { f ->
        val s = f.absUrl("src")
        if (s.startsWith("http") && !s.contains(mainHost)) embeds.add(s)
    }
    epDoc.select("[data-watch],[data-src],[data-link],[data-server],[data-embed]").forEach { el ->
        listOf(el.attr("data-watch"), el.attr("data-src"), el.attr("data-link"), el.attr("data-server"), el.attr("data-embed"))
            .forEach { v -> if (v.trim().startsWith("http")) embeds.add(v.trim()) }
    }
    epDoc.select("a[href]").forEach { a ->
        val h = a.absUrl("href").lowercase()
        if (h.contains("/embed") || h.contains("/see") || h.contains("videoembed") || h.contains("turkvearab") || h.contains("arabveturk") ||
            h.contains("iplayerhls") || h.contains("cdnplus") || h.contains("streamwish") || h.contains("streamruby") ||
            h.contains("vdesk") || h.contains("vidspeed") || h.contains("anafast") ||
            h.contains("ok.ru") || h.contains("larhu")) embeds.add(a.absUrl("href"))
    }
    for (e in embeds.distinct()) {
        resolveStaticHost(e, episodeUrl, "qisat")?.let { return it }
    }

    epDoc.selectFirst("div.getEmbed iframe, iframe[src*='embed'], iframe[src*='video']")?.attr("src")?.let { ifr ->
        val fixed = absUrl(mainUrl, ifr)
        if (fixed.isNotBlank() && !fixed.contains("facebook") && !fixed.contains("twitter"))
            resolveStaticHost(fixed, episodeUrl, "qisat")?.let { return it }
    }
    val servers = mutableListOf<Pair<String, String>>()
    epDoc.select("ul.serversList li").forEach { li ->
        val name = li.attr("data-name").trim(); val id = li.attr("data-server").trim()
        if (name.isNotBlank()) {
            if (id.isNotBlank()) servers.add(name to id)
            else li.selectFirst("code a")?.attr("href")?.trim()?.takeIf { it.isNotBlank() }?.let {
                return resultMap("qisat", "video", absUrl(mainUrl, it), episodeUrl)
            }
        }
    }
    val rawPlayerUrl = epDoc.selectFirst("iframe[src*='qesen.net/watch'], iframe[src*='qesset.com/watch']")?.attr("src")
        ?: epDoc.selectFirst("a.watch-btn")?.attr("href")
        ?: epDoc.selectFirst("a.fullscreen-clickable")?.attr("href")
        ?: epDoc.selectFirst("a[href*='post=']")?.attr("href")
    val playerUrl = rawPlayerUrl?.let { absUrl(mainUrl, it) }
    if (servers.isEmpty() && playerUrl != null) {
        Regex("post=([^&]+)").find(playerUrl)?.groupValues?.get(1)?.let { decodeB64Safe(it) }?.let { servers.addAll(parseQisatServersJson(it)) }
    }
    if (servers.isEmpty() && playerUrl != null) {
        val respHtml = runCatching { fetchHtml(playerUrl, episodeUrl) }.getOrNull().orEmpty()
        if (respHtml.isNotBlank()) {
            val pDoc = Jsoup.parse(respHtml, playerUrl)
            pDoc.selectFirst("div.getEmbed iframe")?.attr("src")?.let { ifr ->
                resolveStaticHost(absUrl(playerUrl, ifr), playerUrl, "qisat")?.let { return it }
            }
            pDoc.select("ul.serversList li").forEach { li ->
                val name = li.attr("data-name").trim(); val id = li.attr("data-server").trim()
                if (name.isNotBlank()) {
                    if (id.isNotBlank()) servers.add(name to id)
                    else li.selectFirst("code a")?.attr("href")?.trim()?.takeIf { it.isNotBlank() }?.let {
                        return resultMap("qisat", "video", absUrl(playerUrl, it), playerUrl)
                    }
                }
            }
            if (servers.isEmpty()) Regex("""var\s+servers\s*=\s*(\[.*?\])""").find(respHtml)?.groupValues?.get(1)?.let { servers.addAll(parseQisatServersJson(it)) }
        }
    }
    val refererForEmbed = playerUrl ?: episodeUrl
    for ((rawName, serverId) in servers) {
        val sName = rawName.lowercase()
        val mappedUrl: String? = when {
            sName.contains("arab") || sName.contains("المشغل الأول") -> "https://v.turkvearab.com/embed-$serverId.html"
            sName.contains("estream") || sName.contains("turk") || sName.contains("المشغل الثاني") -> "https://arabveturk.com/embed-$serverId.html"
            sName.contains("ok") || sName.contains("المشغل الرابع") -> "https://ok.ru/videoembed/$serverId"
            sName.contains("pro") || sName.contains("المشغل الخامس") -> "https://w.larhu.website/play.php?id=$serverId"
            sName.contains("red") || sName.contains("المشغل السادس") -> "https://iplayerhls.com/e/$serverId"
            sName.contains("express") || sName.contains("المشغل الثالث") -> serverId
            serverId.startsWith("http") -> serverId
            else -> null
        }
        if (!mappedUrl.isNullOrBlank()) resolveStaticHost(mappedUrl, refererForEmbed, "qisat")?.let { return it }
    }
    return null
}

suspend fun resolveQisatTv(query: String, episode: Int? = null): Map<String, String>? {
    for (base in qisatBases()) {
        runCatching { resolveQisatOnBase(base, query, episode) }.getOrNull()?.let { return it }
    }
    return null
}
