package com.edde746.plezy.playback.tracks

import com.edde746.plezy.model.MediaSourceInfo
import com.edde746.plezy.model.MediaSubtitleTrack
import com.edde746.plezy.playback.session.SubtitleDownloadOutcome
import com.edde746.plezy.plex.EndedSubtitleDownload
import com.edde746.plezy.plex.PlexClient
import com.edde746.plezy.plex.PlexSubtitleSearchResult
import com.edde746.plezy.plex.jsonResponse
import com.edde746.plezy.plex.testPlexClient
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SubtitleSearchTest {
    @Test
    fun `the new external row ignores embedded and known rows`() {
        val embedded = MediaSubtitleTrack(id = 1, selected = false, forced = false)
        val existing = MediaSubtitleTrack(id = 2, external = true, selected = false, forced = false)
        val downloaded = MediaSubtitleTrack(id = 3, external = true, selected = false, forced = false)
        assertEquals(downloaded, findNewExternalSubtitleTrack(listOf(embedded, existing, downloaded), setOf(1, 2)))
    }

    @Test
    fun `a download onto the already selected source counts as applied`() {
        assertEquals(SubtitleDownloadOutcome.APPLIED, subtitleDownloadOutcomeFor(SourceSwitchOutcome.UNCHANGED))
        assertEquals(SubtitleDownloadOutcome.APPLIED, subtitleDownloadOutcomeFor(SourceSwitchOutcome.APPLIED))
        assertEquals(SubtitleDownloadOutcome.NOT_APPLIED, subtitleDownloadOutcomeFor(SourceSwitchOutcome.BUSY))
    }

    private val result = PlexSubtitleSearchResult(id = 1, key = "/sub/7", providerTitle = "OpenSubtitles", hearingImpaired = true)

    private fun metadata(withDownload: Boolean): String {
        val downloaded = if (withDownload) """,{"streamType":3,"id":403,"codec":"srt","languageCode":"fra","key":"/library/streams/403","external":true}""" else ""
        return """{"MediaContainer":{"Metadata":[{"ratingKey":"42","Media":[{"id":7,"container":"mkv","Part":[{"id":99,"key":"/library/parts/99/file.mkv","Stream":[
            {"streamType":1,"id":300,"codec":"h264"},
            {"streamType":3,"id":401,"index":1,"codec":"ass","languageCode":"eng"}$downloaded]}]}]}]}}"""
    }

    @Test
    fun `a download polls every 2 s until the new row appears then switches to it`() = runTest {
        val requests = mutableListOf<HttpRequestData>()
        var polls = 0
        val client = testPlexClient({ request ->
            requests += request
            if (request.method == HttpMethod.Put) {
                jsonResponse("", 200)
            } else {
                // Playback's own read of the item checks its files; the polls don't wait for that.
                if (request.url.parameters["checkFiles"] == null) polls++
                jsonResponse(metadata(withDownload = polls >= 3))
            }
        })
        val switched = mutableListOf<Int>()
        val outcome = PlexSubtitleDownloader(client, testScheduler.timeSource).downloadAndApply(
            ratingKey = "42",
            result = result,
            searchLanguage = "fr",
            existingSourceIds = setOf(401),
            playing = { null },
            position = { null },
            isCurrent = { true },
            switchToSource = { switched += it; SourceSwitchOutcome.APPLIED },
        )
        assertEquals(SubtitleDownloadOutcome.APPLIED, outcome)
        assertEquals(listOf(403), switched)
        assertEquals(3, polls)
        assertEquals(6_000L, testScheduler.currentTime)
        assertEquals("1", requests.last().url.parameters["checkFiles"], "playback's row in the cache has the subtitle then")
        assertEquals("1", requests[1].url.parameters["asyncRefreshLocalMediaAgent"], "a poll waits for no disk")
        val put = requests.first()
        assertEquals("/library/metadata/42/subtitles", put.url.encodedPath)
        assertEquals("srt", put.url.parameters["codec"])
        assertEquals("fr", put.url.parameters["language"])
        assertEquals("1", put.url.parameters["hearingImpaired"])
        assertEquals("OpenSubtitles", put.url.parameters["providerTitle"])
    }

    @Test
    fun `a row that never appears times out after 100 s`() = runTest {
        var polls = 0
        val client = testPlexClient({ request ->
            if (request.method == HttpMethod.Put) jsonResponse("", 200) else jsonResponse(metadata(withDownload = false)).also { polls++ }
        })
        val outcome = PlexSubtitleDownloader(client, testScheduler.timeSource).downloadAndApply(
            "42", result, "fr", setOf(401), { null }, { null }, { true }, { error("nothing to switch to") },
        )
        assertEquals(SubtitleDownloadOutcome.TIMED_OUT, outcome)
        assertEquals(50, polls)
    }

    @Test
    fun `playback moving on ends the wait unapplied`() = runTest {
        val client = testPlexClient({ request ->
            if (request.method == HttpMethod.Put) jsonResponse("", 200) else jsonResponse(metadata(withDownload = true))
        })
        val outcome = PlexSubtitleDownloader(client, testScheduler.timeSource).downloadAndApply(
            "42", result, "fr", setOf(401), { null }, { null }, { false }, { error("superseded") },
        )
        assertEquals(SubtitleDownloadOutcome.NOT_APPLIED, outcome)
    }

    @Test
    fun `a refused download throws`() = runTest {
        val client = testPlexClient({ jsonResponse("", 201) })
        assertFailsWith<SubtitleDownloadException> {
            PlexSubtitleDownloader(client, testScheduler.timeSource).downloadAndApply("42", result, "fr", emptySet(), { null }, { null }, { true }, { SourceSwitchOutcome.APPLIED })
        }
    }

    /** A server that lists its activities: [until] says how long the download runs, and [body] what the item holds then. */
    private inner class Server(private val until: Duration, private val time: () -> Duration, private val body: (over: Boolean) -> String) {
        val asked = mutableListOf<HttpRequestData>()
        val client = testPlexClient({ request ->
            asked += request
            val over = time() >= until
            when {
                request.method == HttpMethod.Put -> respond("", HttpStatusCode.OK, headersOf("X-Plex-Activity", "a-1"))
                request.url.encodedPath != "/activities" -> jsonResponse(body(over))
                over -> jsonResponse("""{"MediaContainer":{"size":0}}""")
                else -> jsonResponse("""{"MediaContainer":{"Activity":[{"uuid":"a-1","type":"subtitle.download","title":"Downloading Subtitle"}]}}""")
            }
        })
    }

    private suspend fun TestScope.download(client: PlexClient, result: PlexSubtitleSearchResult = this@SubtitleSearchTest.result, playing: MediaSourceInfo? = null) =
        PlexSubtitleDownloader(client, testScheduler.timeSource)
            .downloadAndApply("42", result, "fr", setOf(401), { playing }, { null }, { true }, { SourceSwitchOutcome.APPLIED })

    @Test
    fun `a slow provider gets the time the server gives it`() = runTest {
        val server = Server(until = 89.seconds, time = { testScheduler.currentTime.milliseconds }) { over -> metadata(withDownload = over) }
        assertEquals(SubtitleDownloadOutcome.APPLIED, download(server.client))
        assertEquals(90.seconds, testScheduler.currentTime.milliseconds)
    }

    @Test
    fun `a download the server ended without a subtitle fails at once`() = runTest {
        val server = Server(until = 1.seconds, time = { testScheduler.currentTime.milliseconds }) { metadata(withDownload = false) }
        val failure = assertFailsWith<SubtitleDownloadException> { download(server.client) }
        assertNull(failure.status, "its list of activities gives no reason")
        assertEquals(4.seconds, testScheduler.currentTime.milliseconds, "the row had a moment more to show up")
    }

    @Test
    fun `the server announcing the end brings the answer of its provider`() = runTest {
        val server = Server(until = Duration.ZERO, time = { testScheduler.currentTime.milliseconds }) { metadata(withDownload = false) }
        backgroundScope.launch {
            delay(100.milliseconds)
            server.client.endedSubtitleDownload.value = EndedSubtitleDownload("a-1", 429)
        }
        assertEquals(429, assertFailsWith<SubtitleDownloadException> { download(server.client) }.status)
        assertEquals(4.seconds, testScheduler.currentTime.milliseconds)
    }

    @Test
    fun `an activity never listed ends the wait only after 15 s`() = runTest {
        // Hidden from the account: the item alone tells.
        val hiding = Server(until = Duration.ZERO, time = { testScheduler.currentTime.milliseconds }) {
            metadata(withDownload = testScheduler.currentTime >= 14_000)
        }
        hiding.client.endedSubtitleDownload.value = EndedSubtitleDownload("another", 500)
        assertEquals(SubtitleDownloadOutcome.APPLIED, download(hiding.client))
        assertEquals(14.seconds, testScheduler.currentTime.milliseconds)

        // Refused before the first look.
        val refusing = Server(until = Duration.ZERO, time = { testScheduler.currentTime.milliseconds }) { metadata(withDownload = false) }
        assertFailsWith<SubtitleDownloadException> { download(refusing.client) }
        assertEquals((14 + 18).seconds, testScheduler.currentTime.milliseconds)
    }

    @Test
    fun `an account refused the list of activities asks for it once`() = runTest {
        var refused = 0
        val client = testPlexClient({ request ->
            when {
                request.method == HttpMethod.Put -> respond("", HttpStatusCode.OK, headersOf("X-Plex-Activity", "a-1"))
                request.url.encodedPath == "/activities" -> jsonResponse("", 403).also { refused++ }
                else -> jsonResponse(metadata(withDownload = testScheduler.currentTime >= 10_000))
            }
        })
        assertEquals(SubtitleDownloadOutcome.APPLIED, download(client))
        assertEquals(1, refused)
    }

    @Test
    fun `a subtitle the server had already is taken as it is`() = runTest {
        fun row(id: Int, source: String) = """{"streamType":3,"id":$id,"codec":"srt","key":"/library/streams/$id","sourceKey":"$source"}"""
        val rows = """{"MediaContainer":{"Metadata":[{"ratingKey":"42","Media":[{"id":7,"Part":[{"id":99,"key":"/library/parts/99/file.mkv","Stream":[${row(400, "/os/1")},${row(401, "/os/7")}]}]}]}]}}"""
        val server = Server(until = 1.seconds, time = { testScheduler.currentTime.milliseconds }) { rows }
        val switched = mutableListOf<Int>()
        val outcome = PlexSubtitleDownloader(server.client, testScheduler.timeSource).downloadAndApply(
            "42", result.copy(sourceKey = "/os/7"), "fr", setOf(400, 401), { null }, { null }, { true }, { switched += it; SourceSwitchOutcome.UNCHANGED },
        )
        assertEquals(SubtitleDownloadOutcome.APPLIED, outcome)
        assertEquals(listOf(401), switched)
    }

    /** The one new row once the server is done without an error is the download's, however the server names its source. */
    @Test
    fun `a row of an unknown source is taken only once the download went through`() = runTest {
        fun body(over: Boolean) = metadata(withDownload = true).replace("\"external\":true", "\"external\":true,\"sourceKey\":\"/other/7\"").also { check(over || "/other/7" in it) }
        val server = Server(until = 5.seconds, time = { testScheduler.currentTime.milliseconds }, body = ::body)
        assertEquals(SubtitleDownloadOutcome.APPLIED, download(server.client, result.copy(sourceKey = "/os/7")))
        assertEquals(6.seconds, testScheduler.currentTime.milliseconds)

        val refusing = Server(until = Duration.ZERO, time = { testScheduler.currentTime.milliseconds }, body = ::body)
        refusing.client.endedSubtitleDownload.value = EndedSubtitleDownload("a-1", 429)
        assertEquals(429, assertFailsWith<SubtitleDownloadException> { download(refusing.client, result.copy(sourceKey = "/os/7")) }.status)
    }

    /** Each version of the film has a row of its own for the subtitle, under an id of its own. */
    @Test
    fun `the row is that of the playing version`() = runTest {
        fun version(id: Int, vararg rows: Int) = """{"id":$id,"Part":[{"id":$id,"key":"/library/parts/$id/file.mkv","Stream":[${
            rows.joinToString(",") { """{"streamType":3,"id":$it,"codec":"srt","key":"/library/streams/$it"}""" }
        }]}]}"""
        val server = Server(until = 3.seconds, time = { testScheduler.currentTime.milliseconds }) { over ->
            val media = if (over) listOf(version(1, 500, 501), version(2, 401, 502)) else listOf(version(1, 500), version(2, 401))
            """{"MediaContainer":{"Metadata":[{"ratingKey":"42","Media":[${media.joinToString(",")}]}]}}"""
        }
        val switched = mutableListOf<Int>()
        val second = MediaSourceInfo(videoUrl = "", audioTracks = emptyList(), subtitleTracks = emptyList(), chapters = emptyList(), mediaSourceId = "2", mediaIndex = 1)
        PlexSubtitleDownloader(server.client, testScheduler.timeSource).downloadAndApply(
            "42", result, "fr", setOf(401), { second }, { null }, { true }, { switched += it; SourceSwitchOutcome.APPLIED },
        )
        assertEquals(listOf(502), switched, "neither the other version's sidecar nor its download")
    }

    @Test
    fun `the row of another download is not taken`() {
        fun row(id: Int, source: String?) = MediaSubtitleTrack(id = id, key = "/library/streams/$id", selected = false, forced = false, sourceKey = source)
        assertEquals(3, findNewExternalSubtitleTrack(listOf(row(1, "/os/7"), row(2, "/os/8"), row(3, "/os/7")), setOf(1), "/os/7")?.id)
        assertNull(findNewExternalSubtitleTrack(listOf(row(2, "/os/8")), emptySet(), "/os/7"))
        assertEquals(4, findNewExternalSubtitleTrack(listOf(row(2, "/os/8"), row(4, null)), emptySet(), "/os/7")?.id, "a server that doesn't tell the source")
        assertEquals(2, findNewExternalSubtitleTrack(listOf(row(2, "/os/8")), emptySet())?.id)
    }
}
