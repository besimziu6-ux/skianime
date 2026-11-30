package com.skianime.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.skianime.app.ui.SkianimeRoot
import com.skianime.app.ui.theme.SkianimeTheme

class MainActivity : ComponentActivity() {
    private val deepLinkAnime = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        deepLinkAnime.value = intent.getIntExtra(EXTRA_ANIME_ID, 0)
        requestNotificationPermission()

        val container = (application as SkianimeApp).container
        setContent {
            val themeMode by container.settings.themeMode.collectAsStateWithLifecycle()
            val dynamicColor by container.settings.dynamicColor.collectAsStateWithLifecycle()
            SkianimeTheme(themeMode = themeMode, dynamicColor = dynamicColor) {
                SkianimeRoot(container, initialAnimeId = deepLinkAnime.value)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        deepLinkAnime.value = intent.getIntExtra(EXTRA_ANIME_ID, 0)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    companion object {
        const val EXTRA_ANIME_ID = "anime_id"
    }
}
