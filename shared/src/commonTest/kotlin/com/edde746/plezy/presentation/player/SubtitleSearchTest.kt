package com.edde746.plezy.presentation.player

import com.edde746.plezy.downloads.testMediaItem
import com.edde746.plezy.input.PlayerCommand
import com.edde746.plezy.input.PlayerMenu
import com.edde746.plezy.model.MediaKind
import com.edde746.plezy.playback.session.SubtitleDownloadOutcome
import com.edde746.plezy.playback.session.SubtitleSearchHit
import com.edde746.plezy.playback.tracks.SubtitleDownloadException
import com.edde746.plezy.strings.T
import dev.edde746.mpv.engine.Track
import dev.edde746.mpv.engine.TrackKind
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The marks around a file's own words in a line of the app's. */
private const val ISOLATES = "\u2066\u2067\u2068\u2069"

class SubtitleSearchTest {
    @Test
    fun theLanguageIsTheOneKeptElseTheViewersElseEnglish() {
        assertEquals("fr", SubtitleSearch.language("fr", "nl"), "prefers the saved language")
        assertEquals("pt-BR", SubtitleSearch.language("pt_BR", "nl"), "normalizes a saved locale, its variant kept")
        assertEquals("de", SubtitleSearch.language("de_CH", "nl"), "a region no provider tells apart goes")
        assertEquals("en", SubtitleSearch.language("eng", "nl"), "and a three-letter language")
        assertEquals("nl", SubtitleSearch.language("zz", "nl"), "an invalid saved language falls back to the system's")
        assertEquals("en", SubtitleSearch.language("zz", "xx"), "then to English")
        assertEquals("nl", SubtitleSearch.language(null, "nl"))
    }

    /** Brazilian and European Portuguese, Simplified and Traditional Chinese and Latin American Spanish stay apart. */
    @Test
    fun regionalVariantsStayApartAndTheViewersLanguageKeepsItsVariant() {
        assertEquals("pt-BR", SubtitleSearch.language(null, "pt-BR"))
        assertEquals("pt-BR", SubtitleSearch.language(null, "pt"), "the interface's plain Portuguese is Brazil's")
        assertEquals("pt-PT", SubtitleSearch.language(null, "pt-PT"))
        assertEquals("pt-PT", SubtitleSearch.language(null, "pt-AO"))
        assertEquals("zh-Hant", SubtitleSearch.language(null, "zh-TW"))
        assertEquals("zh-Hant", SubtitleSearch.language(null, "zh-Hant-HK"))
        assertEquals("zh-Hans", SubtitleSearch.language(null, "zh"))
        assertEquals("zh-Hans", SubtitleSearch.language(null, "zh-CN"))
        assertEquals("es-419", SubtitleSearch.language("ea", "en"))
        assertEquals("pt-BR", SubtitleSearch.language("pob", "en"))
        assertEquals("pt", SubtitleSearch.language("pt", "pt-BR"), "a kept plain language stays plain")
        val listed = SubtitleSearch.languages("pt-BR", "en") { PlayerCommand.SearchSubtitles(it, null) }
        val codes = listed.map { (it.command as PlayerCommand.SearchSubtitles).language }
        assertTrue(codes.containsAll(listOf("pt", "pt-BR", "pt-PT", "zh", "zh-Hans", "zh-Hant", "es", "es-419")), "$codes")
        assertEquals(listOf("pt-BR"), listed.filter { it.selected }.map { (it.command as PlayerCommand.SearchSubtitles).language })
    }

    @Test
    fun aRegionalVariantIsSearchedAsItIs() = playerTest {
        searchable()
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        session.actions.clear()
        dispatch(PlayerCommand.SearchSubtitles("pt-BR", null, now = true))
        assertEquals(listOf("search pt-BR null"), session.actions)
        assertEquals("pt-BR", preferences.choices.value.subtitleSearchLanguage)
    }

    private fun PlayerHarness.searchable() {
        playing()
        sessionInfo { it.copy(subtitleSearch = true) }
    }

    @Test
    fun onlyAServerWithSearchHasTheSheet() = playerTest {
        playing()
        assertNull(state.subtitleSearch)
        sessionInfo { it.copy(subtitleSearch = true) }
        assertEquals("Big Buck Bunny", state.subtitleSearch?.title)
    }

    @Test
    fun openingTheSheetSearchesAtOnceInTheKeptLanguage() = playerTest(preferences = PlayerChoices(subtitleSearchLanguage = "de")) {
        searchable()
        session.searchHits = listOf(SubtitleSearchHit("k1", "Movie.de.srt", "OpenSubtitles"))
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        assertEquals(listOf("search de null"), session.actions)
        val search = assertNotNull(state.subtitleSearch)
        assertEquals("de", search.languageCode)
        assertEquals(listOf(SubtitleResult("k1", "Movie.de.srt", "OpenSubtitles", PlayerCommand.DownloadSubtitle("k1"))), search.results)
        assertNull(search.message)
        assertEquals(listOf("de"), search.languages.filter { it.selected }.map { (it.command as PlayerCommand.SearchSubtitles).language })
    }

    @Test
    fun titleEditsSearchOnceTheyRestHalfASecondAndANewLanguageAtOnce() = playerTest {
        searchable()
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        assertEquals("No subtitles found", state.subtitleSearch?.message)
        session.actions.clear()
        dispatch(PlayerCommand.SearchSubtitles("en", "Big"))
        advance(300.milliseconds)
        dispatch(PlayerCommand.SearchSubtitles("en", "Big Buck"))
        advance(499.milliseconds)
        assertEquals(emptyList(), session.actions)
        advance(1.milliseconds)
        assertEquals(listOf("search en Big Buck"), session.actions)
        assertEquals("Big Buck", state.subtitleSearch?.title)

        dispatch(PlayerCommand.SearchSubtitles("en", "Big Buck Bunny", now = true))
        assertEquals("search en Big Buck Bunny", session.actions.last(), "a submit searches now")
        dispatch(PlayerCommand.SearchSubtitles("fr", "Big Buck Bunny"))
        assertEquals("search fr Big Buck Bunny", session.actions.last(), "a new language searches now")
        assertEquals("fr", preferences.choices.value.subtitleSearchLanguage, "and is kept")
    }

    @Test
    fun aPastedLinkIsSearchedInItsLanguageUntilAnotherIsPicked() = playerTest {
        searchable()
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        val link = "https://www.opensubtitles.org/en/subtitles/9985693/dune-part-two-pb"
        dispatch(PlayerCommand.SearchSubtitles("en", link))
        assertEquals("search pt-BR $link", session.actions.last(), "OpenSubtitles' pb is Brazilian Portuguese")
        assertEquals("pt-BR", state.subtitleSearch?.languageCode)
        assertNull(preferences.choices.value.subtitleSearchLanguage, "the viewer picked none to keep")

        dispatch(PlayerCommand.SearchSubtitles("fr", link, now = true))
        assertEquals("search fr $link", session.actions.last())
        assertEquals("fr", preferences.choices.value.subtitleSearchLanguage)
    }

    @Test
    fun theSdhSwitchSearchesAtOnceUntilTheSheetOpensAgain() = playerTest {
        searchable()
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        dispatch(PlayerCommand.SearchSubtitles("en", "Big Buck"))
        val switch = assertNotNull(state.subtitleSearch?.sdhOnly)
        assertEquals("Only SDH subtitles" to false, switch.label to switch.selected)
        session.actions.clear()

        dispatch(switch.command)
        advance(500.milliseconds)
        assertEquals(listOf("search en Big Buck SDH only"), session.actions, "at once, the title typed before it included")
        assertEquals(true, state.subtitleSearch?.sdhOnly?.selected)

        dispatch(PlayerCommand.CloseMenu)
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        assertEquals("search en null", session.actions.last())
        assertEquals(false, state.subtitleSearch?.sdhOnly?.selected)
    }

    @Test
    fun theSdhSwitchStartsOnWhereTheAccountHasSdhOnly() = playerTest {
        session.searchesSdhOnly = true
        searchable()
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        assertEquals("search en null", session.actions.last(), "the account sees to it")
        val switch = assertNotNull(state.subtitleSearch?.sdhOnly)
        assertTrue(switch.selected)

        dispatch(switch.command)
        assertEquals("search en null not only SDH", session.actions.last())
        assertEquals(false, state.subtitleSearch?.sdhOnly?.selected)
    }

    @Test
    fun aFailedSearchSaysWhy() = playerTest {
        searchable()
        session.searchFailure = IllegalStateException("HTTP 500")
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        assertEquals(T.errors.searchFailed(T.errors.reasonUnexpected), state.subtitleSearch?.message)
        assertEquals(emptyList(), state.subtitleSearch?.results)
    }

    @Test
    fun eachDownloadOutcomeHasItsTextAndAShownSubtitleClosesTheSheet() = playerTest {
        searchable()
        session.searchHits = listOf(SubtitleSearchHit("k1", "a.srt", null))
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        for ((outcome, text) in listOf(
            SubtitleDownloadOutcome.NOT_APPLIED to T.videoControls.subtitleDownloadedNotApplied,
            SubtitleDownloadOutcome.TIMED_OUT to T.videoControls.subtitleDownloadTimedOut,
        )) {
            session.downloadOutcome = outcome
            dispatch(PlayerCommand.DownloadSubtitle("k1"))
            assertEquals(text, state.subtitleSearch?.message)
            assertEquals("k1", state.subtitleSearch?.failed, "the message is about the result picked")
            assertEquals(PlayerMenu.SUBTITLE_SEARCH, state.menu)
            assertNull(state.subtitleSearch?.downloading)
        }
        session.downloadFailure = IllegalStateException()
        dispatch(PlayerCommand.DownloadSubtitle("k1"))
        assertEquals(T.videoControls.subtitleDownloadFailed, state.subtitleSearch?.message)

        session.downloadFailure = SubtitleDownloadException("refused", 429)
        dispatch(PlayerCommand.DownloadSubtitle("k1"))
        assertEquals("Your server couldn't get this subtitle (error 429). Pick another one, or try again later", state.subtitleSearch?.message)
        session.downloadFailure = SubtitleDownloadException("an empty file", 200)
        dispatch(PlayerCommand.DownloadSubtitle("k1"))
        assertEquals(T.videoControls.subtitleDownloadFailed, state.subtitleSearch?.message, "200 is no error to name")
        assertNull(state.osd, "the page says it")

        session.downloadFailure = null
        dispatch(PlayerCommand.SearchSubtitles("en", null, now = true))
        assertNull(state.subtitleSearch?.message)
        assertNull(state.subtitleSearch?.failed, "a new search leaves the failure behind")

        session.downloadOutcome = SubtitleDownloadOutcome.APPLIED
        dispatch(PlayerCommand.DownloadSubtitle("k1"))
        assertNull(state.menu)
        assertNull(state.subtitleSearch?.message)
    }

    /** Watching on while the server works: the page that would say why is closed by then. */
    @Test
    fun aDownloadThatFailsAfterItsPageClosedSaysSoOverTheVideo() = playerTest {
        searchable()
        session.searchHits = listOf(SubtitleSearchHit("k1", "a.srt", null))
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        val answer = CompletableDeferred<Unit>()
        session.downloads = { answer.await() }
        session.downloadOutcome = SubtitleDownloadOutcome.TIMED_OUT
        dispatch(PlayerCommand.DownloadSubtitle("k1"))
        dispatch(PlayerCommand.CloseMenu)
        assertNull(state.osd)
        answer.complete(Unit)
        advance(Duration.ZERO)
        assertEquals(T.videoControls.subtitleDownloadTimedOut, state.osd)
    }

    /** A result the server takes long for doesn't hold up the others: the one picked last is the one that counts. */
    @Test
    fun anotherResultPickedMeanwhileTakesTheFirstOnesPlace() = playerTest {
        searchable()
        session.searchHits = listOf(SubtitleSearchHit("k1", "a.srt", null), SubtitleSearchHit("k2", "b.srt", null))
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        val answers = List(2) { CompletableDeferred<Unit>() }
        var asked = 0
        session.downloads = { answers[asked++].await() }
        dispatch(PlayerCommand.DownloadSubtitle("k1"))
        dispatch(PlayerCommand.DownloadSubtitle("k1"))
        assertEquals(1, asked, "one tap too many asks the server once")
        dispatch(PlayerCommand.DownloadSubtitle("k2"))
        assertEquals("k2", state.subtitleSearch?.downloading)
        answers[0].complete(Unit)
        advance(Duration.ZERO)
        assertEquals("k2", state.subtitleSearch?.downloading, "the first one's end says nothing")
        assertEquals(PlayerMenu.SUBTITLE_SEARCH, state.menu)
        answers[1].complete(Unit)
        advance(Duration.ZERO)
        assertNull(state.menu, "the second one shows")
    }

    /** Tired of waiting, the viewer takes another subtitle, or none: the late one doesn't push it aside. */
    @Test
    fun aPickOfTheViewersOwnEndsTheWaitForADownload() = playerTest {
        for (pick in listOf(2L, null)) {
            searchable()
            engineState { it.copy(tracks = listOf(Track(2, TrackKind.SUBTITLE, "German", "de", "subrip", selected = false, external = false))) }
            session.searchHits = listOf(SubtitleSearchHit("k1", "a.srt", null))
            dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
            var applied = false
            val answer = CompletableDeferred<Unit>()
            session.downloads = {
                answer.await()
                applied = true
            }
            dispatch(PlayerCommand.DownloadSubtitle("k1"))
            assertEquals("k1", state.subtitleSearch?.downloading)
            dispatch(PlayerCommand.SelectTrack(TrackKind.SUBTITLE, pick))
            assertNull(state.subtitleSearch?.downloading)
            answer.complete(Unit)
            advance(Duration.ZERO)
            assertEquals(false, applied)
        }
    }

    /** The file loads anew for the subtitle: the toast that names it waits for the picture and stays to be read. */
    @Test
    fun aDownloadedSubtitleIsNamedOnceTheVideoPlaysWithIt() = playerTest {
        searchable()
        val before = Track(1, TrackKind.SUBTITLE, "German", "de", "subrip", selected = true, external = true)
        val downloaded = Track(2, TrackKind.SUBTITLE, "English SDH", "en", "subrip", selected = true, external = true)
        engineState { it.copy(loadId = 1, tracks = listOf(before), playbackRestarts = 1) }
        session.searchHits = listOf(SubtitleSearchHit("k1", "Movie.2024.WEB-DL-GRP", null))
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        dispatch(PlayerCommand.DownloadSubtitle("k1"))
        assertNull(state.menu)
        assertNull(state.osd, "the subtitle shown before, downloaded too, is another one")

        engineState { it.copy(loadId = 2, loaded = false, tracks = emptyList(), playbackRestarts = 0) }
        advance(40.seconds)
        assertNull(state.osd, "a slow server: nothing to say while it loads")
        engineState { it.copy(loaded = true, tracks = listOf(before.copy(selected = false), downloaded)) }
        assertNull(state.osd, "no picture yet")
        engineState { it.copy(playbackRestarts = 1, buffering = true) }
        assertNull(state.osd, "still buffering")
        engineState { it.copy(buffering = false) }
        val said = assertNotNull(state.osd)
        assertEquals("Subtitles on: English SDH · Movie.2024.WEB-DL-GRP", said.filterNot { it in ISOLATES })
        assertEquals(OsdIcon.SUBTITLES, state.osdIcon)
        advance(3.seconds)
        assertEquals(said, state.osd, "long enough to read")
        advance(2.seconds)
        assertNull(state.osd)
    }

    /** One the server burns into a transcode is no track of the engine's: the toast says that it is there. */
    @Test
    fun aSubtitleTheEngineListsNoTrackForIsStillConfirmed() = playerTest {
        searchable()
        session.searchHits = listOf(SubtitleSearchHit("k1", "a.srt", null))
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        dispatch(PlayerCommand.DownloadSubtitle("k1"))
        engineState { it.copy(loadId = it.loadId + 1, playbackRestarts = 1) }
        assertNull(state.osd)
        advance(10.seconds)
        assertEquals(T.videoControls.subtitleDownloaded, state.osd)
    }

    /** A slow device lists the subtitle's file seconds after the picture is back: it is named all the same. */
    @Test
    fun aSubtitleListedLateIsStillNamed() = playerTest {
        searchable()
        session.searchHits = listOf(SubtitleSearchHit("k1", "Movie.2024.WEB-DL-GRP", null))
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        dispatch(PlayerCommand.DownloadSubtitle("k1"))
        engineState { it.copy(loadId = it.loadId + 1, playbackRestarts = 1) }
        advance(8.seconds)
        assertNull(state.osd, "nothing to name yet")
        engineState { it.copy(tracks = listOf(Track(2, TrackKind.SUBTITLE, "English SDH", "en", "subrip", selected = true, external = true))) }
        assertEquals("Subtitles on: English SDH · Movie.2024.WEB-DL-GRP", state.osd?.filterNot { it in ISOLATES })
    }

    /** The next episode under the open page searches for itself; with the page closed the old results go. */
    @Test
    fun anotherItemLeavesNoResultsOfTheOneBefore() = playerTest {
        searchable()
        sessionInfo { it.copy(item = testMediaItem("e1", MediaKind.EPISODE, "srv")) }
        session.searchHits = listOf(SubtitleSearchHit("a", "One.srt", null))
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        session.searchHits = listOf(SubtitleSearchHit("b", "Two.srt", null))
        sessionInfo { it.copy(item = testMediaItem("e2", MediaKind.EPISODE, "srv")) }
        assertEquals(listOf("b"), state.subtitleSearch?.results?.map { it.key })

        dispatch(PlayerCommand.CloseMenu)
        sessionInfo { it.copy(item = testMediaItem("e3", MediaKind.EPISODE, "srv")) }
        assertEquals(emptyList(), state.subtitleSearch?.results)
        assertEquals(2, session.actions.count { it.startsWith("search") }, "nobody looks at it: nothing searches")
    }

    /** A download still on its way as another item opens says nothing about that one and leaves its page open. */
    @Test
    fun aDownloadForTheItemBeforeLeavesTheNextOnesPageAlone() = playerTest {
        searchable()
        sessionInfo { it.copy(item = testMediaItem("e1", MediaKind.EPISODE, "srv")) }
        session.searchHits = listOf(SubtitleSearchHit("a", "One.srt", null))
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        val answer = CompletableDeferred<Unit>()
        session.downloads = { answer.await() }
        dispatch(PlayerCommand.DownloadSubtitle("a"))
        assertEquals("a", state.subtitleSearch?.downloading)
        sessionInfo { it.copy(item = testMediaItem("e2", MediaKind.EPISODE, "srv")) }
        assertNull(state.subtitleSearch?.downloading)
        answer.complete(Unit)
        advance(Duration.ZERO)
        assertEquals(PlayerMenu.SUBTITLE_SEARCH, state.menu)
        assertNull(state.osd)
        assertNull(state.subtitleSearch?.message)
    }

    @Test
    fun `a slow earlier search cannot break downloading a result of the later one`() = playerTest {
        searchable()
        session.hold = true
        dispatch(PlayerCommand.OpenMenu(PlayerMenu.SUBTITLE_SEARCH))
        dispatch(PlayerCommand.SearchSubtitles("fr", null))
        assertEquals(2, session.heldSearches.size)
        session.heldSearches[1].complete(listOf(SubtitleSearchHit("b", "Movie.fr.srt", null)))
        advance(Duration.ZERO)
        session.heldSearches[0].complete(listOf(SubtitleSearchHit("a", "Movie.en.srt", null)))
        advance(Duration.ZERO)
        assertEquals(listOf("b"), state.subtitleSearch?.results?.map { it.key })

        dispatch(PlayerCommand.DownloadSubtitle("b"))
        assertNull(state.menu, "the later search's subtitle downloads and shows")
        engineState { it.copy(loadId = it.loadId + 1, playbackRestarts = 1) }
        advance(10.seconds)
        assertEquals(T.videoControls.subtitleDownloaded, state.osd)
    }
}
