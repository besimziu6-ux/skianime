package com.skianime.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.skianime.app.data.SkipInterval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SkipTimeBarTest {
    @Test
    fun drawsIntroAndOutroRangesAtTheirTimelinePositions() {
        val bar = bar()
        bar.setDuration(100_000)
        bar.setSkipIntervals(
            listOf(SkipInterval("op", 10.0, 20.0), SkipInterval("ed", 90.0, 120.0))
        )

        val image = Bitmap.createBitmap(1000, 48, Bitmap.Config.ARGB_8888)
        bar.draw(Canvas(image))

        assertEquals(SkipTimeBar.INTRO_COLOR, image.getPixel(150, 20))
        assertEquals(SkipTimeBar.OUTRO_COLOR, image.getPixel(950, 20))
        assertNotEquals(SkipTimeBar.INTRO_COLOR, image.getPixel(500, 20))
    }

    @Test
    fun skipsUnknownDurationAndInvalidIntervals() {
        val bar = bar()
        bar.setDuration(C.TIME_UNSET)
        bar.setSkipIntervals(listOf(SkipInterval("op", 10.0, 20.0)))
        val image = Bitmap.createBitmap(1000, 48, Bitmap.Config.ARGB_8888)
        bar.draw(Canvas(image))
        assertNotEquals(SkipTimeBar.INTRO_COLOR, image.getPixel(150, 20))

        bar.setDuration(100_000)
        bar.setSkipIntervals(
            listOf(SkipInterval("op", Double.NaN, 20.0), SkipInterval("ed", 20.0, 10.0))
        )
        image.eraseColor(0)
        bar.draw(Canvas(image))
        assertNotEquals(SkipTimeBar.INTRO_COLOR, image.getPixel(150, 20))
    }

    private fun bar() = SkipTimeBar(RuntimeEnvironment.getApplication()).apply {
        layout(0, 0, 1000, 48)
    }
}
