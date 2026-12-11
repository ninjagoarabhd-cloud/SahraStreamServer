package com.sahra4ever

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

// Selectors and embed patterns adapted from ramailo1/arprov (MIT, MyCimaProvider)
val MYCIMA_GATEWAYS = listOf(
    "https://mycima.gdn",
    "https://mycima.agency",
    "https://mycima.study",
    "https://mycima.house",
    "https://mycima.fly"
)

private var cachedMyCimaBase: Pair<String, Long>? = null
private val mycimaMutex = Mutex()
private var lastMyCimaRequestTs: Long = 0L

private suspend fun mycimaRateLimit(minGapMs: Long = 1200L) {
    mycimaMutex.withLock {
        val now = System.currentTimeMillis()
        val elapsed = now - lastMyCimaRequestTs
        if (elapsed in 0 until minGapMs) {
            delay(minGapMs - elapsed)
        }
        lastMyCimaRequestTs = System.currentTimeMillis()
    }
}

private suspend fun fetchMyCimaHtml(url: String, referer: String? = null): Pair<String, String> {
    mycimaRateLimit()
    val resp = scrapeClient.get(url) {
        header("User-Agent", UA)
        header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        header("Accept-Language", "en-US,en;q=0.9,ar;q=0.8")
        header("Sec-Ch-Ua", "\"Chromium\";v=\"122\", \"Not(A:Brand\";v=\"24\", \"Google Chrome\";v=\"122\"")
        header("Sec-Ch-Ua-Mobile", "?0")
        header("Sec-Ch-Ua-Platform", "\"Windows\"")
        header("Sec-Fetch-Dest", "document")
        header("Sec-Fetch-Mode", "navigate")
        header("Sec-Fetch-Site", if (referer != null) "same-origin" else "none")
        header("Upgrade-Insecure-Requests", "1")
        if (referer != null) header("Referer", referer)
    }
    return resp.request.url.toString() to resp.bodyAsText()
}

private fun isMyCimaBlocked(
    body: String,
    expectedUrl: String? = null,
    actualUrl: String? = null
): Boolean {
    if (body.length < 5000) return true
    if (isRealChallenge(body)) return true

    val low = body.lowercase()
    if (
        low.contains("security verification") ||
        low.contains("performing security verification") ||
        low.contains("verify you are human") ||
        low.contains("just a moment") ||
        low.contains("access denied") ||
        low.contains("verifying you are not a bot") ||
        low.contains("checking your browser") ||
        low.contains("enable javascript and cookies") ||
        low.contains("attention required! | cloudflare") ||
        low.contains("#challenge-form") ||
        low.contains("id=\"challenge-form\"") ||
        low.contains("id='challenge-form'") ||
        low.contains("#turnstile-wrapper") ||
        low.contains("id=\"turnstile-wrapper\"") ||
        low.contains("id='turnstile-wrapper'")
    ) {
        return true
    }

    if (!expectedUrl.isNullOrBlank() && !actualUrl.isNullOrBlank()) {
        val expectedPath = runCatching { URI(expectedUrl).path.orEmpty().trim('/') }.getOrDefault("")
        val actualPath = runCatching { URI(actualUrl).path.orEmpty().trim('/') }.getOrDefault("")
        if (expectedPath.isNotEmpty() && actualPath.isEmpty()) {
            return true
        }
    }

    return false
}

private fun decodeMyCimaB64(raw: String): String? {
    val clean = raw.trim().replace("_", "/").replace("-", "+")
    val padded = when (clean.length % 4) {
        2 -> "$clean=="
        3 -> "$clean="
        else -> clean
    }
    return runCatching {
        String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
    }.getOrNull()
}

private suspend fun resolveMyCimaEmbedFallback(url: String, referer: String): Pair<String, String>? {
    val hostLow = url.lowercase()
    val isKnownHost = hostLow.contains("hglink") || hostLow.contains("vinovo") ||
        hostLow.contains("mxdrop") || hostLow.contains("dsvplay") ||
        hostLow.contains("fdewsdc") || hostLow.contains("linkfas2") ||
        hostLow.contains("/e/") || hostLow.contains("/play/")
    if (!isKnownHost) return null

    return runCatching {
        val (finalUrl, html) = fetchMyCimaHtml(url, referer)
        val unpacked = unpackPacker(html) ?: html

        val mohix = Regex("""(?:const|var)\s+Mohix\s*=\s*["']([0-9a-fA-F]+)["']""")
            .find(unpacked)?.groupValues?.get(1)
        if (!mohix.isNullOrBlank()) {
            val decoded = hexToUrl(mohix)
            if (decoded.startsWith("http")) return@runCatching decoded to finalUrl
        }

        val direct = Regex("""file\s*:\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(unpacked)?.groupValues?.get(1)
            ?: Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
                .find(unpacked)?.value
            ?: Regex("""https?://[^\s"'<>\\]+\.mp4[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
                .find(unpacked)?.value
        if (!direct.isNullOrBlank() && direct.startsWith("http")) {
            return@runCatching direct to finalUrl
        }

        val nestedIframe = Jsoup.parse(html, finalUrl).selectFirst("iframe[src]")?.absUrl("src")
        if (!nestedIframe.isNullOrBlank() && nestedIframe.startsWith("http") && nestedIframe != url) {
            val r = resolvePackerM3u8(nestedIframe)
                ?: resolveStreamWish(nestedIframe)
                ?: resolveStreamRuby(nestedIframe)
            if (r != null) return@runCatching r
        }
        null
    }.getOrNull()
}

private data class GatewayProbeResult(
    val gateway: String,
    val host: String,
    val body: String,
    val length: Int
)

suspend fun resolveMyCimaBase(exclude: Set<String> = emptySet()): String {
    val now = System.currentTimeMillis()
    if (exclude.isEmpty()) {
        cachedMyCimaBase?.let { (b, ts) -> if (now - ts < 600_000) return b }
    }

    val excludeNorm = exclude.map { it.trimEnd('/').lowercase() }.toSet()
    val candidates = MYCIMA_GATEWAYS.filter { g ->
        val gNorm = g.trimEnd('/').lowercase()
        val gHost = runCatching { URI(g).host?.lowercase() }.getOrNull()
        gNorm !in excludeNorm && (gHost == null || excludeNorm.none { it.contains(gHost) })
    }

    val probes = coroutineScope {
        candidates.map { g ->
            async {
                runCatching {
                    val resp = scrapeClient.get("$g/") {
                        header("User-Agent", UA)
                        header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                        header("Accept-Language", "en-US,en;q=0.9,ar;q=0.8")
                        header("Sec-Ch-Ua", "\"Chromium\";v=\"122\", \"Not(A:Brand\";v=\"24\", \"Google Chrome\";v=\"122\"")
                        header("Sec-Ch-Ua-Mobile", "?0")
                        header("Sec-Ch-Ua-Platform", "\"Windows\"")
                        header("Sec-Fetch-Dest", "document")
                        header("Sec-Fetch-Mode", "navigate")
                        header("Sec-Fetch-Site", "none")
                        header("Upgrade-Insecure-Requests", "1")
                    }
                    if (resp.status.value != 200) return@runCatching null
                    val body = resp.bodyAsText()
                    if (isMyCimaBlocked(body)) return@runCatching null
                    val finalUrl = resp.request.url.toString()
                    val host = try { URI(finalUrl).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { g }
                    GatewayProbeResult(g, host, body, body.length)
                }.getOrNull()
            }
        }.awaitAll().filterNotNull()
    }

    val duplicateLengths = probes.groupingBy { it.length }.eachCount().filterValues { it >= 2 }.keys
    val cleanProbes = probes.filter { it.length !in duplicateLengths }

    val chosen = cleanProbes.firstOrNull()
        ?: probes.firstOrNull { it.body.contains("GridItem") || it.body.contains("?s=") }
        ?: throw IllegalStateException("MYCIMA_ALL_GATEWAYS_FAILED")
    var host = chosen.host
    val doc = Jsoup.parse(chosen.body, host)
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
}

private data class MyCimaSearchItem(
    val title: String,
    val href: String,
    val isSeries: Boolean,
    val isMovie: Boolean
)

suspend fun resolveMyCima(query: String, episode: Int? = null): Map<String, String>? {
    val enc = URLEncoder.encode(query.trim(), "UTF-8")
    val q = normTitle(query)
    if (q.isEmpty()) return null

    val excludedGateways = mutableSetOf<String>()
    var activeBase: String? = null
    var activePageUrl: String? = null
    var activePageHtml: String? = null

    for (attempt in 1..3) {
        val base = try {
            resolveMyCimaBase(excludedGateways)
        } catch (_: Exception) {
            return null
        }

        val searchUrl = "$base/?s=$enc"
        val (searchFinalUrl, searchHtml) = runCatching {
            fetchMyCimaHtml(searchUrl, "$base/")
        }.getOrNull() ?: run {
            cachedMyCimaBase = null
            excludedGateways.add(base)
            continue
        }

        if (isMyCimaBlocked(searchHtml, searchUrl, searchFinalUrl)) {
            cachedMyCimaBase = null
            excludedGateways.add(base)
            continue
        }

        val sdoc = Jsoup.parse(searchHtml, base)
        val gridItems = sdoc.select("div#MainFiltar > .GridItem, .GridItem").mapNotNull { el ->
            val a = el.selectFirst("a[href]") ?: return@mapNotNull null
            val t = el.selectFirst("a > strong")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: a.attr("title").trim().takeIf { it.isNotBlank() }
                ?: el.selectFirst("strong")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: a.text().trim()
            val href = a.absUrl("href")
            if (t.isBlank() || href.isBlank()) return@mapNotNull null

            val decodedPath = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href).lowercase()
            val isSeries = decodedPath.contains("/series/") ||
                decodedPath.contains("/anime/") ||
                decodedPath.contains("مسلسل") ||
                decodedPath.contains("حلقة")
            val isMovie = decodedPath.contains("/movies/") || decodedPath.contains("/film/")
            MyCimaSearchItem(t, href, isSeries, isMovie)
        }

        val matched = gridItems.filter { item ->
            val nt = normTitle(item.title)
            nt == q || nt.contains(q) || (nt.length >= 4 && q.contains(nt))
        }.sortedWith(
            compareByDescending<MyCimaSearchItem> { normTitle(it.title) == q }
                .thenByDescending { item ->
                    if (episode == null) {
                        when {
                            item.isMovie -> 2
                            !item.isSeries -> 1
                            else -> 0
                        }
                    } else {
                        when {
                            item.isSeries -> 2
                            !item.isMovie -> 1
                            else -> 0
                        }
                    }
                }
        )

        var targetUrl = matched.firstOrNull()?.href

        if (targetUrl == null && gridItems.isEmpty()) {
            val rssUrl = "$base/search/$enc/feed/"
            val (rssFinalUrl, fallbackRss) = runCatching {
                fetchMyCimaHtml(rssUrl, "$base/")
            }.getOrNull() ?: ("" to "")
            if (fallbackRss.isNotBlank() && !isMyCimaBlocked(fallbackRss, rssUrl, rssFinalUrl)) {
                val rssItems = Regex("<item[^>]*>([\\s\\S]*?)</item>").findAll(fallbackRss).map { m ->
                    val b = m.groupValues[1]
                    val t = Regex("<title>([^<]*)</title>").find(b)?.groupValues?.get(1)?.trim() ?: ""
                    val l = Regex("<link>([^<]*)</link>").find(b)?.groupValues?.get(1)?.trim() ?: ""
                    t to l
                }.toList()
                targetUrl = rssItems.firstOrNull { normTitle(it.first) == q }?.second
                    ?: rssItems.firstOrNull { normTitle(it.first).contains(q) }?.second
            }
        }

        val pageUrl = targetUrl ?: return null

        val (movieFinalUrl, movieHtml) = runCatching {
            fetchMyCimaHtml(pageUrl, "$base/")
        }.getOrNull() ?: run {
            cachedMyCimaBase = null
            excludedGateways.add(base)
            continue
        }

        if (isMyCimaBlocked(movieHtml, pageUrl, movieFinalUrl)) {
            cachedMyCimaBase = null
            excludedGateways.add(base)
            continue
        }

        activeBase = base
        activePageUrl = movieFinalUrl
        activePageHtml = movieHtml
        break
    }

    val base = activeBase ?: return null
    val pageUrl = activePageUrl ?: return null
    val movieHtml = activePageHtml ?: return null

    var activeUrl = pageUrl
    var mdoc = Jsoup.parse(movieHtml, pageUrl)

    if (episode != null) {
        runCatching {
            val epPool = mdoc.select(".Episodes--Seasons--Episodes a[href], .List--Seasons--Episodes a[href], a[href]")
            val epLink = epPool.map { a ->
                val href = a.absUrl("href"); val txt = a.text()
                val hd = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
                val num = Regex("""(?:الحلقة|حلقة|episode|ep)[-\s]*(\d+)""", RegexOption.IGNORE_CASE).find(txt)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("""(?:الحلقة|حلقة|episode|ep)[-\s]*(\d+)""", RegexOption.IGNORE_CASE).find(hd)?.groupValues?.get(1)?.toIntOrNull()
                num to href
            }.firstOrNull { it.first == episode && it.second != pageUrl }?.second
            if (epLink != null) {
                val (epFinalUrl, epHtml) = fetchMyCimaHtml(epLink, pageUrl)
                if (!isMyCimaBlocked(epHtml, epLink, epFinalUrl)) {
                    activeUrl = epFinalUrl
                    mdoc = Jsoup.parse(epHtml, epFinalUrl)
                }
            }
        }
    }

    val cand = mutableListOf<String>()

    fun addWatchCandidate(rawInput: String) {
        val raw = rawInput.trim()
        if (raw.isBlank()) return
        val b64 = Regex("""(?:mycima(?:fsd|vsd|fs|vs)|slp_watch)=([A-Za-z0-9+/=_-]+)""").find(raw)?.groupValues?.get(1)
        val dec = (b64 ?: if (!raw.startsWith("http") && raw.length > 12) raw else null)?.let { decodeMyCimaB64(it) }
        if (dec != null && dec.startsWith("http")) cand.add(dec)
        else if (raw.startsWith("http")) cand.add(raw)
    }

    mdoc.select("[data-watch], [slp_watch]").forEach { el ->
        addWatchCandidate(el.attr("data-watch").ifBlank { el.attr("slp_watch") })
    }

    mdoc.select("[data-link], [data-src]").forEach { el ->
        val v = el.attr("data-link").ifBlank { el.attr("data-src") }.trim()
        if (v.startsWith("http")) cand.add(v)
    }

    mdoc.select("ul.List--Download--Wecima--Single a[href], .DownloadsList a[href], a.hoverable[href]").forEach { a ->
        val h = a.absUrl("href").trim()
        if (h.startsWith("http") && !h.contains(base)) cand.add(h)
    }

    val dataIds = mutableListOf<String>()
    mdoc.select("[data-id]").forEach { el ->
        val sid = el.attr("data-id").trim()
        if (sid.isNotBlank()) dataIds.add(sid)
    }

    mdoc.select("script").forEach { script ->
        val js = script.data()
        if (js.isBlank()) return@forEach
        Regex("""data-id\s*[:=]\s*["']?(\d+)["']?""", RegexOption.IGNORE_CASE).findAll(js).forEach { m ->
            val sid = m.groupValues[1].trim()
            if (sid.isNotBlank()) dataIds.add(sid)
        }
        Regex("""data-watch\s*[:=]\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).findAll(js).forEach { m ->
            addWatchCandidate(m.groupValues[1])
        }
    }

    dataIds.distinct().take(5).forEach { sid ->
        runCatching {
            mycimaRateLimit()
            val ajaxResp = scrapeClient.post("$base/wp-admin/admin-ajax.php") {
                header("Referer", activeUrl)
                header("X-Requested-With", "XMLHttpRequest")
                header("Content-Type", "application/x-www-form-urlencoded")
                header("User-Agent", UA)
                setBody("action=get_player&server=$sid")
            }.bodyAsText()
            val iframeSrc = Jsoup.parse(ajaxResp, activeUrl).selectFirst("iframe[src]")?.absUrl("src")
            if (!iframeSrc.isNullOrBlank() && iframeSrc.startsWith("http")) {
                cand.add(iframeSrc)
            }
        }
    }

    val pageRaw = mdoc.html()
    Regex("""/play/([A-Za-z0-9+/=_-]+)""").findAll(pageRaw).forEach { m ->
        val dec = decodeMyCimaB64(m.groupValues[1])
        if (!dec.isNullOrBlank() && dec.startsWith("http")) cand.add(dec)
    }
    Regex("""/e/(\d+)/?""").findAll(pageRaw).forEach { m ->
        cand.add("$base/e/${m.groupValues[1]}/")
    }

    mdoc.select("iframe[src]").forEach { f ->
        val s = f.absUrl("src")
        if (s.startsWith("http") && !s.contains(base)) cand.add(s)
    }

    for (c in cand.distinct()) {
        val r = resolvePackerM3u8(c)
            ?: resolveStreamWish(c)
            ?: resolveStreamRuby(c)
            ?: resolveMyCimaEmbedFallback(c, activeUrl)
        if (r != null) {
            val kind = if (r.first.contains(".mp4", ignoreCase = true)) "video" else "m3u8"
            return mapOf(
                "source" to "mycima",
                "kind" to kind,
                "url" to r.first,
                "referer" to r.second
            )
        }
    }
    return null
}
