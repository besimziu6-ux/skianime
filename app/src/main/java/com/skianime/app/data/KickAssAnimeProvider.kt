package com.skianime.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * KickAssAnime exposes a JSON API, so titles, episode lists and the HLS
 * manifest behind each server can all be read without scraping.
 */
class KickAssAnimeProvider(private val client: OkHttpClient) {

    suspend fun episodes(anime: Anime): List<Episode> = withContext(Dispatchers.IO) {
        val show = resolveShow(anime)
        val rows = episodeRows(show.slug, langFor(AudioPreference.SUB))
        if (rows.isEmpty()) error("KickAssAnime has no episodes for ${anime.displayTitle}")
        rows.map { row ->
            Episode(
                number = row.number,
                animeId = "kaa:${show.slug}",
                title = row.title,
                watchUrl = "$SITE/anime/${show.slug}/episode/ep-${row.number}-${row.slug}"
            )
        }
    }

    suspend fun sources(
        anime: Anime,
        episode: Int,
        audio: AudioPreference = AudioPreference.SUB
    ): EpisodeSources = withContext(Dispatchers.IO) {
        val show = resolveShow(anime)
        val lang = langFor(audio)
        val row = episodeRows(show.slug, lang).firstOrNull { it.number == episode }
            ?: error("KickAssAnime episode $episode not found")
        val pageUrl = "$SITE/anime/${show.slug}/episode/ep-${row.number}-${row.slug}"

        val detail = json("$SITE/api/show/${show.slug}/episode/ep-${row.number}-${row.slug}")
        val servers = detail?.optJSONArray("servers") ?: JSONArray()
        val manifests = buildList {
            for (index in 0 until servers.length()) {
                val src = servers.optJSONObject(index)?.optString("src").orEmpty()
                val id = ID.find(src)?.groupValues?.get(1) ?: continue
                val url = "$HLS/$id/master.m3u8"
                if (none { it == url }) add(url)
            }
        }
        val url = manifests.firstOrNull()
            ?: error("KickAssAnime has no servers for episode $episode")

        EpisodeSources(
            url = url,
            pageUrl = pageUrl,
            qualities = listOf("auto"),
            subtitles = emptyList(),
            kind = PlaybackKind.HLS,
            audio = audio,
            provider = "KickAssAnime"
        )
    }

    private fun resolveShow(anime: Anime): KaaShow {
        val titles = listOfNotNull(anime.titleEnglish, anime.titleRomaji, anime.titleNative)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        require(titles.isNotEmpty()) { "Missing anime title" }

        var best: KaaShow? = null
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
            ?: error("KickAssAnime could not match ${anime.displayTitle}")
    }

    private fun search(query: String): List<KaaShow> {
        val body = JSONObject()
            .put("page", 1)
            .put("query", query)
            .toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())

        val response = client.newCall(
            Request.Builder()
                .url("$SITE/api/fsearch")
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .header("Referer", "$SITE/")
                .post(body)
                .build()
        ).executeSource().use { res ->
            if (!res.isSuccessful) throw IOException("KickAssAnime search HTTP ${res.code}")
            res.body?.string().orEmpty()
        }

        val json = runCatching { JSONObject(response) }.getOrNull() ?: return emptyList()
        val array = json.optJSONArray("result") ?: return emptyList()
        val shows = mutableListOf<KaaShow>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val slug = item.optString("slug").trim()
            if (slug.isEmpty()) continue
            val titles = buildList {
                item.optString("title").trim().takeIf { it.isNotEmpty() }?.let(::add)
                item.optString("title_en").trim().takeIf { it.isNotEmpty() }?.let(::add)
                item.optString("title_ja").trim().takeIf { it.isNotEmpty() }?.let(::add)
            }.distinct()
            if (titles.isEmpty()) continue
            shows += KaaShow(
                slug = slug,
                titles = titles,
                year = item.optInt("year", 0).takeIf { it > 0 }
            )
        }
        return shows
    }

    private fun episodeRows(slug: String, lang: String): List<KaaRow> {
        val first = json("$SITE/api/show/$slug/episodes?ep=1&lang=$lang") ?: return emptyList()
        val rows = linkedMapOf<Int, KaaRow>()
        collect(rows, first)

        val pages = first.optJSONArray("pages") ?: JSONArray()
        for (index in 1 until pages.length()) {
            val start = pages.optJSONObject(index)?.optJSONArray("eps")?.optInt(0, 0) ?: 0
            if (start <= 0) continue
            val page = runCatching { json("$SITE/api/show/$slug/episodes?ep=$start&lang=$lang") }
                .getOrNull() ?: continue
            collect(rows, page)
        }
        return rows.values.sortedBy { it.number }
    }

    private fun collect(target: MutableMap<Int, KaaRow>, json: JSONObject) {
        val array = json.optJSONArray("result") ?: return
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val number = item.optInt("episode_number", 0)
            val slug = item.optString("slug").trim()
            if (number <= 0 || slug.isEmpty()) continue
            target.putIfAbsent(
                number,
                KaaRow(
                    number = number,
                    slug = slug,
                    title = item.optString("title").trim().takeIf { it.isNotEmpty() }
                )
            )
        }
    }

    private fun json(url: String): JSONObject? = runCatching {
        val body = client.newCall(
            Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .header("Referer", "$SITE/")
                .build()
        ).executeSource().use { res ->
            if (!res.isSuccessful) null else res.body?.string().orEmpty()
        } ?: return null
        JSONObject(body)
    }.getOrNull()

    private fun langFor(audio: AudioPreference): String =
        if (audio == AudioPreference.DUB) "en-US" else "ja-JP"

    private fun yearBonus(requested: Int?, candidate: Int?): Double {
        if (requested == null || candidate == null) return 0.0
        return when (requested - candidate) {
            0 -> 0.06
            -1, 1 -> 0.02
            else -> -0.06
        }
    }

    private companion object {
        const val SITE = "https://kaa.lt"
        const val HLS = "https://hls.krussdomi.com/manifest"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

        val ID = Regex("""[?&]id=([^&]+)""")
    }
}

private data class KaaShow(
    val slug: String,
    val titles: List<String>,
    val year: Int?
)

private data class KaaRow(val number: Int, val slug: String, val title: String?)
