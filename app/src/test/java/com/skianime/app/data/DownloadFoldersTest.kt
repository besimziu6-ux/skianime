package com.skianime.app.data

import android.app.Application
import android.content.ActivityNotFoundException
import android.net.Uri
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DownloadFoldersTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun missingPickerReturnsFallbackWithoutCrashing() {
        assertFalse(
            launchDownloadFolderPicker {
                throw ActivityNotFoundException("No DocumentsUI on this TV")
            }
        )
    }

    @Test
    fun deniedPickerReturnsFallbackWithoutCrashing() {
        assertFalse(launchDownloadFolderPicker { throw SecurityException("Picker unavailable") })
    }

    @Test
    fun availablePickerLaunchesOnce() {
        var count = 0
        assertTrue(launchDownloadFolderPicker { count++ })
        assertEquals(1, count)
    }

    @Test
    fun appFolderSupportsWritingOfflineMediaAndRemovingItsEpisodeDirectory() {
        val uri = appDownloadFolder(context)
        val root = requireNotNull(downloadDirectory(context, uri, tree = true))
        assertTrue(root.isDirectory)
        assertTrue(root.canWrite())
        val episode = requireNotNull(root.createDirectory("test-episode"))
        val playlist =
            requireNotNull(episode.createFile("application/vnd.apple.mpegurl", "video.m3u8"))
        val text = "#EXTM3U\n#EXT-X-ENDLIST\n"
        requireNotNull(
            context.contentResolver.openOutputStream(playlist.uri, "wt")
        ).bufferedWriter().use {
            it.write(text)
        }
        val readBack = requireNotNull(
            context.contentResolver.openInputStream(playlist.uri)
        ).bufferedReader().use {
            it.readText()
        }
        assertEquals(text, readBack)
        val saved = requireNotNull(downloadDirectory(context, episode.uri.toString()))
        assertTrue(saved.delete())
        assertFalse(episode.exists())
        assertTrue(root.exists())
    }

    @Test
    fun refusesFileDirectoriesOutsideTheAppDownloadFolders() {
        assertNull(downloadDirectory(context, Uri.fromFile(context.filesDir).toString()))
        val traversal = File(File(Uri.parse(appDownloadFolder(context)).path!!), "../other-folder")
        assertNull(downloadDirectory(context, Uri.fromFile(traversal).toString(), tree = true))
    }

    @Test
    fun rejectsNonFolderSchemes() {
        assertNull(downloadDirectory(context, "https://example.test/downloads", tree = true))
    }
}
