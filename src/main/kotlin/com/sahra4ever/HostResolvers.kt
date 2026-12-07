package com.sahra4ever

import org.jsoup.Jsoup
import java.net.URI

private val STREAMHG_DOMAINS = listOf("https://hanerix.com", "https://vibuxer.com", "https://hgplaycdn.com")
private val STREAMHG_EMBED_HOSTS = listOf(
    "hanerix.com", "vibuxer.com", "hgplaycdn.com",
    "hgcloud.to", "hglink.to", "streamwish.to", "streamwish.com", "streamwish.net",
    "strwish.com", "awish.pro", "dwish.pro", "mwish.pro"
)

suspend fun resolveStreamWish(embedUrl: String): Pair<String, String>? = try {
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

suspend fun resolveStreamRuby(embedUrl: String): Pair<String, String>? = try {
    val page = fetchHtml(embedUrl, embedUrl)
    val unpacked = unpackPacker(page) ?: page
    val m3u8 = Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").find(unpacked)?.groupValues?.get(1)
        ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(unpacked)?.groupValues?.get(0)
    if (m3u8 != null) m3u8 to embedUrl else null
} catch (_: Exception) { null }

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

suspend fun resolvePackerM3u8(embedUrl: String): Pair<String, String>? = try {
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

suspend fun resolveStaticHost(embedUrl: String, referer: String, sourceName: String): Map<String, String>? {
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
