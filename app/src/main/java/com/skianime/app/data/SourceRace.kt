package com.skianime.app.data

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout

internal data class SourceAttempt(val name: String, val call: suspend () -> EpisodeSources)

internal suspend fun sourceResult(
    timeoutMs: Long = 30_000L,
    call: suspend () -> EpisodeSources
): Result<EpisodeSources> = try {
    Result.success(withTimeout(timeoutMs) { withSourceRequests { call() } })
} catch (timeout: TimeoutCancellationException) {
    currentCoroutineContext().ensureActive()
    Result.failure(IOException("Timed out"))
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (overflow: StackOverflowError) {
    Result.failure(IOException("Provider page could not be parsed", overflow))
} catch (failure: Exception) {
    Result.failure(failure)
}

internal suspend fun firstSource(
    attempts: List<SourceAttempt>,
    audio: AudioPreference,
    timeoutMs: Long = 12_000L,
    concurrency: Int = 2,
    allowEmbed: Boolean = true
): EpisodeSources = supervisorScope {
    val queued = ArrayDeque(attempts)
    val pending = mutableListOf<Pair<SourceAttempt, Deferred<Result<EpisodeSources>>>>()
    val errors = mutableListOf<String>()
    var embed: EpisodeSources? = null

    fun fillSlots() {
        while (pending.size < concurrency.coerceAtLeast(1) && queued.isNotEmpty()) {
            val attempt = queued.removeFirst()
            pending += attempt to async { sourceResult(timeoutMs, attempt.call) }
        }
    }

    fillSlots()
    try {
        while (pending.isNotEmpty()) {
            val (attempt, result) = select<Pair<SourceAttempt, Result<EpisodeSources>>> {
                pending.forEach { (candidate, task) -> task.onAwait { candidate to it } }
            }
            pending.removeAll { it.first == attempt }
            val source = result.getOrNull()
            if (source == null) {
                errors += "${attempt.name}: ${result.exceptionOrNull()?.message ?: "No stream"}"
                fillSlots()
                continue
            }
            if (source.audio != null && source.audio != audio) {
                errors += "${attempt.name}: ${source.audio.label} returned for ${audio.label}"
                fillSlots()
                continue
            }
            if (source.kind != PlaybackKind.EMBED) return@supervisorScope source
            if (embed == null) embed = source
            fillSlots()
        }
        if (allowEmbed && embed != null) return@supervisorScope embed
        throw IOException(errors.joinToString(" · ").ifBlank { "No compatible video source found" })
    } finally {
        pending.forEach { it.second.cancel() }
    }
}
