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
        val zone = runCatching { anizone.episodes(anime) }
        zone.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }

        val hq = runCatching { anihq.episodes(anime) }
        hq.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }

        val details = listOfNotNull(
            zone.exceptionOrNull()?.let { "AniZone: ${it.message}" },
            hq.exceptionOrNull()?.let { "AniHQ: ${it.message}" }
        ).joinToString(" · ")
        throw IOException(details.ifBlank { "No episodes found for ${anime.displayTitle}" })
    }

    suspend fun sources(anime: Anime, episode: Int): EpisodeSources {
        val zone = runCatching { anizone.sources(anime, episode) }
        zone.getOrNull()?.let { return it }

        val hq = runCatching { anihq.sources(anime, episode) }
        hq.getOrNull()?.let { return it }

        val details = listOfNotNull(
            zone.exceptionOrNull()?.let { "AniZone: ${it.message}" },
            hq.exceptionOrNull()?.let { "AniHQ: ${it.message}" }
        ).joinToString(" · ")
        throw IOException(details.ifBlank { "Could not resolve episode $episode" })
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
