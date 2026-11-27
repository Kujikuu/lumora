package com.iptvcinema.tv.core.xtream

import com.iptvcinema.tv.core.model.XtreamCredentials
import com.iptvcinema.tv.core.network.MaybeGzip
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeToSequence
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The sync decodes the big Xtream lists straight from a file with decodeToSequence. These tests
 * run that same path on provider-shaped JSON, with the app's Json settings.
 */
class XtreamStreamingDecodeTest {
    // Same settings as SupabaseModule.provideJson(), which Retrofit used before.
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }
    private val credentials = XtreamCredentials(
        serverUrl = "http://panel.example",
        username = "user",
        password = "pass",
        accountName = "test",
    )

    private fun vodItem(id: Int, extra: String = "") =
        """{"num":$id,"name":"Movie $id","stream_type":"movie","stream_id":$id,"stream_icon":"http://img/$id.jpg",""" +
            """"rating":"7.1","added":"1700000000","category_id":"5","container_extension":"mkv",""" +
            """"backdrop_path":["http://img/b$id.jpg"],"unknown_field":{"nested":true}$extra}"""

    private fun decodeMovies(bytes: ByteArray) =
        MaybeGzip.wrap(bytes.inputStream()).use { input ->
            XtreamNormalizer.normalizeVodStreams(
                sourceId = "src",
                credentials = credentials,
                serverUrl = "http://panel.example",
                dtos = json.decodeToSequence(input, XtreamVodStreamDto.serializer(), DecodeSequenceMode.ARRAY_WRAPPED),
                categoryNames = mapOf("vod_5" to "Action"),
            )
        }

    @Test
    fun `decodes a large provider array item by item`() {
        val body = (1..5_000).joinToString(prefix = "[", postfix = "]", separator = ",") { vodItem(it) }

        val movies = decodeMovies(body.toByteArray())

        assertEquals(5_000, movies.size)
        assertEquals("Movie 1", movies.first().title)
        assertEquals("http://img/b1.jpg", movies.first().backdropUrl)
        assertEquals(4_999, movies.last().sortOrder)
    }

    @Test
    fun `matches the list normalizer exactly`() {
        val body = "[${vodItem(1)},${vodItem(2, ""","tmdb":"550"""")}]"
        val fromList = XtreamNormalizer.normalizeVodStreams(
            sourceId = "src",
            credentials = credentials,
            serverUrl = "http://panel.example",
            dtos = json.decodeFromString<List<XtreamVodStreamDto>>(body),
            categoryNames = mapOf("vod_5" to "Action"),
        )

        assertEquals(fromList, decodeMovies(body.toByteArray()))
        assertEquals(550, decodeMovies(body.toByteArray())[1].tmdbId)
    }

    @Test
    fun `skips items without an id and tolerates string or number fields`() {
        val body = """[{"name":"No id"},{"stream_id":"9","name":"String id","num":"3","category_id":5}]"""

        val movies = decodeMovies(body.toByteArray())

        assertEquals(listOf("9"), movies.map { it.id })
    }

    @Test
    fun `reads a gzip response and an empty array`() {
        val body = "[${vodItem(7)}]".toByteArray()
        val zipped = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(body) } }.toByteArray()

        assertEquals(listOf("7"), decodeMovies(zipped).map { it.id })
        assertEquals(0, decodeMovies("[]".toByteArray()).size)
    }

    @Test
    fun `series and live lists use the same path`() {
        val series = MaybeGzip.wrap("""[{"series_id":11,"name":"Dark","cover":"http://c"}]""".byteInputStream()).use {
            XtreamNormalizer.normalizeSeries(
                "src",
                json.decodeToSequence(it, XtreamSeriesDto.serializer(), DecodeSequenceMode.ARRAY_WRAPPED),
                emptyMap(),
            )
        }
        val live = MaybeGzip.wrap("""[{"stream_id":3,"name":"News","epg_channel_id":"news.hd"}]""".byteInputStream()).use {
            XtreamNormalizer.normalizeLiveStreams(
                "src",
                credentials,
                "http://panel.example",
                json.decodeToSequence(it, XtreamLiveStreamDto.serializer(), DecodeSequenceMode.ARRAY_WRAPPED),
                emptyMap(),
            )
        }

        assertEquals("Dark", series.single().title)
        assertEquals("News", live.single().name)
    }
}
