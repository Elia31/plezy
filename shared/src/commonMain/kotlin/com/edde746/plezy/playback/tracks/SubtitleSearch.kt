package com.edde746.plezy.playback.tracks

import com.edde746.plezy.backend.MediaServerHttpException
import com.edde746.plezy.log.Log
import com.edde746.plezy.model.MediaSourceInfo
import com.edde746.plezy.model.MediaSubtitleTrack
import com.edde746.plezy.playback.session.SubtitleDownloadOutcome
import com.edde746.plezy.plex.PlexClient
import com.edde746.plezy.plex.PlexSubtitleSearchResult
import com.edde746.plezy.plex.downloadSubtitle
import com.edde746.plezy.plex.getActivities
import com.edde746.plezy.plex.getVideoPlaybackData
import com.edde746.plezy.plex.listSubtitles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The external row of [tracks] that is none of [existingSourceIds]: a subtitle the server just downloaded. Of several the
 * one of [sourceKey], the search result's; one of another source is another download's.
 */
fun findNewExternalSubtitleTrack(tracks: List<MediaSubtitleTrack>, existingSourceIds: Set<Int>, sourceKey: String? = null): MediaSubtitleTrack? {
    val new = tracks.filter { it.isExternal && it.id !in existingSourceIds }
    return new.firstOrNull { it.sourceKey == sourceKey } ?: new.firstOrNull { it.sourceKey == null || sourceKey == null }
}

/** How a switch of the playing source's subtitle ended. */
enum class SourceSwitchOutcome { APPLIED, UNCHANGED, BUSY, SUPERSEDED, UNAVAILABLE, FAILED }

/** A downloaded subtitle counts as applied when the switch applied it or found it already selected. */
fun subtitleDownloadOutcomeFor(outcome: SourceSwitchOutcome): SubtitleDownloadOutcome = when (outcome) {
    SourceSwitchOutcome.APPLIED, SourceSwitchOutcome.UNCHANGED -> SubtitleDownloadOutcome.APPLIED
    SourceSwitchOutcome.BUSY,
    SourceSwitchOutcome.SUPERSEDED,
    SourceSwitchOutcome.UNAVAILABLE,
    SourceSwitchOutcome.FAILED,
    -> SubtitleDownloadOutcome.NOT_APPLIED
}

/** Thrown when the server refuses a subtitle download or can't get the subtitle: [status] is its provider's answer. */
class SubtitleDownloadException(message: String, val status: Int? = null) : Exception(message)

/**
 * Downloads a Plex subtitle search result to item [ratingKey] and switches playback to it. The server's download is
 * asynchronous: its stream shows up in the item's metadata seconds later, so the item's subtitles are read again and
 * again ([pollInterval]) until a new external row appears or [pollTimeout] passes: longer than the 90 s a server gives a
 * slow provider before it fails the download itself. A failed one leaves no trace on the item, so the wait ends as soon
 * as the server is known to be done with the download ([PlexClient.endedSubtitleDownload], or its list of activities)
 * and has no row to show for it.
 */
class PlexSubtitleDownloader(
    private val client: PlexClient,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val pollInterval: Duration = 2.seconds,
    private val pollTimeout: Duration = 100.seconds,
) {
    /**
     * Downloads [result] ([searchLanguage] when the result names no language, `srt` when it names no codec), waits
     * for the new row beside [existingSourceIds] (the rows the playing file listed; [playing] is the version and
     * [position] the part whose rows count), then has [switchToSource] select it. [isCurrent] false (playback moved to
     * another item) ends the wait as [SubtitleDownloadOutcome.NOT_APPLIED]. A refused or failed download throws
     * [SubtitleDownloadException].
     */
    suspend fun downloadAndApply(
        ratingKey: String,
        result: PlexSubtitleSearchResult,
        searchLanguage: String,
        existingSourceIds: Set<Int>,
        playing: () -> MediaSourceInfo?,
        position: () -> Duration?,
        isCurrent: () -> Boolean,
        switchToSource: suspend (sourceStreamId: Int) -> SourceSwitchOutcome,
    ): SubtitleDownloadOutcome {
        val download = client.downloadSubtitle(
            ratingKey,
            key = result.key,
            codec = result.codec ?: "srt",
            language = result.languageCode ?: searchLanguage,
            hearingImpaired = result.hearingImpaired,
            forced = result.forced,
            providerTitle = result.providerTitle ?: "",
        ) ?: throw SubtitleDownloadException("The server refused the subtitle download")

        val deadline = timeSource.markNow() + pollTimeout
        val work = ServerWork(download.activity)
        work.look()
        var downloaded: MediaSubtitleTrack? = null
        var overBefore = false
        while (deadline.hasNotPassedNow()) {
            delay(pollInterval)
            if (!isCurrent()) return SubtitleDownloadOutcome.NOT_APPLIED
            // Asked before the item is read: whatever a finished download left is in that answer.
            work.look()
            val over = work.over
            try {
                val version = playing()
                val index = version?.mediaIndex ?: 0
                val rows = client.listSubtitles(ratingKey, index, version?.mediaSourceId, position()) ?: continue
                if (!isCurrent()) return SubtitleDownloadOutcome.NOT_APPLIED
                val row = findNewExternalSubtitleTrack(rows, existingSourceIds, result.sourceKey)
                    ?: rows.takeIf { over && work.error == null }?.let { settledRow(it, existingSourceIds, result.sourceKey) }
                if (row != null) {
                    // Playback opens with the row it finds in the cache, which this reads anew.
                    val data = client.getVideoPlaybackData(ratingKey, index, version?.mediaSourceId, position = position(), forceRefresh = true)
                    if (!isCurrent()) return SubtitleDownloadOutcome.NOT_APPLIED
                    downloaded = data.mediaInfo?.subtitleTracks?.firstOrNull { it.id == row.id }
                    if (downloaded != null) break
                    continue
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, e) { "Subtitle download poll failed" }
                if (!isCurrent()) return SubtitleDownloadOutcome.NOT_APPLIED
                continue
            }
            // Once more after the end, should the item's row take a moment longer than the activity.
            if (over && overBefore) throw SubtitleDownloadException("The server couldn't get the subtitle (its provider's answer: ${work.error ?: "not told"})", work.error)
            overBefore = over
        }
        if (!isCurrent()) return SubtitleDownloadOutcome.NOT_APPLIED
        val track = downloaded ?: return SubtitleDownloadOutcome.TIMED_OUT
        return subtitleDownloadOutcomeFor(switchToSource(track.id))
    }

    /**
     * The row of a download that is over without an error and shows as no new row of [sourceKey]: one the server had
     * already and left as it is, else the new row whatever source the server tells for it.
     */
    private fun settledRow(rows: List<MediaSubtitleTrack>, existingSourceIds: Set<Int>, sourceKey: String?): MediaSubtitleTrack? =
        rows.firstOrNull { it.isExternal && it.sourceKey != null && it.sourceKey == sourceKey } ?: findNewExternalSubtitleTrack(rows, existingSourceIds)

    /**
     * What the server says of its [activity]. Its event socket tells the end and the error, where it is connected; its
     * list tells the end of an activity it showed before. One never listed was over before the first look, or is one the
     * server doesn't show the account: it counts as over after [UNLISTED_OVER_AFTER]. An old server names none.
     */
    private inner class ServerWork(private val activity: String?) {
        private val since = timeSource.markNow()
        private var listed = false
        private var lists = true
        var over = false
            private set
        val error: Int? get() = client.endedSubtitleDownload.value?.takeIf { it.activity == activity }?.error

        suspend fun look() {
            if (activity == null || over) return
            over = client.endedSubtitleDownload.value?.activity == activity
            if (over || !lists) return
            val runs = try {
                client.getActivities().any { it.uuid == activity }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Refused once is refused for good; anything else may pass.
                if (e is MediaServerHttpException && e.statusCode != null) lists = false
                return
            }
            over = !runs && (listed || since.elapsedNow() >= UNLISTED_OVER_AFTER)
            listed = listed || runs
        }
    }

    private companion object {
        const val TAG = "PlexSubtitleDownloader"

        /** Most downloads that work are done by then. */
        val UNLISTED_OVER_AFTER = 15.seconds
    }
}
