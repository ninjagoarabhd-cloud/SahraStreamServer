package com.sahra4ever

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max

private val ANSLAYER_SEEDS = listOf("https://anslayer.com", "https://a-reslayer.com")
private const val ANSLAYER_BASE_TTL_MS = 10L * 60L * 1000L
private const val ANSLAYER_ALIAS_TTL_MS = 7L * 24L * 60L * 60L * 1000L

@Volatile private var cachedAnslayerBase: String? = null
@Volatile private var cachedAnslayerBaseTs: Long = 0L

private val ANSLAYER_OVERRIDES: Map<String, String> = emptyMap()
private val anslayerAliasCache = ConcurrentHashMap<String, Pair<String, Long>>()

suspend fun resolveAnslayerBase(): String {
    val cached = cachedAnslayerBase
    val now = System.currentTimeMillis()
    if (cached != null && now - cachedAnslayerBaseTs < ANSLAYER_BASE_TTL_MS) {
        return cached
    }
    val cid = "android-app2"
    val csec = "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd"
    var lastError: String? = null
    for (seed in ANSLAYER_SEEDS) {
        try {
            val resp = httpClient.get("$seed/anime/public/google.php") {
                header("Client-Id", cid)
                header("Client-Secret", csec)
                header("User-Agent", UA)
            }
            if (resp.status.value == 200) {
                val body = resp.bodyAsText().trim()
                if (body.isNotEmpty()) {
                    val u = resp.request.url
                    val defaultPort = u.protocol.defaultPort
                    val portPart = if (u.specifiedPort != 0 && u.specifiedPort != defaultPort) ":${u.specifiedPort}" else ""
                    val origin = "${u.protocol.name}://${u.host}$portPart"
                    cachedAnslayerBase = origin
                    cachedAnslayerBaseTs = System.currentTimeMillis()
                    return origin
                }
            }
            lastError = "HTTP ${resp.status.value} @ $seed"
        } catch (e: Exception) {
            lastError = e.message ?: "error @ $seed"
        }
    }
    throw IllegalStateException("ANSLAYER_NO_LIVE_BASE: ${lastError ?: "all seeds failed"}")
}

private fun anslayerMirrorUrls(liveBase: String, n: String): List<String> = buildList {
    add("$liveBase/la/public/api/f2?n=$n")
    add("$liveBase/la/public/api/f?n=$n")
    for (seed in ANSLAYER_SEEDS) {
        if (seed != liveBase) {
            add("$seed/la/public/api/f?n=$n")
            add("$seed/la/public/api/f2?n=$n")
        }
    }
}.distinct()

private fun sanitizeStreamUrl(url: String): String =
    url.trim().trimEnd { it == '&' || it == '?' }

private fun cleanAnslayerQuery(raw: String): String {
    val cleaned = raw
        .replace(Regex("""\([^)]*\)|\[[^\]]*]"""), " ")
        .replace(Regex("""\b(?:season|s)\s*\d+\b""", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("""الموسم\s+(?:\d+|الأول|الثاني|الثالث|الرابع|الخامس|السادس|السابع|الثامن|التاسع|العاشر)"""), " ")
        .replace(Regex("""\b(?:19|20)\d{2}\b"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()
    return cleaned.ifBlank { raw.trim() }
}

private fun anslayerTokenOverlap(a: String, b: String): Double {
    val t1 = a.split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotBlank() }.toSet()
    val t2 = b.split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotBlank() }.toSet()
    if (t1.isEmpty() || t2.isEmpty()) return 0.0
    val inter = t1.intersect(t2).size.toDouble()
    return inter / max(t1.size, t2.size).toDouble()
}

private fun anslayerMatchScore(query: String, candidate: String): Double {
    val q = normalizeTitle(cleanAnslayerQuery(query))
    val c = normalizeTitle(cleanAnslayerQuery(candidate))
    if (q.isEmpty() || c.isEmpty()) return 0.0
    if (q == c) return 1.0
    if (q.length >= 3 && c.length >= 3 && (q.contains(c) || c.contains(q))) return 0.9
    if (jaroWinkler(q, c) >= 0.85) return 0.85
    if (anslayerTokenOverlap(q, c) >= 0.6) return 0.8
    return 0.0
}

fun ansEncryptToken(seed: String): String {
    val sha1 = "44D8B79265DDBB9C887320F64521A76D72F6D7D4"
    val keyBytes = (seed.take(10) + sha1.take(22)).take(16).toByteArray(Charsets.UTF_8)
    val plain = "{\"uhy\":\"com.anslayer\",\"dma\":47,\"mvd\":\"1.5.10\",\"vko\":\"$sha1\"}"
    val cipher = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding")
    cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(keyBytes, "AES"))
    return Base64.getEncoder().encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
}

fun ansDecryptStreams(body: String): List<String> {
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

private suspend fun fetchAnslayerCandidates(api: String, cleanedQuery: String): List<Pair<String, String>> {
    val cid = "android-app2"
    val csec = "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd"
    val jsonParam = urlEncode("{\"list_type\":\"anime_list\",\"anime_name\":\"$cleanedQuery\",\"limit\":30}")
    val searchBody = runCatching {
        httpClient.get("$api/animes/get-published-animes?json=$jsonParam") {
            header("Client-Id", cid); header("Client-Secret", csec)
            header("Accept", "application/json"); header("User-Agent", UA)
        }.bodyAsText()
    }.getOrNull().orEmpty()
    if (searchBody.isBlank()) return emptyList()
    val ids = Regex(""""anime_id"\s*:\s*"?(\d+)"?""").findAll(searchBody).map { it.groupValues[1] }.toList()
    val names = Regex(""""anime_name"\s*:\s*"([^"]*)"""").findAll(searchBody).map { it.groupValues[1] }.toList()
    return ids.zip(names)
}

private fun parseAnslayerEpisodes(detailsBody: String): List<Pair<Int?, List<Pair<String, String>>>> {
    val epIdMatches = Regex(""""episode_id"\s*:""").findAll(detailsBody).toList()
    if (epIdMatches.isNotEmpty()) {
        val byId = epIdMatches.mapIndexedNotNull { idx, match ->
            val start = match.range.first
            val end = if (idx + 1 < epIdMatches.size) epIdMatches[idx + 1].range.first else detailsBody.length
            val chunk = detailsBody.substring(start, end)
            val num = Regex(""""episode_number"\s*:\s*"?(\d+)"?""").find(chunk)?.groupValues?.get(1)?.toIntOrNull()
                ?: return@mapIndexedNotNull null
            val serverNames = Regex(""""episode_server_name"\s*:\s*"([^"]*)"""").findAll(chunk)
                .map { it.groupValues[1] }.toList()
            val serverUrls = Regex(""""episode_url"\s*:\s*"([^"]+)"""").findAll(chunk).map {
                it.groupValues[1].replace("\\/", "/").replace("\\u0026", "&").replace("\\\\", "\\")
            }.toList()
            val pairs = serverNames.zip(serverUrls)
            if (pairs.isEmpty()) null else (num as Int?) to pairs
        }
        if (byId.isNotEmpty()) return byId
    }

    val epPos = Regex(""""episode_number"\s*:\s*"?(\d+)"?""").findAll(detailsBody)
        .map { it.range.first to it.groupValues[1].toIntOrNull() }.toList()
    val serverPos = Regex(""""episode_server_name"\s*:\s*"([^"]*)"""").findAll(detailsBody)
        .map { it.range.first to it.groupValues[1] }.toList()
    val urlPos = Regex(""""episode_url"\s*:\s*"([^"]+)"""").findAll(detailsBody).map {
        it.range.first to it.groupValues[1].replace("\\/", "/").replace("\\u0026", "&").replace("\\\\", "\\")
    }.toList()
    val servers = serverPos.zip(urlPos).map { (sp, up) -> sp.first to (sp.second to up.second) }
    return epPos.mapIndexed { i, (pos, num) ->
        val end = if (i + 1 < epPos.size) epPos[i + 1].first else detailsBody.length
        num to servers.filter { it.first in pos until end }.map { it.second }
    }.filter { it.second.isNotEmpty() }
}

private suspend fun probeAnslayerStreamUrl(url: String, sourceReferer: String): Pair<Boolean, String> {
    val refererCandidates = listOf("", sourceReferer).distinct()
    for (ref in refererCandidates) {
        val headOk = runCatching {
            val resp = httpClient.head(url) {
                header("User-Agent", UA)
                if (ref.isNotBlank()) header("Referer", ref)
            }
            resp.status.value == 200 || resp.status.value == 206
        }.getOrDefault(false)
        if (headOk) return true to ref

        val getOk = runCatching {
            val resp = httpClient.get(url) {
                header("User-Agent", UA)
                header("Range", "bytes=0-1")
                if (ref.isNotBlank()) header("Referer", ref)
            }
            resp.status.value == 200 || resp.status.value == 206
        }.getOrDefault(false)
        if (getOk) return true to ref
    }
    return false to ""
}

suspend fun debugAnimeSlayerMatch(query: String): String {
    val cleaned = cleanAnslayerQuery(query)
    val base = resolveAnslayerBase()
    val api = "$base/anime/public"
    val pairs = if (cleaned.isBlank()) emptyList() else fetchAnslayerCandidates(api, cleaned)
    val scored = pairs
        .map { (id, name) -> Triple(id, name, anslayerMatchScore(cleaned, name)) }
        .sortedByDescending { it.third }
        .take(8)
    val pickedId = scored.firstOrNull { it.third >= 0.8 }?.first
    val topJson = scored.joinToString(",") { (_, name, score) ->
        "{\"name\":\"${jsonEscape(name)}\",\"score\":$score}"
    }
    val pickedJson = pickedId?.let { "\"${jsonEscape(it)}\"" } ?: "null"
    return "{\"query\":\"${jsonEscape(cleaned)}\",\"top\":[$topJson],\"pickedId\":$pickedJson}"
}

suspend fun resolveAnimeSlayer(query: String, episode: Int? = null): Map<String, String>? {
    val base = resolveAnslayerBase()
    val api = "$base/anime/public"
    val cid = "android-app2"; val csec = "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd"
    val cleanedQuery = cleanAnslayerQuery(query)
    val aliasKey = normalizeTitle(cleanedQuery)
    val now = System.currentTimeMillis()

    val overrideId = ANSLAYER_OVERRIDES[cleanedQuery] ?: ANSLAYER_OVERRIDES[aliasKey]
    val cachedAliasId = anslayerAliasCache[aliasKey]?.let { (cachedId, ts) ->
        if (now - ts < ANSLAYER_ALIAS_TTL_MS) cachedId else null
    }

    val id = overrideId ?: cachedAliasId ?: run {
        val pairs = fetchAnslayerCandidates(api, cleanedQuery)
        if (pairs.isEmpty()) return null
        pairs
            .map { it to anslayerMatchScore(cleanedQuery, it.second) }
            .filter { it.second >= 0.8 }
            .maxByOrNull { it.second }
            ?.first?.first
            ?: return null
    }

    val detailsBody = runCatching {
        httpClient.get("$api/anime/get-anime-details?anime_id=$id&fetch_episodes=Yes&more_info=Yes") {
            header("Client-Id", cid); header("Client-Secret", csec)
            header("Accept", "application/json"); header("User-Agent", UA)
        }.bodyAsText()
    }.getOrNull().orEmpty()
    if (detailsBody.isBlank()) return null

    val episodes = parseAnslayerEpisodes(detailsBody)
    val firstEp = (if (episode != null) episodes.firstOrNull { it.first == episode } else episodes.firstOrNull())
        ?.second ?: return null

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
            val ordered = (
                files.filter { it.contains("hh.mp4") || it.contains("/h.mp4") } +
                    files.filter { it.contains("s.mp4") } +
                    files
                ).map { sanitizeStreamUrl(it) }.distinct().take(4)

            for (cand in ordered) {
                val (ok, ref) = probeAnslayerStreamUrl(cand, "$base/")
                if (ok) {
                    if (aliasKey.isNotBlank()) anslayerAliasCache[aliasKey] = id to System.currentTimeMillis()
                    return resultMap("anslayer", "video", cand, ref)
                }
            }
        } else {
            val n = Regex("[?&]n=([^&]+)").find(sUrl)?.groupValues?.get(1) ?: continue
            for (mu in anslayerMirrorUrls(base, n)) {
                val arr = runCatching { httpClient.get(mu) { header("User-Agent", UA) }.bodyAsText() }.getOrNull().orEmpty()
                if (arr.isBlank() || arr == "[]") continue
                val urls = Regex(""""(https?://[^"]+)"""").findAll(arr).map { it.groupValues[1].replace("\\/", "/") }.toList()
                for (u in urls) resolveStaticHost(u, mu, "anslayer")?.let { res ->
                    if (aliasKey.isNotBlank()) anslayerAliasCache[aliasKey] = id to System.currentTimeMillis()
                    return res.toMutableMap().apply { this["url"] = sanitizeStreamUrl(this["url"].orEmpty()) }
                }
            }
        }
    }
    return null
}
