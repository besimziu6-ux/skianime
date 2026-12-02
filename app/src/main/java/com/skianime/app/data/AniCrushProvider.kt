package com.skianime.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * AniCrush keeps its catalogue on an AniList-shaped API and plays episodes
 * through MegaPlay, so it needs no scraping of its own.
 */
class AniCrushProvider(
    private val client: OkHttpClient,
    private val megaPlay: MegaPlayResolver = MegaPlayResolver(client)
) {

    suspend fun episodes(anime: Anime): List<Episode> = withContext(Dispatchers.IO) {
        val show = resolveShow(anime)
        val count = show.episodes ?: anime.episodes ?: 0
        if (count <= 0) error("AniCrush has no episodes for ${anime.displayTitle}")
        (1..count).map { number ->
            Episode(
                number = number,
                animeId = "anicrush:${show.malId}",
                watchUrl = "$SITE/watch/${show.malId}"
            )
        }
    }

    suspend fun sources(
        anime: Anime,
        episode: Int,
        audio: AudioPreference = AudioPreference.SUB
    ): EpisodeSources = withContext(Dispatchers.IO) {
        val show = resolveShow(anime)
        val lang = if (audio == AudioPreference.DUB) "dub" else "sub"
        val embed = "$MEGA/stream/mal/${show.malId}/$episode/$lang"
        val stream = megaPlay.resolve(embed, "$SITE/")

        EpisodeSources(
            url = stream.url,
            pageUrl = stream.pageUrl,
            qualities = listOf("auto"),
            subtitles = stream.subtitles,
            kind = if (stream.url.contains(".m3u8", ignoreCase = true)) {
                PlaybackKind.HLS
            } else {
                PlaybackKind.PROGRESSIVE
            },
            audio = audio,
            provider = "AniCrush"
        )
    }

    private fun resolveShow(anime: Anime): CrushShow {
        val titles = listOfNotNull(anime.titleEnglish, anime.titleRomaji, anime.titleNative)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        require(titles.isNotEmpty()) { "Missing anime title" }

        var best: CrushShow? = null
        var bestScore = 0.0
        for (query in titles.take(4)) {
            val results = runCatching { search(query) }.getOrDefault(emptyList())
            for (candidate in results) {
                val score = bestTitleScore(titles, candidate.titles) +
                    yearBonus(anime.seasonYear, candidate.year)
                if (score > bestScore) {
                    best = candidate
                    bestScore = score
                }
            }
            if (bestScore >= 0.97) break
        }

        return best?.takeIf { bestScore >= 0.55 }
            ?: error("AniCrush could not match ${anime.displayTitle}")
    }

    private fun search(query: String): List<CrushShow> {
        val url = "$API/anime?q=${encode(query)}&limit=10&sfw"
        val response = execute(url)
        if (response.code !in 200..299) throw IOException("AniCrush search HTTP ${response.code}")

        val json = runCatching { JSONObject(response.body) }.getOrNull() ?: return emptyList()
        val data = json.optJSONArray("data") ?: return emptyList()
        val shows = mutableListOf<CrushShow>()
        for (index in 0 until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            val malId = item.optInt("mal_id", 0)
            if (malId <= 0) continue

            val titles = buildList {
                item.optString("title").trim().takeIf { it.isNotEmpty() }?.let(::add)
                item.optString("title_english").trim().takeIf { it.isNotEmpty() }?.let(::add)
                item.optString("title_japanese").trim().takeIf { it.isNotEmpty() }?.let(::add)
                item.optJSONArray("titles")?.let { array ->
                    for (position in 0 until array.length()) {
                        array.optJSONObject(position)?.optString("title")?.trim()
                            ?.takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
                item.optJSONArray("title_synonyms")?.let { array ->
                    for (position in 0 until array.length()) {
                        array.optString(position).trim().takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }.distinct()

            shows += CrushShow(
                malId = malId,
                titles = titles,
                episodes = item.optInt("episodes", 0).takeIf { it > 0 },
                year = item.optInt("year", 0).takeIf { it > 0 }
            )
        }
        return shows
    }

    private fun execute(url: String): CrushResponse {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json, text/plain, */*")
            .header("Referer", "$SITE/")
            .build()
        client.newCall(request).executeSource().use { response ->
            return CrushResponse(response.code, response.body?.string().orEmpty())
        }
    }

    private fun yearBonus(requested: Int?, candidate: Int?): Double {
        if (requested == null || candidate == null) return 0.0
        return when (requested - candidate) {
            0 -> 0.06
            -1, 1 -> 0.02
            else -> -0.06
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private companion object {
        const val SITE = "https://anicrush.su"
        const val API = "https://api.anicrush.su/api/v4"
        const val MEGA = "https://megaplay.buzz"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
    }
}

private data class CrushShow(
    val malId: Int,
    val titles: List<String>,
    val episodes: Int?,
    val year: Int?
)

private data class CrushResponse(val code: Int, val body: String)
