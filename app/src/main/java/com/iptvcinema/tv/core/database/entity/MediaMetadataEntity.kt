package com.iptvcinema.tv.core.database.entity

import androidx.room.Entity

/**
 * TMDB metadata for one movie or series of one source. Kept apart from `movies` and `series` so a
 * catalog re-sync never wipes it; it is laid over the provider row at read time.
 *
 * A row with [matched] false is a cached miss, so the title is not looked up again until it is
 * stale.
 */
@Entity(
    tableName = "media_metadata",
    primaryKeys = ["sourceId", "contentType", "contentId"],
)
data class MediaMetadataEntity(
    val sourceId: String,
    val contentType: String,
    val contentId: String,
    val language: String,
    val matched: Boolean,
    val tmdbId: Int?,
    val overview: String?,
    val posterUrl: String?,
    val backdropUrl: String?,
    val voteAverage: Double?,
    val releaseYear: Int?,
    val runtimeMinutes: Int?,
    val genres: String?,
    val cast: String?,
    val trailerKey: String?,
    val fetchedAtMs: Long,
) {
    companion object {
        const val TYPE_MOVIE = "movie"
        const val TYPE_SERIES = "series"
    }
}
