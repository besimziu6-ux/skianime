package com.skianime.app.data

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class OneTwoThreeAnimeProvider(
    private val client: OkHttpClient,
    private val resolver: EmbedResolver = EmbedResolver(client)
) {

    suspend fun sources(
        anime: Anime,
        episode: Int,
        audio: AudioPreference = AudioPreference.SUB
    ): EpisodeSources = withContext(Dispatchers.IO) {
        val show = resolveShow(anime, episode, audio)
        val url = runCatching { streamUrl(show.target) }.getOrNull()
        if (url == null) {
            val resolved = runCatching { resolver.resolve(show.target, "$SITE/") }.getOrNull()
            if (resolved != null) {
                return@withContext EpisodeSources(
                    url = resolved.url,
                    pageUrl = resolved.pageUrl,
                    qualities = listOf("auto"),
                    subtitles = resolved.subtitles,
                    kind = if (resolved.isHls) PlaybackKind.HLS else PlaybackKind.PROGRESSIVE,
                    audio = show.audio,
                    provider = "123Anime"
                )
            }
            return@withContext EpisodeSources(
                url = show.target,
                pageUrl = show.target,
                qualities = listOf("auto"),
                subtitles = emptyList(),
                kind = PlaybackKind.EMBED,
                audio = show.audio,
                provider = "123Anime"
            )
        }

        EpisodeSources(
            url = url,
            pageUrl = "https://play2.echovideo.ru/",
            qualities = listOf("auto"),
            subtitles = emptyList(),
            kind = if (url.contains(".m3u8", ignoreCase = true)) {
                PlaybackKind.HLS
            } else {
                PlaybackKind.PROGRESSIVE
            },
            audio = show.audio,
            provider = "123Anime"
        )
    }

    private fun resolveShow(anime: Anime, episode: Int, audio: AudioPreference): AnimeShow {
        val titles = listOfNotNull(anime.titleEnglish, anime.titleRomaji, anime.titleNative)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        require(titles.isNotEmpty()) { "Missing anime title" }

        val candidates = linkedMapOf<String, AnimeCandidate>()
        for (query in titles.take(4)) {
            for (candidate in runCatching { search(query) }.getOrDefault(emptyList())) {
                if (candidates.containsKey(candidate.slug)) continue
                val score = bestTitleScore(titles, candidate.titles) + audioBonus(audio, candidate.isDub)
                candidates[candidate.slug] = candidate.copy(score = score)
            }
        }

        val ranked = candidates.values
            .filter { it.score >= 0.5 }
            .sortedWith(
                compareByDescending<AnimeCandidate> { if (it.isDub == (audio == AudioPreference.DUB)) 1 else 0 }
                    .thenByDescending { it.score }
            )
            .take(6)
        if (ranked.isEmpty()) error("123Anime could not match ${anime.displayTitle}")

        for (candidate in ranked) {
            val target = runCatching { episodeTarget(candidate.slug, episode) }.getOrNull() ?: continue
            return AnimeShow(
                target = target,
                audio = if (candidate.isDub) AudioPreference.DUB else AudioPreference.SUB
            )
        }
        error("123Anime has no stream for ${anime.displayTitle} episode $episode")
    }

    private fun search(query: String): List<AnimeCandidate> {
        val url = "$SITE/ajax/film/search?keyword=${encode(query)}&_=${System.currentTimeMillis()}"
        val response = execute(
            url = url,
            referer = "$SITE/",
            accept = "application/json, text/javascript, */*; q=0.01",
            xhr = true
        )
        if (response.code !in 200..299) throw IOException("123Anime search HTTP ${response.code}")
        val json = runCatching { JSONObject(response.body) }.getOrNull() ?: return emptyList()
        val html = json.optString("html")
        if (html.isBlank()) return emptyList()

        val found = linkedMapOf<String, AnimeCandidate>()
        for (match in ANCHOR.findAll(html)) {
            val attrs = attributes(match.groupValues[1])
            val href = attrs["href"]?.let(::decodeEntities)?.trim().orEmpty()
            if (!href.contains("/anime/")) continue
            val slug = href.substringAfter("/anime/").substringBefore('/').substringBefore('?')
            if (slug.isEmpty()) continue
            val rawTitle = attrs["data-jtitle"]
                ?: attrs["title"]
                ?: stripTags(match.groupValues[2])
            val title = decodeEntities(rawTitle).trim()
            if (title.isEmpty()) continue
            val clean = title.replace(Regex("""\s*\((?:Dub|Sub)\)\s*$""", RegexOption.IGNORE_CASE), "")
            val titles = listOf(title, clean, slug.replace('-', ' '))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            found.putIfAbsent(
                slug,
                AnimeCandidate(
                    slug = slug,
                    titles = titles,
                    isDub = slug.endsWith("-dub", ignoreCase = true)
                )
            )
        }
        return found.values.toList()
    }

    private fun episodeTarget(slug: String, episode: Int): String? {
        val variants = listOf(
            "$slug/1/$episode",
            "$slug/1",
            "$slug/$episode"
        ).distinct()
        for (variant in variants) {
            val url = "$SITE/ajax/episode/info?epr=${encode(variant)}&ts=1&_=${System.currentTimeMillis()}"
            val response = execute(
                url = url,
                referer = "$SITE/anime/$slug",
                accept = "application/json, text/javascript, */*; q=0.01",
                xhr = true
            )
            if (response.code !in 200..299) continue
            val json = runCatching { JSONObject(response.body) }.getOrNull() ?: continue
            val target = json.optString("target").trim()
            if (target.startsWith("http://") || target.startsWith("https://")) return target
        }
        return null
    }

    private fun streamUrl(target: String): String? {
        val page = client.newCall(
            Request.Builder()
                .url(target)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()
        ).execute().use { response ->
            if (!response.isSuccessful) throw IOException("123Anime embed HTTP ${response.code}")
            EmbedPage(response.body?.string().orEmpty(), response.headers["Set-Cookie"])
        }

        val uri = Uri.parse(target)
        val origin = "${uri.scheme}://${uri.host}"
        val token = target.substringAfterLast('/').substringBefore('?')
        if (token.isEmpty()) return null

        val url = "$origin/hs/getSources?id=${encode(token)}"
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", target)
            .header("Accept", "*/*")
        page.cookie?.substringBefore(';')?.takeIf { it.isNotBlank() }?.let {
            builder.header("Cookie", it)
        }
        val response = client.newCall(builder.build()).execute().use { res ->
            if (!res.isSuccessful) return null
            res.body?.string().orEmpty()
        }
        val json = runCatching { JSONObject(response) }.getOrNull() ?: return null
        val raw = json.opt("sources") ?: return null
        return when (raw) {
            is String -> raw.takeIf { it.isNotBlank() }
            is JSONArray -> (0 until raw.length()).firstNotNullOfOrNull { index ->
                val item = raw.optJSONObject(index) ?: return@firstNotNullOfOrNull null
                listOf("file", "src", "url")
                    .firstNotNullOfOrNull { key -> item.optString(key).takeIf { it.isNotBlank() } }
            }
            is JSONObject -> raw.optString("file").takeIf { it.isNotBlank() }
                ?: raw.optString("url").takeIf { it.isNotBlank() }
            else -> null
        }
    }

    private fun execute(
        url: String,
        referer: String,
        accept: String,
        xhr: Boolean = false
    ): ThreeResponse {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", referer)
            .header("Accept", accept)
        if (xhr) builder.header("X-Requested-With", "XMLHttpRequest")
        client.newCall(builder.build()).execute().use { response ->
            return ThreeResponse(response.code, response.body?.string().orEmpty())
        }
    }

    private fun attributes(raw: String): Map<String, String> =
        ATTR.findAll(raw).associate { it.groupValues[1].lowercase() to it.groupValues[2] }

    private fun audioBonus(audio: AudioPreference, isDub: Boolean): Double {
        val matches = (audio == AudioPreference.DUB) == isDub
        return if (matches) 0.10 else -0.04
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private companion object {
        const val SITE = "https://123animehub.cc"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

        val ANCHOR = Regex("""<a\b([^>]*)>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
        val ATTR = Regex("""([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*["']([^"']*)["']""")
    }
}

private data class AnimeCandidate(
    val slug: String,
    val titles: List<String>,
    val isDub: Boolean,
    val score: Double = 0.0
)

private data class AnimeShow(val target: String, val audio: AudioPreference)
private data class EmbedPage(val html: String, val cookie: String?)
private data class ThreeResponse(val code: Int, val body: String)
