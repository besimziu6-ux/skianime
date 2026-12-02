package com.skianime.app.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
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
    private val kickass: KickAssAnimeProvider,
    private val anvProvider: AnvProvider,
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
            "AniCrush" to { anicrush.episodes(anime) },
            "KickAssAnime" to { kickass.episodes(anime) }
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

    fun sourceOptions(audio: AudioPreference): List<SourceOption> =
        specs(audio).map { SourceOption(it.id, it.name, it.note) }

    fun sourceName(id: String?): String =
        id?.let { SOURCE_NAMES[it] } ?: ""

    suspend fun sources(
        anime: Anime,
        episode: Int,
        audio: AudioPreference = settings.audioPreference.value,
        exclude: Set<String> = emptySet(),
        preferred: String? = null
    ): EpisodeSources {
        val attempts = specs(audio)
            .filterNot { it.id in exclude }
            .sortedByDescending { it.id == preferred }

        val errors = mutableListOf<String>()
        var embedFallback: EpisodeSources? = null
        var directStream: EpisodeSources? = null
        val preferredSpec = attempts.firstOrNull { it.id == preferred }
        if (preferredSpec != null) {
            val result = resolveSource(preferredSpec, anime, episode)
            val value = result.getOrNull()
            when {
                value == null -> result.exceptionOrNull()?.message?.let {
                    errors += "${preferredSpec.name}: $it"
                }
                value.audio != null && value.audio != audio ->
                    errors += "${preferredSpec.name}: returned ${value.audio.label} for ${audio.label}"
                value.kind != PlaybackKind.EMBED -> return value
                else -> embedFallback = value
            }
        }

        val remaining = attempts.filterNot { it.id == preferredSpec?.id }
        for (batch in remaining.chunked(SOURCE_CONCURRENCY)) {
            supervisorScope {
                val pending = batch.map { spec ->
                    spec to async { resolveSource(spec, anime, episode) }
                }.toMutableList()

                try {
                    while (pending.isNotEmpty() && directStream == null) {
                        val (spec, result) = select {
                            pending.forEach { (candidate, task) ->
                                task.onAwait { candidate to it }
                            }
                        }
                        pending.removeAll { it.first == spec }

                        val value = result.getOrNull()
                        if (value == null) {
                            result.exceptionOrNull()?.message?.let { errors += "${spec.name}: $it" }
                            continue
                        }
                        if (value.audio != null && value.audio != audio) {
                            errors += "${spec.name}: returned ${value.audio.label} for ${audio.label}"
                            continue
                        }
                        if (value.kind != PlaybackKind.EMBED) {
                            directStream = value
                            break
                        }
                        if (embedFallback == null) embedFallback = value
                    }
                } finally {
                    pending.forEach { it.second.cancel() }
                }
            }
            if (directStream != null) break
        }

        directStream?.let { return it }
        embedFallback?.let { return it }
        if (errors.isEmpty() && exclude.isNotEmpty()) {
            throw IOException("Every source failed for episode $episode")
        }
        throw IOException(
            errors.joinToString(" · ").ifBlank { "Could not resolve episode $episode" }
        )
    }

    private suspend fun resolveSource(
        spec: ProviderSpec,
        anime: Anime,
        episode: Int
    ): Result<EpisodeSources> = try {
        Result.success(withTimeout(SOURCE_TIMEOUT) { spec.call(anime, episode) })
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        Result.failure(IOException("Timed out"))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }

    /** Resolves one source and times it, for the player's source picker. */
    suspend fun probe(
        anime: Anime,
        episode: Int,
        audio: AudioPreference,
        id: String
    ): SourceStatus {
        val spec = specs(audio).firstOrNull { it.id == id }
            ?: return SourceStatus(
                SourceOption(id, id, ""),
                ProbeState.FAILED,
                null,
                "Unknown source"
            )
        val option = SourceOption(spec.id, spec.name, spec.note)
        val started = System.currentTimeMillis()
        val result = resolveSource(spec, anime, episode)
        val elapsed = System.currentTimeMillis() - started
        val failure = result.exceptionOrNull()
        if (failure != null) {
            return SourceStatus(
                option,
                ProbeState.FAILED,
                elapsed,
                failure.message ?: "Could not resolve stream"
            )
        }
        val value = result.getOrThrow()
        if (value.audio != null && value.audio != audio) {
            return SourceStatus(
                option,
                ProbeState.FAILED,
                elapsed,
                "${value.audio.label} stream returned for ${audio.label}"
            )
        }
        return if (value.kind == PlaybackKind.EMBED) {
            SourceStatus(option, ProbeState.EMBED, elapsed, "Web player only")
        } else {
            SourceStatus(option, ProbeState.READY, elapsed, null)
        }
    }

    private fun specs(audio: AudioPreference): List<ProviderSpec> {
        val zone = ProviderSpec("AniZone", "AniZone", "HLS · biggest library") {
                anime, episode -> anizone.sources(anime, episode, audio)
        }
        val hq = ProviderSpec("AniHQ", "AniHQ", "Sub & dub · WordPress") {
                anime, episode -> anihq.sources(anime, episode, audio)
        }
        val light = ProviderSpec("AniLight", "AniLight", "MP4 · signed tokens") {
                anime, episode -> anilight.sources(anime, episode, audio)
        }
        val koto = ProviderSpec("Anikoto", "Anikoto", "MegaPlay") {
                anime, episode -> anikoto.sources(anime, episode, audio)
        }
        val crush = ProviderSpec("AniCrush", "AniCrush", "MegaPlay · MAL ids") {
                anime, episode -> anicrush.sources(anime, episode, audio)
        }
        val kaa = ProviderSpec("KickAssAnime", "KickAssAnime", "KAA · direct HLS") {
                anime, episode -> kickass.sources(anime, episode, audio)
        }
        val anv = ProviderSpec("ANV", "ANV", "AniList ids · soft subs") {
                anime, episode -> anvProvider.sources(anime, episode, audio)
        }
        val three = ProviderSpec("123Anime", "123Anime", "EchoVideo") {
                anime, episode -> oneTwoThree.sources(anime, episode, audio)
        }

        return if (audio == AudioPreference.DUB) {
            listOf(light, three, hq, koto, crush, kaa, anv, zone)
        } else {
            listOf(hq, zone, light, koto, crush, kaa, anv, three)
        }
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

private data class ProviderSpec(
    val id: String,
    val name: String,
    val note: String,
    val call: suspend (Anime, Int) -> EpisodeSources
)

data class SourceOption(
    val id: String,
    val name: String,
    val note: String
)

enum class ProbeState { CHECKING, READY, EMBED, FAILED }

data class SourceStatus(
    val option: SourceOption,
    val state: ProbeState,
    val latencyMs: Long?,
    val message: String?
)

private val SOURCE_NAMES = mapOf(
    "AniZone" to "AniZone",
    "AniHQ" to "AniHQ",
    "AniLight" to "AniLight",
    "Anikoto" to "Anikoto",
    "AniCrush" to "AniCrush",
    "KickAssAnime" to "KickAssAnime",
    "ANV" to "ANV",
    "123Anime" to "123Anime"
)

private const val SOURCE_TIMEOUT = 12_000L
private const val SOURCE_CONCURRENCY = 4
