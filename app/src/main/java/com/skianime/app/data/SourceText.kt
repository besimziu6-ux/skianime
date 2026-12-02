package com.skianime.app.data

import java.io.IOException
import okhttp3.Response

internal const val MAX_SOURCE_TEXT_BYTES = 2L * 1024 * 1024

internal fun Response.sourceText(): String {
    val body = body ?: return ""
    if (body.contentLength() > MAX_SOURCE_TEXT_BYTES) {
        throw IOException("Provider response is too large")
    }
    val source = body.source()
    source.request(MAX_SOURCE_TEXT_BYTES + 1)
    if (source.buffer.size > MAX_SOURCE_TEXT_BYTES) {
        throw IOException("Provider response is too large")
    }
    return source.readString(body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
}
