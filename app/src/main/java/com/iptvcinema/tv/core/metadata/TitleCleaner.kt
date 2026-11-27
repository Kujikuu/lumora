package com.iptvcinema.tv.core.metadata

import java.time.Year

/**
 * A provider title cut down to what TMDB can search for. [altTitle] is another name for the same
 * title, such as the Arabic half of "Qafla / قفلة"; the server tries it when [title] misses.
 */
data class CleanTitle(val title: String, val year: Int?, val altTitle: String? = null)

/**
 * Provider titles carry language tags, quality labels and years in many shapes, such as
 * `AR | The Batman (2022) 4K` or `[EN] Dune - 2021 FHD`. TMDB search needs just the name, with
 * the year passed separately.
 */
object TitleCleaner {
    private const val MIN_YEAR = 1900
    private const val TATWEEL = "\u0640"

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

    // "مدبلج" (dubbed) and "مترجم" (subtitled) tags, with an optional "للعربية"/"عربي" after them.
    private val arabicTags = Regex("""[\s\-–(\[]*(?:مدبلج|مترجم)ة?(?:\s+(?:للعربية|بالعربية|عربي))?[)\]]?""")
    private val arabicScript = Regex("""[\u0600-\u06FF]""")
    private val latinLetter = Regex("""[A-Za-z]""")
    private val bilingualSeparator = Regex("""\s*/\s*""")
    private val spaces = Regex("""\s+""")

    fun clean(raw: String, knownYear: Int? = null, currentYear: Int = Year.now().value): CleanTitle {
        val maxYear = currentYear + 2
        fun Int.asYear(): Int? = takeIf { it in MIN_YEAR..maxYear }

        var text = raw.trim()
        repeat(2) { text = text.replace(leadingTag, "") }

        // Tatweel (ـ) only stretches letters, as in "مدبــلج"; it is never part of the name.
        text = text.replace(TATWEEL, "").replace(arabicTags, " ")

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

        val (main, alt) = splitBilingual(text)
        return CleanTitle(
            title = main.ifBlank { raw.trim() },
            year = knownYear?.asYear() ?: bracketYear ?: trailingYear,
            altTitle = alt,
        )
    }

    /**
     * "Qafla / قفلة" names one title in two scripts. The Latin half goes first (TMDB's English
     * data is the fullest) and the Arabic half becomes the alternate.
     */
    private fun splitBilingual(text: String): Pair<String, String?> {
        val parts = text.split(bilingualSeparator).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size != 2) return text to null
        val (first, second) = parts
        fun String.isArabic() = arabicScript.containsMatchIn(this) && !latinLetter.containsMatchIn(this)
        fun String.isLatin() = latinLetter.containsMatchIn(this) && !arabicScript.containsMatchIn(this)
        return when {
            first.isLatin() && second.isArabic() -> first to second
            first.isArabic() && second.isLatin() -> second to first
            else -> text to null
        }
    }
}
