package com.sahra4ever

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

val MYCIMA_GATEWAYS = listOf(
    "https://mycima.gdn",
    "https://mycima.agency",
    "https://mycima.study",
    "https://mycima.house"
)

private var cachedMyCimaBase: Pair<String, Long>? = null
suspend fun resolveMyCimaBase(): String {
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

suspend fun resolveMyCima(query: String, episode: Int? = null): Map<String, String>? {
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
