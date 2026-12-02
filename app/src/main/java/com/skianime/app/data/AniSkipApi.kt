package com.skianime.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

data class SkipInterval(
    val type: String,
    val startSeconds: Double,
    val endSeconds: Double
)

class AniSkipApi(private val client: OkHttpClient) {
    suspend fun episode(malId: Int?, episode: Int): List<SkipInterval> {
        if (malId == null || malId <= 0 || episode <= 0) return emptyList()
        return withContext(Dispatchers.IO) {
            withSourceRequests {
                val url = "$API/skip-times/$malId/$episode".toHttpUrl().newBuilder()
                    .addQueryParameter("types[]", "op")
                    .addQueryParameter("types[]", "ed")
                    .addQueryParameter("episodeLength", "0")
                    .build()
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .header("User-Agent", "skianime")
                    .build()
                val body = client.newCall(request).executeSource().use { response ->
                    if (!response.isSuccessful) throw IOException("AniSkip HTTP ${response.code}")
                    response.body?.string().orEmpty()
                }
                parse(body)
            }
        }
    }

    private fun parse(body: String): List<SkipInterval> {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        if (!json.optBoolean("found")) return emptyList()
        val results = json.optJSONArray("results") ?: return emptyList()
        return (0 until results.length()).mapNotNull { index ->
            val item = results.optJSONObject(index) ?: return@mapNotNull null
            val type = item.optString("skipType").lowercase()
            if (type != "op" && type != "ed") return@mapNotNull null
            val interval = item.optJSONObject("interval") ?: return@mapNotNull null
            val start = interval.optDouble("startTime", Double.NaN)
            val end = interval.optDouble("endTime", Double.NaN)
            if (!start.isFinite() || !end.isFinite() || start < 0 || end <= start) {
                return@mapNotNull null
            }
            SkipInterval(type, start, end)
        }
    }

    private companion object {
        const val API = "https://api.aniskip.com/v2"
    }
}
