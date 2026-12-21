package com.sahra4ever

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder

private val ARABSEED_DOMAINS = listOf("https://arabseed.trade", "https://arabseed.ing", "https://arabseed.tv", "https://m.myseed.tv")
private val ARABSEED_PROXY = (System.getenv("ARABSEED_PROXY")?.trim().takeIf { !it.isNullOrBlank() } ?: "https://sahra-proxy.success1mindset.workers.dev").trimEnd('/')
var BASE = ARABSEED_DOMAINS.first()

private var cachedFinalBase: Pair<String, Long>? = null
private val BASE_LOCK = Any()

suspend fun arabSeedFetch(url: String, referer: String? = null): Pair<Int, Pair<String, String>> {
    val proxiedUrl = "$ARABSEED_PROXY/?url=" + URLEncoder.encode(url, "UTF-8")
    val resp = scrapeClient.get(proxiedUrl) {
        header("User-Agent", UA)
        header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        if (!referer.isNullOrBlank()) header("Referer", referer)
    }
    val status = resp.status.value
    val finalUrl = resp.headers["X-Final-Url"] ?: url
    val body = resp.bodyAsText()
    return status to (finalUrl to body)
}

suspend fun arabSeedGet(url: String, referer: String? = null): String {
    val (status, finalAndBody) = arabSeedFetch(url, referer)
    if (status !in 200..299) {
        throw IllegalStateException("HTTP $status @ $url")
    }
    return finalAndBody.second
}

suspend fun arabSeedPost(url: String, formBody: String, referer: String): String {
    val proxiedUrl = "$ARABSEED_PROXY/?url=" + URLEncoder.encode(url, "UTF-8")
    return scrapeClient.post(proxiedUrl) {
        header("Content-Type", "application/x-www-form-urlencoded")
        header("X-Requested-With", "XMLHttpRequest")
        header("Referer", referer)
        header("User-Agent", UA)
        setBody(formBody)
    }.bodyAsText()
}

suspend fun resolveFinalBase(): String {
    val now = System.currentTimeMillis()
    cachedFinalBase?.let { (base, ts) -> if (now - ts < 600_000L) return base }
    synchronized(BASE_LOCK) {
        cachedFinalBase?.let { (base, ts) -> if (now - ts < 600_000L) return base }
    }
    var lastError: String? = null
    for (seed in ARABSEED_DOMAINS) {
        val fetched = try {
            arabSeedFetch("$seed/")
        } catch (e: Exception) {
            lastError = "$seed -> ${e.message}"
            continue
        }
        val (status, finalAndBody) = fetched
        val (finalUrl, body) = finalAndBody
        if (status !in 200..299) {
            lastError = "$seed -> HTTP $status"
            continue
        }
        if (isRealChallenge(body)) {
            lastError = "CLOUDFLARE on $seed"
            continue
        }
        var host = try { URI(finalUrl).let { "${it.scheme}://${it.host}" } } catch (_: Exception) { seed }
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
    throw IllegalStateException("CLOUDFLARE or unreachable on all ArabSeed domains ($lastError)")
}

fun findMovieLink(doc: Document, query: String, base: String): String? {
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
