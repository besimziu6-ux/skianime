package com.skianime.app.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class AnimeRepository(
    private val anilist: AniListApi,
    private val mal: MalApi,
    private val anizone: AniZoneProvider,
    private val anihq: AniHqProvider,
    private val anilight: AniLightProvider,
    private val anikoto: AnikotoProvider,
    private val anicrush: AniCrushProvider,
    private val oneTwoThree: OneTwoThreeAnimeProvider,
    private val settings: SettingsStore
) {
    private val animeCache = ConcurrentHashMap<Int, Anime>()
    private val episodeCache = ConcurrentHashMap<Int, List<Episode>>()
    private val cacheMutex = Mutex()
    suspend fun seasonal(page: Int = 1): List<Anime> = anilist.seasonal(page)

    suspend fun trending(): List<Anime> = anilist.trending()

    suspend fun catalog(
        page: Int,
        genre: String? = null,
        sort: String = "POPULARITY_DESC"
    ): List<Anime> = anilist.catalog(page, genre, sort)

    suspend fun schedule(start: Long, end: Long): List<AiringEntry> =
        anilist.schedule(start, end)

    suspend fun search(text: String): List<Anime> = anilist.search(text)

    suspend fun anime(id: Int): Anime {
        animeCache[id]?.let { return it }
        return cacheMutex.withLock {
            animeCache[id] ?: anilist.media(id).also { animeCache[id] = it }
        }
    }

    suspend fun episodes(anime: Anime): List<Episode> {
        episodeCache[anime.id]?.let { return it }
        return cacheMutex.withLock {
            episodeCache[anime.id] ?: fetchEpisodes(anime).also {
                if (it.isNotEmpty()) episodeCache[anime.id] = it
            }
        }
    }

    private suspend fun fetchEpisodes(anime: Anime): List<Episode> {
        val attempts = listOf<Pair<String, suspend () -> List<Episode>>>(
            "AniZone" to { anizone.episodes(anime) },
            "AniHQ" to { anihq.episodes(anime) },
            "AniLight" to { anilight.episodes(anime) },
            "Anikoto" to { anikoto.episodes(anime) },
            "AniCrush" to { anicrush.episodes(anime) }
        )
        val errors = mutableListOf<String>()
        for ((name, call) in attempts) {
            val result = runCatching { call() }
            result.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
            result.exceptionOrNull()?.message?.let { errors += "$name: $it" }
        }

        if ((anime.episodes ?: 0) > 0) {
            return (1..anime.episodes!!).map { number ->
                Episode(number = number, animeId = "anilist:${anime.id}")
            }
        }

        throw IOException(
            errors.joinToString(" · ").ifBlank { "No episodes found for ${anime.displayTitle}" }
        )
    }

    suspend fun sources(
        anime: Anime,
        episode: Int,
        audio: AudioPreference = settings.audioPreference.value,
        exclude: Set<String> = emptySet()
    ): EpisodeSources {
        val attempts = mutableListOf<Pair<String, suspend () -> EpisodeSources>>()
        if (audio == AudioPreference.DUB) {
            attempts += "AniLight" to { anilight.sources(anime, episode, audio) }
            attempts += "123Anime" to { oneTwoThree.sources(anime, episode, audio) }
            attempts += "AniHQ" to { anihq.sources(anime, episode, audio) }
            attempts += "Anikoto" to { anikoto.sources(anime, episode, audio) }
            attempts += "AniCrush" to { anicrush.sources(anime, episode, audio) }
            attempts += "AniZone" to { anizone.sources(anime, episode, audio) }
        } else {
            attempts += "AniZone" to { anizone.sources(anime, episode, audio) }
            attempts += "AniHQ" to { anihq.sources(anime, episode, audio) }
            attempts += "AniLight" to { anilight.sources(anime, episode, audio) }
            attempts += "Anikoto" to { anikoto.sources(anime, episode, audio) }
            attempts += "AniCrush" to { anicrush.sources(anime, episode, audio) }
            attempts += "123Anime" to { oneTwoThree.sources(anime, episode, audio) }
        }

        val errors = mutableListOf<String>()
        var fallback: EpisodeSources? = null
        var embedFallback: EpisodeSources? = null
        for ((name, call) in attempts) {
            if (name in exclude) continue
            val result = runCatching { call() }
            val value = result.getOrNull()
            if (value != null) {
                val audioMatches =
                    audio == AudioPreference.SUB || value.audio == audio || value.audio == null
                // A browser-only player page is not worth stopping for; keep looking
                // for a provider that hands us a direct stream.
                if (audioMatches && value.kind != PlaybackKind.EMBED) return value
                if (!audioMatches) {
                    if (fallback == null) fallback = value
                } else if (embedFallback == null) {
                    embedFallback = value
                }
            } else {
                result.exceptionOrNull()?.message?.let { errors += "$name: $it" }
            }
        }

        fallback?.let { return it }
        embedFallback?.let { return it }
        if (errors.isEmpty() && exclude.isNotEmpty()) {
            throw IOException("Every source failed for episode $episode")
        }
        throw IOException(
            errors.joinToString(" · ").ifBlank { "Could not resolve episode $episode" }
        )
    }

    suspend fun track(anime: Anime, service: TrackService, status: TrackStatus) {
        when (service) {
            TrackService.ANILIST -> {
                if (settings.anilistToken.value.isBlank()) {
                    error("Add an AniList token in Settings")
                }
                val progress = if (status == TrackStatus.COMPLETED) anime.episodes ?: 0 else 0
                anilist.saveEntry(anime.id, status, progress)
            }

            TrackService.MAL -> {
                if (settings.malToken.value.isBlank()) {
                    error("Add a MyAnimeList token in Settings")
                }
                val malId = anime.idMal ?: error("This title has no MyAnimeList id")
                val progress = if (status == TrackStatus.COMPLETED) anime.episodes ?: 0 else 0
                mal.update(malId, status, progress)
            }
        }
    }

    suspend fun validate(service: TrackService): String = when (service) {
        TrackService.ANILIST -> anilist.viewerName()
        TrackService.MAL -> mal.viewerName()
    }
}
