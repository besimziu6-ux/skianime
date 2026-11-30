package com.skianime.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.math.max

class AniZoneProvider(private val client: OkHttpClient) {

    suspend fun episodes(anime: Anime): List<Episode> = withContext(Dispatchers.IO) {
        val titles = listOfNotNull(anime.titleEnglish, anime.titleRomaji, anime.titleNative)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        require(titles.isNotEmpty()) { "Missing anime title" }

        var candidates = emptyList<Candidate>()
        for (title in titles.take(6)) {
            val html = runCatching {
                get("$BASE_URL/anime?search=${encode(title)}")
            }.getOrDefault("")
            candidates = (candidates + parseSearch(html)).distinctBy { it.animeId }
            if (candidates.size > 10) break
        }
        if (candidates.isEmpty()) error("AniZone search returned no results")

        val animeId = pickBest(candidates, titles)
        val page = get("$BASE_URL/anime/$animeId")
        val found = parseEpisodes(page, animeId)
        if (found.isEmpty()) error("AniZone returned no episodes")
        found
    }

    suspend fun sources(anime: Anime, episode: Int): EpisodeSources =
        withContext(Dispatchers.IO) {
            val list = episodes(anime)
            val selected = list.firstOrNull { it.number == episode }
                ?: error("Episode $episode not found on AniZone")

            val pageUrl = "$BASE_URL/anime/${selected.animeId}/${selected.number}"
            val html = get(pageUrl)
            val masterUrl = MEDIA_PLAYER.find(html)?.groupValues?.getOrNull(1)
                ?: error("AniZone m3u8 source not found")

            val manifest = runCatching { get(masterUrl, referer = pageUrl) }.getOrDefault("")
            val qualities = QUALITY.findAll(manifest)
                .map { it.groupValues[1] + "p" }
                .distinct()
                .toList()
                .ifEmpty { listOf("auto") }

            EpisodeSources(
                url = masterUrl,
                pageUrl = pageUrl,
                qualities = qualities,
                subtitles = parseSubtitles(html)
            )
        }

    private fun get(url: String, referer: String = "$BASE_URL/"): String {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "*/*")
            .header("Referer", referer)
            .header("Origin", BASE_URL)
            .header("User-Agent", USER_AGENT)
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val detail = if (body.isNotEmpty()) ": ${body.take(160)}" else ""
                throw IOException("HTTP ${response.code}$detail")
            }
            return body
        }
    }

    private fun parseSearch(html: String): List<Candidate> =
        SEARCH_ANCHOR.findAll(html).mapNotNull { match ->
            val animeId = match.groupValues[1].trim()
            val title = match.groupValues[2].trim()
            if (animeId.isEmpty() || title.isEmpty()) null else Candidate(animeId, title)
        }.distinctBy { it.animeId }.toList()

    private fun parseEpisodes(html: String, animeId: String): List<Episode> {
        val regex = Regex("/anime/${Regex.escape(animeId)}/(\\d+)", RegexOption.IGNORE_CASE)
        return regex.findAll(html)
            .mapNotNull { it.groupValues[1].toIntOrNull()?.takeIf { number -> number >= 1 } }
            .distinct()
            .sorted()
            .map { Episode(it, animeId) }
            .toList()
    }

    private fun parseSubtitles(html: String): List<Subtitle> =
        TRACK.findAll(html).mapIndexedNotNull { index, match ->
            val src = match.groupValues[1].trim()
            if (src.isEmpty()) return@mapIndexedNotNull null
            val label = match.groupValues[2].trim()
            val language = match.groupValues[3].trim()
            val url = if (src.startsWith("http")) {
                src
            } else {
                "$BASE_URL${if (src.startsWith("/")) "" else "/"}$src"
            }
            Subtitle(
                url = url,
                label = label.ifEmpty { language.ifEmpty { "Unknown" } },
                language = language.ifEmpty { "und" },
                isDefault = index == 0
            )
        }.toList()

    private fun pickBest(candidates: List<Candidate>, titles: List<String>): String {
        if (candidates.isEmpty()) error("AniZone match failed")
        if (titles.isEmpty()) return candidates.first().animeId
        return candidates.maxByOrNull { candidate ->
            titles.maxOf { title -> similarity(candidate.title, title) }
        }!!.animeId
    }

    private fun similarity(a: String, b: String): Double {
        val left = normalize(a)
        val right = normalize(b)
        if (left.isEmpty() && right.isEmpty()) return 1.0
        if (left.isEmpty() || right.isEmpty()) return 0.0
        val distance = levenshtein(left, right)
        return 1.0 - distance.toDouble() / max(left.length, right.length)
    }

    private fun normalize(text: String): String =
        text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\bseason\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun levenshtein(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(
                    previous[j] + 1,
                    current[j - 1] + 1,
                    previous[j - 1] + cost
                )
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.length]
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private companion object {
        const val BASE_URL = "https://anizone.to"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/139.0.0.0 Safari/537.36"

        val SEARCH_ANCHOR = Regex(
            """<a[^>]*href="(?:https?://anizone\.to)?/anime/([^"/?#]+)"[^>]*title="([^"]+)"[^>]*>""",
            RegexOption.IGNORE_CASE
        )
        val MEDIA_PLAYER = Regex(
            """<media-player[^>]+src="([^"]+\.m3u8[^"]*)"""",
            RegexOption.IGNORE_CASE
        )
        val QUALITY = Regex(
            """#EXT-X-STREAM-INF:[^\n]*RESOLUTION=\d+x(\d+)""",
            RegexOption.IGNORE_CASE
        )
        val TRACK = Regex(
            """<track[^>]*src=["']([^"']+)["'][^>]*label=["']([^"']+)["'][^>]*srclang=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
    }
}

private data class Candidate(val animeId: String, val title: String)
