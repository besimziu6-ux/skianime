package com.skianime.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.skianime.app.AppContainer
import com.skianime.app.data.Anime

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(container: AppContainer, onOpen: (Int) -> Unit) {
    var animeList by remember { mutableStateOf<List<Anime>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }

    LaunchedEffect(attempt) {
        loading = true
        error = null
        runCatching { container.repo.seasonal() }
            .onSuccess {
                animeList = it
                loading = false
            }
            .onFailure {
                error = it.message ?: "Could not load anime"
                loading = false
            }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("skianime", fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(onClick = { attempt++ }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                }
            )
        }
    ) { padding ->
        Box(Modifier.padding(padding)) {
            when {
                loading -> LoadingBox()
                error != null -> ErrorBox(error!!, onRetry = { attempt++ })
                else -> AnimeGrid(
                    animes = animeList,
                    onOpen = onOpen,
                    header = { SectionHeader("This season", "Popular anime right now") }
                )
            }
        }
    }
}
