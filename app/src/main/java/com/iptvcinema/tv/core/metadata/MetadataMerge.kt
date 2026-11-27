package com.iptvcinema.tv.core.metadata

import com.iptvcinema.tv.core.database.entity.HeroArt
import com.iptvcinema.tv.core.database.entity.LocalMovieEntity
import com.iptvcinema.tv.core.database.entity.LocalSeriesEntity
import com.iptvcinema.tv.core.database.entity.MediaMetadataEntity

/**
 * Lays TMDB metadata over a provider row. TMDB images win because they are sharper and sized for
 * TV; for text the provider wins and TMDB only fills what is blank.
 *
 * The provider rating and genres are never touched: parental controls read them, and TMDB data
 * must not change what is blocked.
 */
object MetadataMerge {
    fun movie(movie: LocalMovieEntity, meta: MediaMetadataEntity?): LocalMovieEntity {
        if (meta == null || !meta.matched) return movie
        val backdrop = meta.backdropUrl ?: movie.backdropUrl
        val plot = movie.plot.orBlankNull() ?: meta.overview.orBlankNull()
        return movie.copy(
            posterUrl = meta.posterUrl ?: movie.posterUrl,
            backdropUrl = backdrop,
            plot = plot,
            year = movie.year ?: meta.releaseYear,
            durationMinutes = movie.durationMinutes ?: meta.runtimeMinutes,
            cast = movie.cast.orBlankNull() ?: meta.cast.orBlankNull(),
            youtubeTrailer = movie.youtubeTrailer.orBlankNull() ?: meta.trailerKey.orBlankNull(),
            tmdbId = movie.tmdbId ?: meta.tmdbId,
            // copy() does not recompute derived fields, so set the one that depends on art.
            hasHeroArt = HeroArt.of(backdrop, plot),
        )
    }

    fun series(series: LocalSeriesEntity, meta: MediaMetadataEntity?): LocalSeriesEntity {
        if (meta == null || !meta.matched) return series
        return series.copy(
            posterUrl = meta.posterUrl ?: series.posterUrl,
            backdropUrl = meta.backdropUrl ?: series.backdropUrl,
            plot = series.plot.orBlankNull() ?: meta.overview.orBlankNull(),
            year = series.year ?: meta.releaseYear,
            cast = series.cast.orBlankNull() ?: meta.cast.orBlankNull(),
            youtubeTrailer = series.youtubeTrailer.orBlankNull() ?: meta.trailerKey.orBlankNull(),
            tmdbId = series.tmdbId ?: meta.tmdbId,
        )
    }

    private fun String?.orBlankNull(): String? = this?.takeIf { it.isNotBlank() }
}
