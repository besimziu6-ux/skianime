package com.skianime.app.data

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class AniHqProvider(
    private val client: OkHttpClient,
    private val resolver: EmbedResolver = EmbedResolver(client)
) {

    @Volatile
    private var nonce: String? = null

    @Volatile
    private var nonceAt = 0L

    suspend fun episodes(anime: Anime): List<Episode> = withContext(Dispatchers.IO) {
        val series = resolve(anime)
        if (series.episodes.isEmpty()) error("AniHQ has no episodes for ${anime.displayTitle}")
        series.episodes
    }

    suspend fun sources(
        anime: Anime,
        episode: Int,
        audio: AudioPreference = AudioPreference.SUB
    ): EpisodeSources =
        withContext(Dispatchers.IO) {
            val series = resolve(anime, audio)
            val target = series.episodes.firstOrNull { it.number == episode }
                ?: error("AniHQ episode $episode not found")
            val watchUrl = target.watchUrl ?: error("AniHQ episode $episode has no watch page")

            val html = get(watchUrl, referer = watchUrl, accept = "text/html")
            val embeds = watchEmbeds(html)
            resolver.resolvePage(html, watchUrl)?.let { direct ->
                return@withContext direct.toEpisodeSources(watchUrl, audio)
            }

            val compatible = embeds
                .filter { it.audio == null || it.audio == audio }
                .sortedByDescending { it.audio == audio }
            if (compatible.isEmpty()) error("AniHQ has no ${audio.label} player for episode $episode")

            var embedFallback: HqEmbed? = null
            for (embed in compatible) {
                if (embed.url.contains(".m3u8", ignoreCase = true)) {
                    return@withContext EpisodeSources(
                        url = embed.url,
                        pageUrl = watchUrl,
                        qualities = listOf("auto"),
                        subtitles = emptyList(),
                        kind = PlaybackKind.HLS,
                        audio = audio,
                        provider = "AniHQ"
                    )
                }

                val resolved = runCatching { resolver.resolve(embed.url, watchUrl) }.getOrNull()
                if (resolved != null) return@withContext resolved.toEpisodeSources(watchUrl, audio)
                if (embedFallback == null) embedFallback = embed
            }

            val embed = embedFallback ?: error("AniHQ has no player for episode $episode")
            EpisodeSources(
                url = embed.url,
                pageUrl = watchUrl,
                qualities = listOf("auto"),
                subtitles = emptyList(),
                kind = PlaybackKind.EMBED,
                audio = audio,
                provider = "AniHQ"
            )
        }

    private fun resolve(anime: Anime, audio: AudioPreference? = null): Series {
        val titles = listOfNotNull(anime.titleEnglish, anime.titleRomaji, anime.titleNative)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        require(titles.isNotEmpty()) { "Missing anime title" }

        val candidates = linkedMapOf<String, Candidate>()
        for (query in titles.take(6)) {
            val results = runCatching { search(query) }.getOrDefault(emptyList())
            for (candidate in results) {
                val score = bestTitleScore(titles, candidate.titles)
                if (score < 0.55) continue
                val existing = candidates[candidate.slug]
                if (existing == null || score > existing.score) {
                    candidates[candidate.slug] = candidate.copy(score = score)
                }
            }
            if ((candidates.values.maxOfOrNull { it.score } ?: 0.0) >= 0.97) break
        }

        val ranked = candidates.values
            .filter { audio == null || it.audio == null || it.audio == audio.hqLabel() }
            .sortedWith(
                compareByDescending<Candidate> { it.score }
                    .thenByDescending { it.audio == audio?.hqLabel() }
            )
            .take(6)
        if (ranked.isEmpty()) error("AniHQ could not match ${anime.displayTitle}")

        for (candidate in ranked) {
            val post = runCatching { fetchPost(candidate) }.getOrNull() ?: continue
            if (audio != null && !post.supports(audio)) continue
            val rows = runCatching { fetchEpisodes(candidate, post.id) }.getOrDefault(emptyList())
            if (rows.isEmpty()) continue
            return Series(
                episodes = rows.map {
                    Episode(
                        number = it.number,
                        animeId = "anihq:${post.id}",
                        title = it.title,
                        duration = it.duration,
                        image = null,
                        watchUrl = it.watchUrl
                    )
                }
            )
        }
        error("AniHQ could not resolve episodes for ${anime.displayTitle}")
    }

    private fun search(query: String, retry: Boolean = true): List<Candidate> {
        val endpoint = "$SITE/wp-admin/admin-ajax.php?" + form(
            "action" to "instant_search",
            "query" to query,
            "nonce" to searchNonce()
        )
        val response = execute(
            url = endpoint,
            referer = "$SITE/",
            accept = "application/json, text/plain, */*",
            xhr = true
        )
        if ((response.code == 401 || response.code == 403) && retry) {
            searchNonce(force = true)
            return search(query, retry = false)
        }
        if (response.code !in 200..299) throw IOException("AniHQ search HTTP ${response.code}")

        val json = runCatching { JSONObject(response.body) }.getOrNull() ?: return emptyList()
        if (!json.optBoolean("success")) return emptyList()
        val html = json.optJSONObject("data")?.optString("html").orEmpty()
        return parseSearch(html)
    }

    private fun searchNonce(force: Boolean = false): String {
        val cached = nonce
        if (!force && cached != null && System.currentTimeMillis() - nonceAt < 5 * 60_000) {
            return cached
        }
        val html = get("$SITE/", accept = "text/html")
        val value = NONCE.find(html)?.groupValues?.get(1)
            ?: error("AniHQ search nonce not found")
        nonce = value
        nonceAt = System.currentTimeMillis()
        return value
    }

    private fun parseSearch(html: String): List<Candidate> {
        val found = linkedMapOf<String, Candidate>()
        for (match in ANCHOR.findAll(html)) {
            val attrs = attributes(match.groupValues[1])
            val href = attrs["href"]?.let(::decodeEntities) ?: continue
            if (!href.contains("/anime-show/")) continue

            val slug = href.substringAfter("/anime-show/").substringBefore('/').substringBefore('?')
            if (slug.isEmpty()) continue

            val audio = when {
                slug.endsWith("-english-dubbed", ignoreCase = true) -> "dub"
                slug.endsWith("-english-subbed", ignoreCase = true) -> "sub"
                else -> null
            }
            val baseSlug = slug.replace(
                Regex("""-english-(?:subbed|dubbed)$""", RegexOption.IGNORE_CASE),
                ""
            )

            val titles = buildList {
                attrs["title"]?.let { add(removeAudioLabel(decodeEntities(it))) }
                for (span in SPAN.findAll(match.groupValues[2])) {
                    val spanAttrs = attributes(span.groupValues[1])
                    if (spanAttrs["class"]?.contains("group-data-[language") == true) {
                        add(removeAudioLabel(stripTags(span.groupValues[2])))
                    }
                }
                add(baseSlug.replace('-', ' '))
            }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

            val candidate = Candidate(
                slug = slug,
                baseSlug = baseSlug,
                audio = audio,
                url = absoluteUrl(href),
                titles = titles
            )
            val existing = found[slug]
            if (existing == null || candidate.titles.size > existing.titles.size) {
                found[slug] = candidate
            }
        }
        return found.values.toList()
    }

    private fun fetchPost(candidate: Candidate): Post {
        val endpoint = "$REST/anime?slug=${encode(candidate.baseSlug)}"
        val response = execute(endpoint, referer = candidate.url, accept = "application/json")
        if (response.code in 200..299) {
            val posts = runCatching { JSONArray(response.body) }.getOrNull()
            val post = posts?.let { array ->
                (0 until array.length())
                    .mapNotNull { array.optJSONObject(it) }
                    .firstOrNull { it.optString("slug") == candidate.baseSlug }
            }
            val id = post?.optInt("id", 0) ?: 0
            if (id > 0) {
                val classes = post?.optJSONArray("class_list")
                val classList = buildSet {
                    if (classes != null) {
                        for (index in 0 until classes.length()) add(classes.optString(index))
                    }
                }
                return Post(
                    id = id.toString(),
                    hasSub = if (classList.any { it == "anime_attribute-sub" || it == "anime_attribute-dub" }) {
                        classList.contains("anime_attribute-sub")
                    } else {
                        candidate.audio != "dub"
                    },
                    hasDub = if (classList.any { it == "anime_attribute-sub" || it == "anime_attribute-dub" }) {
                        classList.contains("anime_attribute-dub")
                    } else {
                        candidate.audio != "sub"
                    }
                )
            }
        }

        val html = get(candidate.url, accept = "text/html")
        return parsePostPage(html, candidate)
    }

    private fun parsePostPage(html: String, candidate: Candidate): Post {
        val body = BODY.find(html)?.groupValues?.get(1).orEmpty()
        val id = POST_ID.find(body)?.groupValues?.get(1)
            ?: Regex("""data-post-id=["'](\d+)["']""").find(html)?.groupValues?.get(1)
            ?: error("AniHQ post id not found")

        val hasSub = Regex("""anime_attribute-sub|English\s+Sub""", RegexOption.IGNORE_CASE)
            .containsMatchIn(html)
        val hasDub = Regex("""anime_attribute-dub|English\s+Dub""", RegexOption.IGNORE_CASE)
            .containsMatchIn(html)
        val markers = hasSub || hasDub

        return Post(
            id = id,
            hasSub = if (markers) hasSub else candidate.audio != "dub",
            hasDub = if (markers) hasDub else candidate.audio != "sub"
        )
    }

    private fun fetchEpisodes(candidate: Candidate, postId: String): List<Row> {
        val first = episodePage(candidate, postId, 1)
        val maxPages = first.maxPages.coerceIn(0, 100)
        val rows = linkedMapOf<Int, Row>()
        mergeRows(rows, first.rows)

        var page = 2
        val lastPage = maxOf(1, maxPages)
        while (page <= lastPage) {
            val end = minOf(page + 3, lastPage)
            for (current in page..end) {
                val result = runCatching { episodePage(candidate, postId, current) }.getOrNull()
                if (result != null) mergeRows(rows, result.rows)
            }
            page = end + 1
        }
        return rows.values.sortedBy { it.number }
    }

    private fun episodePage(candidate: Candidate, postId: String, page: Int): EpisodePage {
        val endpoint = "$SITE/wp-admin/admin-ajax.php?" + form(
            "action" to "get_episodes",
            "anime_id" to postId,
            "page" to page.toString(),
            "order" to "desc"
        )
        val response = execute(
            url = endpoint,
            referer = candidate.url,
            accept = "application/json, text/plain, */*",
            xhr = true
        )
        if (response.code !in 200..299) {
            throw IOException("AniHQ episode list HTTP ${response.code}")
        }
        val json = runCatching { JSONObject(response.body) }.getOrNull()
            ?: error("AniHQ episode list returned invalid JSON")
        if (!json.optBoolean("success")) error("AniHQ episode list failed")

        val data = json.optJSONObject("data") ?: error("AniHQ episode list missing data")
        val array = data.optJSONArray("episodes") ?: JSONArray()
        val rows = (0 until array.length()).mapNotNull { array.optJSONObject(it)?.toRow() }
        return EpisodePage(rows, data.optInt("max_episodes_page", 0))
    }

    private fun JSONObject.toRow(): Row? {
        val number = optString("meta_number").toDoubleOrNull()?.toInt()
            ?: optString("number").toDoubleOrNull()?.toInt()
            ?: Regex("""\d+(?:\.\d+)?""").find(optString("number"))
                ?.value?.toDoubleOrNull()?.toInt()
            ?: return null
        if (number < 1) return null

        val watch = decodeEntities(optString("url")).trim()
        if (!watch.contains("/watch/")) return null

        val title = removeAudioLabel(
            decodeEntities(optString("post_title").ifBlank { optString("title") })
        )
        return Row(
            number = number,
            watchUrl = watch,
            title = title.takeIf { it.isNotBlank() },
            duration = optString("duration").takeIf { it.isNotBlank() }
        )
    }

    private fun mergeRows(target: MutableMap<Int, Row>, rows: List<Row>) {
        for (row in rows) target.putIfAbsent(row.number, row)
    }

    private fun watchEmbeds(html: String): List<HqEmbed> {
        val embeds = mutableListOf<HqEmbed>()
        for (match in EMBED_ID.findAll(html)) {
            val raw = decodeEntities(match.groupValues[1]).trim()
            val parts = raw.split(':', limit = 2)
            if (parts.size != 2) continue
            val label = decodeBase64(parts[0])
            val url = decodeBase64(parts[1])
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            val audio = when {
                label.contains("dub", ignoreCase = true) -> AudioPreference.DUB
                label.contains("sub", ignoreCase = true) -> AudioPreference.SUB
                else -> null
            }
            if (embeds.none { it.url == url }) embeds += HqEmbed(url, audio)
        }

        for (match in IFRAME.findAll(html)) {
            val attrs = attributes(match.groupValues[1])
            for (key in listOf("src", "data-src", "data-lazy-src", "data-aniturbo-src")) {
                val value = attrs[key]?.let(::decodeEntities)?.trim().orEmpty()
                if (value.isEmpty() || value == "about:blank") continue
                val url = absoluteUrl(value)
                if ((url.startsWith("https://") || url.startsWith("http://")) &&
                    embeds.none { it.url == url }
                ) {
                    embeds += HqEmbed(url, null)
                }
            }
        }

        return embeds
    }

    private fun decodeBase64(value: String): String = runCatching {
        Base64.decode(value, Base64.DEFAULT).toString(StandardCharsets.UTF_8)
    }.getOrDefault(value)

    private fun get(
        url: String,
        referer: String = "$SITE/",
        accept: String = "*/*"
    ): String {
        val response = execute(url, referer, accept)
        if (response.code !in 200..299) throw IOException("AniHQ HTTP ${response.code}: $url")
        return response.body
    }

    private fun execute(
        url: String,
        referer: String,
        accept: String,
        xhr: Boolean = false
    ): HqResponse {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", accept)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Referer", referer)
            .apply { if (xhr) header("X-Requested-With", "XMLHttpRequest") }
            .build()

        client.newCall(request).executeSource().use { response ->
            return HqResponse(
                code = response.code,
                body = response.body?.string().orEmpty(),
                url = response.request.url.toString()
            )
        }
    }

    private fun absoluteUrl(value: String): String = when {
        value.startsWith("http://") || value.startsWith("https://") -> value
        value.startsWith("//") -> "https:$value"
        value.startsWith("/") -> "$SITE$value"
        else -> "$SITE/$value"
    }

    private fun ResolvedStream.toEpisodeSources(watchPageUrl: String, audio: AudioPreference) =
        EpisodeSources(
            url = url,
            pageUrl = pageUrl.ifBlank { watchPageUrl },
            qualities = listOf("auto"),
            subtitles = subtitles,
            kind = if (isHls) PlaybackKind.HLS else PlaybackKind.PROGRESSIVE,
            audio = audio,
            provider = "AniHQ"
        )

    private fun attributes(raw: String): Map<String, String> =
        ATTR.findAll(raw).associate { it.groupValues[1].lowercase() to it.groupValues[2] }

    private fun removeAudioLabel(value: String): String =
        value.replace(Regex("""\s+english\s+(?:subbed|dubbed)\s*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun form(vararg pairs: Pair<String, String>): String =
        pairs.joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private companion object {
        const val SITE = "https://anihq.cc"
        const val REST = "$SITE/wp-json/wp/v2"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/157.0.0.0 Safari/537.36"

        val NONCE = Regex("""search_actions\\?["']?\s*:\s*\\?["']([a-z0-9_-]+)""", RegexOption.IGNORE_CASE)
        val ANCHOR = Regex("""<a\b([^>]*)>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
        val SPAN = Regex("""<span\b([^>]*)>([\s\S]*?)</span>""", RegexOption.IGNORE_CASE)
        val ATTR = Regex("""([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*["']([^"']*)["']""")
        val IFRAME = Regex("""<iframe\b([^>]*)>""", RegexOption.IGNORE_CASE)
        val EMBED_ID = Regex("""data-embed-id=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val BODY = Regex("""<body\b([^>]*)>""", RegexOption.IGNORE_CASE)
        val POST_ID = Regex("""\bpostid-(\d+)\b""")
    }
}

private data class Candidate(
    val slug: String,
    val baseSlug: String,
    val audio: String?,
    val url: String,
    val titles: List<String>,
    val score: Double = 0.0
)

private data class HqEmbed(val url: String, val audio: AudioPreference?)
private data class Post(val id: String, val hasSub: Boolean, val hasDub: Boolean)
private data class Row(val number: Int, val watchUrl: String, val title: String?, val duration: String?)
private data class EpisodePage(val rows: List<Row>, val maxPages: Int)
private data class Series(val episodes: List<Episode>)
private data class HqResponse(val code: Int, val body: String, val url: String)

private fun AudioPreference.hqLabel(): String = when (this) {
    AudioPreference.SUB -> "sub"
    AudioPreference.DUB -> "dub"
}

private fun Post.supports(audio: AudioPreference): Boolean = when (audio) {
    AudioPreference.SUB -> hasSub
    AudioPreference.DUB -> hasDub
}
