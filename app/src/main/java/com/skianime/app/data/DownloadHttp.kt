package com.skianime.app.data

import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal data class DownloadRange(val offset: Long, val length: Long)

internal class DownloadHttp(
    private val client: OkHttpClient,
    relayUrl: String,
    private val relayToken: String
) {
    private val relay = relayUrl.takeIf { it.isNotBlank() }?.toHttpUrl()
    private var bypassRelay = false

    fun originalUrl(url: String): String {
        val parsed = url.toHttpUrl()
        if (relay != null && parsed.host == relay.host && parsed.encodedPath == relay.encodedPath) {
            return parsed.queryParameter("url") ?: url
        }
        return url
    }

    suspend fun text(url: String, referer: String): String = read(url, referer) { response ->
        val source = response.body?.source() ?: throw IOException("Empty response")
        source.request(MAX_TEXT_BYTES + 1)
        if (source.buffer.size > MAX_TEXT_BYTES) throw IOException("Playlist or subtitles are too large")
        source.readUtf8()
    }

    suspend fun copy(
        url: String,
        referer: String,
        range: DownloadRange?,
        output: () -> OutputStream,
        onBytes: suspend (Long, Long) -> Unit
    ): Long = read(url, referer, range) { response ->
        val body = response.body ?: throw IOException("Empty download")
        val length = range?.length ?: body.contentLength()
        body.byteStream().use { input ->
            if (range != null && response.code == 200) {
                var remaining = range.offset
                val scratch = ByteArray(16 * 1024)
                while (remaining > 0) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                    if (count < 0) throw EOFException("Stream ended before the requested range")
                    remaining -= count
                }
            } else if (range != null) {
                val start = response.header("Content-Range")?.substringAfter("bytes ")
                    ?.substringBefore('-')?.toLongOrNull()
                if (start != range.offset) throw IOException("Server returned the wrong byte range")
            }
            output().use { out ->
                val buffer = ByteArray(32 * 1024)
                var copied = 0L
                var lastUpdate = 0L
                while (length < 0 || copied < length) {
                    currentCoroutineContext().ensureActive()
                    val wanted = if (length < 0) buffer.size
                    else minOf(buffer.size.toLong(), length - copied).toInt()
                    val count = input.read(buffer, 0, wanted)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    copied += count
                    val now = System.nanoTime()
                    if (now - lastUpdate >= 500_000_000L) {
                        onBytes(copied, length)
                        lastUpdate = now
                    }
                }
                if (copied == 0L || (length >= 0 && copied != length)) {
                    throw EOFException("Download ended early")
                }
                onBytes(copied, length)
                copied
            }
        }
    }

    private suspend fun <T> read(
        url: String,
        referer: String,
        range: DownloadRange? = null,
        consume: suspend (Response) -> T
    ): T {
        currentCoroutineContext().ensureActive()
        val upstream = originalUrl(url)
        if (relay != null && !bypassRelay) {
            val routed = relay.newBuilder()
                .addQueryParameter("url", upstream)
                .addQueryParameter("referer", referer)
                .build().toString()
            try {
                return fetch(routed, referer, range, useRelay = true, consume)
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                bypassRelay = true
            }
        }
        return fetch(upstream, referer, range, useRelay = false, consume)
    }

    private suspend fun <T> fetch(
        url: String,
        referer: String,
        range: DownloadRange?,
        useRelay: Boolean,
        consume: suspend (Response) -> T
    ): T {
        val request = Request.Builder().url(url)
            .header("User-Agent", if (useRelay) PROXY_USER_AGENT else MEDIA_USER_AGENT)
            .header("Accept", "*/*")
        if (referer.isNotBlank()) {
            request.header("Referer", referer)
            val page = referer.toHttpUrl()
            request.header("Origin", "${page.scheme}://${page.host}")
        }
        if (useRelay && relayToken.isNotBlank()) request.header("Authorization", "Bearer $relayToken")
        range?.let { request.header("Range", "bytes=${it.offset}-${it.offset + it.length - 1}") }
        return client.newCall(request.build()).executeSource().use { response ->
            if (!response.isSuccessful) throw IOException("Download HTTP ${response.code}")
            consume(response)
        }
    }

    private companion object {
        const val MAX_TEXT_BYTES = 4L * 1024 * 1024
        const val MEDIA_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/139.0.0.0 Safari/537.36"
        const val PROXY_USER_AGENT = "ski-animeapp/1.1"
    }
}
