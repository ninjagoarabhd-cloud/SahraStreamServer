package com.sahra4ever

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withPermit
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

private suspend fun respondWithResolveHeaders(call: ApplicationCall, outcome: ResolveOutcome) {
    call.response.header("X-Cache", outcome.cacheStatus)
    call.response.header("X-Cache-Age", outcome.cacheAgeSec.toString())
    call.response.header("X-Upstream-Ms", outcome.upstreamMs.toString())
    println("[RESOLVE] path=${call.request.local.uri} cache=${outcome.cacheStatus} age=${outcome.cacheAgeSec}s upstream=${outcome.upstreamMs}ms")
    call.respondText(outcome.json, ContentType.Application.Json)
}

fun Routing.registerApiRoutes() {
    registerTitleMatchRoute()
    get("/") { call.respondText("Sahra4Ever Server Running 🚀\nCurrent base: $BASE") }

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

    get("/api/test-mycima") {
        val results = mutableListOf<String>()
        for (g in MYCIMA_GATEWAYS) {
            try {
                val resp = scrapeClient.get("$g/") {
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
                            val ajaxResp = scrapeClient.post(ajaxUrl) {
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
                    val resp = scrapeClient.get(u) { header("User-Agent", UA) }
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
                    val resp = scrapeClient.post("$base/wp-admin/admin-ajax.php") {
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
            val outcome = singleFlightResolve(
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
        val ep = call.request.queryParameters["episode"]?.toIntOrNull()
        val refresh = call.request.queryParameters["refresh"]?.let { it == "1" || it.equals("true", true) } == true
        val key = "turkish|$name|ep=${ep ?: 1}"
        try {
            val outcome = singleFlightResolve(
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
            respondWithResolveHeaders(call, outcome)
        } catch (e: Exception) { call.respondText("{\"success\":false,\"error\":\"${jsonEscape(e.message ?: "unknown")}\"}", ContentType.Application.Json) }
    }

    get("/api/debug-search") {
        val name = call.request.queryParameters["name"] ?: "Inception"
        try {
            val base = resolveFinalBase()
            val searchUrl = "$base/?s=" + name.trim().replace(" ", "+")
            val resp = scrapeClient.get(searchUrl) {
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
        val statSource = when (force) {
            "mycima" -> "mycima"
            "topcinema" -> "topcinema"
            else -> "arabseed"
        }
        var lastStage = when (force) {
            "mycima" -> "mycima-base"
            "topcinema" -> "topcinema-base"
            else -> "search"
        }

        try {
            val outcome = singleFlightResolve(
                key = cacheKey,
                statSource = statSource,
                refresh = refresh,
                failureJson = "{\"success\":false,\"error\":\"ALL_SOURCES_FAILED\"}"
            ) {
                val arabJson: String? = if (force == "mycima" || force == "topcinema") null else try {
                    semaphoreFor("arabseed").withPermit {
                        lastStage = "search"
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
                                lastStage = "series"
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
                                        lastStage = "ajax"
                                        for (page in 1..15) {
                                            val ajaxBody = runCatching {
                                                scrapeClient.post("$base/wp-admin/admin-ajax.php") {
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
                            lastStage = "watch"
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
                                lastStage = "play"
                                val altServers = watchDoc.select("#watch li[data-link]").mapNotNull { it.attr("data-link").takeIf { s -> s.isNotBlank() } }
                                "{\"success\":true,\"source\":\"arabseed\",\"kind\":\"play\",\"base\":\"" + jsonEscape(base) + "\",\"playUrl\":\"" + jsonEscape(playUrl) + "\",\"referer\":\"https://govid.live/\",\"altServers\":[" +
                                    altServers.joinToString(",") { "\"" + jsonEscape(it) + "\"" } + "]}"
                            }
                        }
                    }
                } catch (_: Exception) { null }

                if (arabJson != null) {
                    arabJson to "play"
                } else if (force == "arabseed") {
                    null
                } else if (force == "mycima") {
                    val myJson: String? = try {
                        lastStage = "mycima-base"
                        semaphoreFor("mycima").withPermit {
                            val r = resolveMyCima(name, ep)
                            if (r == null) null else
                                "{\"success\":true,\"source\":\"mycima\",\"kind\":\"m3u8\",\"m3u8\":\"" + jsonEscape(r["url"]!!) + "\",\"referer\":\"" + jsonEscape(r["referer"]!!) + "\",\"altServers\":[]}"
                        }
                    } catch (e: Exception) {
                        val msg = e.message.orEmpty().lowercase()
                        lastStage = when {
                            msg.contains("rss") || msg.contains("feed") -> "mycima-rss"
                            msg.contains("embed") || msg.contains("iframe") -> "mycima-embed"
                            else -> "mycima-base"
                        }
                        null
                    }
                    if (myJson != null) myJson to "m3u8" else null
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
