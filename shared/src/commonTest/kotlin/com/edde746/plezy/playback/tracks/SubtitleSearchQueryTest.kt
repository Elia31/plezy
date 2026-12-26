package com.edde746.plezy.playback.tracks

import com.edde746.plezy.model.SubtitleAccessibilityPreference
import com.edde746.plezy.plex.PlexSubtitleSearchResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private const val FLUX = "Dune.Part.Two.2024.1080p.AMZN.WEB-DL.DDP5.1.Atmos.H.264-FLUX"
private const val NTB = "Dune.Part.Two.2024.1080p.WEB-DL.DDP5.1.Atmos.H.264-NTb"
private const val HDTS = "Dune.Part.Two.2024.HDTS"
private const val FLUX_SLUG = "dune-part-two-2024-1080p-amzn-web-dl-ddp5-1-atmos-h-264-flux"

class SubtitleSearchQueryTest {
    private fun sdh(text: String, preference: SubtitleAccessibilityPreference? = null) = SubtitleSearchQuery.parse(text).accessibility(preference)

    // What the text says.

    @Test
    fun `a title is searched as it is`() {
        for (title in listOf("Dune: Part Two", "Hi, Mom!", "Say Hi", "1917", "尚气与十环传奇")) {
            assertEquals(title, SubtitleSearchQuery.parse(" $title ").title)
            assertEquals(SubtitleAccessibilityPreference.PREFER_NON_SDH, sdh(title), title)
        }
        assertNull(SubtitleSearchQuery.parse("  ").title)
    }

    @Test
    fun `an SDH tag and a subtitle file extension come off the name and SDH comes first`() {
        for ((text, title) in listOf(
            "dune part two sdh" to "dune part two",
            "Dune Part Two (SDH)" to "Dune Part Two",
            "$FLUX-HI.srt" to FLUX,
            "$FLUX.SDH.srt" to FLUX,
            "$FLUX [CC]" to FLUX,
            "SDH" to null,
        )) {
            assertEquals(title, SubtitleSearchQuery.parse(text).title, text)
            assertEquals(SubtitleAccessibilityPreference.PREFER_SDH, sdh(text), text)
        }
        assertEquals("Dune.2024.hi", SubtitleSearchQuery.parse("Dune.2024.hi.srt").title, "Hindi, not hearing impaired")
        assertEquals(SubtitleAccessibilityPreference.PREFER_NON_SDH, sdh("Dune.2024.hi.srt"))
    }

    @Test
    fun `the SDH preference of the account stands unless the text asks for SDH`() {
        for (preference in SubtitleAccessibilityPreference.entries) assertEquals(preference, sdh("Dune", preference))
        assertEquals(SubtitleAccessibilityPreference.PREFER_SDH, sdh("Dune SDH", SubtitleAccessibilityPreference.ONLY_NON_SDH))
        assertEquals(SubtitleAccessibilityPreference.ONLY_SDH, sdh("Dune SDH", SubtitleAccessibilityPreference.ONLY_SDH))
    }

    @Test
    fun `an opensubtitles com link names the release`() {
        for (link in listOf(
            "https://www.opensubtitles.com/en/subtitles/9985693-$FLUX_SLUG",
            "https://www.opensubtitles.com/pt-BR/subtitles/9985693-$FLUX_SLUG?download=1",
            "https://www.opensubtitles.com/en/subtitles/$FLUX_SLUG",
            "www.OpenSubtitles.com/en/subtitles/9985693-$FLUX_SLUG",
            "Dune: Part Two subtitles English https://www.opensubtitles.com/en/subtitles/9985693-$FLUX_SLUG",
        )) {
            val query = SubtitleSearchQuery.parse(link)
            assertEquals("dune part two 2024 1080p amzn web dl ddp5 1 atmos h 264 flux", query.title, link)
            assertNull(query.language, "the address only has the site's language")
        }
        for (link in listOf("1917-2019-1080p-bluray", "8112345-1917-2019-1080p-bluray")) {
            assertEquals("1917 2019 1080p bluray", SubtitleSearchQuery.parse("https://www.opensubtitles.com/en/subtitles/$link").title)
        }
    }

    @Test
    fun `an opensubtitles org link names the title and the language of the subtitle`() {
        val query = SubtitleSearchQuery.parse("https://www.opensubtitles.org/de/subtitles/9985693/dune-part-two-en")
        assertEquals("dune part two" to "en", query.title to query.language)
    }

    @Test
    fun `a link that names no subtitle leaves the search to the ids of the item`() {
        for (link in listOf(
            "https://www.opensubtitles.com/en/subtitles/legacy/9985693",
            "https://www.opensubtitles.com/en/subtitles/7756604/transreq",
            "https://www.opensubtitles.com/en/movies/2024-dune-part-two",
            "https://www.opensubtitles.com/",
            "https://www.opensubtitles.org/en/subtitles/9985693",
            "https://www.opensubtitles.org/en/search/sublanguageid-eng/idmovie-1085976",
            "https://www.opensubtitles.org/en/subtitles/%zz/%FF",
        )) {
            assertNull(SubtitleSearchQuery.parse(link).title, link)
            assertNull(SubtitleSearchQuery.parse(link).language, link)
        }
    }

    // What it finds.

    private fun result(title: String, key: String = title, sdh: Boolean = false, perfectMatch: Boolean = false) =
        PlexSubtitleSearchResult(id = 1, key = key, title = title, hearingImpaired = sdh, perfectMatch = perfectMatch)

    /** Answers a title search with [byTitle], and one without a title with [ofItem], as Plex matches the item's ids. */
    private class Server(
        val byTitle: List<PlexSubtitleSearchResult> = emptyList(),
        val ofItem: List<PlexSubtitleSearchResult> = emptyList(),
        val itemFailure: Exception? = null,
    ) {
        val searches = mutableListOf<String?>()

        suspend fun search(text: String): List<String> = SubtitleSearchQuery.parse(text).searchWith { title ->
            searches += title
            if (title != null) byTitle else itemFailure?.let { throw it } ?: ofItem
        }.map { it.key }
    }

    @Test
    fun `without text or with a title it finds the server is asked once and its order stays`() = runTest {
        val untitled = Server(ofItem = listOf(result("B.2024"), result("A.2024")))
        assertEquals(listOf("B.2024", "A.2024"), untitled.search(""))
        assertEquals(listOf<String?>(null), untitled.searches)

        val titled = Server(byTitle = listOf(result("Dune.2.UHD"), result(NTB), result(FLUX)))
        assertEquals(listOf("Dune.2.UHD", NTB, FLUX), titled.search("Dune: Part Two"))
        assertEquals(listOf<String?>("Dune: Part Two"), titled.searches)
    }

    @Test
    fun `a pasted name the title search finds goes first`() = runTest {
        val server = Server(byTitle = listOf(result(NTB), result("$FLUX.PROPER"), result(FLUX)))
        assertEquals(listOf(FLUX, NTB, "$FLUX.PROPER"), server.search("$FLUX.srt"))
        assertEquals(listOf<String?>(FLUX), server.searches)
    }

    @Test
    fun `a name or link the title search misses is found among the subtitles of the item`() = runTest {
        for (text in listOf(FLUX, "$FLUX.srt", "https://www.opensubtitles.com/en/subtitles/9985693-$FLUX_SLUG")) {
            val server = Server(ofItem = listOf(result(HDTS), result(NTB), result(FLUX)))
            assertEquals(listOf(FLUX, NTB, HDTS), server.search(text), "the closest names first: $text")
            assertEquals(2, server.searches.size)
        }
        val hashed = Server(ofItem = listOf(result(HDTS), result(NTB), result("Dune.2.UHD", perfectMatch = true), result(FLUX)))
        assertEquals(listOf(FLUX, "Dune.2.UHD", NTB, HDTS), hashed.search(FLUX), "a match by the file's hash right after the name")
    }

    @Test
    fun `only the named subtitle joins what the title search found`() = runTest {
        val server = Server(byTitle = listOf(result(HDTS)), ofItem = listOf(result(HDTS), result(NTB), result(FLUX)))
        assertEquals(listOf(FLUX, HDTS), server.search(FLUX))
        // An item the library matched to the wrong film, searched by the right one's German title.
        val foreign = Server(byTitle = listOf(result("The.Godfather.1972")), ofItem = listOf(result("Der.Untergang.2004")))
        assertEquals(listOf("The.Godfather.1972"), foreign.search("Der Pate"))
    }

    @Test
    fun `the SDH version is looked for when only the plain one was found`() = runTest {
        val server = Server(
            byTitle = listOf(result(FLUX, "plain")),
            ofItem = listOf(result(NTB, sdh = true), result(FLUX, "sdh", sdh = true), result(FLUX, "plain")),
        )
        assertEquals(listOf("sdh", "plain"), server.search("$FLUX-HI.srt"))
    }

    @Test
    fun `text copied off a page heading finds the item and an unrelated title nothing`() = runTest {
        for (heading in listOf("Dune: Part Two subtitles English", "Subtitles Dune: Part Two - subtitles english 1CD srt (eng)")) {
            assertEquals(listOf(FLUX), Server(ofItem = listOf(result(FLUX))).search(heading), heading)
        }
        assertEquals(emptyList(), Server(ofItem = listOf(result(FLUX, perfectMatch = true), result(NTB))).search("Blade Runner"))
    }

    @Test
    fun `a failing second search leaves what the first one found`() = runTest {
        assertEquals(listOf(HDTS), Server(byTitle = listOf(result(HDTS)), itemFailure = IllegalStateException()).search(FLUX))
        assertFailsWith<IllegalStateException> { Server(itemFailure = IllegalStateException()).search(FLUX) }
    }
}
