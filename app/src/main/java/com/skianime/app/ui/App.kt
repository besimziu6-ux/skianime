package com.skianime.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.skianime.app.AppContainer
import com.skianime.app.isTelevision
import com.skianime.app.data.UpdateInfo

@Composable
private fun navItemColors() = NavigationBarItemDefaults.colors(
    selectedIconColor = MaterialTheme.colorScheme.primary,
    selectedTextColor = MaterialTheme.colorScheme.primary,
    indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
)

@Composable
private fun navRailItemColors() = NavigationRailItemDefaults.colors(
    selectedIconColor = MaterialTheme.colorScheme.primary,
    selectedTextColor = MaterialTheme.colorScheme.primary,
    indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
)

private data class TopLevelDestination(
    val route: String,
    val label: String,
    val icon: ImageVector
)

private val destinations = listOf(
    TopLevelDestination("home", "Home", Icons.Default.Home),
    TopLevelDestination("catalog", "Catalogue", Icons.AutoMirrored.Filled.List),
    TopLevelDestination("calendar", "Calendar", Icons.Default.DateRange),
    TopLevelDestination("search", "Search", Icons.Default.Search),
    TopLevelDestination("settings", "Settings", Icons.Default.Settings)
)

@Composable
fun SkianimeRoot(container: AppContainer, initialAnimeId: Int = 0, accountCallback: Int = 0) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val route = backStackEntry?.destination?.route
    val showBar = destinations.any { it.route == route }
    var pendingUpdate by remember { mutableStateOf<UpdateInfo?>(null) }

    val configuration = LocalConfiguration.current
    val context = LocalContext.current
    val isTv = remember(context) {
        context.isTelevision()
    }
    // A rail keeps the navigation out of the way on tablets and televisions.
    val useRail = showBar && (isTv || configuration.screenWidthDp >= 600)

    fun navigateTo(target: String) {
        navController.navigate(target) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    LaunchedEffect(initialAnimeId) {
        if (initialAnimeId > 0) navController.navigate("detail/$initialAnimeId")
    }

    LaunchedEffect(accountCallback) {
        if (accountCallback > 0) navigateTo("settings")
    }

    LaunchedEffect(Unit) {
        pendingUpdate = runCatching { container.updates.check() }.getOrNull()
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (showBar && !useRail) {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    tonalElevation = 0.dp
                ) {
                    destinations.forEach { destination ->
                        NavigationBarItem(
                            selected = route == destination.route,
                            onClick = { navigateTo(destination.route) },
                            colors = navItemColors(),
                            icon = {
                                Icon(destination.icon, contentDescription = null)
                            },
                            label = {
                                Text(
                                    text = destination.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }
                }
            }
        }
    ) { padding ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = padding.calculateBottomPadding())
        ) {
            if (useRail) {
                NavigationRail(
                    modifier = Modifier.fillMaxHeight(),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Spacer(Modifier.height(12.dp))
                    destinations.forEach { destination ->
                        NavigationRailItem(
                            selected = route == destination.route,
                            onClick = { navigateTo(destination.route) },
                            colors = navRailItemColors(),
                            icon = {
                                Icon(destination.icon, contentDescription = null)
                            },
                            label = { Text(destination.label) }
                        )
                    }
                }
            }

            NavHost(
                navController = navController,
                startDestination = "home",
                modifier = Modifier.weight(1f)
            ) {
                composable("home") {
                    HomeScreen(container, onOpen = { navController.navigate("detail/$it") })
                }

                composable("catalog") {
                    CatalogScreen(container, onOpen = { navController.navigate("detail/$it") })
                }

                composable("calendar") {
                    CalendarScreen(container, onOpen = { navController.navigate("detail/$it") })
                }

                composable("search") {
                    SearchScreen(container, onOpen = { navController.navigate("detail/$it") })
                }

                composable("settings") {
                    SettingsScreen(container) { id -> navController.navigate("offline/$id") }
                }

                composable(
                    route = "offline/{id}",
                    arguments = listOf(navArgument("id") { type = NavType.StringType })
                ) { entry ->
                    OfflinePlayerScreen(
                        container = container,
                        downloadId = entry.arguments?.getString("id").orEmpty(),
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(
                    route = "detail/{id}",
                    arguments = listOf(navArgument("id") { type = NavType.IntType })
                ) { entry ->
                    DetailScreen(
                        container = container,
                        animeId = entry.arguments?.getInt("id") ?: 0,
                        onBack = { navController.popBackStack() },
                        onPlay = { anime, episode ->
                            navController.navigate("player/${anime.id}/$episode")
                        }
                    )
                }

                composable(
                    route = "player/{id}/{ep}",
                    arguments = listOf(
                        navArgument("id") { type = NavType.IntType },
                        navArgument("ep") { type = NavType.IntType }
                    )
                ) { entry ->
                    val id = entry.arguments?.getInt("id") ?: 0
                    PlayerScreen(
                        container = container,
                        animeId = id,
                        episode = entry.arguments?.getInt("ep") ?: 1,
                        onBack = { navController.popBackStack() },
                        onNextEpisode = { next ->
                            navController.navigate("player/$id/$next") {
                                popUpTo("player/{id}/{ep}") { inclusive = true }
                            }
                        }
                    )
                }
            }
        }
    }

    pendingUpdate?.let { info ->
        AlertDialog(
            onDismissRequest = { pendingUpdate = null },
            title = { Text("Update available") },
            text = {
                Text(
                    "Version ${info.version} is available. Open Settings to download and install it."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingUpdate = null
                        navController.navigate("settings")
                    }
                ) { Text("Open Settings") }
            },
            dismissButton = {
                TextButton(onClick = { pendingUpdate = null }) { Text("Later") }
            }
        )
    }
}
