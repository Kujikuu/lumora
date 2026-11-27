package com.iptvcinema.tv.core.metadata

import java.time.Year

/** A provider title cut down to what TMDB can search for. */
data class CleanTitle(val title: String, val year: Int?)

/**
 * Provider titles carry language tags, quality labels and years in many shapes, such as
 * `AR | The Batman (2022) 4K` or `[EN] Dune - 2021 FHD`. TMDB search needs just the name, with
 * the year passed separately.
 */
object TitleCleaner {
    private const val MIN_YEAR = 1900

    // Upper-case language tags at the start: "AR |", "EN:", "AR -", "[AR]", "(EN)", "|AR|".
    // Upper case only, so "Thor: Ragnarok" keeps its "Thor".
    private val leadingTag = Regex("""^\s*(?:[\[(|]\s*[A-Z]{2,4}\s*[\])|]|[A-Z]{2,3}\s*[|:]|[A-Z]{2,3}\s+-)\s*""")

    // Quality, codec and release labels, matched as whole words.
    private val noiseWords = Regex(
        """(?i)\b(?:4k|uhd|fhd|hd|sd|hdr10\+?|hdr|1080p|720p|2160p|480p|x264|x265|h\.?264|h\.?265|hevc|""" +
            """web-?dl|webrip|bluray|brrip|dvdrip|hdcam|multi[- ]?subs?|multi|dubbed|subbed|""" +
            """vostfr|imax|remastered|extended|uncut)\b""",
    )
    private val bracketedYear = Regex("""[\[(]\s*((?:19|20)\d{2})\s*[\])]""")
    private val bracketed = Regex("""[\[(][^\])]*[\])]""")
    private val suffixYear = Regex("""[\s\-]+((?:19|20)\d{2})\s*$""")
    private val separators = Regex("""[|_]+""")
    private val spaces = Regex("""\s+""")

    fun clean(raw: String, knownYear: Int? = null, currentYear: Int = Year.now().value): CleanTitle {
        val maxYear = currentYear + 2
        fun Int.asYear(): Int? = takeIf { it in MIN_YEAR..maxYear }

        var text = raw.trim()
        repeat(2) { text = text.replace(leadingTag, "") }

        val bracketYear = bracketedYear.find(text)?.groupValues?.get(1)?.toInt()?.asYear()
        if (bracketYear != null) text = text.replace(bracketedYear, " ")
        text = text.replace(bracketed, " ")
        text = text.replace(noiseWords, " ")
        text = text.replace(separators, " ").replace(spaces, " ").trim()

        // A bare trailing year counts only when no bracketed one was found and it is a real
        // release year, so "Blade Runner 2049" keeps its 2049.
        var trailingYear: Int? = null
        if (bracketYear == null) {
            suffixYear.find(text)?.let { match ->
                val year = match.groupValues[1].toInt().asYear()
                if (year != null && match.range.first > 0) {
                    trailingYear = year
                    text = text.removeRange(match.range)
                }
            }
        }
        text = text.replace(spaces, " ").trim().trimEnd('-', ':', '.', ',').trim()

        return CleanTitle(
            title = text.ifBlank { raw.trim() },
            year = knownYear?.asYear() ?: bracketYear ?: trailingYear,
        )
    }
}
