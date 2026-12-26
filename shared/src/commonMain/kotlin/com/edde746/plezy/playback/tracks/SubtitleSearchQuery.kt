package com.edde746.plezy.playback.tracks

import com.edde746.plezy.model.SubtitleAccessibilityPreference
import com.edde746.plezy.model.normalizeSearchText
import com.edde746.plezy.plex.PlexSubtitleSearchResult
import kotlinx.coroutines.CancellationException

/**
 * The text of a subtitle search: a title, or what OpenSubtitles shows for one subtitle, which is its release name, its
 * file name or the link to its page.
 *
 * @property language the subtitle's language as a link names it (OpenSubtitles' code); null when none does.
 */
internal class SubtitleSearchQuery private constructor(name: String, val language: String? = null, sdhTag: Boolean = false) {
    /** The text for the server's title search; null has the server match the item by its ids. */
    val title: String? = name.ifEmpty { null }

    private val name = comparable(name)
    private val words = this.name.split(' ').filter { it.isNotEmpty() }.toSet()
    private val wantsSdh = sdhTag || "sdh" in words

    /** The account's [preference], unless the text itself asks for SDH ("dune part two sdh", `…-HI.srt`). */
    fun accessibility(preference: SubtitleAccessibilityPreference?): SubtitleAccessibilityPreference = when {
        wantsSdh && preference != SubtitleAccessibilityPreference.ONLY_SDH -> SubtitleAccessibilityPreference.PREFER_SDH
        else -> preference ?: SubtitleAccessibilityPreference.PREFER_NON_SDH
    }

    /**
     * What the server's [search] has for the text. A title search doesn't reliably lead to one release: it can miss a
     * subtitle that is among those the server finds by the item's ids, so a name it didn't turn up is looked for there
     * too. Text about something else entirely finds nothing.
     */
    suspend fun searchWith(search: suspend (title: String?) -> List<PlexSubtitleSearchResult>): List<PlexSubtitleSearchResult> {
        val found = search(title)
        if (title == null) return found
        if (found.any(::isNamed)) return exactFirst(found)
        val ofItem = try {
            search(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (found.isEmpty()) throw e
            return found
        }
        return when {
            found.isNotEmpty() -> ofItem.filter(::isNamed) + exactFirst(found)
            ofItem.any { sharedWords(it) >= RELATED_SHARE } -> ofItem.sortedByDescending(::closeness)
            else -> emptyList()
        }
    }

    /** [result] is what the text names, down to the SDH tag. */
    private fun isNamed(result: PlexSubtitleSearchResult): Boolean = sharedWords(result) == 1.0 && (result.hearingImpaired || !wantsSdh)

    private fun isExact(result: PlexSubtitleSearchResult): Boolean = comparable(result.title) == name

    /** The share of the text's words that [result]'s name has. */
    private fun sharedWords(result: PlexSubtitleSearchResult): Double {
        if (words.isEmpty()) return 0.0
        val named = comparable(result.title).split(' ').toSet()
        return words.count { it in named }.toDouble() / words.size
    }

    /** The exact name, then a match by the file's hash, then the most similar names. */
    private fun closeness(result: PlexSubtitleSearchResult): Double = when {
        isExact(result) -> 2.0
        result.perfectMatch -> 1.0
        else -> sharedWords(result)
    }

    /** Beside the exact name, the server's order stays: it knows SDH handling, downloads and file hashes. */
    private fun exactFirst(results: List<PlexSubtitleSearchResult>): List<PlexSubtitleSearchResult> = results.sortedByDescending(::isExact)

    companion object {
        private val LINK = Regex("""opensubtitles\.(?:com|org)/\S*""", RegexOption.IGNORE_CASE)

        /** The id before a release name in a link: six digits and up, so that `1917` or `10000 BC` stays whole. */
        private val LINK_ID = Regex("""^\d{6,}(?:-|$)""")

        private val SUBTITLE_EXTENSION = Regex("""\.(?:srt|ass|ssa|vtt|sub|smi)$""", RegexOption.IGNORE_CASE)

        /** An SDH tag ending a name. The short ones count in capitals only: `.hi` is also how file names say Hindi. */
        private val SDH_TAG = Regex("""(?:^|[\s._\-(\[]+)(?:[Ss][Dd][Hh]|HI|CC)[)\]]*$""")

        /**
         * The share of its words a text about the playing item has in common with one of the item's subtitles: low, as
         * text copied off a page brings words along that no release name has.
         */
        private const val RELATED_SHARE = 1.0 / 3

        fun parse(text: String): SubtitleSearchQuery {
            LINK.find(text)?.let { return ofLink(it.value) }
            val name = text.trim().replace(SUBTITLE_EXTENSION, "")
            return SubtitleSearchQuery(name.replace(SDH_TAG, ""), sdhTag = SDH_TAG.containsMatchIn(name))
        }

        /**
         * Reads the address only, as both sites put a bot check before the page:
         * - `opensubtitles.com/en/subtitles/9985693-dune-part-two-2024-1080p-…` names the release; its id may be missing.
         * - `opensubtitles.org/en/subtitles/9985693/dune-part-two-en` names the title and the subtitle's language.
         * - Any other address (`…/subtitles/legacy/9985693`, a film's page) names no subtitle.
         */
        private fun ofLink(link: String): SubtitleSearchQuery {
            val path = link.lowercase().split('/', '?', '#')
            val subtitle = path.dropWhile { it != "subtitles" }.drop(1)
            if (path.first().endsWith(".com")) {
                val release = subtitle.firstOrNull().orEmpty().replace(LINK_ID, "")
                return SubtitleSearchQuery(if (release == "legacy") "" else normalizeSearchText(release))
            }
            val words = subtitle.getOrNull(1).orEmpty().split('-')
            return SubtitleSearchQuery(words.dropLast(1).joinToString(" "), language = words.last().takeIf { words.size > 1 })
        }

        private fun comparable(name: String?): String =
            normalizeSearchText(name?.replace(SUBTITLE_EXTENSION, "")?.replace(SDH_TAG, ""))
    }
}
