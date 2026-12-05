package com.skianime.app.data

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject

internal class AccountHttpException(service: String, val status: Int) : IOException(
    if (status == 401) "$service session expired. Reconnect in Settings."
    else "$service request failed (HTTP $status). Try again later."
)

class MalTokenClient(
    client: OkHttpClient,
    private val endpoint: String = "https://myanimelist.net/v1/oauth2/token",
    private val now: () -> Long = System::currentTimeMillis
) {
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    suspend fun exchange(code: String, verifier: String): AccountSession = request(
        FormBody.Builder().add("grant_type", "authorization_code")
            .add("code", code).add("code_verifier", verifier).add("redirect_uri", MAL_REDIRECT)
    )

    suspend fun refresh(token: String): AccountSession = request(
        FormBody.Builder().add("grant_type", "refresh_token").add("refresh_token", token)
    ).let { it.copy(refreshToken = it.refreshToken.ifBlank { token }) }

    private suspend fun request(form: FormBody.Builder): AccountSession = withContext(Dispatchers.IO) {
        withSourceRequests {
            val request = Request.Builder().url(endpoint)
                .header("Accept", "application/json")
                .post(form.add("client_id", MAL_CLIENT_ID).build()).build()
            client.newCall(request).executeSource().use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 400 || response.code == 401) {
                        throw IOException("MyAnimeList sign-in expired or was rejected. Connect again in Settings.")
                    }
                    throw AccountHttpException("MyAnimeList", response.code)
                }
                try {
                    val json = JSONObject(response.sourceText())
                    if (!json.optString("token_type").equals("Bearer", ignoreCase = true)) {
                        throw IOException("MyAnimeList returned an unsupported token.")
                    }
                    val lifetime = json.optLong("expires_in").takeIf { it in 1..MAX_TOKEN_LIFETIME_SECONDS }
                        ?: throw IOException("MyAnimeList returned an invalid token lifetime.")
                    AccountSession(
                        accessToken = validAccessToken(json.getString("access_token")),
                        refreshToken = if (json.isNull("refresh_token")) "" else
                            json.optString("refresh_token").takeIf { it.isNotBlank() }?.let(::validAccessToken).orEmpty(),
                        expiresAt = now() + lifetime * 1000
                    )
                } catch (_: JSONException) {
                    throw IOException("MyAnimeList returned an invalid sign-in response.")
                }
            }
        }
    }
}
