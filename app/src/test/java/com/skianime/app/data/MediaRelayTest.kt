package com.skianime.app.data

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaRelayTest {
    private val relay = "https://api.banime.top/api/proxy"
    private val url = "https://media.example/video.m3u8?token=a%2Bb&expires=123"
    private val referer = "https://provider.example/watch/episode 1?lang=sub&server=1"

    @Test
    fun preservesSignedUrlAndRefererThroughEncoding() {
        val routed = mediaRelayUrl(url, referer, relay).toHttpUrl()

        assertEquals("api.banime.top", routed.host)
        assertEquals("/api/proxy", routed.encodedPath)
        assertEquals(url, routed.queryParameter("url"))
        assertEquals(referer, routed.queryParameter("referer"))
        assertEquals(url, directMediaUrl(routed.toString(), relay))
    }

    @Test
    fun doesNotWrapTheSameRelayTwice() {
        val routed = mediaRelayUrl(url, referer, relay)

        assertEquals(routed, mediaRelayUrl(routed, referer, relay))
        assertEquals(url, mediaRelayUrl(url, referer, ""))
    }

    @Test
    fun doesNotUnwrapAUrlOnAnotherHost() {
        val unrelated = "https://another.example/api/proxy?url=https%3A%2F%2Fmedia.example%2Fvideo.m3u8"

        assertEquals(unrelated, directMediaUrl(unrelated, relay))
    }
}
