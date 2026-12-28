package com.edde746.plezy.playback.session

import com.edde746.plezy.model.AccountPreferences
import com.edde746.plezy.model.ForcedSubtitlePreference
import com.edde746.plezy.model.ServerId
import com.edde746.plezy.model.SubtitleAccessibilityPreference
import com.edde746.plezy.playback.source.FakePlaybackServers
import com.edde746.plezy.plex.TEST_SERVER_ID
import com.edde746.plezy.plex.jsonResponse
import com.edde746.plezy.plex.testPlexClient
import io.ktor.http.Parameters
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The subtitle search of a video playing from a Plex server. */
class PlexSubtitleSearchTest {
    /** The query of each search the server got. */
    private val searches = mutableListOf<Parameters>()

    /** Movie 42 playing from a server that answers each search with [found]: `Stream` entries, by the title searched. */
    private fun TestScope.rig(found: (title: String?) -> String = { "" }) = SessionRig(
        this,
        servers = FakePlaybackServers(
            testPlexClient(
                { request ->
                    when (request.url.encodedPath) {
                        "/library/metadata/42/subtitles" -> {
                            searches += request.url.parameters
                            jsonResponse("""{"MediaContainer":{"Stream":[${found(request.url.parameters["title"])}]}}""")
                        }
                        "/library/metadata/42" -> jsonResponse(
                            """{"MediaContainer":{"Metadata":[{"ratingKey":"42","type":"movie","title":"Movie",
                                "Media":[{"id":1,"container":"mkv","Part":[{"id":1,"key":"/library/parts/1/file.mkv","Stream":[]}]}]}]}}""",
                        )
                        else -> jsonResponse("{}")
                    }
                },
                scope = backgroundScope,
            ),
        ),
    )

    private suspend fun SessionRig.search(scope: TestScope, title: String? = null): List<SubtitleSearchHit> {
        session.start(PlayRequest.Item(ServerId(TEST_SERVER_ID), "42", item = movie("42").copy(serverId = TEST_SERVER_ID)))
        scope.runCurrent()
        return session.searchSubtitles("en", title)
    }

    @Test
    fun theSearchGoesByTheAccountsSdhAndForcedPreference() = runTest {
        with(rig()) {
            profile = AccountPreferences(
                subtitleAccessibility = SubtitleAccessibilityPreference.ONLY_SDH,
                forcedSubtitles = ForcedSubtitlePreference.ONLY_NON_FORCED,
            )
            search(this@runTest)
            assertEquals("2" to "3", searches.single().let { it["hearingImpaired"] to it["forced"] })
        }
    }

    @Test
    fun withoutPreferencesTheSearchHasPlexsDefaults() = runTest {
        with(rig()) {
            search(this@runTest)
            assertEquals("0" to "0", searches.first().let { it["hearingImpaired"] to it["forced"] })
        }
    }

    /** A provider answers with one page: every kind of subtitle is searched for on its own too, a name typed only as it is. */
    @Test
    fun theItemsSearchListsWhatOnlyTheKindsSearchesFind() = runTest {
        with(rig { title -> if (title != null) "" else """{"key":"/sub/${searches.size}","title":"Movie.${searches.last().let { it["hearingImpaired"] + it["forced"] }}","codec":"srt"}""" }) {
            assertEquals(listOf("Movie.00", "Movie.30", "Movie.20", "Movie.02"), search(this@runTest).map { it.label })
            searches.clear()
            assertEquals(1, session.searchSubtitles("en", null, sdhOnly = true).size)
            assertEquals(listOf("2"), searches.map { it["hearingImpaired"] }, "SDH alone is one search")
        }
    }

    @Test
    fun theViewersSdhChoiceGoesBeforeTheAccounts() = runTest {
        with(rig()) {
            suspend fun asked(search: suspend () -> Unit): String? {
                searches.clear()
                search()
                return searches.first()["hearingImpaired"]
            }
            assertEquals("0", asked { search(this@runTest) })
            assertEquals("2", asked { session.searchSubtitles("en", null, sdhOnly = true) })
            assertFalse(session.searchesSdhOnly)
            profile = AccountPreferences(subtitleAccessibility = SubtitleAccessibilityPreference.ONLY_SDH)
            assertTrue(session.searchesSdhOnly)
            assertEquals("2", asked { session.searchSubtitles("en", null) })
            assertEquals("1", asked { session.searchSubtitles("en", null, sdhOnly = false) }, "turned off, SDH subtitles still come first")
        }
    }

    @Test
    fun sdhAndForcedSubtitlesSaySo() = runTest {
        val found = """{"key":"/sub/1","title":"Movie.2024","codec":"srt","providerTitle":"OpenSubtitles"},
            {"key":"/sub/2","title":"Movie.2024","codec":"srt","providerTitle":"OpenSubtitles","hearingImpaired":true},
            {"key":"/sub/3","title":"Movie.2024","codec":"srt","providerTitle":"OpenSubtitles","forced":true}"""
        with(rig { found }) {
            assertEquals(
                listOf("OpenSubtitles · SRT", "OpenSubtitles · SRT · SDH", "OpenSubtitles · SRT · Forced"),
                search(this@runTest).map { it.detail },
            )
        }
    }

    @Test
    fun aPastedLinkFindsItsSubtitleAmongTheItems() = runTest {
        val ofItem = """{"key":"/sub/1","title":"Movie.2024.HDTS"},{"key":"/sub/2","title":"Movie.2024.1080p.WEB-DL-FLUX"}"""
        with(rig { title -> if (title == null) ofItem else "" }) {
            val hits = search(this@runTest, "https://www.opensubtitles.com/en/subtitles/9985693-movie-2024-1080p-web-dl-flux")
            assertEquals(listOf("/sub/2", "/sub/1"), hits.map { it.key })
            assertEquals(listOf("movie 2024 1080p web dl flux", null), searches.map { it["title"] }.distinct())
        }
    }
}
