package com.skianime.app.ui

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.skianime.app.AppContainer
import com.skianime.app.data.AiringEntry
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalendarScreen(container: AppContainer, onOpen: (Int) -> Unit) {
    var days by remember { mutableStateOf<List<DaySchedule>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }

    LaunchedEffect(attempt) {
        loading = true
        error = null
        val starts = weekStarts(8)
        runCatching {
            coroutineScope {
                (0 until 7).map { index ->
                    async {
                        container.repo.schedule(starts[index] / 1000, starts[index + 1] / 1000)
                    }
                }.awaitAll()
            }
        }.onSuccess { results ->
            days = (0 until 7).map { index ->
                DaySchedule(
                    dayStart = starts[index],
                    entries = results[index].sortedBy { it.airingAt }
                )
            }
            loading = false
        }.onFailure {
            error = it.message ?: "Could not load the calendar"
            loading = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Calendar") },
                actions = {
                    IconButton(onClick = { attempt++ }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                }
            )
        }
    ) { padding ->
        when {
            loading -> LoadingBox(Modifier.padding(padding))
            error != null -> ErrorBox(
                message = error!!,
                onRetry = { attempt++ },
                modifier = Modifier.padding(padding)
            )

            else -> LazyColumn(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize()
            ) {
                days.forEachIndexed { index, day ->
                    item(key = "header-${day.dayStart}") {
                        DayHeader(index, day)
                    }
                    if (day.entries.isEmpty()) {
                        item(key = "empty-${day.dayStart}") {
                            Text(
                                text = "No episodes scheduled.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                            )
                        }
                    }
                    items(
                        items = day.entries,
                        key = { entry -> "${entry.anime.id}-${entry.episode}-${entry.airingAt}" }
                    ) { entry ->
                        AiringRow(entry, onOpen = { onOpen(entry.anime.id) })
                    }
                }
            }
        }
    }
}

@Composable
private fun DayHeader(index: Int, day: DaySchedule) {
    Column(Modifier.padding(top = 12.dp)) {
        Text(
            text = when (index) {
                0 -> "Today"
                1 -> "Tomorrow"
                else -> SimpleDateFormat("EEEE, MMM d", Locale.getDefault())
                    .format(Date(day.dayStart))
            },
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        )
        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
        )
    }
}

@Composable
private fun AiringRow(entry: AiringEntry, onOpen: () -> Unit) {
    val time = DateFormat.getTimeFormat(LocalContext.current)
        .format(Date(entry.airingAt * 1000))

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = time,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.width(64.dp)
        )
        AsyncImage(
            model = entry.anime.cover,
            contentDescription = entry.anime.displayTitle,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(width = 44.dp, height = 62.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = entry.anime.displayTitle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = buildString {
                    append("Episode ${entry.episode}")
                    entry.anime.format?.let {
                        append(" · ")
                        append(it.replace('_', ' '))
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private data class DaySchedule(val dayStart: Long, val entries: List<AiringEntry>)

private fun weekStarts(count: Int): List<Long> {
    val calendar = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    return (0 until count).map {
        val value = calendar.timeInMillis
        calendar.add(Calendar.DAY_OF_YEAR, 1)
        value
    }
}
