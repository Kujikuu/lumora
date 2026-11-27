package com.iptvcinema.tv.core.epg

import com.iptvcinema.tv.core.database.entity.LocalChannelEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.zip.GZIPOutputStream
import com.iptvcinema.tv.core.database.entity.LocalProgramEntity
import com.iptvcinema.tv.core.network.MaybeGzip
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.kxml2.io.KXmlParser

class XmltvParserTest {
    private val sourceId = "source-1"

    @Test
    fun buildChannelLookup_matchesTvgIdAndNormalizedName() {
        val channels = listOf(
            LocalChannelEntity(
                id = "101",
                sourceId = sourceId,
                name = "News HD",
                streamUrl = "http://example.com/stream",
                logoUrl = null,
                categoryId = "cat1",
                categoryName = "News",
                tvgId = "news.hd",
                channelNumber = 1,
            ),
        )

        val lookup = XmltvParser.buildChannelLookup(channels)

        assertEquals("101", lookup["news.hd"])
        assertEquals("101", lookup["101"])
        assertEquals("101", lookup["newshd"])
    }

    @Test
    fun isProgramInIngestWindow_filtersOutsidePastAndFutureBounds() {
        val nowMs = 1_000_000L
        val pastCutoff = nowMs - EpgRetention.PAST_MS
        val futureCutoff = nowMs + 48L * 60 * 60 * 1000

        assertTrue(
            XmltvParser.isProgramInIngestWindow(
                startMs = nowMs - 60_000,
                endMs = nowMs + 60_000,
                nowMs = nowMs,
            ),
        )
        assertFalse(
            XmltvParser.isProgramInIngestWindow(
                startMs = pastCutoff - 60_000,
                endMs = pastCutoff - 1_000,
                nowMs = nowMs,
            ),
        )
        assertFalse(
            XmltvParser.isProgramInIngestWindow(
                startMs = futureCutoff + 1_000,
                endMs = futureCutoff + 60_000,
                nowMs = nowMs,
            ),
        )
    }

    // ---- Streaming parse ----

    private val kxmlParser = XmltvParser { KXmlParser() }
    private val utc: ZoneId = ZoneOffset.UTC
    private val now = parseUtc("20240101120000")

    private val newsChannel = LocalChannelEntity(
        id = "101",
        sourceId = sourceId,
        name = "News HD",
        streamUrl = "http://example.com/stream",
        logoUrl = null,
        categoryId = "cat1",
        categoryName = "News",
        tvgId = "news.hd",
        channelNumber = 1,
    )

    private fun parseUtc(value: String): Long =
        checkNotNull(XmltvParser.parseXmltvDate(value, ZoneOffset.UTC))

    private fun programme(channel: String, start: String, stop: String, title: String) =
        """<programme channel="$channel" start="$start" stop="$stop"><title lang="en">$title</title><desc>About $title</desc></programme>"""

    private fun xml(vararg programmes: String) =
        """<?xml version="1.0" encoding="UTF-8"?><tv><channel id="news.hd"><display-name>News</display-name></channel>${programmes.joinToString("")}</tv>"""

    private suspend fun parseAll(
        bytes: ByteArray,
        batchSize: Int = XmltvParser.DEFAULT_BATCH_SIZE,
        batches: MutableList<Int> = mutableListOf(),
    ): Pair<List<LocalProgramEntity>, Int> {
        val collected = mutableListOf<LocalProgramEntity>()
        val total = kxmlParser.parse(
            sourceId = sourceId,
            input = MaybeGzip.wrap(bytes.inputStream()),
            channels = listOf(newsChannel),
            nowMs = now,
            batchSize = batchSize,
            deviceZone = utc,
        ) { batch ->
            batches += batch.size
            collected += batch
        }
        return collected to total
    }

    @Test
    fun `parse reads programmes for known channels from a stream`() = runTest {
        val bytes = xml(
            programme("news.hd", "20240101110000 +0000", "20240101120000 +0000", "Morning"),
            programme("unknown.ch", "20240101110000 +0000", "20240101120000 +0000", "Skip me"),
        ).toByteArray()

        val (programs, total) = parseAll(bytes)

        assertEquals(1, total)
        assertEquals("Morning", programs.single().title)
        assertEquals("About Morning", programs.single().description)
        assertEquals("101", programs.single().channelId)
        assertEquals(parseUtc("20240101110000"), programs.single().startEpochMs)
    }

    @Test
    fun `parse hands programmes back in batches`() = runTest {
        val programmes = (0 until 5).map { hour ->
            programme("news.hd", "2024010110${hour}000 +0000", "2024010110${hour + 1}000 +0000", "Show $hour")
        }
        val batches = mutableListOf<Int>()

        val (programs, total) = parseAll(xml(*programmes.toTypedArray()).toByteArray(), batchSize = 2, batches = batches)

        assertEquals(5, total)
        assertEquals(5, programs.size)
        assertEquals(listOf(2, 2, 1), batches)
    }

    @Test
    fun `parse reads gzip input`() = runTest {
        val plain = xml(programme("news.hd", "20240101110000 +0000", "20240101120000 +0000", "Zipped")).toByteArray()
        val zipped = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(plain) } }.toByteArray()

        val (programs, _) = parseAll(zipped)

        assertEquals("Zipped", programs.single().title)
    }

    @Test
    fun `parse drops programmes outside the ingest window`() = runTest {
        val bytes = xml(programme("news.hd", "20240110110000 +0000", "20240110120000 +0000", "Next week")).toByteArray()

        val (programs, total) = parseAll(bytes)

        assertTrue(programs.isEmpty())
        assertEquals(0, total)
    }

    @Test
    fun `parseXmltvDate honours positive and negative offsets`() {
        val utcNoon = parseUtc("20240101120000")

        assertEquals(utcNoon, XmltvParser.parseXmltvDate("20240101140000 +0200", utc))
        assertEquals(utcNoon, XmltvParser.parseXmltvDate("20240101070000 -0500", utc))
        assertEquals(utcNoon, XmltvParser.parseXmltvDate("20240101140000 +02:00", ZoneId.of("America/New_York")))
    }

    @Test
    fun `parseXmltvDate falls back to the device zone without an offset`() {
        val cairo = ZoneId.of("Africa/Cairo")

        assertEquals(
            parseUtc("20240101100000"),
            XmltvParser.parseXmltvDate("20240101120000", cairo),
        )
    }

    @Test
    fun `parseXmltvDate accepts minutes precision and rejects junk`() {
        assertEquals(parseUtc("20240101120000"), XmltvParser.parseXmltvDate("202401011200 +0000", utc))
        assertEquals(null, XmltvParser.parseXmltvDate("not a date", utc))
        assertEquals(null, XmltvParser.parseXmltvDate(null, utc))
        assertEquals(null, XmltvParser.parseXmltvDate("20241399120000", utc))
    }
}
