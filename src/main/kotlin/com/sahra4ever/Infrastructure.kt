package com.sahra4ever

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit

const val UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

private val sharedCookieStorage = AcceptAllCookiesStorage()

val httpClient = HttpClient(OkHttp) {
    engine {
        config {
            followRedirects(true)
            retryOnConnectionFailure(true)
            connectTimeout(4, TimeUnit.SECONDS)
            readTimeout(12, TimeUnit.SECONDS)
            writeTimeout(12, TimeUnit.SECONDS)
            callTimeout(12, TimeUnit.SECONDS)
        }
    }
    install(DefaultRequest) {
        header(HttpHeaders.UserAgent, UA)
        header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9,ar;q=0.8")
    }
    install(HttpCookies) { storage = sharedCookieStorage }
}

val scrapeClient = HttpClient(OkHttp) {
    engine {
        config {
            followRedirects(true)
            retryOnConnectionFailure(true)
            connectTimeout(6, TimeUnit.SECONDS)
            readTimeout(30, TimeUnit.SECONDS)
            writeTimeout(30, TimeUnit.SECONDS)
            callTimeout(45, TimeUnit.SECONDS)
        }
    }
    install(DefaultRequest) {
        header(HttpHeaders.UserAgent, UA)
        header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9,ar;q=0.8")
    }
    install(HttpCookies) { storage = sharedCookieStorage }
}

fun jsonEscape(s: String): String {
    val sb = StringBuilder()
    for (c in s) when (c) {
        '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\")
        '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t")
        else -> sb.append(c)
    }
    return sb.toString()
}

fun isRealChallenge(body: String): Boolean {
    val low = body.lowercase()
    return low.contains("cf-chl-c") || low.contains("challenge-form") ||
        low.contains("just a moment") ||
        (low.contains("challenge-platform/scripts/jsd/main.js") && body.length < 3000) ||
        (low.contains("__cf\$cv\$params") && body.length < 3000) ||
        (low.contains("checking your browser") && body.length < 20000)
}

fun normTitle(s: String): String =
    s.lowercase().replace(Regex("[^a-z0-9\\u0600-\\u06FF]"), "")

suspend fun fetchHtml(url: String, referer: String? = null): String {
    var last: Exception? = null
    for (i in 0 until 3) {
        try {
            val resp = scrapeClient.get(url) { if (referer != null) header("Referer", referer) }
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

fun hexToUrl(hex: String): String =
    hex.chunked(2).joinToString("") { it.toInt(16).toChar().toString() }

private const val PACKER_HEADER = "eval(function(p,a,c,k,e,d){while(c--)if(k[c])p=p.replace(new RegExp('\\\\b'+c.toString(a)+'\\\\b','g'),k[c]);return p}('"
private const val PACKER_SPLIT_END = "'.split('|'))"
fun unpackPacker(html: String): String? {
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

fun decodeHexStr(hex: String): String = try {
    val sb = StringBuilder()
    for (i in 0 until hex.length step 2) {
        val byte = hex.substring(i, i + 2)
        sb.append(byte.toInt(16).toChar())
    }
    sb.toString()
} catch (_: Exception) { "" }

fun decodeB64Safe(s: String): String? = try {
    String(Base64.getDecoder().decode(s))
} catch (_: Exception) { null }

fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

fun absUrl(baseUrl: String, raw: String): String {
    val trimmed = raw.trim()
    return when {
        trimmed.isEmpty() -> ""
        trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
        trimmed.startsWith("//") -> "https:$trimmed"
        trimmed.startsWith("/") -> "${baseUrl.trimEnd('/')}$trimmed"
        else -> "${baseUrl.trimEnd('/')}/$trimmed"
    }
}

fun normalizeArabicDigits(input: String): String {
    val arabic = "٠١٢٣٤٥٦٧٨٩"
    val latin = "0123456789"
    var out = input
    for (i in arabic.indices) out = out.replace(arabic[i], latin[i])
    return out
}

fun resultMap(source: String, kind: String, url: String, referer: String): Map<String, String> =
    mapOf("source" to source, "kind" to kind, "url" to url, "referer" to referer)
