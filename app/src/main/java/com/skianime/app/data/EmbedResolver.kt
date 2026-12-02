package com.skianime.app.data

import android.net.Uri
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * Resolves third-party player pages (VOE, Filemoon and similar) into a direct
 * HLS or progressive URL so the app can play them with ExoPlayer instead of a
 * WebView.
 */
class EmbedResolver(private val client: OkHttpClient) {

    fun resolve(embedUrl: String, referer: String): ResolvedStream? =
        resolve(embedUrl, referer, depth = 0, visited = HashSet())

    fun resolvePage(html: String, pageUrl: String): ResolvedStream? {
        val origin = originOf(pageUrl) ?: return null
        return scan(html, pageUrl, origin)
    }

    private fun resolve(
        embedUrl: String,
        referer: String,
        depth: Int,
        visited: MutableSet<String>
    ): ResolvedStream? {
        if (depth > 2 || !visited.add(embedUrl)) return null
        val origin = originOf(embedUrl) ?: return null
        if (Uri.parse(embedUrl).host.equals("play.echovideo.ru", ignoreCase = true)) {
            resolveVidplay(embedUrl, referer, origin)?.let { return it }
        }
        val page = fetch(
            url = embedUrl,
            referer = referer,
            accept = HTML_ACCEPT,
            origin = origin
        ) ?: return null

        if (Uri.parse(embedUrl).host?.endsWith("voe.sx", ignoreCase = true) == true) {
            resolveVoe(page, embedUrl, origin)?.let { return it }
        }
        scan(page, embedUrl, origin)?.let { return it }

        for (frame in nestedPlayers(page, origin)) {
            resolve(frame, embedUrl, depth + 1, visited)?.let { return it }
        }
        return null
    }

    private fun scan(html: String, pageUrl: String, origin: String): ResolvedStream? {
        val texts = decodeViews(html)
        val subtitles = parseSubtitles(texts, origin)

        for (text in texts) {
            for (match in HLS.findAll(text)) {
                val url = clean(match.value)
                if (!plausible(url)) continue
                if (!isHls(url, pageUrl, origin)) continue
                return ResolvedStream(url, pageUrl, isHls = true, subtitles = subtitles)
            }
        }

        for (text in texts) {
            for (match in PROGRESSIVE.findAll(text)) {
                val url = clean(match.value)
                if (!plausible(url)) continue
                return ResolvedStream(url, pageUrl, isHls = false, subtitles = subtitles)
            }
        }
        return null
    }

    private fun resolveVidplay(embedUrl: String, referer: String, origin: String): ResolvedStream? {
        val uri = Uri.parse(embedUrl)
        val match = VIDPLAY_PATH.matchEntire(uri.path.orEmpty()) ?: return null
        val endpoint = Uri.parse("$origin/${match.groupValues[1]}/getSources")
            .buildUpon()
            .appendQueryParameter("id", match.groupValues[2])
            .build()
        val request = Request.Builder()
            .url(endpoint.toString())
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json,*/*")
            .header("Referer", embedUrl)
            .header("X-Requested-With", "XMLHttpRequest")
            .build()
        val body = runCatching {
            client.newCall(request).executeSource().use { response ->
                if (response.isSuccessful) response.sourceText() else null
            }
        }.getOrNull() ?: return null
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val sources = json.opt("sources")
        val urls = buildList {
            when (sources) {
                is JSONArray -> for (index in 0 until sources.length()) {
                    val item = sources.opt(index)
                    val url = when (item) {
                        is String -> item
                        is JSONObject -> item.optString("file").ifBlank { item.optString("url") }
                        else -> ""
                    }
                    if (url.startsWith("http")) add(url)
                }
                is String -> if (sources.startsWith("http")) add(sources)
            }
        }
        for (url in urls.sortedByDescending { it.contains(".m3u8", ignoreCase = true) }) {
            if (url.contains(".m3u8", ignoreCase = true)) {
                if (isHls(url, referer, origin)) {
                    return ResolvedStream(url, embedUrl, isHls = true, subtitles = emptyList())
                }
                continue
            }
            if (url.contains(".mp4", ignoreCase = true)) {
                return ResolvedStream(url, embedUrl, isHls = false, subtitles = emptyList())
            }
        }
        return null
    }

    private fun resolveVoe(html: String, pageUrl: String, origin: String): ResolvedStream? {
        val payload = VOE_PAYLOAD.find(html)?.groupValues?.get(1) ?: return null
        val first = runCatching { JSONArray(payload).optString(0) }.getOrNull().orEmpty()
        if (first.isEmpty()) return null
        val config = runCatching { JSONObject(decodeVoePayload(first)) }.getOrNull() ?: return null
        val url = config.optString("source")
        if (!url.startsWith("http") || !url.contains(".m3u8", ignoreCase = true)) return null
        if (!isHls(url, pageUrl, origin)) return null
        return ResolvedStream(
            url = url,
            pageUrl = pageUrl,
            isHls = true,
            subtitles = voeSubtitles(config.optJSONArray("captions"))
        )
    }

    private fun decodeVoePayload(raw: String): String {
        val transformed = buildString(raw.length) {
            for (char in raw) append(
                when (char) {
                    in 'a'..'z' -> 'a' + (char - 'a' + 13) % 26
                    in 'A'..'Z' -> 'A' + (char - 'A' + 13) % 26
                    else -> char
                }
            )
        }.replace("@$", "")
            .replace("^^", "")
            .replace("~@", "")
            .replace("%?", "")
            .replace("*~", "")
            .replace("!!", "")
            .replace("#&", "")
            .replace("_", "")
        val decoded = Base64.decode(transformed, Base64.DEFAULT)
        val shifted = buildString(decoded.size) {
            for (index in decoded.lastIndex downTo 0) {
                append(((decoded[index].toInt() and 0xff) - 3).toChar())
            }
        }
        return String(Base64.decode(shifted, Base64.DEFAULT), StandardCharsets.UTF_8)
    }

    private fun voeSubtitles(captions: JSONArray?): List<Subtitle> = buildList {
        if (captions == null) return@buildList
        for (index in 0 until captions.length()) {
            val item = captions.opt(index)
            val url: String
            val label: String
            val language: String
            val isDefault: Boolean
            when (item) {
                is String -> {
                    url = item
                    label = "Subtitle"
                    language = "und"
                    isDefault = false
                }
                is JSONObject -> {
                    url = item.optString("url").ifBlank {
                        item.optString("src").ifBlank { item.optString("file") }
                    }
                    label = item.optString("label").ifBlank {
                        item.optString("language").ifBlank { item.optString("lang", "Subtitle") }
                    }
                    language = item.optString("srclang").ifBlank {
                        item.optString("lang").ifBlank { item.optString("language", "und") }
                    }
                    isDefault = item.optBoolean("default")
                }
                else -> continue
            }
            if (!url.startsWith("http") || !url.contains(".vtt", ignoreCase = true)) continue
            add(Subtitle(url, label, language, isDefault, format = "vtt"))
        }
    }

    private fun decodeViews(html: String): List<String> {
        val views = mutableListOf(html)
        if ('\\' in html) {
            val unescaped = jsUnescape(html)
            if (unescaped != html) views += unescaped
        }
        var decodedBytes = 0
        for (blob in BASE64.findAll(html)) {
            val raw = blob.value
            if (raw.length > 400_000) continue
            if (views.size >= 8 || decodedBytes + raw.length > 512_000) break
            decodedBytes += raw.length
            val decoded = runCatching {
                Base64.decode(raw, Base64.DEFAULT).toString(StandardCharsets.UTF_8)
            }.getOrNull()
            if (decoded == null) continue
            if (decoded.contains(".m3u8", ignoreCase = true) ||
                decoded.contains(".mp4", ignoreCase = true)
            ) {
                views += decoded
            }
        }
        return views
    }

    private fun parseSubtitles(texts: List<String>, origin: String): List<Subtitle> {
        val found = linkedMapOf<String, Subtitle>()
        for (text in texts) {
            for (match in TRACK_TAG.findAll(text)) {
                val attrs = attributes(match.groupValues[1])
                val raw = attrs["src"]?.let(::decodeEntities)?.trim().orEmpty()
                if (raw.isEmpty()) continue
                val url = absoluteUrl(raw, origin)
                if (!url.contains(".vtt", ignoreCase = true)) continue
                val label = attrs["label"]?.let(::decodeEntities)?.trim().orEmpty()
                found.putIfAbsent(
                    url,
                    Subtitle(
                        url = url,
                        label = label.ifBlank { "Subtitles" },
                        language = attrs["srclang"]?.ifBlank { null } ?: label.ifBlank { "und" },
                        isDefault = attrs.containsKey("default"),
                        format = "vtt"
                    )
                )
            }
            for (match in TRACK_OBJECT.findAll(text)) {
                val block = match.value
                val file = STRING_FIELD("file").find(block)
                    ?.groupValues?.getOrNull(1)?.let(::jsUnescape)
                    ?: continue
                if (!file.contains(".vtt", ignoreCase = true)) continue
                if (file.startsWith("data:")) continue
                val url = absoluteUrl(file.trim(), origin)
                val label = STRING_FIELD("label").find(block)
                    ?.groupValues?.getOrNull(1).orEmpty()
                found.putIfAbsent(
                    url,
                    Subtitle(
                        url = url,
                        label = label.ifBlank { "Subtitles" },
                        language = label.ifBlank { "und" },
                        isDefault = block.contains("\"default\":true", ignoreCase = true) ||
                            block.contains("\"default\": true", ignoreCase = true),
                        format = "vtt"
                    )
                )
            }
        }
        return found.values.toList()
    }

    private fun nestedPlayers(html: String, origin: String): List<String> {
        val players = mutableListOf<String>()
        for (match in IFRAME.findAll(html)) {
            val attrs = attributes(match.groupValues[1])
            for (key in listOf("src", "data-src", "data-lazy-src")) {
                val raw = attrs[key]?.let(::decodeEntities)?.trim().orEmpty()
                if (raw.isEmpty() || raw == "about:blank" || raw.startsWith("javascript:")) continue
                val url = absoluteUrl(raw, origin)
                if (!url.startsWith("http")) continue
                if (players.none { it == url }) players += url
            }
        }
        return players
    }

    private fun isHls(url: String, referer: String, origin: String): Boolean {
        val body = fetch(
            url = url,
            referer = referer,
            accept = "application/vnd.apple.mpegurl, application/x-mpegURL, */*",
            origin = origin
        ) ?: return false
        return body.contains("#EXTM3U", ignoreCase = true)
    }

    private fun fetch(
        url: String,
        referer: String,
        accept: String,
        origin: String?
    ): String? = runCatching {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", accept)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Referer", referer)
        if (origin != null) builder.header("Origin", origin)
        client.newCall(builder.build()).executeSource().use { response ->
            if (!response.isSuccessful) null else response.sourceText()
        }
    }.getOrNull()

    private fun plausible(url: String): Boolean {
        if (url.length < 12) return false
        if (url.contains("adserver", ignoreCase = true)) return false
        if (url.contains("/ads/", ignoreCase = true)) return false
        return true
    }

    private fun clean(url: String): String =
        decodeEntities(url.replace("\\/", "/").replace("\\u0026", "&")).trim()

    private fun absoluteUrl(value: String, origin: String): String = when {
        value.startsWith("http://") || value.startsWith("https://") -> value
        value.startsWith("//") -> "https:$value"
        value.startsWith("/") -> "$origin$value"
        else -> "$origin/$value"
    }

    private fun originOf(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val scheme = uri.scheme ?: return null
        val host = uri.host ?: return null
        return "$scheme://$host"
    }

    private fun attributes(raw: String): Map<String, String> =
        ATTR.findAll(raw).associate { it.groupValues[1].lowercase() to it.groupValues[2] }

    private companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

        const val HTML_ACCEPT =
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"

        val HLS = Regex("""https?://[^\s"'<>\\)]+?\.m3u8[^\s"'<>\\)]*""", RegexOption.IGNORE_CASE)
        val PROGRESSIVE = Regex("""https?://[^\s"'<>\\)]+?\.mp4[^\s"'<>\\)]*""", RegexOption.IGNORE_CASE)
        val BASE64 = Regex("""[A-Za-z0-9+/]{120,}={0,2}""")
        val IFRAME = Regex("""<iframe\b([^>]*)>""", RegexOption.IGNORE_CASE)
        val VIDPLAY_PATH = Regex("""/(embed-[01])/([^/]+)/?""", RegexOption.IGNORE_CASE)
        val VOE_PAYLOAD = Regex(
            """<script\b(?=[^>]*type\s*=\s*["']application/json["'])[^>]*>\s*(\[[\s\S]*?])\s*</script>""",
            RegexOption.IGNORE_CASE
        )
        val ATTR = Regex("""([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*["']([^"']*)["']""")
        val TRACK_TAG = Regex("""<track\b([^>]*)>""", RegexOption.IGNORE_CASE)
        val TRACK_OBJECT = Regex("""\{[^{}]*?\.vtt[^{}]*?\}""", RegexOption.IGNORE_CASE)

        fun STRING_FIELD(name: String) =
            Regex("""["']$name["']\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    }
}

data class ResolvedStream(
    val url: String,
    val pageUrl: String,
    val isHls: Boolean,
    val subtitles: List<Subtitle>
)
