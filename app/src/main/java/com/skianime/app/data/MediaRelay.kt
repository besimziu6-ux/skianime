package com.skianime.app.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun mediaRelayUrl(url: String, referer: String, relayUrl: String): String {
    val relay = relayUrl.toHttpUrlOrNull() ?: return url
    val upstream = url.toHttpUrlOrNull() ?: return url
    if (sameRelay(upstream, relay)) return url
    return relay.newBuilder()
        .addQueryParameter("url", url)
        .addQueryParameter("referer", referer)
        .build().toString()
}

internal fun directMediaUrl(url: String, relayUrl: String): String {
    val relay = relayUrl.toHttpUrlOrNull() ?: return url
    val parsed = url.toHttpUrlOrNull() ?: return url
    return if (sameRelay(parsed, relay)) parsed.queryParameter("url") ?: url else url
}

private fun sameRelay(url: HttpUrl, relay: HttpUrl): Boolean =
    url.scheme == relay.scheme && url.host == relay.host && url.port == relay.port &&
        url.encodedPath == relay.encodedPath
