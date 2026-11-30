package com.skianime.app.data

class AnimeRepository(
    private val anilist: AniListApi,
    private val mal: MalApi,
    private val provider: AniZoneProvider,
    private val settings: SettingsStore
) {
    suspend fun seasonal(page: Int = 1): List<Anime> = anilist.seasonal(page)

    suspend fun search(text: String): List<Anime> = anilist.search(text)

    suspend fun anime(id: Int): Anime = anilist.media(id)

    suspend fun episodes(anime: Anime): List<Episode> = provider.episodes(anime)

    suspend fun sources(anime: Anime, episode: Int): EpisodeSources =
        provider.sources(anime, episode)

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
