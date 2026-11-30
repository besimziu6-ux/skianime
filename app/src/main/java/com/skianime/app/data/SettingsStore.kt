package com.skianime.app.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class SettingsStore(context: Context) {
    private val prefs =
        context.applicationContext.getSharedPreferences("skianime_settings", Context.MODE_PRIVATE)

    private val _anilistToken = MutableStateFlow(prefs.getString(KEY_ANILIST, "").orEmpty())
    private val _malToken = MutableStateFlow(prefs.getString(KEY_MAL, "").orEmpty())
    private val _anilistUser = MutableStateFlow(prefs.getString(KEY_ANILIST_USER, "").orEmpty())
    private val _malUser = MutableStateFlow(prefs.getString(KEY_MAL_USER, "").orEmpty())

    val anilistToken: StateFlow<String> = _anilistToken.asStateFlow()
    val malToken: StateFlow<String> = _malToken.asStateFlow()
    val anilistUser: StateFlow<String> = _anilistUser.asStateFlow()
    val malUser: StateFlow<String> = _malUser.asStateFlow()

    fun setAnilistToken(value: String) {
        prefs.edit().putString(KEY_ANILIST, value).apply()
        _anilistToken.value = value
    }

    fun setMalToken(value: String) {
        prefs.edit().putString(KEY_MAL, value).apply()
        _malToken.value = value
    }

    fun setAnilistUser(value: String) {
        prefs.edit().putString(KEY_ANILIST_USER, value).apply()
        _anilistUser.value = value
    }

    fun setMalUser(value: String) {
        prefs.edit().putString(KEY_MAL_USER, value).apply()
        _malUser.value = value
    }

    private companion object {
        const val KEY_ANILIST = "anilist_token"
        const val KEY_MAL = "mal_token"
        const val KEY_ANILIST_USER = "anilist_user"
        const val KEY_MAL_USER = "mal_user"
    }
}
