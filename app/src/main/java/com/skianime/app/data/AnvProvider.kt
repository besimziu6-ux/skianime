package com.skianime.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

/**
 * ANV resolves playback from AniList ids, which the app already has, and
 * returns HLS sources with their subtitle tracks.
 */
class AnvProvider(private val client: OkHttpClient) {

    @Volatile
    private var cookie: String? = null

    @Volatile
    private var cookieAt = 0L

    suspend fun sources(
        anime: Anime,
        episode: Int,
        audio: AudioPreference = AudioPreference.SUB
    ): EpisodeSources = withContext(Dispatchers.IO) {
        val variant = variantFor(audio)
        val payload = requestEpisode(anime, episode)
        val variants = payload.optJSONArray("variants")
            ?: error("ANV returned no variants")

        val picked = (0 until variants.length())
            .mapNotNull { variants.optJSONObject(it) }
            .firstOrNull { it.optString("id").equals(variant, ignoreCase = true) }
            ?: (0 until variants.length())
                .mapNotNull { variants.optJSONObject(it) }
                .firstOrNull()
            ?: error("ANV has no ${audio.label} stream for episode $episode")

        val sources = picked.optJSONArray("sources") ?: error("ANV source missing")
        val stream = (0 until sources.length())
            .mapNotNull { sources.optJSONObject(it) }
            .firstOrNull { it.optString("url").isNotBlank() }
            ?: error("ANV source missing")

        val url = absoluteUrl(stream.optString("url"))
        val subtitles = mutableListOf<Subtitle>()
        stream.optJSONArray("tracks")?.let { tracks ->
            for (index in 0 until tracks.length()) {
                val track = tracks.optJSONObject(index) ?: continue
                val file = track.optString("src").trim()
                if (file.isEmpty()) continue
                val label = track.optString("label").trim()
                subtitles += Subtitle(
                    url = absoluteUrl(file),
                    label = label.ifBlank { "Subtitles" },
                    language = track.optString("language")
                        .ifBlank { label.ifBlank { "und" } },
                    isDefault = label.equals("English", ignoreCase = true),
                    format = if (file.contains(".vtt", ignoreCase = true)) "vtt" else null
                )
            }
        }

        EpisodeSources(
            url = url,
            pageUrl = "$SITE/",
            qualities = listOf("auto"),
            subtitles = subtitles,
            kind = if (url.contains(".m3u8", ignoreCase = true)) {
                PlaybackKind.HLS
            } else {
                PlaybackKind.PROGRESSIVE
            },
            audio = if (picked.optString("id").equals("dub", ignoreCase = true)) {
                AudioPreference.DUB
            } else {
                AudioPreference.SUB
            },
            provider = "ANV"
        )
    }

    private fun requestEpisode(anime: Anime, episode: Int): JSONObject {
        val body = JSONObject()
            .put("anilistId", anime.id)
            .put("malId", anime.idMal ?: JSONObject.NULL)
            .put("episode", episode)
            .toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())

        val builder = Request.Builder()
            .url("$SITE/api/episode")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .header("Content-Type", "application/json")
            .header("Origin", SITE)
            .header("Referer", "$SITE/")
            .post(body)
        sessionCookie()?.let { builder.header("Cookie", it) }

        val response = client.newCall(builder.build()).execute().use { res ->
            if (!res.isSuccessful) throw IOException("ANV episode HTTP ${res.code}")
            res.body?.string().orEmpty()
        }
        val json = runCatching { JSONObject(response) }.getOrNull()
            ?: throw IOException("ANV returned invalid JSON")
        if (!json.optString("status").equals("ready", ignoreCase = true)) {
            error("ANV has no stream for episode $episode")
        }
        return json
    }

    /**
     * The episode endpoint rejects requests without the watch cookie, so grab
     * one from any recent episode page and keep it for a day.
     */
    private fun sessionCookie(): String? {
        val cached = cookie
        if (cached != null && System.currentTimeMillis() - cookieAt < COOKIE_TTL) return cached

        val page = runCatching { recentEpisode() }.getOrNull()
        if (page == null) return cached

        val found = runCatching {
            client.newCall(
                Request.Builder()
                    .url(page)
                    .header("User-Agent", USER_AGENT)
                    .header("Referer", "$SITE/")
                    .header(
                        "Accept",
                        "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                    )
                    .build()
            ).execute().use { res ->
                res.headers.values("Set-Cookie")
                    .mapNotNull { SET_COOKIE.find(it)?.groupValues?.get(1) }
                    .firstOrNull()
            }
        }.getOrNull()

        if (found != null) {
            cookie = "shiro_watch=$found"
            cookieAt = System.currentTimeMillis()
        }
        return cookie
    }

    private fun recentEpisode(): String? {
        val xml = client.newCall(
            Request.Builder()
                .url("$SITE/recents.xml")
                .header("User-Agent", USER_AGENT)
                .header("Referer", "$SITE/")
                .build()
        ).execute().use { res ->
            if (!res.isSuccessful) return null
            res.body?.string().orEmpty()
        }
        return RECENT.find(xml)?.groupValues?.get(1)
    }

    private fun absoluteUrl(value: String): String = when {
        value.startsWith("http://") || value.startsWith("https://") -> value
        value.startsWith("//") -> "https:$value"
        value.startsWith("/") -> "$SITE$value"
        else -> "$SITE/$value"
    }

    private fun variantFor(audio: AudioPreference): String =
        if (audio == AudioPreference.DUB) "dub" else "sub"

    private companion object {
        const val SITE = "https://anv.to"
        const val COOKIE_TTL = 20 * 60 * 60 * 1000L
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

        val SET_COOKIE = Regex("""shiro_watch=([^;]+)""")
        val RECENT = Regex("""<link>(https://anv\.to/anime/[^<]+)</link>""")
    }
}
