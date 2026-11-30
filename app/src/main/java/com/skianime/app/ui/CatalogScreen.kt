package com.skianime.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.skianime.app.AppContainer
import com.skianime.app.data.Anime

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CatalogScreen(container: AppContainer, onOpen: (Int) -> Unit) {
    var items by remember { mutableStateOf<List<Anime>>(emptyList()) }
    var nextPage by remember { mutableIntStateOf(1) }
    var loading by remember { mutableStateOf(true) }
    var endReached by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(nextPage) {
        if (endReached) return@LaunchedEffect
        loading = true
        error = null
        runCatching { container.repo.catalog(nextPage) }
            .onSuccess { page ->
                if (page.isEmpty()) {
                    endReached = true
                } else {
                    items = (items + page).distinctBy { it.id }
                    if (page.size < PAGE_SIZE) endReached = true
                }
            }
            .onFailure { error = it.message ?: "Could not load the catalogue" }
        loading = false
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Catalogue") }) }
    ) { padding ->
        when {
            items.isEmpty() && loading -> LoadingBox(Modifier.padding(padding))

            items.isEmpty() && error != null -> ErrorBox(
                message = error!!,
                onRetry = { nextPage++ },
                modifier = Modifier.padding(padding)
            )

            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(104.dp),
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                items(items, key = { it.id }) { anime ->
                    AnimeCard(anime = anime, onClick = { onOpen(anime.id) })
                }

                item(span = { GridItemSpan(maxLineSpan) }) {
                    LaunchedEffect(items.size) {
                        if (!endReached && !loading) {
                            loading = true
                            nextPage++
                        }
                    }

                    when {
                        loading -> CircularProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            strokeWidth = 2.dp
                        )

                        error != null -> TextButton(
                            onClick = { nextPage++ },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Could not load more. Tap to retry.")
                        }

                        endReached -> Text(
                            text = "That's everything.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp)
                        )
                    }
                }
            }
        }
    }
}

private const val PAGE_SIZE = 30
