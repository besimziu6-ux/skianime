package com.skianime.app.data

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject

class MalApi(
    private val client: OkHttpClient,
    private val settings: SettingsStore,
    private val tokens: MalTokenClient = MalTokenClient(client),
    private val baseUrl: String = "https://api.myanimelist.net/v2/",
    private val now: () -> Long = System::currentTimeMillis
) {
    private val refreshMutex = Mutex()

    suspend fun update(animeId: Int, status: TrackStatus, episodes: Int? = null) {
        val form = FormBody.Builder().add("status", status.mal)
            .apply { episodes?.let { add("num_watched_episodes", it.toString()) } }.build()
        request { token ->
            Request.Builder().url("${baseUrl}anime/$animeId/my_list_status").put(form)
                .header("Authorization", "Bearer $token").build()
        }
    }

    suspend fun viewerName(token: String? = null): String {
        val text = request(token) { access ->
            Request.Builder().url("${baseUrl}users/@me?fields=name")
                .header("Authorization", "Bearer $access").build()
        }
        return try {
            JSONObject(text).optString("name").takeIf { it.isNotBlank() }
                ?: throw IOException("MyAnimeList did not identify the connected account.")
        } catch (_: JSONException) {
            throw IOException("MyAnimeList returned an invalid account response.")
        }
    }

    private suspend fun request(tokenOverride: String? = null, build: (String) -> Request): String = withContext(Dispatchers.IO) {
        withSourceRequests {
            val token = tokenOverride ?: currentToken()
            client.newCall(build(token)).executeSource().use { response ->
                if (response.code != 401 || tokenOverride != null) {
                    if (!response.isSuccessful) throw AccountHttpException("MyAnimeList", response.code)
                    return@withSourceRequests response.sourceText()
                }
            }
            val refreshed = refresh(token)
            client.newCall(build(refreshed)).executeSource().use { response ->
                if (!response.isSuccessful) throw AccountHttpException("MyAnimeList", response.code)
                response.sourceText()
            }
        }
    }

    private suspend fun currentToken(): String {
        val session = settings.accounts.session(TrackService.MAL)
            ?: throw IOException("Connect MyAnimeList in Settings.")
        if (session.expiresAt > 0 && session.expiresAt <= now() + 60_000 && session.refreshToken.isNotBlank()) {
            return refresh(session.accessToken)
        }
        return session.accessToken
    }

    private suspend fun refresh(rejectedToken: String): String = refreshMutex.withLock {
        val snapshot = settings.accounts.snapshot(TrackService.MAL)
        val session = snapshot.session ?: throw IOException("Connect MyAnimeList in Settings.")
        if (session.accessToken != rejectedToken) return@withLock session.accessToken
        if (session.refreshToken.isBlank()) throw IOException("MyAnimeList session expired. Reconnect in Settings.")
        val renewed = tokens.refresh(session.refreshToken).copy(userName = session.userName)
        if (!settings.accounts.renewIfCurrent(snapshot.version, session.accessToken, renewed)) {
            throw IOException("The MyAnimeList connection changed. Try again from Settings.")
        }
        renewed.accessToken
    }
}
