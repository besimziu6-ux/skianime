package com.skianime.app.data

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * MegaPlay is the player behind Anikoto and AniCrush. It hands back an encoded
 * payload that has to be decoded before it gives up the manifest URL.
 */
class MegaPlayResolver(private val client: OkHttpClient) {

    suspend fun resolve(embedUrl: String, referer: String): MegaPlayStream =
        withContext(Dispatchers.IO) { resolveBlocking(embedUrl, referer) }

    private fun resolveBlocking(embedUrl: String, referer: String): MegaPlayStream {
        val uri = runCatching { Uri.parse(embedUrl) }.getOrNull()
        val origin = uri?.let { "${it.scheme}://${it.host}" }
            ?: error("MegaPlay embed host missing")
        val page = get(
            url = embedUrl,
            referer = referer,
            accept = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            origin = origin
        )

        val contentId = FILE_TITLE.find(page)?.groupValues?.get(1)
            ?: DATA_ID.find(page)?.groupValues?.get(1)
            ?: FILE_ID.find(page)?.groupValues?.get(1)
            ?: error("MegaPlay id missing")
        val sParam = uri?.getQueryParameter("s").orEmpty()

        val candidates = buildList {
            if (sParam.isNotBlank() && sParam != "other") {
                add("$origin/stream/getSources?id=${encode(contentId)}&platform=OTHER&st=${encode(sParam)}")
            }
            add("$origin/stream/getSources?id=${encode(contentId)}&platform=OTHER")
        }

        var payload: JSONObject? = null
        for (candidate in candidates) {
            val response = execute(
                url = candidate,
                referer = embedUrl,
                accept = "application/json, text/plain, */*",
                origin = origin,
                xhr = true
            )
            if (response.code !in 200..299) continue
            val json = runCatching { JSONObject(response.body) }.getOrNull() ?: continue
            if (json.optString("enc").isNotBlank() || json.has("sources")) {
                payload = json
                break
            }
        }
        val source = payload ?: error("MegaPlay payload missing")

        // Older payloads are plain, newer ones are encrypted and need decoding.
        var decoded: JSONObject? = null
        val encrypted = source.optString("enc")
        if (encrypted.isNotEmpty()) {
            val body = JSONObject().put("text", encrypted).toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            val request = Request.Builder()
                .url(DECRYPT_API)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .post(body)
                .build()
            decoded = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("MegaPlay decrypt HTTP ${response.code}")
                val json = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
                if (json?.optInt("status", 0) != 200) null else json.opt("result") as? JSONObject
            } ?: error("MegaPlay decrypt failed")
        }

        val stream = decoded ?: source
        val url = streamUrl(stream).trim()
        if (url.isEmpty()) error("MegaPlay stream missing")

        val subtitles = mutableListOf<Subtitle>()
        for (tracks in listOf(source.optJSONArray("tracks"), decoded?.optJSONArray("tracks"))) {
            if (tracks == null) continue
            for (index in 0 until tracks.length()) {
                val track = tracks.optJSONObject(index) ?: continue
                val kind = track.optString("kind")
                if (kind.isNotBlank() && !kind.equals("captions", ignoreCase = true)) continue
                val file = track.optString("file").trim()
                if (file.isEmpty() || file.startsWith("data:")) continue
                val label = track.optString("label").trim()
                subtitles += Subtitle(
                    url = absoluteUrl(file, origin),
                    label = label.ifBlank { "Subtitles" },
                    language = label.ifBlank { "und" },
                    isDefault = track.optBoolean("default", false),
                    format = if (file.contains(".vtt", ignoreCase = true)) "vtt" else null
                )
            }
        }

        return MegaPlayStream(
            url = absoluteUrl(url, origin),
            pageUrl = "$origin/",
            subtitles = subtitles.distinctBy { it.url }
        )
    }

    private fun streamUrl(json: JSONObject): String {
        json.optString("file").takeIf { it.isNotBlank() }?.let { return it }
        json.optString("url").takeIf { it.isNotBlank() }?.let { return it }

        val sources = json.opt("sources")
        return when (sources) {
            is String -> sources
            is JSONArray -> (0 until sources.length()).firstNotNullOfOrNull { index ->
                val item = sources.optJSONObject(index) ?: return@firstNotNullOfOrNull null
                listOf("file", "url", "src")
                    .firstNotNullOfOrNull { key -> item.optString(key).takeIf { it.isNotBlank() } }
            }.orEmpty()
            is JSONObject -> listOf("file", "url", "src")
                .firstNotNullOfOrNull { key -> sources.optString(key).takeIf { it.isNotBlank() } }
                .orEmpty()
            else -> ""
        }
    }

    private fun get(
        url: String,
        referer: String,
        accept: String,
        origin: String?
    ): String {
        val response = execute(url, referer, accept, origin, xhr = false)
        if (response.code !in 200..299) throw IOException("MegaPlay HTTP ${response.code}: $url")
        return response.body
    }

    private fun execute(
        url: String,
        referer: String,
        accept: String,
        origin: String?,
        xhr: Boolean
    ): MegaResponse {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", accept)
            .header("Referer", referer)
        if (origin != null) builder.header("Origin", origin)
        if (xhr) builder.header("X-Requested-With", "XMLHttpRequest")
        client.newCall(builder.build()).execute().use { response ->
            return MegaResponse(response.code, response.body?.string().orEmpty())
        }
    }

    private fun absoluteUrl(value: String, origin: String): String = when {
        value.startsWith("http://") || value.startsWith("https://") -> value
        value.startsWith("//") -> "https:$value"
        value.startsWith("/") -> "$origin$value"
        else -> "$origin/$value"
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private companion object {
        const val DECRYPT_API = "https://enc-dec.app/api/dec-megaplay"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

        val FILE_TITLE = Regex(
            """<title>(?:File (\d+)|Error) - MegaPlay</title>""",
            RegexOption.IGNORE_CASE
        )
        val DATA_ID = Regex("""\bdata-id\s*=\s*["'](\d+)["']""", RegexOption.IGNORE_CASE)
        val FILE_ID = Regex("""\bfileId["']?\s*[:=]\s*["']?(\d+)""", RegexOption.IGNORE_CASE)
    }
}

data class MegaPlayStream(
    val url: String,
    val pageUrl: String,
    val subtitles: List<Subtitle>
)

private data class MegaResponse(val code: Int, val body: String)
