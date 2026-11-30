package com.skianime.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

class MalApi(
    private val client: OkHttpClient,
    private val settings: SettingsStore
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun update(animeId: Int, status: TrackStatus, episodes: Int) =
        withContext(Dispatchers.IO) {
            val token = requireToken()
            val form = FormBody.Builder()
                .add("status", status.mal)
                .add("num_watched_episodes", episodes.toString())
                .build()

            val request = Request.Builder()
                .url("https://api.myanimelist.net/v2/anime/$animeId/my_list_status")
                .put(form)
                .header("Authorization", "Bearer $token")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("MAL ${response.code}: ${response.body?.string()?.take(200)}")
                }
            }
        }

    suspend fun viewerName(): String = withContext(Dispatchers.IO) {
        val token = requireToken()
        val request = Request.Builder()
            .url("https://api.myanimelist.net/v2/users/@me?fields=name")
            .header("Authorization", "Bearer $token")
            .build()

        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("MAL ${response.code}: ${text.take(200)}")
            }
            json.decodeFromString<MalUser>(text).name ?: "MAL user"
        }
    }

    private fun requireToken(): String {
        val token = settings.malToken.value.trim()
        if (token.isEmpty()) throw IOException("Add a MyAnimeList token in Settings")
        return token
    }
}

@Serializable
private data class MalUser(val name: String? = null)
