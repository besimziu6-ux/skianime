package com.skianime.app

import android.app.Application
import android.content.Context
import com.skianime.app.data.AniListApi
import com.skianime.app.data.AniZoneProvider
import com.skianime.app.data.AnimeRepository
import com.skianime.app.data.MalApi
import com.skianime.app.data.SettingsStore
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class SkianimeApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

class AppContainer(context: Context) {
    val settings = SettingsStore(context)

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val anilist = AniListApi(client, settings)
    private val mal = MalApi(client, settings)
    private val provider = AniZoneProvider(client)

    val repo = AnimeRepository(anilist, mal, provider, settings)
}
