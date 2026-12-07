package com.sahra4ever

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import java.util.Base64

private fun sanitizeStreamUrl(url: String): String =
    url.trim().trimEnd { it == '&' || it == '?' }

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
            if (best != null) return resultMap("anslayer", "video", sanitizeStreamUrl(best), "")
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
                for (u in urls) resolveStaticHost(u, mu, "anslayer")?.let { res ->
                    return res.toMutableMap().apply { this["url"] = sanitizeStreamUrl(this["url"].orEmpty()) }
                }
            }
        }
    }
    return null
}
