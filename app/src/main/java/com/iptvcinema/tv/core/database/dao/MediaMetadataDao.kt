package com.iptvcinema.tv.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import com.iptvcinema.tv.core.database.entity.LocalMovieEntity
import com.iptvcinema.tv.core.database.entity.MediaMetadataEntity

@Dao
interface MediaMetadataDao {
    @Query(
        """
        SELECT * FROM media_metadata
        WHERE sourceId = :sourceId AND contentType = :contentType AND contentId IN (:contentIds)
        """,
    )
    suspend fun getFor(
        sourceId: String,
        contentType: String,
        contentIds: List<String>,
    ): List<MediaMetadataEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rows: List<MediaMetadataEntity>)

    /**
     * Movies the provider left without hero art but TMDB filled in. Home merges these with the
     * provider's own hero candidates.
     */
    @Query(
        """
        SELECT movies.* FROM movies
        INNER JOIN media_metadata AS meta
            ON meta.sourceId = movies.sourceId
            AND meta.contentType = 'movie'
            AND meta.contentId = movies.id
        WHERE movies.sourceId = :sourceId
            AND movies.hasHeroArt = 0
            AND meta.matched = 1
            AND meta.backdropUrl IS NOT NULL
            AND (meta.overview IS NOT NULL OR (movies.plot IS NOT NULL AND TRIM(movies.plot) != ''))
        ORDER BY movies.addedAt DESC, movies.sortOrder DESC
        LIMIT :limit
        """,
    )
    suspend fun getNewestEnrichedHeroMovies(sourceId: String, limit: Int): List<LocalMovieEntity>

    /** Ticks whenever this source's metadata changes, so open screens can lay it over again. */
    @Query("SELECT COUNT(*) || ':' || IFNULL(MAX(fetchedAtMs), 0) FROM media_metadata WHERE sourceId = :sourceId")
    fun observeVersion(sourceId: String): Flow<String>

    @Query("DELETE FROM media_metadata WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: String)
}
