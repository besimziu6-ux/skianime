package com.skianime.app.data

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.skianime.app.SkianimeApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

data class DownloadChoice(
    val episode: Int,
    val audio: AudioPreference,
    val quality: String
)

object EpisodeDownloads {
    fun enqueue(
        context: Context,
        animeId: Int,
        title: String,
        choice: DownloadChoice,
        folderUri: String
    ): OneTimeWorkRequest {
        val request = OneTimeWorkRequestBuilder<EpisodeDownloadWorker>()
            .setInputData(
                workDataOf(
                    EpisodeDownloadWorker.KEY_ANIME_ID to animeId,
                    EpisodeDownloadWorker.KEY_TITLE to title,
                    EpisodeDownloadWorker.KEY_EPISODE to choice.episode,
                    EpisodeDownloadWorker.KEY_AUDIO to choice.audio.name,
                    EpisodeDownloadWorker.KEY_QUALITY to choice.quality,
                    EpisodeDownloadWorker.KEY_FOLDER_URI to folderUri
                )
            )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(context).enqueue(request)
        return request
    }
}

class EpisodeDownloadWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(2, TimeUnit.MINUTES)
        .build()

    override suspend fun doWork(): Result = try {
        val app = applicationContext as? SkianimeApp ?: return Result.failure()
        val folderUri = inputData.getString(KEY_FOLDER_URI).orEmpty()
        val tree = DocumentFile.fromTreeUri(applicationContext, Uri.parse(folderUri))
            ?: throw IOException("Download folder is unavailable")
        val animeId = inputData.getInt(KEY_ANIME_ID, 0)
        val episode = inputData.getInt(KEY_EPISODE, 0)
        val audio = AudioPreference.entries.firstOrNull {
            it.name == inputData.getString(KEY_AUDIO)
        } ?: AudioPreference.SUB
        val title = inputData.getString(KEY_TITLE).orEmpty()
        val quality = inputData.getString(KEY_QUALITY).orEmpty()
        val anime = app.container.repo.anime(animeId)
        val source = app.container.repo.sources(anime, episode, audio)
        if (source.kind == PlaybackKind.EMBED) throw IOException("This source cannot be downloaded")

        withContext(Dispatchers.IO) {
            val base = safeName("${title.ifBlank { anime.displayTitle }} - E$episode - ${audio.label}")
            if (source.kind == PlaybackKind.HLS) {
                downloadHls(tree, base, source, quality)
            } else {
                downloadFile(tree, "$base.mp4", source.url, source.pageUrl)
            }
        }
        Result.success()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        if (runAttemptCount < 2) Result.retry() else Result.failure()
    }

    private suspend fun downloadHls(
        tree: DocumentFile,
        base: String,
        source: EpisodeSources,
        quality: String
    ) {
        val playlistUrl = selectPlaylist(source.url, source.pageUrl, quality)
        val playlist = getText(playlistUrl, source.pageUrl)
        val directory = tree.createDirectory(base) ?: throw IOException("Could not create download folder")
        val localLines = playlist.lines().toMutableList()
        var segmentNumber = 0
        for (index in localLines.indices) {
            currentCoroutineContext().ensureActive()
            val line = localLines[index].trim()
            if (line.isBlank() || line.startsWith("#")) continue
            val segmentName = "segment-${segmentNumber.toString().padStart(4, '0')}.bin"
            val target = directory.createFile("application/octet-stream", segmentName)
                ?: throw IOException("Could not create download segment")
            downloadResource(target, resolve(playlistUrl, line), source.pageUrl)
            localLines[index] = segmentName
            segmentNumber++
            setProgress(workDataOf(KEY_PROGRESS to segmentNumber))
        }

        val manifest = directory.createFile("application/vnd.apple.mpegurl", "$base.m3u8")
            ?: throw IOException("Could not create local playlist")
        writeText(manifest, localLines.joinToString("\n"))
    }

    private fun selectPlaylist(url: String, referer: String, quality: String): String {
        val body = getText(url, referer)
        val lines = body.lines()
        val variants = lines.mapIndexedNotNull { index, line ->
            if (!line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) return@mapIndexedNotNull null
            val next = lines.drop(index + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                ?: return@mapIndexedNotNull null
            val height = Regex("RESOLUTION=\\d+x(\\d+)", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            Triple(height, line.substringAfter("BANDWIDTH=", "0").substringBefore(',').toIntOrNull() ?: 0, next)
        }
        if (variants.isEmpty()) return url
        val requested = quality.filter { it.isDigit() }.toIntOrNull()
        val picked = if (requested == null) {
            variants.maxWithOrNull(compareBy<Triple<Int, Int, String>> { it.first }.thenBy { it.second })
        } else {
            variants.minByOrNull { candidate ->
                if (candidate.first == 0) Int.MAX_VALUE else kotlin.math.abs(candidate.first - requested)
            }
        } ?: return url
        return resolve(url, picked.third)
    }

    private fun downloadFile(tree: DocumentFile, name: String, url: String, referer: String) {
        val target = tree.createFile("video/mp4", name) ?: throw IOException("Could not create download file")
        downloadResource(target, url, referer)
    }

    private fun getText(url: String, referer: String): String {
        val request = request(url, referer).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Download HTTP ${response.code}")
            return response.body?.string().orEmpty()
        }
    }

    private fun downloadResource(target: DocumentFile, url: String, referer: String) {
        val request = request(url, referer).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Download HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty download")
            val output = applicationContext.contentResolver.openOutputStream(target.uri)
                ?: throw IOException("Could not open download file")
            output.use { body.byteStream().use { input -> input.copyTo(it) } }
        }
    }

    private fun writeText(target: DocumentFile, text: String) {
        val output = applicationContext.contentResolver.openOutputStream(target.uri)
            ?: throw IOException("Could not open playlist")
        output.bufferedWriter().use { it.write(text) }
    }

    private fun request(url: String, referer: String) = Request.Builder()
        .url(url)
        .header("Referer", referer)
        .header("User-Agent", USER_AGENT)
        .header("Accept", "*/*")

    private fun resolve(base: String, value: String): String =
        base.toHttpUrl().resolve(value)?.toString() ?: throw IOException("Invalid playlist URL")

    private fun safeName(value: String): String = value
        .replace(Regex("[\\/:*?\"<>|]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(100)
        .ifBlank { "skianime-download" }

    internal companion object {
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/139 Mobile Safari/537.36"
        const val KEY_ANIME_ID = "anime_id"
        const val KEY_TITLE = "title"
        const val KEY_EPISODE = "episode"
        const val KEY_AUDIO = "audio"
        const val KEY_QUALITY = "quality"
        const val KEY_FOLDER_URI = "folder_uri"
        const val KEY_PROGRESS = "progress"
    }
}
