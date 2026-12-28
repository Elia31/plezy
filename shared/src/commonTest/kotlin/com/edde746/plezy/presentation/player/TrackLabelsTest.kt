package com.edde746.plezy.presentation.player

import com.edde746.plezy.model.MediaSubtitleTrack
import com.edde746.plezy.model.TrackLabel
import com.edde746.plezy.model.cleanSubtitleTitle
import com.edde746.plezy.playback.session.SubtitleFile
import dev.edde746.mpv.engine.Track
import dev.edde746.mpv.engine.TrackKind
import kotlin.test.Test
import kotlin.test.assertEquals

/** The audio menu names a track by its codec's profile, so a lossless track and its lossy core read differently. */
class TrackLabelsTest {
    private fun audio(id: Long, codec: String, profile: String?, channels: Int) =
        Track(id, TrackKind.AUDIO, null, null, codec, selected = false, external = false, channels = channels, codecProfile = profile)

    @Test
    fun audioRowsNameTheCodecByItsProfile() {
        val tracks = listOf(
            audio(1, "dts", "DTS-HD MA", 8),
            audio(2, "dts", "DTS", 6),
            audio(3, "dts", "DTS-HD MA + DTS:X", 8),
            audio(4, "truehd", "Dolby TrueHD + Dolby Atmos", 8),
            audio(5, "eac3", "Dolby Digital Plus + Dolby Atmos", 6),
            audio(6, "eac3", null, 6),
            audio(7, "aac", "LC", 2),
        )
        assertEquals(
            listOf("DTS-HD MA · 7.1", "DTS · 5.1", "DTS-HD MA + DTS:X · 7.1", "TrueHD Atmos · 7.1", "E-AC3 Atmos · 5.1", "E-AC3 · 5.1", "AAC · Stereo"),
            TrackLabels.items(tracks, TrackKind.AUDIO, selectedId = null, secondId = null, locale = "en").map { it.detail },
        )
    }

    @Test
    fun anExternalSubtitleNamesItsCodecAndExternalOnce() {
        val title = cleanSubtitleTitle("English - SUBRIP - External", "subrip")
        val tracks = listOf(Track(1, TrackKind.SUBTITLE, title, "eng", "subrip", selected = false, external = true))
        val row = TrackLabels.items(tracks, TrackKind.SUBTITLE, selectedId = null, secondId = null, locale = "en").last()
        assertEquals("English", row.label)
        assertEquals("SRT · External", row.detail)
    }

    /** Two downloads of one language read the same but for their files' names: those stand alone, exactly as they are. */
    @Test
    fun aSubtitleTheServerDownloadedShowsItsFileAsPlexDoes() {
        val name = "Dune- Part 2 (2024) [2160p BluRay SDH].eng-SDH"
        fun external(id: Long, title: String?, file: String?) =
            Track(id, TrackKind.SUBTITLE, title, "eng", "subrip", selected = false, external = true, externalFilename = file)
        val tracks = listOf(external(1, "Englisch SDH", "/tmp/1.srt"), external(2, "Englisch SDH", "/tmp/2.srt"), external(3, null, "/tmp/3.srt"))
        val files = mapOf("/tmp/1.srt" to SubtitleFile(name, "OpenSubtitles"), "/tmp/3.srt" to SubtitleFile("Dune", "OpenSubtitles"))
        val rows = TrackLabels.items(tracks, TrackKind.SUBTITLE, selectedId = 1, secondId = null, locale = "de", files).drop(1)
        assertEquals("Englisch SDH (SRT OpenSubtitles)" to name, rows[0].label to rows[0].detail)
        assertEquals("Englisch", rows[1].label, "one that lies beside the video stays as it was")
        assertEquals("Englisch (SRT OpenSubtitles)" to "Dune", rows[2].label to rows[2].detail)
    }

    /** While the server transcodes, its own list is the menu. */
    @Test
    fun theServersListShowsADownloadedFileTheSameWay() {
        val row = MediaSubtitleTrack(id = 1, codec = "srt", languageCode = "eng", title = "Dune.2024.eng-SDH", displayTitle = "English SDH", selected = true, forced = false, key = "/library/streams/1")
        assertEquals(TrackLabel("English SDH (SRT OpenSubtitles)", "Dune.2024.eng-SDH"), row.copy(provider = "OpenSubtitles").label)
        assertEquals(TrackLabel("English", "Dune.2024.eng-SDH · SRT"), row.label)
    }
}
