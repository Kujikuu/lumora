package com.iptvcinema.tv.core.metadata

import com.iptvcinema.tv.core.database.entity.MediaMetadataEntity
import com.iptvcinema.tv.core.xtream.XtreamNormalizer
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetadataPolicyTest {
    private val now = MetadataPolicy.MISS_RULES_CHANGED_AT_MS + 30L * 24 * 60 * 60 * 1000

    private fun cached(matched: Boolean, ageMs: Long, language: String = "ar") = MediaMetadataEntity(
        sourceId = "s",
        contentType = MediaMetadataEntity.TYPE_MOVIE,
        contentId = "1",
        language = language,
        matched = matched,
        tmdbId = if (matched) 1 else null,
        overview = null,
        posterUrl = null,
        backdropUrl = null,
        voteAverage = null,
        releaseYear = null,
        runtimeMinutes = null,
        genres = null,
        cast = null,
        trailerKey = null,
        fetchedAtMs = now - ageMs,
    )

    @Test
    fun `looks up titles never seen or in another language`() {
        assertTrue(MetadataPolicy.needsLookup(null, "ar", now))
        assertTrue(MetadataPolicy.needsLookup(cached(matched = true, ageMs = 0, language = "en"), "ar", now))
    }

    @Test
    fun `hits stay fresh for 30 days and misses for 7`() {
        val day = 24L * 60 * 60 * 1000
        assertFalse(MetadataPolicy.needsLookup(cached(matched = true, ageMs = 29 * day), "ar", now))
        assertTrue(MetadataPolicy.needsLookup(cached(matched = true, ageMs = 31 * day), "ar", now))
        assertFalse(MetadataPolicy.needsLookup(cached(matched = false, ageMs = 6 * day), "ar", now))
        assertTrue(MetadataPolicy.needsLookup(cached(matched = false, ageMs = 8 * day), "ar", now))
    }

    @Test
    fun `misses saved before the Arabic search fix are retried once`() {
        val old = cached(matched = false, ageMs = 0).copy(fetchedAtMs = MetadataPolicy.MISS_RULES_CHANGED_AT_MS - 1)
        val fresh = cached(matched = false, ageMs = 0).copy(fetchedAtMs = MetadataPolicy.MISS_RULES_CHANGED_AT_MS + 1)

        assertTrue(MetadataPolicy.needsLookup(old, "ar", MetadataPolicy.MISS_RULES_CHANGED_AT_MS + 10))
        assertFalse(MetadataPolicy.needsLookup(fresh, "ar", MetadataPolicy.MISS_RULES_CHANGED_AT_MS + 10))
    }

    @Test
    fun `result becomes a row with TV sized image urls`() {
        val row = MetadataPolicy.toEntity(
            sourceId = "s",
            contentType = MediaMetadataEntity.TYPE_MOVIE,
            contentId = "42",
            language = "ar",
            result = TmdbLookupResult(
                index = 0,
                matched = true,
                tmdbId = 438631,
                overview = "  Plot  ",
                posterPath = "/p.jpg",
                backdropPath = "/b.jpg",
                runtime = 0,
                genres = listOf("Drama", " "),
                cast = (1..12).map { TmdbCast(name = "Actor $it") },
                trailerKey = "abc",
            ),
            nowMs = now,
        )

        assertTrue(row.matched)
        assertEquals("Plot", row.overview)
        assertEquals("https://image.tmdb.org/t/p/w500/p.jpg", row.posterUrl)
        assertEquals("https://image.tmdb.org/t/p/w1280/b.jpg", row.backdropUrl)
        assertNull(row.runtimeMinutes)
        assertEquals("Drama", row.genres)
        assertEquals(10, row.cast.orEmpty().split(", ").size)
        assertEquals(now, row.fetchedAtMs)
    }

    @Test
    fun `a miss is stored as unmatched`() {
        val row = MetadataPolicy.toEntity(
            "s", MediaMetadataEntity.TYPE_SERIES, "7", "en",
            TmdbLookupResult(index = 0, matched = false),
            now,
        )

        assertFalse(row.matched)
        assertNull(row.posterUrl)
    }

    @Test
    fun `xtream tmdb id is read from either field and junk is ignored`() {
        assertEquals(550, XtreamNormalizer.parseTmdbId(JsonPrimitive("550"), null))
        assertEquals(550, XtreamNormalizer.parseTmdbId(null, JsonPrimitive(550)))
        assertEquals(550, XtreamNormalizer.parseTmdbId(JsonPrimitive(""), JsonPrimitive("550")))
        assertNull(XtreamNormalizer.parseTmdbId(JsonPrimitive("0"), JsonPrimitive("abc")))
        assertNull(XtreamNormalizer.parseTmdbId(null, null))
    }
}
