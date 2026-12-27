package com.edde746.plezy

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import com.edde746.plezy.data.settings.DeviceSettings
import dev.edde746.mpv.engine.android.MpvEngineEvents
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PlezyMpvEngineTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun aLoadsStartRecordsThePlaybackBeforeMpvOpensTheFile() {
        val diagnostics = PlaybackDiagnostics(context)
        diagnostics.released()
        awaitStored("player_disposed")
        var loads = 0
        val events = PlezyMpvEngine.diagnosed(object : MpvEngineEvents {
            override fun onLoad() {
                loads++
            }
        }, diagnostics)

        // A crash now, before mpv's file-loaded, must leave the exit report the playing player.
        events.onLoad()

        awaitStored("player")
        assertEquals(PlaybackDiagnostics.PLAYER_MPV, PlaybackDiagnostics.read(context)["player"])
        assertEquals(1, loads, "the app's own onLoad still runs")
    }

    /** On a tablet lying on its side, and there alone, subtitles are sized by the screen; the viewer's own line comes after. */
    @Test
    fun onlyATabletOnItsSideSizesSubtitlesByTheScreen() {
        val own = DeviceSettings.DEFAULT.copy(mpvConfigText = "sub-scale-with-window=no")
        fun config(widthDp: Int, orientation: Int, tv: Boolean = false) = PlezyMpvEngine.subtitlesByScreen(
            own, tv, Configuration().apply { smallestScreenWidthDp = widthDp; this.orientation = orientation },
        )
        assertEquals("sub-scale-with-window=yes\nsub-scale-with-window=no", config(800, Configuration.ORIENTATION_LANDSCAPE).mpvConfigText)
        assertEquals(own, config(800, Configuration.ORIENTATION_PORTRAIT), "an upright tablet")
        assertEquals(own, config(411, Configuration.ORIENTATION_LANDSCAPE), "a phone")
        assertEquals(own, config(960, Configuration.ORIENTATION_LANDSCAPE, tv = true), "a TV has it already")
    }

    /** The diagnostics write on a thread of their own: waits, at most 5 s, for the stored UI state to be [uiState]. */
    private fun awaitStored(uiState: String) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (PlaybackDiagnostics.read(context)["uiState"] != uiState && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals(uiState, PlaybackDiagnostics.read(context)["uiState"])
    }
}
