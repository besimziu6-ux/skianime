package com.skianime.app.data

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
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
import kotlinx.coroutines.job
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
        anime: Anime,
        choice: DownloadChoice,
        folderUri: String
    ): OneTimeWorkRequest {
        val id = java.util.UUID.randomUUID().toString()
        val request = OneTimeWorkRequestBuilder<EpisodeDownloadWorker>()
            .setInputData(
                workDataOf(
                    EpisodeDownloadWorker.KEY_DOWNLOAD_ID to id
                )
            )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        val entry = EpisodeDownload(
            id = id,
            anime = anime,
            episode = choice.episode,
            audio = choice.audio,
            quality = choice.quality,
            folderUri = folderUri
        )
        (context.applicationContext as SkianimeApp).container.downloads.put(entry)
        WorkManager.getInstance(context).enqueueUniqueWork(id, ExistingWorkPolicy.REPLACE, request)
        return request
    }

    fun cancel(context: Context, id: String) {
        WorkManager.getInstance(context).cancelUniqueWork(id)
        (context.applicationContext as SkianimeApp).container.downloads.update(id) {
            it.copy(state = DownloadState.CANCELLED, message = "Cancelled")
        }
    }

    fun remove(context: Context, id: String) {
        val app = context.applicationContext as SkianimeApp
        val entry = app.container.downloads.get(id) ?: return
        if (entry.state == DownloadState.QUEUED || entry.state == DownloadState.RUNNING) {
            WorkManager.getInstance(context).cancelUniqueWork(id)
        }
        entry.directoryUri?.let { uri ->
            DocumentFile.fromSingleUri(context, Uri.parse(uri))?.delete()
        }
        app.container.downloads.remove(id)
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
        val id = inputData.getString(KEY_DOWNLOAD_ID) ?: return Result.failure()
        val entry = app.container.downloads.get(id) ?: return Result.failure()
        val tree = DocumentFile.fromTreeUri(applicationContext, Uri.parse(entry.folderUri))
            ?: throw IOException("Download folder is unavailable")
        app.container.downloads.update(id) { it.copy(state = DownloadState.RUNNING, message = null) }
        val source = entry.source ?: app.container.repo.sources(
            entry.anime,
            entry.episode,
            entry.audio,
            quality = entry.quality
        )
        if (source.kind == PlaybackKind.EMBED) throw IOException("This source cannot be downloaded")
        app.container.downloads.update(id) { it.copy(source = source, provider = source.provider) }

        withContext(Dispatchers.IO) {
            val base = safeName("${entry.anime.displayTitle} - E${entry.episode} - ${entry.audio.label}")
            if (source.kind == PlaybackKind.HLS) {
                val downloaded = downloadHls(tree, "$base-${id.take(8)}", source, entry.quality, id)
                app.container.downloads.update(id) {
                    it.copy(
                        state = DownloadState.COMPLETE,
                        progress = 100,
                        directoryUri = downloaded.first,
                        source = source.copy(url = downloaded.second, pageUrl = "", subtitles = downloaded.third)
                    )
                }
            } else {
                val localUri = downloadFile(tree, "$base-${id.take(8)}.mp4", source.url, source.pageUrl, id)
                val subtitles = downloadSubtitles(tree, base, source.subtitles, source.pageUrl, id)
                app.container.downloads.update(id) {
                    it.copy(
                        state = DownloadState.COMPLETE,
                        progress = 100,
                        bytes = localLength(localUri),
                        directoryUri = localUri,
                        source = source.copy(url = localUri, pageUrl = "", subtitles = subtitles)
                    )
                }
            }
        }
        Result.success()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        inputData.getString(KEY_DOWNLOAD_ID)?.let { id ->
            val app = applicationContext as? SkianimeApp
            app?.container?.downloads?.update(id) {
                it.copy(
                    state = if (runAttemptCount < 2) DownloadState.QUEUED else DownloadState.FAILED,
                    progress = 0,
                    bytes = 0,
                    source = null,
                    message = failure.message ?: "Download failed"
                )
            }
        }
        if (runAttemptCount < 2) Result.retry() else Result.failure()
    }

    private suspend fun downloadHls(
        tree: DocumentFile,
        base: String,
        source: EpisodeSources,
        quality: String,
        id: String
    ): Triple<String, String, List<Subtitle>> {
        tree.findFile(base)?.delete()
        val directory = tree.createDirectory(base) ?: throw IOException("Could not create download folder")
        val id = inputData.getString(KEY_DOWNLOAD_ID).orEmpty()
        val app = applicationContext as? SkianimeApp
        app?.container?.downloads?.update(id) { it.copy(directoryUri = directory.uri.toString()) }
        val masterText = getText(source.url, source.pageUrl)
        val master = parseMaster(source.url, masterText, quality, source.audio ?: AudioPreference.SUB)
        val count = master.video.segmentCount + (master.audio?.segmentCount ?: 0)
        var done = 0
        val videoPlaylist = downloadMediaPlaylist(directory, "video.m3u8", master.video, source.pageUrl, id) {
            done++
            progress(done, count, id)
        }
        val audioPlaylist = master.audio?.let { media ->
            downloadMediaPlaylist(directory, "audio.m3u8", media, source.pageUrl, id) {
                done++
                progress(done, count, id)
            }
        }
        val subtitleFiles = downloadSubtitles(directory, base, master.subtitles, source.pageUrl, id)
        val mainUri = if (audioPlaylist == null) {
            videoPlaylist
        } else {
            val masterUri = writeText(directory, "master.m3u8", buildMaster(master, videoPlaylist, audioPlaylist))
            masterUri
        }
        return Triple(directory.uri.toString(), mainUri, subtitleFiles)
    }

    private suspend fun parseMaster(
        url: String,
        body: String,
        quality: String,
        audio: AudioPreference
    ): MasterSelection {
        val lines = body.lines()
        val variants = lines.mapIndexedNotNull { index, line ->
            if (!line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) return@mapIndexedNotNull null
            val next = lines.drop(index + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                ?: return@mapIndexedNotNull null
            val height = Regex("RESOLUTION=\\d+x(\\d+)", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val bandwidth = Regex("(?:AVERAGE-)?BANDWIDTH=(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val audioGroup = Regex("AUDIO=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.getOrNull(1)
            MasterVariant(height, bandwidth, line, resolve(url, next), audioGroup)
        }
        if (variants.isEmpty()) {
            val media = parseMedia(url, body, audio)
            return MasterSelection(media, null, emptyList(), null)
        }
        val selectedAudio = parseAudioRenditions(url, lines)
        val requestedGroup = variants.firstOrNull { it.audioGroup != null }?.audioGroup
        val audioRendition = selectedAudio
            .filter { it.group == requestedGroup }
            .firstOrNull { rendition -> audioMatches(rendition, audio) }
            ?: selectedAudio.firstOrNull { it.group == requestedGroup && it.isDefault }
            ?: selectedAudio.firstOrNull { it.group == requestedGroup }
        val videoCandidates = variants.filter { variant ->
            requestedGroup == null || variant.audioGroup == requestedGroup
        }.ifEmpty { variants }
        val heights = videoCandidates.map { it.height }
        val index = qualityIndex(
            heights,
            videoCandidates.map { it.bandwidth },
            quality
        )
        val variant = videoCandidates[index]
        val video = MediaSelection(
            url = variant.url,
            text = getText(variant.url, sourcePage(url)),
            height = variant.height,
            bandwidth = variant.bandwidth,
            segmentCount = 0
        ).let { it.copy(segmentCount = countSegments(it.text)) }
        val audioMedia = audioRendition?.uri?.let { audioUrl ->
            val text = getText(audioUrl, sourcePage(url))
            MediaSelection(audioUrl, text, 0, 0, countSegments(text))
        }
        val subtitles = parseSubtitles(url, lines)
        return MasterSelection(video, audioMedia, subtitles, audioRendition)
    }

    private suspend fun downloadMediaPlaylist(
        folder: DocumentFile,
        name: String,
        selection: MediaSelection,
        referer: String,
        id: String,
        progress: suspend () -> Unit
    ): String {
        val lines = selection.text.lines().toMutableList()
        val uriCache = mutableMapOf<String, String>()
        var part = 0
        var byteRange: Pair<Long, Long?>? = null
        var previousRangeUrl: String? = null
        var nextRangeOffset = 0L
        for (index in lines.indices) {
            currentCoroutineContext().ensureActive()
            val raw = lines[index].trim()
            val rangeMatch = Regex("#EXT-X-BYTERANGE:(\\d+)(?:@(\\d+))?").matchEntire(raw)
            if (rangeMatch != null) {
                byteRange = rangeMatch.groupValues[1].toLong() to rangeMatch.groupValues[2].toLongOrNull()
                lines[index] = ""
                continue
            }
            if (raw.startsWith("#EXT-X-KEY") || raw.startsWith("#EXT-X-MAP")) {
                val match = Regex("URI=\"([^\"]+)\"").find(raw) ?: continue
                val remote = resolve(selection.url, match.groupValues[1])
                var local = uriCache[remote]
                if (local == null) {
                    val ext = if (raw.startsWith("#EXT-X-KEY")) "key" else "map"
                    val file = createFile(folder, "${name.substringBeforeLast('.')}-${part++}.$ext", "application/octet-stream")
                    downloadResource(file, remote, referer, id, range = null)
                    local = file.uri.toString()
                    uriCache[remote] = local
                }
                lines[index] = raw.replace(match.value, "URI=\"$local\"")
                continue
            }
            if (raw.isEmpty() || raw.startsWith("#")) continue
            val remote = resolve(selection.url, raw)
            byteRange?.let { (length, offset) ->
                val start = offset ?: if (previousRangeUrl == remote) nextRangeOffset else 0L
                byteRange = length to start
                previousRangeUrl = remote
                nextRangeOffset = start + length
            } ?: run {
                previousRangeUrl = null
                nextRangeOffset = 0L
            }
            val local = createFile(folder, "${name.substringBeforeLast('.')}-${part++}.bin", "application/octet-stream")
            downloadResource(local, remote, referer, id, range = byteRange)
            lines[index] = local.uri.toString()
            byteRange = null
            progress()
        }
        return writeText(folder, name, lines.joinToString("\n"))
    }

    private fun buildMaster(
        selection: MasterSelection,
        videoUri: String,
        audioUri: String
    ): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:7")
        val audio = selection.audioRendition
        val label = audio?.name?.replace("\"", "") ?: "Audio"
        val language = audio?.language?.takeIf { it.isNotBlank() }?.replace("\"", "") ?: "und"
        appendLine("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"local-audio\",NAME=\"$label\",LANGUAGE=\"$language\",DEFAULT=YES,AUTOSELECT=YES,URI=\"$audioUri\"")
        appendLine("#EXT-X-STREAM-INF:BANDWIDTH=${selection.video.bandwidth.coerceAtLeast(1)},RESOLUTION=1280x${selection.video.height.coerceAtLeast(1)},AUDIO=\"local-audio\"")
        appendLine(videoUri)
    }

    private fun parseAudioRenditions(base: String, lines: List<String>): List<AudioRendition> =
        lines.mapNotNull { line ->
            if (!line.startsWith("#EXT-X-MEDIA:") || !line.contains("TYPE=AUDIO")) return@mapNotNull null
            val group = attr(line, "GROUP-ID") ?: return@mapNotNull null
            val uri = attr(line, "URI") ?: return@mapNotNull null
            AudioRendition(
                group = group,
                name = attr(line, "NAME").orEmpty(),
                language = attr(line, "LANGUAGE").orEmpty(),
                uri = resolve(base, uri),
                isDefault = attr(line, "DEFAULT").equals("YES", true)
            )
        }

    private fun parseSubtitles(base: String, lines: List<String>): List<Subtitle> =
        lines.mapNotNull { line ->
            if (!line.startsWith("#EXT-X-MEDIA:") || !line.contains("TYPE=SUBTITLES")) return@mapNotNull null
            val url = attr(line, "URI") ?: return@mapNotNull null
            val lang = attr(line, "LANGUAGE").orEmpty()
            Subtitle(
                url = resolve(base, url),
                label = attr(line, "NAME") ?: lang.ifBlank { "Subtitles" },
                language = lang.ifBlank { "und" },
                isDefault = attr(line, "DEFAULT").equals("YES", true),
                format = "vtt"
            )
        }

    private fun parseMedia(url: String, text: String, audio: AudioPreference) =
        MediaSelection(url, text, 0, 0, countSegments(text))

    private fun audioMatches(rendition: AudioRendition, audio: AudioPreference): Boolean {
        val value = "${rendition.name} ${rendition.language}".lowercase()
        return if (audio == AudioPreference.DUB) {
            value.contains("eng") || value.contains("en-") || value.contains("english") || value.contains("dub")
        } else {
            value.contains("jpn") || value.contains("ja-") || value.contains("japanese") || value.contains("sub")
        }
    }

    private fun attr(line: String, name: String): String? =
        Regex("(?:^|,)\\s*$name=(?:\"([^\"]*)\"|([^,]*))", RegexOption.IGNORE_CASE)
            .find(line.substringAfter(':'))?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }

    private fun countSegments(body: String): Int = body.lineSequence()
        .count { it.isNotBlank() && !it.startsWith("#") }

    private suspend fun progress(done: Int, total: Int, id: String) {
        setProgress(workDataOf(KEY_PROGRESS to if (total > 0) done * 100 / total else 0))
        val app = applicationContext as? SkianimeApp
        app?.container?.downloads?.update(id) { it.copy(progress = if (total > 0) done * 100 / total else 0) }
    }

    private suspend fun downloadSubtitles(
        folder: DocumentFile,
        base: String,
        subtitles: List<Subtitle>,
        referer: String,
        id: String
    ): List<Subtitle> {
        val downloaded = mutableListOf<Subtitle>()
        subtitles.forEachIndexed { index, subtitle ->
            currentCoroutineContext().ensureActive()
            try {
                val body = getText(subtitle.url, referer)
                if (body.trimStart().startsWith("#EXTM3U")) return@forEachIndexed
                val format = subtitle.format?.lowercase()
                    ?: subtitle.url.substringBefore('?').substringAfterLast('.', "").lowercase()
                val extension = when (format) {
                    "srt" -> "srt"
                    "ass", "ssa" -> format
                    else -> "vtt"
                }
                val mime = when (extension) {
                    "srt" -> "application/x-subrip"
                    "ass", "ssa" -> "text/x-ssa"
                    else -> "text/vtt"
                }
                val file = createFile(folder, "${safeName(base)}-sub-$index.$extension", mime)
                writeContent(file, body)
                downloaded += subtitle.copy(url = file.uri.toString())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Unit
            }
        }
        return downloaded
    }

    private suspend fun downloadFile(
        tree: DocumentFile,
        name: String,
        url: String,
        referer: String,
        id: String
    ): String {
        val file = createFile(tree, name, "video/mp4")
        downloadResource(file, url, referer, id, range = null, reportPercent = true)
        return file.uri.toString()
    }

    private fun createFile(folder: DocumentFile, name: String, mime: String): DocumentFile {
        folder.findFile(name)?.delete()
        return folder.createFile(mime, name) ?: throw IOException("Could not create $name")
    }

    private suspend fun getText(url: String, referer: String): String {
        val request = request(url, referer).build()
        val call = client.newCall(request)
        val cancellation = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        try {
        call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("Download HTTP ${response.code}")
            return response.body?.string().orEmpty()
        }
        } finally {
            cancellation.dispose()
        }
    }

    private suspend fun downloadResource(
        target: DocumentFile,
        url: String,
        referer: String,
        id: String,
        range: Pair<Long, Long?>?,
        reportPercent: Boolean = false
    ) {
        val builder = request(url, referer)
        range?.let { (length, offset) ->
            val start = offset ?: 0L
            builder.header("Range", "bytes=$start-${start + length - 1}")
        }
        val request = builder.build()
        val call = client.newCall(request)
        val cancellation = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        try {
        call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("Download HTTP ${response.code}")
            if (range != null && response.code != 206) throw IOException("Server ignored HLS byte range")
            val body = response.body ?: throw IOException("Empty download")
            val output = applicationContext.contentResolver.openOutputStream(target.uri)
                ?: throw IOException("Could not open download file")
            val expected = range?.first ?: body.contentLength()
            var copied = 0L
            var stored = 0L
            var lastUpdateAt = System.currentTimeMillis()
            output.use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        copied += read
                        val now = System.currentTimeMillis()
                        if (copied - stored >= 512 * 1024 || now - lastUpdateAt >= 500) {
                            storeBytes(id, copied - stored)
                            if (reportPercent && expected > 0) {
                                storeProgress(id, (copied * 100 / expected).toInt().coerceIn(0, 99))
                            }
                            stored = copied
                            lastUpdateAt = now
                        }
                    }
                }
            }
            storeBytes(id, copied - stored)
            if (expected > 0 && copied < expected) throw IOException("Download ended early")
        }
        } finally {
            cancellation.dispose()
        }
    }

    private suspend fun writeText(folder: DocumentFile, name: String, text: String): String {
        val target = createFile(folder, name, "application/vnd.apple.mpegurl")
        writeContent(target, text)
        return target.uri.toString()
    }

    private fun writeContent(target: DocumentFile, text: String) {
        val output = applicationContext.contentResolver.openOutputStream(target.uri)
            ?: throw IOException("Could not open playlist")
        output.bufferedWriter().use { it.write(text) }
    }

    private fun storeBytes(id: String, count: Long) {
        if (count <= 0) return
        val app = applicationContext as? SkianimeApp
        app?.container?.downloads?.update(id) { it.copy(bytes = it.bytes + count) }
    }

    private fun storeProgress(id: String, value: Int) {
        val app = applicationContext as? SkianimeApp
        app?.container?.downloads?.update(id) { it.copy(progress = value) }
    }

    private fun request(url: String, referer: String) = Request.Builder()
        .url(url)
        .header("Referer", referer)
        .header("User-Agent", USER_AGENT)
        .header("Accept", "*/*")

    private fun resolve(base: String, value: String): String =
        base.toHttpUrl().resolve(value)?.toString() ?: throw IOException("Invalid playlist URL")

    private fun sourcePage(url: String): String = url.substringBeforeLast('/', url)

    private fun localLength(uri: String): Long = runCatching {
        DocumentFile.fromSingleUri(applicationContext, Uri.parse(uri))?.length() ?: 0L
    }.getOrDefault(0L)

    private fun safeName(value: String): String = value
        .replace(Regex("[\\/:*?\"<>|]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(100)
        .ifBlank { "skianime-download" }

    internal companion object {
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/139 Mobile Safari/537.36"
        const val KEY_ANIME_ID = "anime_id"
        const val KEY_DOWNLOAD_ID = "download_id"
        const val KEY_PROGRESS = "progress"
    }
}

private data class MasterVariant(
    val height: Int,
    val bandwidth: Int,
    val line: String,
    val url: String,
    val audioGroup: String?
)

private data class AudioRendition(
    val group: String,
    val name: String,
    val language: String,
    val uri: String,
    val isDefault: Boolean
)

private data class MediaSelection(
    val url: String,
    val text: String,
    val height: Int,
    val bandwidth: Int,
    val segmentCount: Int
)

private data class MasterSelection(
    val video: MediaSelection,
    val audio: MediaSelection?,
    val subtitles: List<Subtitle>,
    val audioRendition: AudioRendition?
)
