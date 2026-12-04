package com.skianime.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.skianime.app.data.appDownloadFolder
import com.skianime.app.data.launchDownloadFolderPicker
import com.skianime.app.data.persistDownloadFolder
import com.skianime.app.isTelevision
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberDownloadFolderPicker(
    onSelected: (String) -> Unit,
    onDismiss: () -> Unit = {}
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val selected by rememberUpdatedState(onSelected)
    val dismissed by rememberUpdatedState(onDismiss)
    var showChoices by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun saveFolder(folder: () -> String) {
        scope.launch {
            busy = true
            try {
                val value = withContext(Dispatchers.IO) { folder() }
                showChoices = false
                selected(value)
            } catch (_: SecurityException) {
                message =
                    "Folder access was denied. Choose another folder or use the app download folder."
                showChoices = true
            } catch (_: IllegalArgumentException) {
                message =
                    "That folder could not be opened. Choose another folder or use the app download folder."
                showChoices = true
            } catch (failure: IOException) {
                message = failure.message
                showChoices = true
            } finally {
                busy = false
            }
        }
    }

    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) dismissed() else saveFolder { persistDownloadFolder(context, uri) }
        }

    fun browse() {
        if (launchDownloadFolderPicker { picker.launch(null) }) {
            showChoices = false
        } else {
            message =
                "A folder picker is unavailable on this device. You can use the app download folder."
            showChoices = true
        }
    }

    if (showChoices) {
        AlertDialog(
            onDismissRequest = {
                if (!busy) {
                    showChoices = false
                    dismissed()
                }
            },
            title = { Text("Download folder") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        message
                            ?: "Use the app's folder on this device or choose a different folder."
                    )
                    Text("The app download folder is removed when Skianime is uninstalled.")
                    Button(
                        onClick = { saveFolder { appDownloadFolder(context) } },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Use app download folder") }
                    OutlinedButton(onClick = {
                        browse()
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("Browse folders")
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = {
                    showChoices = false
                    dismissed()
                }, enabled = !busy) { Text("Cancel") }
            }
        )
    }

    return {
        message = null
        if (context.isTelevision()) showChoices = true else browse()
    }
}
