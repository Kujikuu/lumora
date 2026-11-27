package com.iptvcinema.tv.core.metadata

import org.junit.Assert.assertEquals
import org.junit.Test

class TitleCleanerTest {
    private fun check(raw: String, title: String, year: Int?) {
        assertEquals(raw, CleanTitle(title, year), TitleCleaner.clean(raw, currentYear = 2026))
    }

    @Test
    fun `strips language tags quality labels and the year`() {
        check("AR | The Batman (2022) 4K", "The Batman", 2022)
        check("[EN] Dune - 2021 FHD", "Dune", 2021)
        check("EN: Oppenheimer 2023 HEVC", "Oppenheimer", 2023)
        check("|AR| Inception (2010) [MULTI-SUB]", "Inception", 2010)
        check("Top Gun Maverick 2022 1080p WEB-DL", "Top Gun Maverick", 2022)
    }

    @Test
    fun `keeps years that are part of the name`() {
        check("Blade Runner 2049 (2017)", "Blade Runner 2049", 2017)
        check("1917 (2019)", "1917", 2019)
        check("Blade Runner 2049", "Blade Runner 2049", null)
        check("1917", "1917", null)
    }

    @Test
    fun `keeps a title word before a colon`() {
        check("Thor: Ragnarok (2017)", "Thor: Ragnarok", 2017)
        check("EN: Thor: Ragnarok", "Thor: Ragnarok", null)
    }

    @Test
    fun `keeps Arabic titles intact`() {
        check("AR | الفيل الأزرق 2 (2019)", "الفيل الأزرق 2", 2019)
        check("كيرة والجن", "كيرة والجن", null)
    }

    @Test
    fun `drops Arabic dubbed and subtitled tags`() {
        check("المينيون والوحوش - مدبلج", "المينيون والوحوش", null)
        check("سجين 9 مدبلج", "سجين 9", null)
        check("معوز - مدبلج", "معوز", null)
        check("Inception (2010) مترجم", "Inception", 2010)
        check("أختان غير شقيقتين -مدبلج", "أختان غير شقيقتين", null)
        check("كونغ فو باندا (مدبلج للعربية)", "كونغ فو باندا", null)
        check("Ratatouille مدبــلج", "Ratatouille", null)
    }

    @Test
    fun `splits a two-script name into a title and an alternate`() {
        assertEquals(CleanTitle("Qafla", null, "قفلة"), TitleCleaner.clean("Qafla/ قفلة", currentYear = 2026))
        assertEquals(CleanTitle("The Batman", 2022, "باتمان"), TitleCleaner.clean("باتمان / The Batman (2022)", currentYear = 2026))
        // Same script on both sides is not a translation pair.
        assertEquals(CleanTitle("AC/DC Live", null, null), TitleCleaner.clean("AC/DC Live", currentYear = 2026))
    }

    @Test
    fun `prefers a known year from the catalog`() {
        assertEquals(CleanTitle("Dune", 2021), TitleCleaner.clean("Dune FHD", knownYear = 2021))
    }

    @Test
    fun `falls back to the raw title when cleaning leaves nothing`() {
        assertEquals("4K", TitleCleaner.clean("4K").title)
    }
}
