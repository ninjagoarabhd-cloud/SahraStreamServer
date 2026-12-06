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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

private val ARABSEED_DOMAINS = listOf("https://arabseed.trade")
private var BASE = ARABSEED_DOMAINS.first()

private val MYCIMA_GATEWAYS = listOf(
    "https://mycima.gdn",
    "https://mycima.agency",
    "https://mycima.study",
    "https://mycima.house"
)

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

private suspend fun resolveMyCima(query: String, episode: Int? = null): Map<String, String>? {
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
    var mdoc = Jsoup.parse(movieHtml, movie.second)
    if (episode != null) {
        runCatching {
            val epLink = mdoc.select("a[href]").map { a ->
                val href = a.absUrl("href"); val txt = a.text()
                val hd = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
                val num = Regex("""(?:الحلقة|حلقة|episode|ep)[-\\s]*(\\d+)""", RegexOption.IGNORE_CASE).find(txt)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("""(?:الحلقة|حلقة|episode|ep)[-\\s]*(\\d+)""", RegexOption.IGNORE_CASE).find(hd)?.groupValues?.get(1)?.toIntOrNull()
                num to href
            }.firstOrNull { it.first == episode && it.second != movie.second }?.second
            if (epLink != null) mdoc = Jsoup.parse(fetchHtml(epLink, movie.second), epLink)
        }
    }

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

// ==================== التركي + الأنمي ====================

private val QISAT_GATEWAYS = listOf("https://qesset.com", "https://esheeeq.my", "https://3iskk.xyz")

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
    val epTarget = if (episode != null) epAnchors.map { a ->
        val hd = runCatching { URLDecoder.decode(a.attr("href"), "UTF-8") }.getOrDefault(a.attr("href"))
        val num = Regex("""(?:الحلقة|حلقة|episode|ep)[-\\s]*(\\d+)""", RegexOption.IGNORE_CASE).find(hd)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""[-/](\\d{1,4})/?$""").find(hd)?.groupValues?.get(1)?.toIntOrNull()
        num to absUrl(mainUrl, a.attr("href"))
    }.firstOrNull { it.first == episode }?.second else null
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

suspend fun resolveQisatTv(query: String, episode: Int? = null): Map<String, String>? {
    for (base in qisatBases()) {
        runCatching { resolveQisatOnBase(base, query, episode) }.getOrNull()?.let { return it }
    }
    return null
}

// ==================== AnimeSlayer (anslayer.com) ====================

private fun ansEncryptToken(seed: String): String {
    val sha1 = "44D8B79265DDBB9C887320F64521A76D72F6D7D4"
    val keyBytes = (seed.take(10) + sha1.take(22)).take(16).toByteArray(Charsets.UTF_8)
    val plain = "{\"uhy\":\"com.anslayer\",\"dma\":47,\"mvd\":\"1.5.10\",\"vko\":\"$sha1\"}"
    val cipher = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding")
    cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(keyBytes, "AES"))
    return Base64.getEncoder().encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
}

private fun ansDecryptStreams(body: String): List<String> {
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

suspend fun resolveAnimeSlayer(query: String, episode: Int? = null): Map<String, String>? {
    val api = "https://anslayer.com/anime/public"
    val cid = "android-app2"; val csec = "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd"
    val jsonParam = urlEncode("{\"list_type\":\"anime_list\",\"anime_name\":\"$query\",\"limit\":30}")
    val searchBody = runCatching {
        httpClient.get("$api/animes/get-published-animes?json=$jsonParam") {
            header("Client-Id", cid); header("Client-Secret", csec)
            header("Accept", "application/json"); header("User-Agent", UA)
        }.bodyAsText()
    }.getOrNull().orEmpty()
    if (searchBody.isBlank()) return null
    val ids = Regex(""""anime_id"\s*:\s*"?(\d+)"?""").findAll(searchBody).map { it.groupValues[1] }.toList()
    val names = Regex(""""anime_name"\s*:\s*"([^"]*)"""").findAll(searchBody).map { it.groupValues[1] }.toList()
    val pairs = ids.zip(names)
    val target = normTitle(query)
    val id = pairs.firstOrNull { normTitle(it.second) == target }?.first
        ?: pairs.firstOrNull { normTitle(it.second).contains(target) || target.contains(normTitle(it.second)) }?.first
        ?: return null
    val detailsBody = runCatching {
        httpClient.get("$api/anime/get-anime-details?anime_id=$id&fetch_episodes=Yes&more_info=Yes") {
            header("Client-Id", cid); header("Client-Secret", csec)
            header("Accept", "application/json"); header("User-Agent", UA)
        }.bodyAsText()
    }.getOrNull().orEmpty()
    if (detailsBody.isBlank()) return null

    val epPos = Regex(""""episode_number"\s*:\s*"?(\d+)"?""").findAll(detailsBody).map { it.range.first to it.groupValues[1].toIntOrNull() }.toList()
    val serverPos = Regex(""""episode_server_name"\s*:\s*"([^"]*)"""").findAll(detailsBody).map { it.range.first to it.groupValues[1] }.toList()
    val urlPos = Regex(""""episode_url"\s*:\s*"([^"]+)"""").findAll(detailsBody).map {
        it.range.first to it.groupValues[1].replace("\\/", "/").replace("\\u0026", "&").replace("\\\\", "\\")
    }.toList()
    val servers = serverPos.zip(urlPos).map { (sp, up) -> sp.first to (sp.second to up.second) }
    val episodes = epPos.mapIndexed { i, (pos, num) ->
        val end = if (i + 1 < epPos.size) epPos[i + 1].first else detailsBody.length
        num to servers.filter { it.first in pos until end }.map { it.second }
    }.filter { it.second.isNotEmpty() }
    val firstEp = (episodes.firstOrNull { it.first == episode } ?: episodes.firstOrNull())?.second ?: return null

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
            val best = files.firstOrNull { it.contains("hh.mp4") || it.contains("/h.mp4") }
                ?: files.firstOrNull { it.contains("s.mp4") } ?: files.firstOrNull()
            if (best != null) return resultMap("anslayer", "video", best, "")
        } else {
            val n = Regex("[?&]n=([^&]+)").find(sUrl)?.groupValues?.get(1) ?: continue
            for (mu in listOf(
                "https://anslayer.com/la/public/api/f2?n=$n",
                "https://anslayer.com/la/public/api/f?n=$n",
                "https://a-reslayer.com/la/public/api/f?n=$n",
                "https://a-reslayer.com/la/public/api/f2?n=$n"
            )) {
                val arr = runCatching { httpClient.get(mu) { header("User-Agent", UA) }.bodyAsText() }.getOrNull().orEmpty()
                if (arr.isBlank() || arr == "[]") continue
                val urls = Regex(""""(https?://[^"]+)"""").findAll(arr).map { it.groupValues[1].replace("\\/", "/") }.toList()
                for (u in urls) resolveStaticHost(u, mu, "anslayer")?.let { return it }
            }
        }
    }
    return null
}
private val watchCache = ConcurrentHashMap<String, Triple<String, Long, String>>()
private val negativeCache = ConcurrentHashMap<String, Long>()
private val inflight = ConcurrentHashMap<String, CompletableDeferred<String>>()

private const val NEGATIVE_TTL_MS = 45_000L

private fun ttlForKind(kind: String): Long =
    if (kind == "play") 6L * 3_600_000L else 600_000L

private val sourceSemaphores = mapOf(
    "arabseed" to Semaphore(6),
    "mycima" to Semaphore(6),
    "qisat" to Semaphore(6),
    "anslayer" to Semaphore(6)
)

private fun semaphoreFor(source: String): Semaphore =
    sourceSemaphores[source] ?: Semaphore(6)

private class SourceStats {
    val hits = AtomicLong(0)
    val misses = AtomicLong(0)
    val negative = AtomicLong(0)
    val inflightWaits = AtomicLong(0)
    val refreshes = AtomicLong(0)
}

private val statsMap = mapOf(
    "arabseed" to SourceStats(),
    "mycima" to SourceStats(),
    "qisat" to SourceStats(),
    "anslayer" to SourceStats()
)

private suspend fun singleFlightResolve(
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

                    val epResp = httpClient.get(epUrl) { header("User-Agent", UA); header("Referer", target) }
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
                val ep = call.request.queryParameters["episode"]?.toIntOrNull()
                val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
                val key = "mycima|$name|ep=${ep ?: 1}"
                try {
                    val json = singleFlightResolve(
                        key = key,
                        statSource = "mycima",
                        refresh = refresh,
                        failureJson = "{\"success\":false,\"error\":\"MYCIMA_NO_LINK\"}"
                    ) {
                        val r = semaphoreFor("mycima").withPermit { resolveMyCima(name, ep) }
                        if (r == null) null else {
                            val kind = r["kind"] ?: "m3u8"
                            "{\"success\":true,\"source\":\"mycima\",\"kind\":\"$kind\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}" to kind
                        }
                    }
                    call.respondText(json, ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/anslayer") {
                val name = call.request.queryParameters["name"] ?: "Naruto"
                val ep = call.request.queryParameters["episode"]?.toIntOrNull()
                val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
                val key = "anslayer|$name|ep=${ep ?: 1}"
                try {
                    val json = singleFlightResolve(
                        key = key,
                        statSource = "anslayer",
                        refresh = refresh,
                        failureJson = "{\"success\":false,\"error\":\"ANSLAYER_NO_LINK\"}"
                    ) {
                        val r = semaphoreFor("anslayer").withPermit { resolveAnimeSlayer(name, ep) }
                        if (r == null) null else {
                            val kind = r["kind"] ?: "video"
                            "{\"success\":true,\"source\":\"${r["source"]}\",\"kind\":\"$kind\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}" to kind
                        }
                    }
                    call.respondText(json, ContentType.Application.Json)
                } catch (e: Exception) { call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json) }
            }

            get("/api/qisat") {
                val name = call.request.queryParameters["name"] ?: "عثمان"
                val ep = call.request.queryParameters["episode"]?.toIntOrNull()
                val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
                val key = "qisat|$name|ep=${ep ?: 1}"
                try {
                    val json = singleFlightResolve(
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
                    call.respondText(json, ContentType.Application.Json)
                } catch (e: Exception) { call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json) }
            }

            get("/api/anime") {
                val name = call.request.queryParameters["name"] ?: "Naruto"
                val ep = call.request.queryParameters["episode"]?.toIntOrNull()
                val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
                val key = "anime|$name|ep=${ep ?: 1}"
                try {
                    val json = singleFlightResolve(
                        key = key,
                        statSource = "anslayer",
                        refresh = refresh,
                        failureJson = "{\"success\":false,\"error\":\"ANIME_NO_LINK\"}"
                    ) {
                        val r = try { semaphoreFor("anslayer").withPermit { resolveAnimeSlayer(name, ep) } } catch (_: Exception) { null }
                        if (r == null) null else {
                            val kind = r["kind"] ?: "video"
                            "{\"success\":true,\"source\":\"${r["source"]}\",\"kind\":\"$kind\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}" to kind
                        }
                    }
                    call.respondText(json, ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
                }
            }

            get("/api/turkish") {
                val name = call.request.queryParameters["name"] ?: "عثمان"
                val ep = call.request.queryParameters["episode"]?.toIntOrNull()
                val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
                val key = "turkish|$name|ep=${ep ?: 1}"
                try {
                    val json = singleFlightResolve(
                        key = key,
                        statSource = "qisat",
                        refresh = refresh,
                        failureJson = "{\"success\":false,\"error\":\"TURKISH_NO_LINK\"}"
                    ) {
                        val r = semaphoreFor("qisat").withPermit { resolveQisatTv(name, ep) }
                        if (r == null) null else {
                            val kind = r["kind"] ?: "m3u8"
                            "{\"success\":true,\"source\":\"${r["source"]}\",\"kind\":\"$kind\",\"m3u8\":\"${jsonEscape(r["url"]!!)}\",\"referer\":\"${jsonEscape(r["referer"]!!)}\"}" to kind
                        }
                    }
                    call.respondText(json, ContentType.Application.Json)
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
                val ep = call.request.queryParameters["episode"]?.toIntOrNull()
                val season = call.request.queryParameters["season"]?.toIntOrNull()
                val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
                val cacheKey = (if (force == null) name else "$name@$force") + "|s=" + (season ?: 1) + "|ep=" + (ep ?: 1)
                val statSource = if (force == "mycima") "mycima" else "arabseed"

                try {
                    val outJson = singleFlightResolve(
                        key = cacheKey,
                        statSource = statSource,
                        refresh = refresh,
                        failureJson = "{\"success\":false,\"error\":\"ALL_SOURCES_FAILED\"}"
                    ) {
                        val arabJson: String? = if (force == "mycima") null else try {
                            semaphoreFor("arabseed").withPermit {
                                val base = resolveFinalBase()
                                val searchHtml = fetchHtml("$base/?s=" + name.trim().replace(" ", "+"), "$base/")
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
                                        val epHtml = fetchHtml(current, "$base/")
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
                                                for (page in 1..15) {
                                                    val ajaxBody = runCatching {
                                                        httpClient.post("$base/wp-admin/admin-ajax.php") {
                                                            header("Referer", current)
                                                            header("X-Requested-With", "XMLHttpRequest")
                                                            header("Content-Type", "application/x-www-form-urlencoded")
                                                            header("User-Agent", UA)
                                                            setBody("action=$ajaxAction&season=$seasonId&page=$page")
                                                        }.bodyAsText()
                                                    }.getOrNull().orEmpty()
                                                    if (ajaxBody.isBlank() || ajaxBody == "0" || ajaxBody == "-1") break
                                                    val epAnchors = Jsoup.parse(ajaxBody, base).select("a[href]")
                                                    if (epAnchors.isEmpty()) break
                                                    val match = epAnchors.map { a ->
                                                        val href = a.absUrl("href"); val txt = a.text()
                                                        val hd = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
                                                        val num = Regex("""(?:الحلقة|حلقة|episode|ep)[-\s]*(\d+)""", RegexOption.IGNORE_CASE).find(hd)?.groupValues?.get(1)?.toIntOrNull()
                                                            ?: Regex("""(?:الحلقة|حلقة|episode|ep)[-\s]*(\d+)""", RegexOption.IGNORE_CASE).find(txt)?.groupValues?.get(1)?.toIntOrNull()
                                                        num to href
                                                    }.firstOrNull { it.first == ep }?.second
                                                    if (match != null) {
                                                        movieUrl = match
                                                        foundByAjax = true
                                                        break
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
                                val finalUrl = movieUrl
                                if (finalUrl == null) null else {
                                    val guess = finalUrl.trimEnd('/') + "/watch"
                                    var watchUrl = guess
                                    var watchDoc: Document? = try {
                                        val d = Jsoup.parse(fetchHtml(guess, finalUrl), guess)
                                        if (d.selectFirst("iframe#videoIframe") != null) d else null
                                    } catch (_: Exception) { null }
                                    if (watchDoc == null) {
                                        val movieHtml = fetchHtml(finalUrl, "$base/")
                                        watchUrl = Jsoup.parse(movieHtml, finalUrl).selectFirst("a.watch__btn")?.absUrl("href") ?: guess
                                        watchDoc = Jsoup.parse(fetchHtml(watchUrl, finalUrl), watchUrl)
                                    }
                                    val playUrl = watchDoc.selectFirst("iframe#videoIframe")?.absUrl("src")
                                    if (playUrl == null) null else {
                                        val altServers = watchDoc.select("#watch li[data-link]").mapNotNull { it.attr("data-link").takeIf { s -> s.isNotBlank() } }
                                        "{\"success\":true,\"source\":\"arabseed\",\"kind\":\"play\",\"base\":\"" + jsonEscape(base) + "\",\"playUrl\":\"" + jsonEscape(playUrl) + "\",\"referer\":\"https://govid.live/\",\"altServers\":[" +
                                            altServers.joinToString(",") { "\"" + jsonEscape(it) + "\"" } + "]}"
                                    }
                                }
                            }
                        } catch (_: Exception) { null }

                        if (arabJson != null) {
                            arabJson to "play"
                        } else {
                            val myJson: String? = if (force == "arabseed") null else try {
                                semaphoreFor("mycima").withPermit {
                                    val r = resolveMyCima(name, ep)
                                    if (r == null) null else
                                        "{\"success\":true,\"source\":\"mycima\",\"kind\":\"m3u8\",\"m3u8\":\"" + jsonEscape(r["url"]!!) + "\",\"referer\":\"" + jsonEscape(r["referer"]!!) + "\",\"altServers\":[]}"
                                }
                            } catch (_: Exception) { null }
                            if (myJson != null) myJson to "m3u8" else null
                        }
                    }
                    call.respondText(outJson, ContentType.Application.Json)
                } catch (e: Exception) {
                    call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json)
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
