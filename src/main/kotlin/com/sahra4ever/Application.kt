package com.sahra4ever

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private const val UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

private val ARABSEED_DOMAINS = listOf("https://arabseed.trade")
private var BASE = ARABSEED_DOMAINS.first()

private val EGYDEAD_GATEWAYS = listOf("https://tv10.egydead.live")

private val MYCIMA_GATEWAYS = listOf(
    "https://mycima.gdn",
    "https://mycima.agency",
    "https://mycima.study",
    "https://mycima.house"
)

// ✅ مخزن كوكيز مشترك بين العميلين (جلسة Laravel تُحفظ وتُرسل تلقائياً)
private val sharedCookieStorage = AcceptAllCookiesStorage()

private val httpClient = HttpClient(OkHttp) {
    engine {
        config {
            followRedirects(true)
            retryOnConnectionFailure(true)
            connectTimeout(15, TimeUnit.SECONDS)
            readTimeout(40, TimeUnit.SECONDS)
            writeTimeout(20, TimeUnit.SECONDS)
        }
    }
    install(DefaultRequest) {
        header(HttpHeaders.UserAgent, UA)
        header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9,ar;q=0.8")
    }
    install(HttpCookies) { storage = sharedCookieStorage }
}

// ✅ عميل بدون متابعة redirects (لالتقاط Location من gate) — يشارك نفس الكوكيز
private val noRedirectHttpClient = HttpClient(OkHttp) {
    engine {
        config {
            followRedirects(false)
            followSslRedirects(false)
            retryOnConnectionFailure(true)
            connectTimeout(15, TimeUnit.SECONDS)
            readTimeout(40, TimeUnit.SECONDS)
            writeTimeout(20, TimeUnit.SECONDS)
        }
    }
    install(DefaultRequest) {
        header(HttpHeaders.UserAgent, UA)
        header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9,ar;q=0.8")
    }
    install(HttpCookies) { storage = sharedCookieStorage }
}

private fun jsonEscape(s: String): String {
    val sb = StringBuilder()
    for (c in s) when (c) {
        '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\")
        '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t")
        else -> sb.append(c)
    }
    return sb.toString()
}

private fun isRealChallenge(body: String): Boolean {
    val low = body.lowercase()
    return low.contains("cf-chl-c") || low.contains("challenge-form") ||
        low.contains("just a moment") ||
        (low.contains("challenge-platform/scripts/jsd/main.js") && body.length < 3000) ||
        (low.contains("__cf\$cv\$params") && body.length < 3000) ||
        (low.contains("checking your browser") && body.length < 20000)
}

private fun normTitle(s: String): String =
    s.lowercase().replace(Regex("[^a-z0-9\\u0600-\\u06FF]"), "")

private var cachedFinalBase: Pair<String, Long>? = null
private val BASE_LOCK = Any()

private suspend fun resolveFinalBase(): String {
    val now = System.currentTimeMillis()
    cachedFinalBase?.let { (base, ts) -> if (now - ts < 600_000) return base }
    synchronized(BASE_LOCK) {
        cachedFinalBase?.let { (base, ts) -> if (now - ts < 600_000) return base }
    }
    val resp = httpClient.get("$BASE/")
    val finalUrl = resp.request.url.toString()
    var host = try { URI(finalUrl).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { BASE }
    val body = resp.bodyAsText()
    if (isRealChallenge(body)) {
        throw IllegalStateException("CLOUDFLARE on final base $host")
    }
    val doc = Jsoup.parse(body, host)
    val counts = mutableMapOf<String, Int>()
    doc.select("a[href]").forEach { a ->
        val href = a.absUrl("href")
        if (href.startsWith("http")) {
            val h = try { URI(href).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { null }
            if (h != null) counts[h] = (counts[h] ?: 0) + 1
        }
    }
    val top = counts.maxByOrNull { it.value }?.key
    if (top != null && top != host && (counts[top] ?: 0) >= 5) host = top
    synchronized(BASE_LOCK) { cachedFinalBase = host to now; BASE = host }
    return host
}

private var cachedEgyDeadBase: Pair<String, Long>? = null
private suspend fun resolveEgyDeadBase(): String {
    val now = System.currentTimeMillis()
    cachedEgyDeadBase?.let { (b, ts) -> if (now - ts < 600_000) return b }
    for (g in EGYDEAD_GATEWAYS) {
        try {
            val resp = httpClient.get("$g/")
            val finalUrl = resp.request.url.toString()
            var host = try { URI(finalUrl).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { g }
            val body = resp.bodyAsText()
            if (isRealChallenge(body)) continue
            if (body.length < 500) continue
            val doc = Jsoup.parse(body, host)
            val counts = mutableMapOf<String, Int>()
            doc.select("a[href]").forEach { a ->
                val href = a.absUrl("href")
                if (href.startsWith("http")) {
                    val h = try { URI(href).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { null }
                    if (h != null) counts[h] = (counts[h] ?: 0) + 1
                }
            }
            val top = counts.maxByOrNull { it.value }?.key
            if (top != null && top != host && (counts[top] ?: 0) >= 5) host = top
            cachedEgyDeadBase = host to now
            return host
        } catch (_: Exception) {}
    }
    throw IllegalStateException("EGYDEAD_ALL_GATEWAYS_FAILED")
}

private var cachedMyCimaBase: Pair<String, Long>? = null
private suspend fun resolveMyCimaBase(): String {
    val now = System.currentTimeMillis()
    cachedMyCimaBase?.let { (b, ts) -> if (now - ts < 600_000) return b }
    for (g in MYCIMA_GATEWAYS) {
        try {
            val resp = httpClient.get("$g/") {
                header("User-Agent", UA)
                header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            }
            if (resp.status.value != 200) continue
            val body = resp.bodyAsText()
            if (body.length < 5000) continue
            if (isRealChallenge(body)) continue
            val finalUrl = resp.request.url.toString()
            var host = try { URI(finalUrl).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { g }
            val doc = Jsoup.parse(body, host)
            val counts = mutableMapOf<String, Int>()
            doc.select("a[href]").forEach { a ->
                val href = a.absUrl("href")
                if (href.startsWith("http")) {
                    val h = try { URI(href).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { null }
                    if (h != null) counts[h] = (counts[h] ?: 0) + 1
                }
            }
            val top = counts.maxByOrNull { it.value }?.key
            if (top != null && top != host && (counts[top] ?: 0) >= 5) host = top
            cachedMyCimaBase = host to now
            return host
        } catch (_: Exception) {}
    }
    throw IllegalStateException("MYCIMA_ALL_GATEWAYS_FAILED")
}

private suspend fun fetchHtml(url: String, referer: String? = null): String {
    var last: Exception? = null
    for (i in 0 until 3) {
        try {
            val resp = httpClient.get(url) { if (referer != null) header("Referer", referer) }
            val body = resp.bodyAsText()
            if (isRealChallenge(body)) {
                throw IllegalStateException("CLOUDFLARE len=${body.length} @ $url")
            }
            return body
        } catch (e: Exception) {
            last = e
            kotlinx.coroutines.delay(700L * (i + 1))
        }
    }
    throw last ?: IllegalStateException("fetch failed @ $url")
}

private suspend fun postHtml(url: String, referer: String? = null): String {
    var last: Exception? = null
    for (i in 0 until 3) {
        try {
            val resp = httpClient.post(url) {
                if (referer != null) header("Referer", referer)
                header("Content-Type", "application/x-www-form-urlencoded")
                setBody("View=1")
            }
            val body = resp.bodyAsText()
            if (isRealChallenge(body)) {
                throw IllegalStateException("CLOUDFLARE len=${body.length} @ $url")
            }
            return body
        } catch (e: Exception) {
            last = e
            kotlinx.coroutines.delay(700L * (i + 1))
        }
    }
    throw last ?: IllegalStateException("post failed @ $url")
}

private fun findMovieLink(doc: Document, query: String, base: String): String? {
    val byText = doc.select("a[href]").firstOrNull { a ->
        val href = a.absUrl("href"); val txt = a.text()
        href.startsWith(base) && href.removePrefix(base).trim('/').isNotEmpty() &&
            !href.contains("/category/") && !href.contains("/home") &&
            !href.contains("/page/") && !href.contains("/tag/") &&
            txt.contains(query, ignoreCase = true)
    }?.absUrl("href")
    if (byText != null) return byText
    return doc.selectFirst(".BlockItem a, .post-item a, .BoxItem a, article a[href]")?.absUrl("href")
}

private fun hexToUrl(hex: String): String =
    hex.chunked(2).joinToString("") { it.toInt(16).toChar().toString() }

private const val PACKER_HEADER = "eval(function(p,a,c,k,e,d){while(c--)if(k[c])p=p.replace(new RegExp('\\\\b'+c.toString(a)+'\\\\b','g'),k[c]);return p}('"
private const val PACKER_SPLIT_END = "'.split('|'))"
private fun unpackPacker(html: String): String? {
    val start = html.indexOf(PACKER_HEADER); if (start < 0) return null
    val end = html.indexOf(PACKER_SPLIT_END, start); if (end < 0) return null
    val sepStart = html.lastIndexOf("',", end); if (sepStart < start) return null
    val sep = html.substring(sepStart + 2, end)
    val m = Regex("^(\\d+),(\\d+),'([\\s\\S]*)$").find(sep) ?: return null
    val a = m.groupValues[1].toInt(); val c = m.groupValues[2].toInt()
    val k = m.groupValues[3].split("|"); if (c > k.size) return null
    var p = html.substring(start + PACKER_HEADER.length, sepStart)
    for (i in c - 1 downTo 0) { val ki = k.getOrNull(i) ?: continue; if (ki.isEmpty()) continue; p = p.replace(Regex("\\b" + i.toString(a) + "\\b"), ki) }
    return p
}

private suspend fun resolveStreamWish(embedUrl: String): Pair<String, String>? = try {
    val page = fetchHtml(embedUrl, embedUrl)
    val unpacked = unpackPacker(page) ?: page
    val block = Regex("var links=\\{([\\s\\S]*?)\\};").find(unpacked)?.groupValues?.get(1)
    fun lv(n: String) = block?.let { Regex("\"$n\":\"([^\"]*)\"").find(it)?.groupValues?.get(1) }
    val raw = lv("hls4") ?: lv("hls2") ?: lv("hls3")
        ?: Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").find(unpacked)?.groupValues?.get(1)
    if (raw != null) {
        val url = if (raw.startsWith("http")) raw else "https://" + URI(embedUrl).host + raw
        url to embedUrl
    } else null
} catch (_: Exception) { null }

private suspend fun resolveStreamRuby(embedUrl: String): Pair<String, String>? = try {
    val page = fetchHtml(embedUrl, embedUrl)
    val unpacked = unpackPacker(page) ?: page
    val m3u8 = Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").find(unpacked)?.groupValues?.get(1)
        ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(unpacked)?.groupValues?.get(0)
    if (m3u8 != null) m3u8 to embedUrl else null
} catch (_: Exception) { null }

private val STREAMHG_DOMAINS = listOf("https://hanerix.com", "https://vibuxer.com", "https://hgplaycdn.com")
private val STREAMHG_EMBED_HOSTS = listOf(
    "hanerix.com", "vibuxer.com", "hgplaycdn.com",
    "hgcloud.to", "hglink.to", "streamwish.to", "streamwish.com", "streamwish.net",
    "strwish.com", "awish.pro", "dwish.pro", "mwish.pro"
)

private suspend fun resolveStreamHg(fileId: String, originalEmbed: String? = null): Pair<String, String>? {
    val urls = mutableListOf<String>()
    if (originalEmbed != null) urls.add(originalEmbed)
    STREAMHG_DOMAINS.forEach { urls.add("$it/e/$fileId") }
    for (u in urls) {
        try {
            val page = fetchHtml(u, u)
            val unpacked = unpackPacker(page) ?: page
            val block = Regex("var links=\\{([\\s\\S]*?)\\};").find(unpacked)?.groupValues?.get(1)
            fun lv(n: String) = block?.let { Regex("\"$n\":\"([^\"]*)\"").find(it)?.groupValues?.get(1) }
            val raw = lv("hls4") ?: lv("hls2") ?: lv("hls3")
                ?: Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").find(unpacked)?.groupValues?.get(1)
            if (raw != null) {
                val host = URI(u).let { "${it.scheme}://${it.host}" }
                val url = if (raw.startsWith("http")) raw else "$host$raw"
                return url to u
            }
        } catch (_: Exception) {}
    }
    return null
}

private suspend fun resolveMixDrop(embedUrl: String): Pair<String, String>? {
    return try {
        val page = fetchHtml(embedUrl, embedUrl)
        val unpacked = unpackPacker(page) ?: page
        val wurl = Regex("""wurl\s*=\s*["']([^"']+)["']""").find(unpacked)?.groupValues?.get(1) ?: return null
        val url = if (wurl.startsWith("//")) "https:$wurl" else wurl
        url to embedUrl
    } catch (_: Exception) { null }
}

private suspend fun resolveMegaMax(embedUrl: String): Pair<String, String>? {
    val pageUrl = embedUrl.replace("/download/", "/iframe/")
    return try {
        val html = fetchHtml(pageUrl, EGYDEAD_GATEWAYS.first())
        val version = Regex(""""version"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
        val rawComp = Regex(""""component"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1) ?: "files/mirror/video"
        val component = rawComp.replace("\\/", "/")
        val jsonText = if (!version.isNullOrEmpty()) {
            httpClient.get(pageUrl) {
                header("Referer", pageUrl)
                header("X-Requested-With", "XMLHttpRequest")
                header("X-Inertia", "true")
                header("X-Inertia-Version", version)
                header("X-Inertia-Partial-Component", component)
                header("X-Inertia-Partial-Data", "streams")
            }.bodyAsText()
        } else html
        val links = Regex(""""link"\s*:\s*"([^"]+)"""").findAll(jsonText)
            .map { it.groupValues[1].replace("\\/", "/") }.toList()
        for (raw in links) {
            val link = if (raw.startsWith("//")) "https:$raw" else raw
            val host = try { URI(link).host?.removePrefix("www.") ?: "" } catch (_: Exception) { "" }
            val r = when {
                host.contains("streamruby") || host.contains("stmruby") -> resolveStreamRuby(link)
                STREAMHG_EMBED_HOSTS.any { host.endsWith(it) } || link.contains("streamwish") -> {
                    val fid = link.substringAfterLast('/').substringBefore('?')
                    if (fid.isNotEmpty()) resolveStreamHg(fid, link) else null
                }
                else -> null
            }
            if (r != null) return r
        }
        null
    } catch (_: Exception) { null }
}

private suspend fun resolveEgyDead(query: String): Map<String, String>? {
    val base = resolveEgyDeadBase()
    val searchHtml = fetchHtml("$base/?s=" + query.trim().replace(" ", "+"), "$base/")
    val sdoc = Jsoup.parse(searchHtml, base)

    val movieUrl = sdoc.select("li.movieItem, div.BlockItem").mapNotNull { el ->
        val a = if (el.tagName() == "a") el else el.selectFirst("a") ?: return@mapNotNull null
        val href = a.absUrl("href")
        val title = a.selectFirst("h1, h2, h3, .BottomTitle")?.text() ?: a.attr("title")
        if (href.isEmpty() || href.contains("/category/") || href.contains("/page/") || href.contains("/tag/")) return@mapNotNull null
        if (title.contains(query, true) || href.contains(query.replace(" ", "-"), true)) href else null
    }.firstOrNull() ?: findMovieLink(sdoc, query, base) ?: return null

    val doc = try {
        val d = Jsoup.parse(postHtml(movieUrl, "$base/"), movieUrl)
        if (d.selectFirst("ul.serversList, div.ServersList, .donwload-servers-list, [data-link]") != null) d
        else Jsoup.parse(fetchHtml(movieUrl, "$base/"), movieUrl)
    } catch (_: Exception) {
        Jsoup.parse(fetchHtml(movieUrl, "$base/"), movieUrl)
    }

    val cand = mutableListOf<String>()
    doc.select("ul.serversList [data-link], div.ServersList [data-link], ul.serversList > li, div.ServersList li").forEach { el ->
        val u = el.attr("data-link").trim().ifEmpty { el.attr("href").trim() }
        if (u.isNotEmpty() && !u.startsWith("javascript")) cand.add(u)
    }
    doc.select(".donwload-servers-list > li a, ul.download a").forEach { el ->
        val u = el.attr("href").trim()
        if (u.isNotEmpty() && !u.startsWith("javascript") && !u.contains("egydead")) cand.add(u)
    }
    doc.select("iframe").forEach { ifr ->
        val s = ifr.attr("src").trim()
        if (s.isNotEmpty() && !s.contains("youtube") && !s.contains("google") && !s.contains("egydead") && !s.startsWith("javascript")) cand.add(s)
    }

    for (c in cand.distinct()) {
        val link = if (c.startsWith("//")) "https:$c" else c
        val host = try { URI(link).host?.removePrefix("www.") ?: "" } catch (_: Exception) { "" }
        val lower = link.lowercase()
        val r = when {
            lower.contains("/iframe/") || lower.contains("/download/") || lower.contains("megamax") -> resolveMegaMax(link)
            host.contains("mixdrop") -> resolveMixDrop(link)
            host.contains("streamruby") || host.contains("stmruby") -> resolveStreamRuby(link)
            STREAMHG_EMBED_HOSTS.any { host.endsWith(it) } || link.contains("streamwish") -> {
                val fid = link.substringAfterLast('/').substringBefore('?')
                if (fid.isNotEmpty()) resolveStreamHg(fid, link) else null
            }
            else -> null
        }
        if (r != null) return mapOf(
            "source" to "egydead",
            "kind" to (if (r.first.contains(".m3u8")) "m3u8" else "video"),
            "url" to r.first,
            "referer" to r.second
        )
    }
    return null
}

private fun decodeHexStr(hex: String): String = try {
    val sb = StringBuilder()
    for (i in 0 until hex.length step 2) {
        val byte = hex.substring(i, i + 2)
        sb.append(byte.toInt(16).toChar())
    }
    sb.toString()
} catch (_: Exception) { "" }

private fun decodeB64Safe(s: String): String? = try {
    String(Base64.getDecoder().decode(s))
} catch (_: Exception) { null }

private suspend fun resolvePackerM3u8(embedUrl: String): Pair<String, String>? = try {
    val page = fetchHtml(embedUrl, embedUrl)
    val unpacked = unpackPacker(page) ?: page
    val block = Regex("var links=\\{([\\s\\S]*?)\\};").find(unpacked)?.groupValues?.get(1)
    fun lv(n: String) = block?.let { Regex("\"$n\":\"([^\"]*)\"").find(it)?.groupValues?.get(1) }
    val cands = listOfNotNull(lv("hls2"), lv("hls4"), lv("hls3"), lv("hls1"))
    val abs = cands.firstOrNull { it.startsWith("http") && it.contains(".m3u8") }
    val rel = cands.firstOrNull { it.contains(".m3u8") }
    val raw = abs ?: rel
        ?: Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").find(unpacked)?.groupValues?.get(1)
    if (raw != null) {
        val url = if (raw.startsWith("http")) raw else "https://" + URI(embedUrl).host + raw
        url to embedUrl
    } else null
} catch (_: Exception) { null }

private suspend fun resolveMyCima(query: String): Map<String, String>? {
    val base = resolveMyCimaBase()
    val enc = URLEncoder.encode(query.trim(), "UTF-8")
    val rss = fetchHtml("$base/search/$enc/feed/", "$base/")
    val items = Regex("<item[^>]*>([\\s\\S]*?)</item>").findAll(rss).map { m ->
        val b = m.groupValues[1]
        val t = Regex("<title>([^<]*)</title>").find(b)?.groupValues?.get(1)?.trim() ?: ""
        val l = Regex("<link>([^<]*)</link>").find(b)?.groupValues?.get(1)?.trim() ?: ""
        t to l
    }.toList()
    val q = normTitle(query)
    val movie = items.firstOrNull { normTitle(it.first).contains(q) } ?: return null

    val movieHtml = fetchHtml(movie.second, "$base/")
    val mdoc = Jsoup.parse(movieHtml, movie.second)

    val cand = mutableListOf<String>()
    mdoc.select("[data-watch]").forEach { el ->
        val v = el.attr("data-watch").trim()
        val b64 = Regex("mycima(?:fsd|vsd|fs|vs)=([A-Za-z0-9+/=_-]+)").find(v)?.groupValues?.get(1)
        val dec = b64?.let { decodeB64Safe(it) }
        if (dec != null && dec.startsWith("http")) cand.add(dec)
        else if (v.startsWith("http")) cand.add(v)
    }
    mdoc.select("[data-link],[data-src]").forEach { el ->
        val v = (el.attr("data-link") + el.attr("data-src")).trim()
        if (v.startsWith("http")) cand.add(v)
    }
    mdoc.select("iframe[src]").forEach { f ->
        val s = f.absUrl("src")
        if (s.startsWith("http") && !s.contains(base)) cand.add(s)
    }

    for (c in cand.distinct()) {
        val r = resolvePackerM3u8(c) ?: resolveStreamWish(c) ?: resolveStreamRuby(c)
        if (r != null) return mapOf(
            "source" to "mycima",
            "kind" to "m3u8",
            "url" to r.first,
            "referer" to r.second
        )
    }
    return null
}

// ==================== مصادر الأنمي + التركي ====================

private val ANIME4UP_GATEWAYS = listOf("https://4i.nku67qv.shop", "https://w1.anime4up.rest", "https://anime4up.com", "https://anime4up.rest")
private val WITANIME_GATEWAYS = listOf("https://witanime.site")
private val QISAT_GATEWAYS = listOf("https://qesset.com", "https://esheeeq.my", "https://3iskk.xyz")

private var cachedAnime4upBase: Pair<String, Long>? = null
private suspend fun resolveAnime4upBase(): String {
    val now = System.currentTimeMillis()
    cachedAnime4upBase?.let { (b, ts) -> if (now - ts < 600_000) return b }
    for (g in ANIME4UP_GATEWAYS) {
        try {
            val resp = httpClient.get("$g/") { header("User-Agent", UA) }
            if (resp.status.value != 200) continue
            val body = resp.bodyAsText()
            if (body.length < 5000 || isRealChallenge(body)) continue
            val host = try { URI(resp.request.url.toString()).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { g }
            cachedAnime4upBase = host to now
            return host
        } catch (_: Exception) {}
    }
    throw IllegalStateException("ANIME4UP_ALL_GATEWAYS_FAILED")
}

private var cachedWitAnimeBase: Pair<String, Long>? = null
private suspend fun resolveWitAnimeBase(): String {
    val now = System.currentTimeMillis()
    cachedWitAnimeBase?.let { (b, ts) -> if (now - ts < 600_000) return b }
    for (g in WITANIME_GATEWAYS) {
        try {
            val resp = httpClient.get("$g/") { header("User-Agent", UA) }
            if (resp.status.value != 200) continue
            val body = resp.bodyAsText()
            if (body.length < 5000 || isRealChallenge(body)) continue
            val host = try { URI(resp.request.url.toString()).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { g }
            cachedWitAnimeBase = host to now
            return host
        } catch (_: Exception) {}
    }
    throw IllegalStateException("WITANIME_ALL_GATEWAYS_FAILED")
}

private var cachedQisatBase: Pair<String, Long>? = null
private suspend fun resolveQisatBase(): String {
    val now = System.currentTimeMillis()
    cachedQisatBase?.let { (b, ts) -> if (now - ts < 600_000) return b }
    for (g in QISAT_GATEWAYS) {
        try {
            val resp = httpClient.get("$g/") { header("User-Agent", UA) }
            if (resp.status.value != 200) continue
            val body = resp.bodyAsText()
            if (body.length < 5000 || isRealChallenge(body)) continue
            val host = try { URI(resp.request.url.toString()).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { g }
            cachedQisatBase = host to now
            return host
        } catch (_: Exception) {}
    }
    throw IllegalStateException("QISAT_ALL_GATEWAYS_FAILED")
}

private var cachedQisatBases: Pair<List<String>, Long>? = null
private suspend fun qisatBases(): List<String> {
    val now = System.currentTimeMillis()
    cachedQisatBases?.let { (b, ts) -> if (now - ts < 600_000) return b }
    val out = mutableListOf<String>()
    for (g in QISAT_GATEWAYS) {
        try {
            val resp = httpClient.get("$g/") { header("User-Agent", UA) }
            if (resp.status.value != 200) continue
            val body = resp.bodyAsText()
            if (body.length < 5000 || isRealChallenge(body)) continue
            val host = try { URI(resp.request.url.toString()).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { g }
            if (!out.contains(host)) out.add(host)
        } catch (_: Exception) {}
    }
    cachedQisatBases = out to now
    return out
}

private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

private fun absUrl(baseUrl: String, raw: String): String {
    val trimmed = raw.trim()
    return when {
        trimmed.isEmpty() -> ""
        trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
        trimmed.startsWith("//") -> "https:$trimmed"
        trimmed.startsWith("/") -> "${baseUrl.trimEnd('/')}$trimmed"
        else -> "${baseUrl.trimEnd('/')}/$trimmed"
    }
}

private fun pickBestMatchUrl(query: String, candidates: List<Pair<String, String>>): String? {
    if (candidates.isEmpty()) return null
    val target = normTitle(query)
    return candidates.firstOrNull { normTitle(it.first) == target }?.second
        ?: candidates.firstOrNull {
            val nt = normTitle(it.first)
            nt.contains(target) || target.contains(nt)
        }?.second
        ?: candidates.first().second
}

private fun normalizeArabicDigits(input: String): String {
    val arabic = "٠١٢٣٤٥٦٧٨٩"
    val latin = "0123456789"
    var out = input
    for (i in arabic.indices) out = out.replace(arabic[i], latin[i])
    return out
}

private fun resultMap(source: String, kind: String, url: String, referer: String): Map<String, String> =
    mapOf("source" to source, "kind" to kind, "url" to url, "referer" to referer)

private fun posterSearchCandidates(doc: Document, mainUrl: String): List<Pair<String, String>> {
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

private suspend fun anime4upSearchCandidates(mainUrl: String, query: String): List<Pair<String, String>> {
    val enc = urlEncode(query)
    for (path in listOf("/?search_param=animes&s=$enc", "/home8/?search_param=animes&s=$enc", "/?s=$enc")) {
        try {
            val html = fetchHtml("$mainUrl$path", mainUrl)
            val doc = Jsoup.parse(html, mainUrl)
            val all = posterSearchCandidates(doc, mainUrl)
            val anime = all.filter { it.second.contains("/anime/") }
            val cands = anime.ifEmpty { all }
            if (cands.isNotEmpty()) return cands
        } catch (_: Exception) {}
    }
    return emptyList()
}

private suspend fun resolveStaticHost(embedUrl: String, referer: String, sourceName: String): Map<String, String>? {
    val cleanUrl = embedUrl.trim()
    if (!cleanUrl.startsWith("http")) return null
    val host = runCatching { URI(cleanUrl).host?.lowercase()?.removePrefix("www.") ?: "" }.getOrDefault("")
    if (host.contains("ok.ru") || host.contains("mega.nz") || host.contains("mediafire.com") ||
        host.contains("megamax.me") || host.contains("larhu.website") ||
        host.contains("facebook.com") || host.contains("twitter.com")) return null

    val lower = cleanUrl.lowercase()
    if (lower.contains(".m3u8")) return resultMap(sourceName, "m3u8", cleanUrl, referer)
    if (lower.endsWith(".mp4") || lower.contains(".mp4?")) return resultMap(sourceName, "video", cleanUrl, referer)

    if (host.contains("cdnplus.cyou") || host.contains("cdnplus.online")) {
        val html = runCatching { fetchHtml(cleanUrl, referer) }.getOrNull() ?: return null
        val unpacked = unpackPacker(html) ?: html
        val m3u8 = Regex("""file\s*:\s*["']([^"']+)["']""").find(unpacked)?.groupValues?.get(1)
        if (!m3u8.isNullOrBlank()) return resultMap(sourceName, "m3u8", absUrl(cleanUrl, m3u8), cleanUrl)
        return null
    }

    when {
        host.contains("streamwish") || host.contains("strwish") || host.endsWith("wish.pro") ||
            host.contains("wishembed") || host.contains("flaswish") ->
            resolveStreamWish(cleanUrl)?.let { return resultMap(sourceName, "m3u8", it.first, it.second) }
        host.contains("streamruby") || host.contains("stmruby") || host.contains("rubystream") ->
            resolveStreamRuby(cleanUrl)?.let { return resultMap(sourceName, "m3u8", it.first, it.second) }
        host.contains("hgcloud") || host.contains("hglink") || host.contains("hanerix") ||
            host.contains("vibuxer") || host.contains("hgplaycdn") || host.contains("streamhg") -> {
            val fileId = cleanUrl.substringAfterLast('/').substringBefore('?')
            if (fileId.isNotBlank()) resolveStreamHg(fileId, cleanUrl)?.let { return resultMap(sourceName, "m3u8", it.first, it.second) }
        }
        host.contains("mixdrop") || host.contains("mixdroop") ->
            resolveMixDrop(cleanUrl)?.let { return resultMap(sourceName, "video", it.first, it.second) }
    }

    resolvePackerM3u8(cleanUrl)?.let { return resultMap(sourceName, "m3u8", it.first, it.second) }
    val pageHtml = runCatching { fetchHtml(cleanUrl, referer) }.getOrNull() ?: return null
    val unpacked = unpackPacker(pageHtml) ?: pageHtml
    val m3u8 = Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").find(unpacked)?.groupValues?.get(1)
        ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(unpacked)?.value
        ?: Regex("""https?://[^\s"'<>]+\.mp4[^\s"'<>]*""").find(unpacked)?.value
    if (!m3u8.isNullOrBlank()) return resultMap(sourceName, if (m3u8.contains(".mp4")) "video" else "m3u8", m3u8, cleanUrl)
    val innerIframe = Jsoup.parse(pageHtml, cleanUrl).selectFirst("iframe[src]")?.absUrl("src")
    if (!innerIframe.isNullOrBlank() && innerIframe != cleanUrl) {
        val r2 = resolvePackerM3u8(innerIframe)
        if (r2 != null) return resultMap(sourceName, "m3u8", r2.first, r2.second)
        val p2 = runCatching { fetchHtml(innerIframe, cleanUrl) }.getOrNull()
        if (p2 != null) {
            val u2 = unpackPacker(p2) ?: p2
            val m2 = Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").find(u2)?.groupValues?.get(1)
                ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(u2)?.value
                ?: Regex("""https?://[^\s"'<>]+\.mp4[^\s"'<>]*""").find(u2)?.value
            if (!m2.isNullOrBlank()) return resultMap(sourceName, if (m2.contains(".mp4")) "video" else "m3u8", m2, innerIframe)
        }
    }
    return null
}

private fun buildStatelessCookieOkHttp(followRedirects: Boolean): OkHttpClient {
    val store = mutableMapOf<String, MutableList<Cookie>>()
    val jar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val list = store.getOrPut(url.host) { mutableListOf() }
            cookies.forEach { c -> list.removeAll { it.name == c.name }; list.add(c) }
        }
        override fun loadForRequest(url: HttpUrl): List<Cookie> = store[url.host].orEmpty()
    }
    return OkHttpClient.Builder().cookieJar(jar)
        .followRedirects(followRedirects).followSslRedirects(followRedirects)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
}

private fun extractWitAnimeTokens(jsonText: String, section: String): List<String> {
    val sectionRegex = Regex(""""$section"\s*:\s*\{""")
    val start = sectionRegex.find(jsonText)?.range?.last ?: return emptyList()
    var depth = 1; var i = start + 1
    while (i < jsonText.length && depth > 0) {
        when (jsonText[i]) { '{' -> depth++; '}' -> depth-- }
        i++
    }
    val block = jsonText.substring(start, i.coerceAtMost(jsonText.length))
    return Regex(""""token"\s*:\s*"([^"]+)"""").findAll(block).map { it.groupValues[1] }.toList()
}

// ✅ سلسلة WitAnime كاملة على httpClient المزوّد بالكوكيز + محددات موسعة + Retry عند 419
private suspend fun resolveWitAnimeBlocking(query: String): Map<String, String>? {
    val mainUrl = resolveWitAnimeBase()
    val targetUrl = if (query.startsWith("http")) query else {
        val searchHtml = fetchHtml("$mainUrl/browse?search=${urlEncode(query)}", mainUrl)
        val searchDoc = Jsoup.parse(searchHtml, mainUrl)
        val candidates = searchDoc.select("a[href*='/anime/']").mapNotNull { el ->
            val href = absUrl(mainUrl, el.attr("href"))
            if (!href.contains("/anime/") || href.contains("/anime-type/")) return@mapNotNull null
            val title = el.selectFirst("img")?.attr("alt")?.trim()?.ifEmpty { null }
                ?: el.attr("title").trim().ifEmpty { null }
                ?: el.selectFirst("h1, h2, h3, .title, span")?.text()?.trim()?.ifEmpty { null }
                ?: el.text().trim().ifEmpty { null }
                ?: return@mapNotNull null
            if (title.length < 2) return@mapNotNull null
            title to href
        }.distinctBy { it.second }
        pickBestMatchUrl(query, candidates) ?: return null
    }
    val episodeUrl = if (targetUrl.contains("/watch/")) targetUrl else {
        val animeHtml = fetchHtml(targetUrl, mainUrl)
        val animeDoc = Jsoup.parse(animeHtml, targetUrl)
        animeDoc.select("a[href*='/watch/']").firstOrNull { a ->
            val href = absUrl(mainUrl, a.attr("href"))
            a.text().trim().contains("الحلقة") || href.matches(Regex(""".*/watch/.+/\d+.*"""))
        }?.let { absUrl(mainUrl, it.attr("href")) } ?: return null
    }

    // ✅ نفس العميل (كوكيز مشتركة) → جلسة Laravel محفوظة
    val epHtml = fetchHtml(episodeUrl, mainUrl)
    var csrf = Jsoup.parse(epHtml, episodeUrl).selectFirst("meta[name=csrf-token]")?.attr("content").orEmpty()

    var jsonText = runCatching {
        httpClient.post("${episodeUrl.trimEnd('/')}/sources") {
            header("Referer", episodeUrl)
            header("X-CSRF-TOKEN", csrf)
            header("X-Requested-With", "XMLHttpRequest")
            header("Accept", "application/json")
        }.bodyAsText()
    }.getOrNull().orEmpty()

    // ✅ إعادة محاولة عند CSRF token mismatch (جلسة/توكن جديد)
    if (jsonText.contains("CSRF token mismatch")) {
        val epHtml2 = fetchHtml(episodeUrl, mainUrl)
        csrf = Jsoup.parse(epHtml2, episodeUrl).selectFirst("meta[name=csrf-token]")?.attr("content").orEmpty()
        jsonText = runCatching {
            httpClient.post("${episodeUrl.trimEnd('/')}/sources") {
                header("Referer", episodeUrl)
                header("X-CSRF-TOKEN", csrf)
                header("X-Requested-With", "XMLHttpRequest")
                header("Accept", "application/json")
            }.bodyAsText()
        }.getOrNull().orEmpty()
    }
    if (jsonText.isBlank()) return null

    for (token in extractWitAnimeTokens(jsonText, "players")) {
        runCatching {
            httpClient.post("$mainUrl/watch/stream-source/$token") {
                header("Referer", episodeUrl)
                header("X-CSRF-TOKEN", csrf)
                header("X-Requested-With", "XMLHttpRequest")
                header("Accept", "application/json")
            }
            val gateRes = noRedirectHttpClient.get("$mainUrl/watch/stream-gate/$token") { header("Referer", "") }
            val loc = gateRes.headers["Location"]
            if (!loc.isNullOrBlank()) {
                resolveStaticHost(absUrl(mainUrl, loc), episodeUrl, "witanime")?.let { return it }
            } else {
                val body = gateRes.bodyAsText()
                if (body.contains("iframe")) {
                    for (ifr in Jsoup.parse(body, mainUrl).select("iframe[src]")) {
                        resolveStaticHost(absUrl(mainUrl, ifr.attr("src")), episodeUrl, "witanime")?.let { return it }
                    }
                }
            }
        }
    }
    for (token in extractWitAnimeTokens(jsonText, "downloads")) {
        runCatching {
            httpClient.post("$mainUrl/watch/download-source/$token") {
                header("Referer", episodeUrl)
                header("X-CSRF-TOKEN", csrf)
                header("X-Requested-With", "XMLHttpRequest")
                header("Accept", "application/json")
            }
            val dlRes = noRedirectHttpClient.get("$mainUrl/watch/download-gate/$token") { header("Referer", "") }
            val loc = dlRes.headers["Location"]
            if (!loc.isNullOrBlank()) resolveStaticHost(absUrl(mainUrl, loc), episodeUrl, "witanime")?.let { return it }
        }
    }
    return null
}

suspend fun resolveWitAnime(query: String): Map<String, String>? =
    withContext(Dispatchers.IO) { resolveWitAnimeBlocking(query) }

suspend fun resolveAnime4up(query: String): Map<String, String>? {
    val mainUrl = resolveAnime4upBase()
    var targetUrl = if (query.startsWith("http")) query else {
        val candidates = anime4upSearchCandidates(mainUrl, query)
        pickBestMatchUrl(query, candidates) ?: return null
    }
    var doc = Jsoup.parse(fetchHtml(targetUrl, mainUrl), targetUrl)
    if (targetUrl.contains("/episode/")) {
        val animeLink = doc.select("a[href*='/anime/']").firstOrNull {
            it.text().contains("جميع حلقات") || it.text().contains("حلقات")
        }?.attr("href") ?: doc.select("a[href*='/anime/']").firstOrNull()?.attr("href")
        if (!animeLink.isNullOrBlank()) {
            targetUrl = absUrl(mainUrl, animeLink)
            doc = Jsoup.parse(fetchHtml(targetUrl, mainUrl), targetUrl)
        }
    }
    val episodeUrl = if (query.startsWith("http") && query.contains("/episode/")) query else {
        doc.select("div.ep_num, #episodesList .themexblock, .episodes-list a, .DivEpisodesList a, div.anime-card-poster")
            .mapNotNull { el ->
                val aTag = if (el.tagName() == "a") el else el.selectFirst("a") ?: return@mapNotNull null
                absUrl(mainUrl, aTag.attr("href")).takeIf { it.isNotBlank() }
            }.distinct().firstOrNull() ?: targetUrl
    }
    val epDoc = if (episodeUrl == targetUrl) doc else Jsoup.parse(fetchHtml(episodeUrl, targetUrl), episodeUrl)
    val servers = mutableListOf<String>()
    epDoc.select("ul#episode-servers li[data-watch], ul#episode-servers li, [data-watch], [data-embed]").forEach { li ->
        val link = li.attr("data-watch").ifBlank { li.attr("data-embed") }.ifBlank { li.selectFirst("a")?.attr("href").orEmpty() }
        val abs = absUrl(mainUrl, link)
        if (abs.startsWith("http")) servers.add(abs)
    }
    epDoc.select("iframe[src]").forEach { ifr ->
        val src = absUrl(mainUrl, ifr.attr("src"))
        if (src.startsWith("http")) servers.add(src)
    }
    for (link in servers.distinct()) {
        runCatching {
            val embedHtml = fetchHtml(link, episodeUrl)
            val streamUrl = Regex("""(?:let|const|var)\s+streamUrl\s*=\s*["']([^"']+)["']""").find(embedHtml)?.groupValues?.get(1)
            if (!streamUrl.isNullOrBlank()) return resultMap("anime4up", "m3u8", absUrl(link, streamUrl), link)
        }
        resolveStaticHost(link, episodeUrl, "anime4up")?.let { return it }
    }
    return null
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

private suspend fun resolveQisatOnBase(mainUrl: String, query: String): Map<String, String>? {
    var targetUrl = if (query.startsWith("http")) query else {
        val searchHtml = fetchHtml("$mainUrl/?s=${urlEncode(query)}", mainUrl)
        val searchDoc = Jsoup.parse(searchHtml, mainUrl)
        val all = posterSearchCandidates(searchDoc, mainUrl)
        val series = all.filter { it.second.contains("/series/") || it.second.contains("/episode/") || it.second.contains("/watch/episodes/") || it.second.contains("/watch/") }
        val candidates = series.ifEmpty { all }
        pickBestMatchUrl(query, candidates) ?: return null
    }
    var doc = Jsoup.parse(fetchHtml(targetUrl, mainUrl), targetUrl)
    val seriesLink = doc.selectFirst("div.singleSeries .info h2 a, a[href*='/series/']")?.attr("href")
    if (!seriesLink.isNullOrBlank() && !targetUrl.contains("/series/")) {
        val fixed = absUrl(mainUrl, seriesLink)
        runCatching { doc = Jsoup.parse(fetchHtml(fixed, targetUrl), fixed); targetUrl = fixed }
    }

    val epAnchors = doc.select("a[href*='/watch/episodes/'], a[href*='/episodes/'], a[href*='/episode/'], a[href*='/watch/']").filter { a ->
        val h = absUrl(mainUrl, a.attr("href"))
        if (h == targetUrl || h.contains("/tvshows/") || h.contains("/series/") || h.contains("/movies/")) false
        else {
            val t = a.text()
            val hd = runCatching { URLDecoder.decode(a.attr("href"), "UTF-8") }.getOrDefault(a.attr("href"))
            t.contains("الحلقة") || hd.contains("الحلقة") || hd.contains("episode-") || hd.contains("-episode-") ||
                Regex("""حلقة\s*\d+""").find(t) != null || Regex("""[-/](\d{1,4})/?$""").find(hd) != null
        }
    }
    val isSeries = epAnchors.isNotEmpty() ||
        doc.select("article.postEp, div.postEp, a.ep-item").isNotEmpty() ||
        targetUrl.contains("/series/") || targetUrl.contains("/yeni-show/") || targetUrl.contains("/tvshows/")
    val episodeUrl = if (isSeries) {
        epAnchors.map { absUrl(mainUrl, it.attr("href")) }.distinct().firstOrNull()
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

    val epHtmlRaw = runCatching { fetchHtml(episodeUrl, targetUrl) }.getOrNull().orEmpty()
    val epDoc = Jsoup.parse(epHtmlRaw, episodeUrl)
    val seeUrl = if (episodeUrl.endsWith("/see/")) episodeUrl else episodeUrl.trimEnd('/') + "/see/"
    val seeHtml = if (seeUrl != episodeUrl) runCatching { fetchHtml(seeUrl, episodeUrl) }.getOrNull().orEmpty() else epHtmlRaw
    val seeDoc = Jsoup.parse(seeHtml, seeUrl)
    val minePages = listOf(epDoc to episodeUrl, seeDoc to seeUrl)

    for ((pg, pgUrl) in minePages) {
        val pageHtml = if (pgUrl == seeUrl) seeHtml else epHtmlRaw
        if (pageHtml.isBlank()) continue
        val themeEmbedBase = Regex("""cl_theme\s*=\s*\{\s*"embed"\s*:\s*"([^"]+)"""").find(pageHtml)?.groupValues?.get(1)
            ?.replace("\\/", "/") ?: (mainUrl.trimEnd('/') + "/")
        val cands = mutableListOf<String>()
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
            listOf(el.attr("data-src"), el.attr("data-embed"), el.attr("data-link"), el.attr("data-watch"), el.attr("data-server"))
                .forEach { v -> if (v.trim().startsWith("http")) cands.add(v.trim()) }
        }
        Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").findAll(pageHtml).take(3).forEach { cands.add(it.value) }
        Regex("""https?://[^\s"'<>]+\.mp4[^\s"'<>]*""").findAll(pageHtml).take(3).forEach { cands.add(it.value) }
        for (c in cands.distinct()) {
            resolveStaticHost(c, pgUrl, "qisat")?.let { return it }
        }
        for (c in cands.distinct().take(8)) {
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

suspend fun resolveQisatTv(query: String): Map<String, String>? {
    for (base in qisatBases()) {
        runCatching { resolveQisatOnBase(base, query) }.getOrNull()?.let { return it }
    }
    return null
}

private val watchCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        routing {
            get("/") { call.respondText("Sahra4Ever Server Running 🚀\nCurrent base: $BASE") }

            get("/api/resolve") {
                try {
                    val base = resolveFinalBase()
                    call.respondText("{\"currentBase\":\"$base\"}", ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/test-egydead") {
                try {
                    val resp = httpClient.get("${EGYDEAD_GATEWAYS.first()}/")
                    val body = resp.bodyAsText()
                    val challenge = isRealChallenge(body)
                    call.respondText("{\"code\":${resp.status.value},\"len\":${body.length},\"challenge\":$challenge}", ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/egydead") {
                val name = call.request.queryParameters["name"] ?: "Inception"
                try {
                    val r = resolveEgyDead(name)
                    if (r == null) { call.respondText("{\"success\":false,\"error\":\"EGYDEAD_NO_LINK\"}", ContentType.Application.Json); return@get }
                    call.respondText("{\"success\":true,\"source\":\"egydead\",\"kind\":\"${r["kind"]}\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}", ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/debug-qisat") {
                val name = call.request.queryParameters["name"] ?: "شراب التوت"
                try {
                    val bases = qisatBases()
                    val mainUrl = bases.firstOrNull() ?: resolveQisatBase()
                    val mainHost = mainUrl.substringAfter("://").substringBefore("/")
                    val searchHtml = fetchHtml("$mainUrl/?s=${urlEncode(name)}", mainUrl)
                    val target = pickBestMatchUrl(name, posterSearchCandidates(Jsoup.parse(searchHtml, mainUrl), mainUrl))
                    if (target == null) { call.respondText("{\"error\":\"NO_TARGET\"}", ContentType.Application.Json); return@get }
                    val sDoc = Jsoup.parse(fetchHtml(target, mainUrl), target)
                    val epUrl = sDoc.select("a[href*='/watch/episodes/'], a[href*='/episodes/'], a[href*='/episode/'], a[href*='/watch/']")
                        .map { absUrl(target, it.attr("href")) }.distinct().firstOrNull { it != target && !it.contains("/tvshows/") }
                    if (epUrl == null) { call.respondText("{\"error\":\"NO_EPISODE_LINK\"}", ContentType.Application.Json); return@get }

                    val epResp = httpClient.get(epUrl) { header("User-Agent", UA); header("Referer", target) }
                    val epHtml = epResp.bodyAsText()
                    val epStatus = epResp.status.value
                    val epFinal = epResp.request.url.toString()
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
                    val embResp = runCatching { httpClient.get(probeUrl) { header("User-Agent", UA); header("Referer", epUrl) } }.getOrNull()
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

            get("/api/debug-anime4up") {
                val name = call.request.queryParameters["name"] ?: "Naruto"
                try {
                    val alive = mutableListOf<String>()
                    for (g in ANIME4UP_GATEWAYS) {
                        try {
                            val r = httpClient.get("$g/") { header("User-Agent", UA) }
                            if (r.status.value != 200) continue
                            val b = r.bodyAsText()
                            if (b.length < 5000 || isRealChallenge(b)) continue
                            val h = try { URI(r.request.url.toString()).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { g }
                            if (!alive.contains(h)) alive.add(h)
                        } catch (_: Exception) {}
                    }
                    val mainUrl = alive.firstOrNull() ?: resolveAnime4upBase()
                    val enc = urlEncode(name)
                    var searchHtml = ""; var usedUrl = ""
                    for (u in listOf("$mainUrl/?search_param=animes&s=$enc", "$mainUrl/home8/?search_param=animes&s=$enc", "$mainUrl/?s=$enc")) {
                        val h = runCatching { fetchHtml(u, mainUrl) }.getOrNull().orEmpty()
                        if (h.length > 3000) { searchHtml = h; usedUrl = u; break }
                    }
                    val sDoc = Jsoup.parse(searchHtml, mainUrl)
                    val allC = posterSearchCandidates(sDoc, mainUrl)
                    val animeC = allC.filter { it.second.contains("/anime/") }
                    val target = pickBestMatchUrl(name, animeC.ifEmpty { allC })
                    if (target == null) {
                        call.respondText("{\"error\":\"NO_TARGET\",\"mainUrl\":\"${jsonEscape(mainUrl)}\",\"usedUrl\":\"${jsonEscape(usedUrl)}\",\"searchLen\":${searchHtml.length},\"candidates\":[" + allC.take(8).joinToString(",") { "\"${jsonEscape(it.first.take(40))} -> ${jsonEscape(it.second.take(80))}\"" } + "]}", ContentType.Application.Json)
                        return@get
                    }
                    val tDoc = Jsoup.parse(fetchHtml(target, mainUrl), target)
                    val epAnch = tDoc.select("a[href*='/episode/']").map { absUrl(mainUrl, it.attr("href")) }.distinct()
                    val epUrl = epAnch.firstOrNull() ?: target
                    val epHtml = runCatching { fetchHtml(epUrl, target) }.getOrNull().orEmpty()
                    val epDoc = Jsoup.parse(epHtml, epUrl)
                    val serverEls = epDoc.select("ul#episode-servers li, [data-watch], [data-embed], [data-src], [data-link]").take(10).map { it.outerHtml().take(200) }
                    val iframes = epDoc.select("iframe[src]").map { it.absUrl("src") }.take(6)
                    val firstServer = epDoc.selectFirst("[data-watch]")?.attr("data-watch")?.trim()?.ifBlank { null }
                        ?: epDoc.selectFirst("ul#episode-servers li a")?.attr("href")?.trim()?.ifBlank { null }
                        ?: epDoc.selectFirst("[data-embed]")?.attr("data-embed")?.trim()?.ifBlank { null }
                    val probeHtml = if (firstServer != null && firstServer.startsWith("http")) runCatching { fetchHtml(firstServer, epUrl) }.getOrNull().orEmpty() else ""
                    val probeIframes = Jsoup.parse(probeHtml, firstServer ?: epUrl).select("iframe[src]").map { it.absUrl("src") }.take(6)
                    val probeM3u8 = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(probeHtml)?.value
                        ?: Regex("""file\s*:\s*["']([^"']+)["']""").find(probeHtml)?.groupValues?.get(1)
                    val bundleSrc = epDoc.selectFirst("script[src*='/themes/']")?.absUrl("src")
                    val bundleHints = mutableListOf<String>()
                    if (bundleSrc != null) {
                        val bHtml = runCatching { fetchHtml(bundleSrc, epUrl) }.getOrNull().orEmpty()
                        for (kw in listOf("data-watch", "admin-ajax", "action", "embed", "ajax", "player")) {
                            val idx = bHtml.lowercase().indexOf(kw.lowercase())
                            if (idx >= 0) bundleHints.add(kw + " :: " + bHtml.substring(maxOf(0, idx - 100), minOf(bHtml.length, idx + 240)).replace("\n", " ").replace("\r", " "))
                        }
                    }
                    val inlineHints = mutableListOf<String>()
                    epDoc.select("script:not([src])").forEach { sc ->
                        val t = sc.html()
                        for (kw in listOf("normalizeUrl", "resolvePath", "episode-player", ".src", "iframe", "embed/")) {
                            var idx = t.lowercase().indexOf(kw.lowercase()); var c = 0
                            while (idx >= 0 && c < 2) {
                                inlineHints.add(kw + " :: " + t.substring(maxOf(0, idx - 120), minOf(t.length, idx + 500)).replace("\n", " ").replace("\r", " "))
                                idx = t.lowercase().indexOf(kw.lowercase(), idx + 1); c++
                            }
                        }
                    }
                    val ajaxProbes = mutableListOf<String>()
                    if (firstServer != null) {
                        outer@ for (action in listOf("get_player", "anime_player", "get_embed", "ajax_get_player")) {
                            for (param in listOf("server", "data-watch", "id")) {
                                val resp = runCatching {
                                    httpClient.post("$mainUrl/wp-admin/admin-ajax.php") {
                                        header("Referer", epUrl)
                                        header("X-Requested-With", "XMLHttpRequest")
                                        header("Content-Type", "application/x-www-form-urlencoded")
                                        setBody("action=$action&$param=$firstServer")
                                    }
                                }.getOrNull() ?: continue
                                val body = resp.bodyAsText()
                                if (body.isNotBlank() && body != "0" && body != "-1") {
                                    ajaxProbes.add("$action/$param code=${resp.status.value} len=${body.length} :: " + body.take(150).replace("\n", " ").replace("\r", " "))
                                }
                                if (ajaxProbes.size >= 4) break@outer
                            }
                        }
                    }
                    call.respondText("{" +
                        "\"mainUrl\":\"${jsonEscape(mainUrl)}\",\"alive\":[" + alive.joinToString(",") { "\"${jsonEscape(it)}\"" } + "]," +
                        "\"usedUrl\":\"${jsonEscape(usedUrl)}\",\"searchLen\":${searchHtml.length}," +
                        "\"candidates\":[" + allC.take(6).joinToString(",") { "\"${jsonEscape(it.first.take(40))} -> ${jsonEscape(it.second.take(80))}\"" } + "]," +
                        "\"target\":\"${jsonEscape(target)}\"," +
                        "\"epAnchors\":[" + epAnch.take(6).joinToString(",") { "\"${jsonEscape(it.take(110))}\"" } + "]," +
                        "\"epUrl\":\"${jsonEscape(epUrl)}\",\"epLen\":${epHtml.length}," +
                        "\"serverEls\":[" + serverEls.joinToString(",") { "\"${jsonEscape(it)}\"" } + "]," +
                        "\"iframes\":[" + iframes.joinToString(",") { "\"${jsonEscape(it.take(120))}\"" } + "]," +
                        "\"firstServer\":" + (if (firstServer != null) "\"${jsonEscape(firstServer.take(140))}\"" else "null") + "," +
                        "\"probeLen\":${probeHtml.length}," +
                        "\"probeIframes\":[" + probeIframes.joinToString(",") { "\"${jsonEscape(it.take(120))}\"" } + "]," +
                        "\"probeM3u8\":" + (if (probeM3u8 != null) "\"${jsonEscape(probeM3u8.take(140))}\"" else "null") + "," +
                        "\"bundleSrc\":" + (if (bundleSrc != null) "\"${jsonEscape(bundleSrc)}\"" else "null") + "," +
                        "\"bundleHints\":[" + bundleHints.take(6).joinToString(",") { "\"${jsonEscape(it.take(280))}\"" } + "]," +
                        "\"inlineHints\":[" + inlineHints.take(6).joinToString(",") { "\"${jsonEscape(it.take(280))}\"" } + "]," +
                        "\"ajaxProbes\":[" + ajaxProbes.joinToString(",") { "\"${jsonEscape(it.take(220))}\"" } + "]" +
                        "}", ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/debug-witanime") {
                val name = call.request.queryParameters["name"] ?: "Naruto"
                val base = "https://witanime.site"
                try {
                    val searchUrl = "$base/?search_param=animes&s=${urlEncode(name)}"
                    val searchHtml = runCatching { fetchHtml(searchUrl, base) }.getOrNull().orEmpty()
                    val sDoc = Jsoup.parse(searchHtml, base)
                    val cards = sDoc.select("div.anime-card-poster div.ehover6, div.anime-list-content div.anime-card-poster")
                    val cardLinks = cards.mapNotNull { el ->
                        val a = el.selectFirst("a") ?: return@mapNotNull null
                        val href = absUrl(base, a.attr("href"))
                        val title = el.selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null } ?: a.text().trim()
                        title to href
                    }.take(6)
                    val animeLinks = sDoc.select("a[href*='/anime/']").map { absUrl(base, it.attr("href")) }.distinct().take(6)
                    val browseHtml = runCatching { fetchHtml("$base/browse?search=${urlEncode(name)}", base) }.getOrNull().orEmpty()
                    val browseAnimeCount = Jsoup.parse(browseHtml, base).select("a[href*='/anime/']").size
                    val target = cardLinks.firstOrNull()?.second ?: animeLinks.firstOrNull()
                    if (target == null) {
                        call.respondText("{\"error\":\"NO_TARGET\",\"searchUrl\":\"${jsonEscape(searchUrl)}\",\"searchLen\":${searchHtml.length},\"cardsCount\":${cards.size},\"browseLen\":${browseHtml.length},\"browseAnimeCount\":$browseAnimeCount,\"animeLinks\":[" + animeLinks.joinToString(",") { "\"${jsonEscape(it.take(110))}\"" } + "]}", ContentType.Application.Json)
                        return@get
                    }
                    val tDoc = Jsoup.parse(runCatching { fetchHtml(target, base) }.getOrNull().orEmpty(), target)
                    val epOld = tDoc.select("div.episodes-card-title h3 a, div.ehover6 > div.episodes-card-title > h3 a").map { absUrl(base, it.attr("href")) }.distinct()
                    val epWatch = tDoc.select("a[href*='/watch/']").map { absUrl(base, it.attr("href")) }.distinct()
                    val epAny = tDoc.select("a[href*='/episode/']").map { absUrl(base, it.attr("href")) }.distinct()
                    val epUrl = epOld.firstOrNull() ?: epWatch.firstOrNull() ?: epAny.firstOrNull()
                    if (epUrl == null) {
                        call.respondText("{\"error\":\"NO_EPISODE\",\"target\":\"${jsonEscape(target)}\",\"searchLen\":${searchHtml.length},\"cardsCount\":${cards.size},\"epOldCount\":${epOld.size},\"epWatchCount\":${epWatch.size},\"epAnyCount\":${epAny.size}}", ContentType.Application.Json)
                        return@get
                    }
                    val epHtml = runCatching { fetchHtml(epUrl, target) }.getOrNull().orEmpty()
                    val epDoc = Jsoup.parse(epHtml, epUrl)
                    val csrf = epDoc.selectFirst("meta[name=csrf-token]")?.attr("content")?.trim()?.ifBlank { null }
                    val sourcesResp = if (csrf != null) runCatching {
                        httpClient.post("${epUrl.trimEnd('/')}/sources") {
                            header("Referer", epUrl)
                            header("X-CSRF-TOKEN", csrf)
                            header("X-Requested-With", "XMLHttpRequest")
                            header("Accept", "application/json")
                        }
                    }.getOrNull() else null
                    val sourcesStatus = sourcesResp?.status?.value ?: -1
                    val sourcesBody = sourcesResp?.bodyAsText().orEmpty()
                    val serverAs = epDoc.select("ul#episode-servers li a")
                    val dataUrls = serverAs.mapNotNull { a -> a.attr("data-url").trim().ifBlank { null } }.take(6)
                    val decoded = dataUrls.mapNotNull { runCatching { String(Base64.getDecoder().decode(it)) }.getOrNull() }.take(6)
                    val onclickDecoded = serverAs.mapNotNull { a ->
                        val oc = a.attr("onclick")
                        if (oc.contains("'")) runCatching { String(Base64.getDecoder().decode(oc.substringAfter("'").substringBefore("'"))) }.getOrNull() else null
                    }.take(4)
                    val liWatchTokens = epDoc.select("ul#episode-servers li[data-watch]").map { it.attr("data-watch") }.take(4)
                    val iframes = epDoc.select("iframe[src]").map { it.absUrl("src") }.take(6)
                    val probeUrl = decoded.firstOrNull() ?: onclickDecoded.firstOrNull()
                    val probeHtml = if (probeUrl != null && probeUrl.startsWith("http")) runCatching { fetchHtml(probeUrl, epUrl) }.getOrNull().orEmpty() else ""
                    val probeM3u8 = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(probeHtml)?.value
                        ?: Regex("""file\s*:\s*["']([^"']+)["']""").find(probeHtml)?.groupValues?.get(1)
                    val probeIframes = Jsoup.parse(probeHtml, probeUrl ?: epUrl).select("iframe[src]").map { it.absUrl("src") }.take(6)
                    call.respondText("{" +
                        "\"base\":\"${jsonEscape(base)}\",\"searchUrl\":\"${jsonEscape(searchUrl)}\",\"searchLen\":${searchHtml.length}," +
                        "\"cardsCount\":${cards.size},\"cardLinks\":[" + cardLinks.joinToString(",") { "\"${jsonEscape(it.first.take(40))} -> ${jsonEscape(it.second.take(90))}\"" } + "]," +
                        "\"browseAnimeCount\":$browseAnimeCount," +
                        "\"target\":\"${jsonEscape(target)}\"," +
                        "\"epOldCount\":${epOld.size},\"epWatchCount\":${epWatch.size},\"epAnyCount\":${epAny.size}," +
                        "\"epUrl\":\"${jsonEscape(epUrl)}\",\"epLen\":${epHtml.length}," +
                        "\"csrfPresent\":${csrf != null}," +
                        "\"dataUrlsRaw\":[" + dataUrls.joinToString(",") { "\"${jsonEscape(it.take(120))}\"" } + "]," +
                        "\"decodedUrls\":[" + decoded.joinToString(",") { "\"${jsonEscape(it.take(140))}\"" } + "]," +
                        "\"onclickDecoded\":[" + onclickDecoded.joinToString(",") { "\"${jsonEscape(it.take(140))}\"" } + "]," +
                        "\"liWatchTokens\":[" + liWatchTokens.joinToString(",") { "\"${jsonEscape(it.take(80))}\"" } + "]," +
                        "\"iframes\":[" + iframes.joinToString(",") { "\"${jsonEscape(it.take(120))}\"" } + "]," +
                        "\"probeUrl\":" + (if (probeUrl != null) "\"${jsonEscape(probeUrl.take(140))}\"" else "null") + "," +
                        "\"probeLen\":${probeHtml.length}," +
                        "\"probeM3u8\":" + (if (probeM3u8 != null) "\"${jsonEscape(probeM3u8.take(140))}\"" else "null") + "," +
                        "\"probeIframes\":[" + probeIframes.joinToString(",") { "\"${jsonEscape(it.take(120))}\"" } + "]," +
                        "\"csrfToken\":" + (if (csrf != null) "\"${jsonEscape(csrf.take(60))}\"" else "null") + "," +
                        "\"sourcesStatus\":$sourcesStatus,\"sourcesLen\":${sourcesBody.length}," +
                        "\"sourcesHead\":\"${jsonEscape(sourcesBody.take(600))}\"" +
                        "}", ContentType.Application.Json)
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

            get("/api/debug-egydead") {
                val name = call.request.queryParameters["name"] ?: "Inception"
                try {
                    val base = resolveEgyDeadBase()
                    val html = fetchHtml("$base/?s=" + name.trim().replace(" ", "+"), "$base/")
                    val doc = Jsoup.parse(html, base)
                    val links = doc.select("a[href]").take(30).map { a -> "\"${jsonEscape(a.absUrl("href") + " | " + a.text().take(60))}\"" }
                    val movieUrl = findMovieLink(doc, name, base)
                    val servers = mutableListOf<String>()
                    if (movieUrl != null) {
                        try { Jsoup.parse(fetchHtml(movieUrl, "$base/"), movieUrl).select("li[data-link], li[data-src], iframe[src]").forEach { servers.add(it.attr("data-link").ifBlank { it.attr("data-src") }.ifBlank { it.absUrl("src") }) } } catch (_: Exception) {}
                        try {
                            val d = Jsoup.parse(postHtml(movieUrl, "$base/"), movieUrl)
                            d.select("ul.serversList [data-link], div.ServersList [data-link], .donwload-servers-list a, iframe[src]").forEach {
                                servers.add(it.attr("data-link").ifBlank { it.attr("href").ifBlank { it.absUrl("src") } })
                            }
                        } catch (_: Exception) {}
                    }
                    call.respondText("{\"base\":\"${jsonEscape(base)}\",\"containsQuery\":${html.lowercase().contains(name.lowercase())},\"movieUrl\":" + (if (movieUrl != null) "\"${jsonEscape(movieUrl)}\"" else "null") + ",\"links\":[${links.joinToString(",")}],\"servers\":[${servers.joinToString(",") { "\"${jsonEscape(it)}\"" }}]}", ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/test-mycima") {
                val results = mutableListOf<String>()
                for (g in MYCIMA_GATEWAYS) {
                    try {
                        val resp = httpClient.get("$g/") {
                            header("User-Agent", UA)
                            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                        }
                        val body = resp.bodyAsText()
                        val challenge = isRealChallenge(body)
                        val blocked = body.contains("verifying you are not a bot", true) || body.contains("checking your browser", true)
                        results.add("{\"gateway\":\"$g\",\"code\":${resp.status.value},\"len\":${body.length},\"challenge\":$challenge,\"blocked\":$blocked}")
                    } catch (e: Exception) {
                        results.add("{\"gateway\":\"$g\",\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}")
                    }
                }
                val resolved = try { "\"${resolveMyCimaBase()}\"" } catch (e: Exception) { "null" }
                call.respondText("{\"gateways\":[${results.joinToString(",")}],\"resolvedBase\":$resolved}", ContentType.Application.Json)
            }

            get("/api/debug-mycima") {
                val name = call.request.queryParameters["name"] ?: "Inception"
                try {
                    val base = resolveMyCimaBase()
                    val encoded = URLEncoder.encode(name.trim(), "UTF-8")
                    val searchUrl = "$base/?s=$encoded"
                    val searchHtml = fetchHtml(searchUrl, "$base/")
                    val sdoc = Jsoup.parse(searchHtml, base)

                    val searchResults = sdoc.select("div#MainFiltar > .GridItem, .GridItem").take(5).mapNotNull { el ->
                        val a = el.selectFirst("a") ?: return@mapNotNull null
                        val title = a.selectFirst("strong")?.text()?.trim() ?: a.attr("title").trim()
                        val href = a.absUrl("href")
                        if (title.isBlank() || href.isBlank()) return@mapNotNull null
                        "{\"title\":\"${jsonEscape(title)}\",\"href\":\"${jsonEscape(href)}\"}"
                    }

                    val movieUrl = sdoc.select("div#MainFiltar > .GridItem, .GridItem").mapNotNull { el ->
                        val a = el.selectFirst("a") ?: return@mapNotNull null
                        val title = a.selectFirst("strong")?.text()?.trim() ?: a.attr("title").trim()
                        val href = a.absUrl("href")
                        if (href.isBlank()) return@mapNotNull null
                        if (title.contains(name, true) || href.contains(name.replace(" ", "-"), true)) href else null
                    }.firstOrNull()

                    var movieInfo: String = "null"
                    var ajaxTest: String = "null"
                    var iframeCount = 0
                    var dataIdCount = 0
                    var dataWatchCount = 0
                    var embedUrls = mutableListOf<String>()
                    var playUrls = mutableListOf<String>()
                    var mohixFound: String? = null

                    if (movieUrl != null) {
                        try {
                            val movieHtml = fetchHtml(movieUrl, "$base/")
                            val mdoc = Jsoup.parse(movieHtml, movieUrl)
                            iframeCount = mdoc.select("iframe[src]").size
                            dataIdCount = mdoc.select("[data-id]").size
                            dataWatchCount = mdoc.select("[data-watch]").size

                            Regex("""/e/(\d+)/?""").findAll(movieHtml).take(3).forEach {
                                embedUrls.add("$base/e/${it.groupValues[1]}/")
                            }
                            Regex("""/play/([A-Za-z0-9+/=_-]+)""").findAll(movieHtml).take(3).forEach {
                                val b64 = it.groupValues[1]
                                try {
                                    val decoded = String(Base64.getDecoder().decode(b64.replace("_", "/").replace("-", "+")))
                                    playUrls.add(decoded)
                                } catch (_: Exception) {
                                    playUrls.add("DECODE_FAILED:$b64")
                                }
                            }
                            mohixFound = Regex("""(?:const|var)\s+Mohix\s*=\s*["']([0-9a-fA-F]+)["']""").find(movieHtml)?.groupValues?.get(1)

                            movieInfo = "{\"htmlLen\":${movieHtml.length},\"iframeCount\":$iframeCount,\"dataIdCount\":$dataIdCount,\"dataWatchCount\":$dataWatchCount,\"mohixFound\":" +
                                (if (mohixFound != null) "\"${jsonEscape(mohixFound!!.take(50))}\"" else "null") + "}"

                            val firstId = mdoc.select("[data-id]").firstOrNull()?.attr("data-id")
                            if (!firstId.isNullOrBlank()) {
                                try {
                                    val ajaxUrl = "$base/wp-admin/admin-ajax.php"
                                    val ajaxResp = httpClient.post(ajaxUrl) {
                                        header("Referer", movieUrl)
                                        header("X-Requested-With", "XMLHttpRequest")
                                        header("Content-Type", "application/x-www-form-urlencoded")
                                        setBody("action=get_player&server=$firstId")
                                    }
                                    val ajaxBody = ajaxResp.bodyAsText()
                                    val ajaxDoc = Jsoup.parse(ajaxBody)
                                    val iframeSrc = ajaxDoc.selectFirst("iframe")?.attr("src") ?: ""
                                    ajaxTest = "{\"code\":${ajaxResp.status.value},\"len\":${ajaxBody.length},\"firstId\":\"$firstId\",\"iframeSrc\":\"${jsonEscape(iframeSrc.take(150))}\"}"
                                } catch (e: Exception) {
                                    ajaxTest = "{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}"
                                }
                            }
                        } catch (e: Exception) {
                            movieInfo = "{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}"
                        }
                    }

                    val json = "{" +
                        "\"base\":\"${jsonEscape(base)}\"," +
                        "\"searchUrl\":\"${jsonEscape(searchUrl)}\"," +
                        "\"searchHtmlLen\":${searchHtml.length}," +
                        "\"containsQuery\":${searchHtml.lowercase().contains(name.lowercase())}," +
                        "\"searchResults\":[${searchResults.joinToString(",")}]," +
                        "\"movieUrl\":" + (if (movieUrl != null) "\"${jsonEscape(movieUrl)}\"" else "null") + "," +
                        "\"movieInfo\":$movieInfo," +
                        "\"embedUrls\":[${embedUrls.joinToString(",") { "\"${jsonEscape(it)}\"" }}]," +
                        "\"playUrls\":[${playUrls.joinToString(",") { "\"${jsonEscape(it)}\"" }}]," +
                        "\"ajaxTest\":$ajaxTest" +
                        "}"
                    call.respondText(json, ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/debug-mycima-search") {
                val name = call.request.queryParameters["name"] ?: "Inception"
                try {
                    val base = resolveMyCimaBase()
                    val encoded = URLEncoder.encode(name.trim(), "UTF-8")
                    val html = fetchHtml("$base/?s=$encoded", "$base/")
                    val doc = Jsoup.parse(html, base)

                    val counts = mapOf(
                        "GridItem" to doc.select(".GridItem").size,
                        "MainFiltar" to doc.select("#MainFiltar").size,
                        "MovieBlock" to doc.select(".MovieBlock").size,
                        "postDiv" to doc.select(".postDiv").size,
                        "entry-box" to doc.select(".entry-box").size,
                        "article" to doc.select("article").size,
                        "blockMovie" to doc.select(".blockMovie").size,
                        "SearchResult" to doc.select(".SearchResult").size,
                        "item" to doc.select(".item").size,
                        "card" to doc.select(".card").size,
                        "post" to doc.select(".post").size,
                        "row" to doc.select(".row").size,
                        "col" to doc.select(".col").size,
                        "all_a" to doc.select("a[href]").size
                    )

                    val anchors = doc.select("a[href]").filter { a ->
                        val t = a.text().trim(); val ti = a.attr("title").trim()
                        (t.isNotBlank() || ti.isNotBlank()) && !a.absUrl("href").isBlank()
                    }.take(35).map { a ->
                        val t = a.text().trim().ifBlank { a.attr("title").trim() }
                        "\"${jsonEscape(a.absUrl("href").take(90))} | ${jsonEscape(t.take(40))}\""
                    }

                    val idx = html.lowercase().indexOf(name.lowercase())
                    val sample = if (idx >= 0)
                        html.substring(maxOf(0, idx - 250), minOf(html.length, idx + 250))
                    else ""

                    val json = "{" +
                        "\"base\":\"${jsonEscape(base)}\"," +
                        "\"htmlLen\":${html.length}," +
                        "\"containsQuery\":${html.lowercase().contains(name.lowercase())}," +
                        "\"counts\":{" + counts.entries.joinToString(",") { "\"${it.key}\":${it.value}" } + "}," +
                        "\"anchors\":[" + anchors.joinToString(",") + "]," +
                        "\"sampleAroundQuery\":\"${jsonEscape(sample)}\"" +
                        "}"
                    call.respondText(json, ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/debug-mycima-rss") {
                val name = call.request.queryParameters["name"] ?: "Spider man"
                try {
                    val encoded = URLEncoder.encode(name.trim(), "UTF-8")
                    val encodedAr = URLEncoder.encode("العراب", "UTF-8")
                    val candidates = listOf(
                        "https://mycima.house/feed/",
                        "https://mycima.gdn/feed/",
                        "https://mycima.house/search/$encodedAr/feed/",
                        "https://mycima.house/search/$encoded/feed/"
                    )
                    val results = mutableListOf<String>()
                    for (u in candidates) {
                        try {
                            val resp = httpClient.get(u) { header("User-Agent", UA) }
                            val body = resp.bodyAsText()
                            val low = body.lowercase()
                            val isRss = low.contains("<rss") || low.contains("<item") || low.contains("<feed")
                            val itemCount = Regex("<item[ >]").findAll(body).count()
                            val items = Regex("<item[^>]*>([\\s\\S]*?)</item>").findAll(body).take(3)
                                .map { m ->
                                    val blk = m.groupValues[1]
                                    val t = Regex("<title>([^<]*)</title>").find(blk)?.groupValues?.get(1)?.trim() ?: ""
                                    val l = Regex("<link>([^<]*)</link>").find(blk)?.groupValues?.get(1)?.trim() ?: ""
                                    "\"${jsonEscape(t.take(45))} -> ${jsonEscape(l.take(110))}\""
                                }.toList().joinToString(",")
                            val title = Regex("<title>([^<]+)</title>").find(body)?.groupValues?.get(1)?.trim() ?: ""
                            results.add("{\"url\":\"${jsonEscape(u)}\",\"code\":${resp.status.value},\"len\":${body.length},\"isRss\":$isRss,\"itemCount\":$itemCount,\"title\":\"${jsonEscape(title.take(50))}\",\"items\":[$items]}")
                        } catch (e: Exception) {
                            results.add("{\"url\":\"${jsonEscape(u)}\",\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}")
                        }
                    }
                    call.respondText("{\"results\":[$results]}", ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/debug-mycima-filter") {
                val name = call.request.queryParameters["name"] ?: "Spider man"
                try {
                    val base = resolveMyCimaBase()
                    val html = fetchHtml("$base/", "$base/")
                    val actions = Regex("""action["':=\s]+([a-zA-Z0-9_]+)""").findAll(html)
                        .map { it.groupValues[1] }.distinct().take(15).map { "\"${jsonEscape(it)}\"" }
                    val filterPaths = Regex("""['"](/[^'"]*(?:filter|search|ajax)[^'"]*)['"]""").findAll(html)
                        .map { it.groupValues[1] }.distinct().take(15).map { "\"${jsonEscape(it.take(120))}\"" }
                    val forms = Jsoup.parse(html, base).select("form").take(3).map { f ->
                        val act = f.attr("action"); val mth = f.attr("method")
                        val ins = f.select("input").joinToString(",") { "${it.attr("name")}:${it.attr("type")}" }
                        "\"form action=${jsonEscape(act.take(90))} method=$mth inputs=${jsonEscape(ins.take(120))}\""
                    }
                    val jsCalls = Regex("""(?:fetch|\\$\\.ajax|\\$\\.post|XMLHttpRequest)[\\s\\S]{0,120}?(?:['"]([^'"]*(?:filter|search|ajax)[^'"]*)['"])""")
                        .findAll(html).map { it.groupValues[1] }.distinct().take(8).map { "\"${jsonEscape(it.take(120))}\"" }
                    val idx = html.lowercase().indexOf("filter")
                    val sample = if (idx >= 0) html.substring(maxOf(0, idx - 200), minOf(html.length, idx + 200)) else ""
                    call.respondText("{" +
                        "\"base\":\"${jsonEscape(base)}\"," +
                        "\"htmlLen\":${html.length}," +
                        "\"actions\":[$actions]," +
                        "\"filterPaths\":[$filterPaths]," +
                        "\"forms\":[$forms]," +
                        "\"jsCalls\":[$jsCalls]," +
                        "\"sampleAroundFilter\":\"${jsonEscape(sample)}\"" +
                        "}", ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/debug-mycima-movie") {
                val name = call.request.queryParameters["name"] ?: "Spider man"
                try {
                    val base = resolveMyCimaBase()
                    val encoded = URLEncoder.encode(name.trim(), "UTF-8")
                    val rssUrl = "$base/search/$encoded/feed/"
                    val rssHtml = fetchHtml(rssUrl, "$base/")
                    val items = Regex("<item[^>]*>([\\s\\S]*?)</item>").findAll(rssHtml)
                        .map { m ->
                            val blk = m.groupValues[1]
                            val t = Regex("<title>([^<]*)</title>").find(blk)?.groupValues?.get(1)?.trim() ?: ""
                            val l = Regex("<link>([^<]*)</link>").find(blk)?.groupValues?.get(1)?.trim() ?: ""
                            t to l
                        }.toList()
                    val movie = items.firstOrNull { it.first.contains(name, true) } ?: items.firstOrNull()
                    if (movie == null) { call.respondText("{\"error\":\"NO_MOVIE_IN_RSS\"}", ContentType.Application.Json); return@get }

                    val movieHtml = fetchHtml(movie.second, "$base/")
                    val mdoc = Jsoup.parse(movieHtml, movie.second)

                    val iframeSrcs = mdoc.select("iframe[src]").map { it.attr("abs:src") }.take(10)
                    val dataIds = mdoc.select("[data-id]").map { it.attr("data-id") }.take(10)
                    val dataWatch = mdoc.select("[data-watch]").map { it.attr("data-watch") }.take(10)
                    val dataSrc = mdoc.select("[data-src]").map { it.attr("data-src") }.take(10)
                    val links = mdoc.select("a[href]").filter { a ->
                        val h = a.absUrl("href").lowercase()
                        h.contains("govid") || h.contains("vidsharing") || h.contains("fsdcmo") ||
                        h.contains("voe") || h.contains("filemoon") || h.contains("streamhg") ||
                        h.contains("dood") || h.contains("uqload") || h.contains("/e/") || h.contains("/play/")
                    }.map { it.absUrl("href") }.take(15)

                    val mohix = Regex("""(?:const|var)\s+Mohix\s*=\s*["']([0-9a-fA-F]+)["']""").find(movieHtml)?.groupValues?.get(1)
                    val mohixDecoded = if (mohix != null) decodeHexStr(mohix) else null

                    val ajaxTest = if (dataIds.isNotEmpty()) {
                        try {
                            val resp = httpClient.post("$base/wp-admin/admin-ajax.php") {
                                header("Referer", movie.second)
                                header("X-Requested-With", "XMLHttpRequest")
                                header("Content-Type", "application/x-www-form-urlencoded")
                                setBody("action=get_player&server=${dataIds.first()}")
                            }
                            val body = resp.bodyAsText()
                            val iframe = Jsoup.parse(body).selectFirst("iframe")?.attr("src") ?: ""
                            "{\"code\":${resp.status.value},\"len\":${body.length},\"iframe\":\"${jsonEscape(iframe.take(150))}\"}"
                        } catch (e: Exception) { "{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}" }
                    } else "null"

                    val itemsJson = items.take(5).joinToString(",") {
                        "\"${jsonEscape(it.first.take(50))} -> ${jsonEscape(it.second.take(100))}\""
                    }

                    call.respondText("{" +
                        "\"base\":\"${jsonEscape(base)}\"," +
                        "\"rssUrl\":\"${jsonEscape(rssUrl)}\"," +
                        "\"items\":[$itemsJson]," +
                        "\"movieTitle\":\"${jsonEscape(movie.first.take(60))}\"," +
                        "\"movieUrl\":\"${jsonEscape(movie.second.take(150))}\"," +
                        "\"movieHtmlLen\":${movieHtml.length}," +
                        "\"iframeSrcs\":[" + iframeSrcs.joinToString(",") { "\"${jsonEscape(it.take(120))}\"" } + "]," +
                        "\"dataIds\":[" + dataIds.joinToString(",") { "\"${jsonEscape(it)}\"" } + "]," +
                        "\"dataWatch\":[" + dataWatch.joinToString(",") { "\"${jsonEscape(it.take(120))}\"" } + "]," +
                        "\"dataSrc\":[" + dataSrc.joinToString(",") { "\"${jsonEscape(it.take(120))}\"" } + "]," +
                        "\"links\":[" + links.joinToString(",") { "\"${jsonEscape(it.take(120))}\"" } + "]," +
                        "\"mohix\":" + (if (mohix != null) "\"${jsonEscape(mohix.take(60))}\"" else "null") + "," +
                        "\"mohixDecoded\":" + (if (mohixDecoded != null) "\"${jsonEscape(mohixDecoded.take(120))}\"" else "null") + "," +
                        "\"ajaxTest\":$ajaxTest" +
                        "}", ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/mycima") {
                val name = call.request.queryParameters["name"] ?: "Spider man"
                try {
                    val r = resolveMyCima(name)
                    if (r == null) { call.respondText("{\"success\":false,\"error\":\"MYCIMA_NO_LINK\"}", ContentType.Application.Json); return@get }
                    call.respondText("{\"success\":true,\"source\":\"mycima\",\"kind\":\"${r["kind"]}\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}", ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/anime4up") {
                val name = call.request.queryParameters["name"] ?: "Naruto"
                try {
                    val r = resolveAnime4up(name)
                    if (r == null) { call.respondText("{\"success\":false,\"error\":\"ANIME4UP_NO_LINK\"}", ContentType.Application.Json); return@get }
                    call.respondText("{\"success\":true,\"source\":\"${r["source"]}\",\"kind\":\"${r["kind"]}\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}", ContentType.Application.Json)
                } catch (e: Exception) { call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json) }
            }

            get("/api/witanime") {
                val name = call.request.queryParameters["name"] ?: "Naruto"
                try {
                    val r = resolveWitAnime(name)
                    if (r == null) { call.respondText("{\"success\":false,\"error\":\"WITANIME_NO_LINK\"}", ContentType.Application.Json); return@get }
                    call.respondText("{\"success\":true,\"source\":\"${r["source"]}\",\"kind\":\"${r["kind"]}\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}", ContentType.Application.Json)
                } catch (e: Exception) { call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json) }
            }

            get("/api/qisat") {
                val name = call.request.queryParameters["name"] ?: "عثمان"
                try {
                    val r = resolveQisatTv(name)
                    if (r == null) { call.respondText("{\"success\":false,\"error\":\"QISAT_NO_LINK\"}", ContentType.Application.Json); return@get }
                    call.respondText("{\"success\":true,\"source\":\"${r["source"]}\",\"kind\":\"${r["kind"]}\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}", ContentType.Application.Json)
                } catch (e: Exception) { call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json) }
            }

            get("/api/anime") {
                val name = call.request.queryParameters["name"] ?: "Naruto"
                val r = try { resolveAnime4up(name) } catch (_: Exception) { null }
                    ?: try { resolveWitAnime(name) } catch (_: Exception) { null }
                if (r == null) { call.respondText("{\"success\":false,\"error\":\"ANIME_NO_LINK\"}", ContentType.Application.Json); return@get }
                call.respondText("{\"success\":true,\"source\":\"${r["source"]}\",\"kind\":\"${r["kind"]}\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}", ContentType.Application.Json)
            }

            get("/api/turkish") {
                val name = call.request.queryParameters["name"] ?: "عثمان"
                try {
                    val r = resolveQisatTv(name)
                    if (r == null) { call.respondText("{\"success\":false,\"error\":\"TURKISH_NO_LINK\"}", ContentType.Application.Json); return@get }
                    call.respondText("{\"success\":true,\"source\":\"${r["source"]}\",\"kind\":\"${r["kind"]}\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}", ContentType.Application.Json)
                } catch (e: Exception) { call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json) }
            }

            get("/api/debug-search") {
                val name = call.request.queryParameters["name"] ?: "Inception"
                try {
                    val base = resolveFinalBase()
                    val searchUrl = "$base/?s=" + name.trim().replace(" ", "+")
                    val resp = httpClient.get(searchUrl) {
                        header("User-Agent", UA)
                        header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                        header("Referer", "$base/")
                    }
                    val html = resp.bodyAsText()
                    val doc = Jsoup.parse(html, base)
                    val allLinks = doc.select("a[href]").take(50).map { a ->
                        val href = a.absUrl("href"); val txt = a.text().take(80); "$href | $txt"
                    }
                    val containsQuery = html.lowercase().contains(name.lowercase())
                    val movieUrl = findMovieLink(doc, name, base)
                    val json = "{" +
                        "\"status\":${resp.status.value}," +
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
                val cacheKey = if (force == null) name else "$name@$force"
                val now = System.currentTimeMillis()
                watchCache[cacheKey]?.let { (json, ts) ->
                    if (now - ts < 600_000) { call.respondText(json, ContentType.Application.Json); return@get }
                }

                val arabJson: String? = if (force == "mycima") null else try {
                    val base = resolveFinalBase()
                    val searchHtml = fetchHtml("$base/?s=" + name.trim().replace(" ", "+"), "$base/")
                    val movieUrl = Jsoup.parse(searchHtml, base).select("a[href]").firstOrNull { a ->
                        val href = a.absUrl("href"); val txt = a.text()
                        href.startsWith(base) && href.removePrefix(base).trim('/').isNotEmpty() &&
                            !href.contains("/category/") && !href.contains("/home") &&
                            !href.contains("/page/") && !href.contains("/tag/") &&
                            txt.contains(name, true)
                    }?.absUrl("href")
                    if (movieUrl == null) null else {
                        val guess = movieUrl.trimEnd('/') + "/watch"
                        var watchUrl = guess
                        var watchDoc: Document? = try {
                            val d = Jsoup.parse(fetchHtml(guess, movieUrl), guess)
                            if (d.selectFirst("iframe#videoIframe") != null) d else null
                        } catch (_: Exception) { null }
                        if (watchDoc == null) {
                            val movieHtml = fetchHtml(movieUrl, "$base/")
                            watchUrl = Jsoup.parse(movieHtml, movieUrl).selectFirst("a.watch__btn")?.absUrl("href") ?: guess
                            watchDoc = Jsoup.parse(fetchHtml(watchUrl, movieUrl), watchUrl)
                        }
                        val playUrl = watchDoc.selectFirst("iframe#videoIframe")?.absUrl("src")
                        if (playUrl == null) null else {
                            val altServers = watchDoc.select("#watch li[data-link]").mapNotNull { it.attr("data-link").takeIf { s -> s.isNotBlank() } }
                            "{\"success\":true,\"source\":\"arabseed\",\"kind\":\"play\",\"base\":\"" + jsonEscape(base) + "\",\"playUrl\":\"" + jsonEscape(playUrl) + "\",\"referer\":\"https://govid.live/\",\"altServers\":[" +
                                altServers.joinToString(",") { "\"" + jsonEscape(it) + "\"" } + "]}"
                        }
                    }
                } catch (_: Exception) { null }

                if (arabJson != null) {
                    watchCache[cacheKey] = arabJson to now
                    call.respondText(arabJson, ContentType.Application.Json); return@get
                }

                val myJson: String? = if (force == "arabseed") null else try {
                    val r = resolveMyCima(name)
                    if (r == null) null else
                        "{\"success\":true,\"source\":\"mycima\",\"kind\":\"m3u8\",\"m3u8\":\"" + jsonEscape(r["url"]!!) + "\",\"referer\":\"" + jsonEscape(r["referer"]!!) + "\",\"altServers\":[]}"
                } catch (_: Exception) { null }

                if (myJson != null) {
                    watchCache[cacheKey] = myJson to now
                    call.respondText(myJson, ContentType.Application.Json); return@get
                }

                call.respondText("{\"success\":false,\"error\":\"ALL_SOURCES_FAILED\"}", ContentType.Application.Json)
            }

            get("/api/extract") {
                val name = call.request.queryParameters["name"] ?: "Inception"
                try {
                    val base = resolveFinalBase()
                    val searchHtml = fetchHtml("$base/?s=" + name.trim().replace(" ", "+"), "$base/")
                    val movieUrl = findMovieLink(Jsoup.parse(searchHtml, base), name, base)
                    if (movieUrl == null) { call.respondText("{\"step\":\"search\",\"error\":\"NO_MOVIE_LINK\",\"base\":\"$base\"}", ContentType.Application.Json); return@get }
                    val movieHtml = fetchHtml(movieUrl, "$base/")
                    val watchUrl = Jsoup.parse(movieHtml, movieUrl).selectFirst("a.watch__btn")?.absUrl("href")
                        ?: (movieUrl.trimEnd('/') + "/watch")
                    val watchHtml = fetchHtml(watchUrl, movieUrl)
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
                    val testResp = httpClient.get(m3u8) { header("Referer", "https://govid.live/") }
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
    }.start(wait = true)
                                    }
