package com.skianime.app.data

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class AnikotoProvider(
    private val client: OkHttpClient,
    private val megaPlay: MegaPlayResolver = MegaPlayResolver(client)
) {

    suspend fun episodes(anime: Anime): List<Episode> = withContext(Dispatchers.IO) {
        val show = resolveShow(anime)
        val rows = episodeRows(show)
        if (rows.isEmpty()) error("Anikoto has no episodes for ${anime.displayTitle}")
        rows.map {
            Episode(
                number = it.number,
                animeId = "anikoto:${show.id}",
                watchUrl = it.url
            )
        }
    }

    suspend fun sources(
        anime: Anime,
        episode: Int,
        audio: AudioPreference = AudioPreference.SUB
    ): EpisodeSources = withContext(Dispatchers.IO) {
        val show = resolveShow(anime)
        val rows = episodeRows(show)
        val target = rows.firstOrNull { it.number == episode }
            ?: error("Anikoto episode $episode not found")

        val servers = serverList(show, target.ids)
        if (servers.isEmpty()) error("Anikoto has no servers for episode $episode")

        var fallback: EpisodeSources? = null
        val ordered = servers.sortedBy { if (it.audio == audio) 0 else 1 }
        for (server in ordered) {
            val result = runCatching { resolveServer(show, server, audio) }.getOrNull() ?: continue
            if (result.audio == audio) return@withContext result
            if (fallback == null) fallback = result
        }
        fallback ?: error("Anikoto could not resolve episode $episode")
    }

    private fun resolveShow(anime: Anime): KotoShow {
        val titles = listOfNotNull(anime.titleEnglish, anime.titleRomaji, anime.titleNative)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        require(titles.isNotEmpty()) { "Missing anime title" }

        var best: ScoredKoto? = null
        for (query in titles.take(5)) {
            val html = runCatching { get("$SITE/filter?keyword=${encode(query)}") }
                .getOrNull() ?: continue
            for (show in parseSearch(html)) {
                val score = bestTitleScore(titles, show.titles) + formatBonus(anime.format, show.format)
                if (best == null || score > best.score) best = ScoredKoto(show, score)
            }
            if ((best?.score ?: 0.0) >= 1.0) break
        }

        val found = best
        if (found == null || found.score < 0.55) {
            error("Anikoto could not match ${anime.displayTitle}")
        }
        return found.show
    }

    private fun parseSearch(html: String): List<KotoShow> {
        val start = html.indexOf("id=\"list-items\"")
        val section = if (start >= 0) html.substring(start) else html
        val chunks = section.split(ITEM).drop(1)
        val shows = mutableListOf<KotoShow>()
        for (chunk in chunks) {
            val id = TIP.find(chunk)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val anchor = NAME.find(chunk) ?: continue
            val attrs = attributes(anchor.groupValues[1])
            val href = attrs["href"]?.let(::decodeEntities)?.trim().orEmpty()
            if (href.isEmpty()) continue
            val title = stripTags(anchor.groupValues[2])
            val jpTitle = decodeEntities(attrs["data-jp"].orEmpty()).trim()
            val format = RIGHT.find(chunk)?.let { stripTags(it.groupValues[1]) }.orEmpty()
                .uppercase()
            val titles = listOf(title, jpTitle).filter { it.isNotBlank() }.distinct()
            if (titles.isEmpty()) continue
            shows += KotoShow(
                id = id,
                url = absoluteUrl(href),
                titles = titles,
                format = format
            )
        }
        return shows.distinctBy { it.id }
    }

    private fun episodeRows(show: KotoShow): List<KotoRow> {
        val url = "$SITE/ajax/episode/list/${show.id}?style=&vrf="
        val response = execute(
            url = url,
            referer = show.url,
            accept = "application/json, text/javascript, */*; q=0.01",
            xhr = true
        )
        if (response.code !in 200..299) throw IOException("Anikoto episode list HTTP ${response.code}")
        val json = runCatching { JSONObject(response.body) }.getOrNull()
            ?: throw IOException("Anikoto episode list returned invalid JSON")
        if (json.optInt("status", 0) != 200) error("Anikoto episode list failed")
        val html = json.optString("result")
        if (html.isBlank()) return emptyList()

        val rows = mutableListOf<KotoRow>()
        for (match in ANCHOR.findAll(html)) {
            val attrs = attributes(match.groupValues[1])
            val ids = decodeEntities(attrs["data-ids"].orEmpty()).trim()
            if (ids.isEmpty()) continue
            val number = attrs["data-num"]?.toDoubleOrNull()?.toInt()
                ?: attrs["data-slug"]?.toDoubleOrNull()?.toInt()
                ?: continue
            if (number < 1) continue
            val watch = show.url.replace(Regex("""/ep-\d+/?$"""), "/ep-$number")
            rows += KotoRow(number, ids, watch)
        }
        return rows.sortedBy { it.number }
    }

    private fun serverList(show: KotoShow, ids: String): List<KotoServer> {
        val url = "$SITE/ajax/server/list?servers=${encode(ids)}"
        val response = execute(
            url = url,
            referer = show.url,
            accept = "application/json, text/javascript, */*; q=0.01",
            xhr = true
        )
        if (response.code !in 200..299) throw IOException("Anikoto server list HTTP ${response.code}")
        val json = runCatching { JSONObject(response.body) }.getOrNull()
            ?: throw IOException("Anikoto server list returned invalid JSON")
        if (json.optInt("status", 0) != 200) error("Anikoto server list failed")
        val html = json.optString("result")
        if (html.isBlank()) return emptyList()

        val servers = mutableListOf<KotoServer>()
        for (group in GROUP.findAll(html)) {
            val audio = when (group.groupValues[1].lowercase()) {
                "dub" -> AudioPreference.DUB
                "sub", "softsub" -> AudioPreference.SUB
                else -> null
            }
            for (item in LIST_ITEM.findAll(group.groupValues[2])) {
                val attrs = attributes(item.groupValues[1])
                val linkId = attrs["data-link-id"]?.trim().orEmpty()
                if (linkId.isEmpty()) continue
                servers += KotoServer(
                    linkId = linkId,
                    name = stripTags(item.groupValues[2]),
                    audio = audio,
                    subtitleType = when (group.groupValues[1].lowercase()) {
                        "sub" -> SubtitleType.HARD
                        "softsub" -> SubtitleType.SOFT
                        else -> SubtitleType.UNKNOWN
                    }
                )
            }
        }

        if (servers.isEmpty()) {
            for (item in LIST_ITEM.findAll(html)) {
                val attrs = attributes(item.groupValues[1])
                val linkId = attrs["data-link-id"]?.trim().orEmpty()
                if (linkId.isEmpty()) continue
                servers += KotoServer(linkId, stripTags(item.groupValues[2]), null)
            }
        }
        return servers
    }

    private fun resolveServer(
        show: KotoShow,
        server: KotoServer,
        requested: AudioPreference
    ): EpisodeSources {
        val url = "$SITE/ajax/server?get=${encode(server.linkId)}"
        val response = execute(
            url = url,
            referer = show.url,
            accept = "application/json, text/javascript, */*; q=0.01",
            xhr = true
        )
        if (response.code !in 200..299) throw IOException("Anikoto server HTTP ${response.code}")
        val json = runCatching { JSONObject(response.body) }.getOrNull()
            ?: throw IOException("Anikoto server returned invalid JSON")
        val result = json.optJSONObject("result") ?: error("Anikoto server payload missing")
        val embed = result.optString("url").trim()
        if (embed.isEmpty()) error("Anikoto server has no embed")

        val audio = server.audio ?: requested
        if (embed.contains(".m3u8", ignoreCase = true) ||
            embed.contains(".mp4", ignoreCase = true)
        ) {
            return EpisodeSources(
                url = embed,
                pageUrl = "$SITE/",
                qualities = listOf("auto"),
                subtitles = emptyList(),
                kind = if (embed.contains(".m3u8", ignoreCase = true)) {
                    PlaybackKind.HLS
                } else {
                    PlaybackKind.PROGRESSIVE
                },
                audio = audio,
                provider = "Anikoto",
                subtitleType = server.subtitleType
            )
        }

        val mega = megaPlay.resolve(embed, "$SITE/")
        return EpisodeSources(
            url = mega.url,
            pageUrl = mega.pageUrl,
            qualities = listOf("auto"),
            subtitles = mega.subtitles,
            kind = if (mega.url.contains(".m3u8", ignoreCase = true)) {
                PlaybackKind.HLS
            } else {
                PlaybackKind.PROGRESSIVE
            },
            audio = audio,
            provider = "Anikoto",
            subtitleType = server.subtitleType
        )
    }

    private fun get(
        url: String,
        referer: String = "$SITE/",
        accept: String = "*/*",
        origin: String? = null,
        xhr: Boolean = false
    ): String {
        val response = execute(url, referer, accept, origin, xhr)
        if (response.code !in 200..299) throw IOException("Anikoto HTTP ${response.code}: $url")
        return response.body
    }

    private fun execute(
        url: String,
        referer: String,
        accept: String,
        origin: String? = null,
        xhr: Boolean = false
    ): KotoResponse {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", accept)
            .header("Referer", referer)
        if (origin != null) builder.header("Origin", origin)
        if (xhr) builder.header("X-Requested-With", "XMLHttpRequest")
        val request = builder.build()
        client.newCall(request).executeSource().use { response ->
            return KotoResponse(response.code, response.sourceText())
        }
    }

    private fun absoluteUrl(value: String, origin: String = SITE): String = when {
        value.startsWith("http://") || value.startsWith("https://") -> value
        value.startsWith("//") -> "https:$value"
        value.startsWith("/") -> "$origin$value"
        else -> "$origin/$value"
    }

    private fun attributes(raw: String): Map<String, String> =
        ATTR.findAll(raw).associate { it.groupValues[1].lowercase() to it.groupValues[2] }

    private fun formatBonus(requested: String?, candidate: String): Double {
        if (requested.isNullOrBlank() || candidate.isBlank()) return 0.0
        val wanted = requested.uppercase()
        val actual = candidate.uppercase()
        val tv = setOf("TV", "ONA", "OVA", "SPECIAL")
        return when {
            wanted == actual -> 0.06
            wanted in tv && actual in tv -> 0.03
            wanted == "MOVIE" && actual == "MOVIE" -> 0.06
            else -> -0.06
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private companion object {
        const val SITE = "https://anikoto.cz"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

        val ITEM = Regex("""<div\s+class="item\s*"[^>]*>""", RegexOption.IGNORE_CASE)
        val TIP = Regex("""\bdata-tip\s*=\s*"(\d+)"""", RegexOption.IGNORE_CASE)
        val NAME = Regex(
            """<a\b([^>]*\bclass\s*=\s*"[^"]*\bname\b[^"]*"[^>]*)>([\s\S]*?)</a>""",
            RegexOption.IGNORE_CASE
        )
        val RIGHT = Regex("""<div\s+class="right">([\s\S]*?)</div>""", RegexOption.IGNORE_CASE)
        val ANCHOR = Regex("""<a\b([^>]*)>""", RegexOption.IGNORE_CASE)
        val ATTR = Regex("""([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*["']([^"']*)["']""")
        val GROUP = Regex(
            """<div\b[^>]*\bdata-type="(sub|dub|softsub)"[^>]*>([\s\S]*?)</div>""",
            RegexOption.IGNORE_CASE
        )
        val LIST_ITEM = Regex("""<li\b([^>]*)>([\s\S]*?)</li>""", RegexOption.IGNORE_CASE)
    }
}

private data class KotoShow(
    val id: Int,
    val url: String,
    val titles: List<String>,
    val format: String
)

private data class ScoredKoto(val show: KotoShow, val score: Double)
private data class KotoRow(val number: Int, val ids: String, val url: String)
private data class KotoServer(
    val linkId: String,
    val name: String,
    val audio: AudioPreference?,
    val subtitleType: SubtitleType = SubtitleType.UNKNOWN
)
private data class KotoResponse(val code: Int, val body: String)
