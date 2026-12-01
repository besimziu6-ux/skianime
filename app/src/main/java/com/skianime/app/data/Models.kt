package com.skianime.app.data

data class Anime(
    val id: Int,
    val idMal: Int? = null,
    val titleRomaji: String = "",
    val titleEnglish: String? = null,
    val titleNative: String? = null,
    val cover: String? = null,
    val banner: String? = null,
    val description: String? = null,
    val episodes: Int? = null,
    val score: Int? = null,
    val genres: List<String> = emptyList(),
    val seasonYear: Int? = null,
    val format: String? = null,
    val status: String? = null
) {
    val displayTitle: String
        get() = titleEnglish?.takeIf { it.isNotBlank() }
            ?: titleRomaji.takeIf { it.isNotBlank() }
            ?: titleNative.orEmpty()
}

data class Episode(
    val number: Int,
    val animeId: String,
    val title: String? = null,
    val duration: String? = null,
    val image: String? = null,
    val watchUrl: String? = null
)

data class Subtitle(
    val url: String,
    val label: String,
    val language: String,
    val isDefault: Boolean,
    val format: String? = null
)

enum class AudioPreference(val label: String) {
    SUB("Sub"),
    DUB("Dub")
}

enum class PlaybackKind {
    HLS,
    PROGRESSIVE,
    EMBED
}

data class EpisodeSources(
    val url: String,
    val pageUrl: String,
    val qualities: List<String>,
    val subtitles: List<Subtitle>,
    val kind: PlaybackKind = PlaybackKind.HLS,
    val audio: AudioPreference? = null,
    val provider: String? = null
)

data class TrackedAnime(
    val mediaId: Int,
    val title: String,
    val progress: Int,
    val episodes: Int?,
    val status: String?,
    val nextEpisode: Int?,
    val nextAiringAt: Long?
)

data class AiringEntry(
    val airingAt: Long,
    val episode: Int,
    val anime: Anime
)

enum class TrackService(val label: String) {
    ANILIST("AniList"),
    MAL("MyAnimeList")
}

enum class TrackStatus(val label: String, val anilist: String, val mal: String) {
    WATCHING("Watching", "CURRENT", "watching"),
    PLANNING("Plan to watch", "PLANNING", "plan_to_watch"),
    COMPLETED("Completed", "COMPLETED", "completed"),
    PAUSED("Paused", "PAUSED", "on_hold"),
    DROPPED("Dropped", "DROPPED", "dropped")
}
