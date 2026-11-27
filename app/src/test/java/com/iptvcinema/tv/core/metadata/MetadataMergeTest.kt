package com.iptvcinema.tv.core.metadata

import com.iptvcinema.tv.core.database.entity.LocalMovieEntity
import com.iptvcinema.tv.core.database.entity.LocalSeriesEntity
import com.iptvcinema.tv.core.database.entity.MediaMetadataEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MetadataMergeTest {
    private val movie = LocalMovieEntity(
        id = "m1",
        sourceId = "s1",
        title = "Dune",
        streamUrl = "http://x/1.mkv",
        posterUrl = "http://provider/poster.jpg",
        backdropUrl = null,
        categoryId = null,
        categoryName = null,
        year = null,
        durationMinutes = null,
        rating = "7",
        plot = null,
        genres = null,
    )

    private fun meta(matched: Boolean = true) = MediaMetadataEntity(
        sourceId = "s1",
        contentType = MediaMetadataEntity.TYPE_MOVIE,
        contentId = "m1",
        language = "en",
        matched = matched,
        tmdbId = 438631,
        overview = "A noble family becomes embroiled in a war.",
        posterUrl = "https://image.tmdb.org/t/p/w500/p.jpg",
        backdropUrl = "https://image.tmdb.org/t/p/w1280/b.jpg",
        voteAverage = 7.8,
        releaseYear = 2021,
        runtimeMinutes = 155,
        genres = "Science Fiction, Adventure",
        cast = "Timothee Chalamet, Zendaya",
        trailerKey = "n9xhJrPXop4",
        fetchedAtMs = 0,
    )

    @Test
    fun `no metadata or a miss leaves the row as it is`() {
        assertSame(movie, MetadataMerge.movie(movie, null))
        assertSame(movie, MetadataMerge.movie(movie, meta(matched = false)))
    }

    @Test
    fun `TMDB images win and blank text is filled`() {
        val merged = MetadataMerge.movie(movie, meta())

        assertEquals("https://image.tmdb.org/t/p/w500/p.jpg", merged.posterUrl)
        assertEquals("https://image.tmdb.org/t/p/w1280/b.jpg", merged.backdropUrl)
        assertEquals("A noble family becomes embroiled in a war.", merged.plot)
        assertEquals(2021, merged.year)
        assertEquals(155, merged.durationMinutes)
        assertEquals("Timothee Chalamet, Zendaya", merged.cast)
        assertEquals("n9xhJrPXop4", merged.youtubeTrailer)
        assertEquals(438631, merged.tmdbId)
    }

    @Test
    fun `provider text wins when it is present`() {
        val withPlot = movie.copy(plot = "Provider plot", year = 2020, cast = "Provider cast")

        val merged = MetadataMerge.movie(withPlot, meta())

        assertEquals("Provider plot", merged.plot)
        assertEquals(2020, merged.year)
        assertEquals("Provider cast", merged.cast)
    }

    @Test
    fun `hero art flag is recomputed after the merge`() {
        assertFalse(movie.hasHeroArt)

        assertTrue(MetadataMerge.movie(movie, meta()).hasHeroArt)
    }

    @Test
    fun `provider rating and genres are never changed so parental controls stay the same`() {
        val unrated = movie.copy(rating = null)

        assertEquals(null, MetadataMerge.movie(unrated, meta()).rating)
        assertEquals("7", MetadataMerge.movie(movie, meta()).rating)
        assertEquals(null, MetadataMerge.movie(movie, meta()).genres)
    }

    @Test
    fun `series get images and blank text`() {
        val series = LocalSeriesEntity(
            id = "s9",
            sourceId = "s1",
            title = "Dark",
            posterUrl = null,
            backdropUrl = null,
            categoryId = null,
            categoryName = null,
            plot = "",
            rating = null,
            year = null,
        )

        val merged = MetadataMerge.series(series, meta().copy(contentType = MediaMetadataEntity.TYPE_SERIES))

        assertEquals("https://image.tmdb.org/t/p/w500/p.jpg", merged.posterUrl)
        assertEquals("A noble family becomes embroiled in a war.", merged.plot)
        assertEquals(null, merged.rating)
    }
}
