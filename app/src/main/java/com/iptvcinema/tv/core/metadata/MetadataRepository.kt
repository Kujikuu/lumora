package com.iptvcinema.tv.core.metadata

import android.content.Context
import android.util.Log
import com.iptvcinema.tv.core.database.dao.MediaMetadataDao
import com.iptvcinema.tv.core.database.entity.LocalMovieEntity
import com.iptvcinema.tv.core.database.entity.LocalSeriesEntity
import com.iptvcinema.tv.core.database.entity.MediaMetadataEntity
import com.iptvcinema.tv.core.platform.AppLocaleHelper
import com.iptvcinema.tv.core.di.ApplicationScope
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** What one title needs for a TMDB lookup. */
data class MetadataTarget(
    val contentId: String,
    val title: String,
    val year: Int?,
    val tmdbId: Int?,
)

/**
 * Lays cached TMDB metadata over provider rows, and fetches what is missing or stale through the
 * edge function. Lookups only ever add to the cache; a failure leaves the provider data as it is.
 */
@Singleton
class MetadataRepository @Inject constructor(
    private val dao: MediaMetadataDao,
    private val client: TmdbMetadataClient,
    @ApplicationContext private val context: Context,
    @ApplicationScope private val applicationScope: CoroutineScope,
) {
    private data class AutoLookup(val sourceId: String, val contentType: String, val targets: List<MetadataTarget>)

    // Titles a screen showed without fresh metadata. One worker drains it, so lookups never
    // run in parallel and never block the screen that asked.
    private val autoLookups = Channel<AutoLookup>(Channel.UNLIMITED)
    private val queuedKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var lastFailureAtMs = 0L

    init {
        applicationScope.launch {
            for (request in autoLookups) {
                try {
                    enrich(request.sourceId, request.contentType, request.targets)
                } finally {
                    request.targets.forEach { queuedKeys.remove(queueKey(request.sourceId, request.contentType, it.contentId)) }
                }
            }
        }
    }

    /**
     * Lays cached metadata over [movies] and queues a background lookup for the ones shown
     * without it. When those land, [observeChanges] ticks and open screens redraw.
     */
    suspend fun overlayMovies(sourceId: String, movies: List<LocalMovieEntity>): List<LocalMovieEntity> {
        if (movies.isEmpty()) return movies
        val byId = load(sourceId, MediaMetadataEntity.TYPE_MOVIE, movies.map { it.id })
        queueMissing(sourceId, MediaMetadataEntity.TYPE_MOVIE, byId, movies.asSequence().map { it.toTarget() })
        return movies.map { MetadataMerge.movie(it, byId[it.id]) }
    }

    suspend fun overlaySeries(sourceId: String, series: List<LocalSeriesEntity>): List<LocalSeriesEntity> {
        if (series.isEmpty()) return series
        val byId = load(sourceId, MediaMetadataEntity.TYPE_SERIES, series.map { it.id })
        queueMissing(sourceId, MediaMetadataEntity.TYPE_SERIES, byId, series.asSequence().map { it.toTarget() })
        return series.map { MetadataMerge.series(it, byId[it.id]) }
    }

    private fun queueMissing(
        sourceId: String,
        contentType: String,
        cached: Map<String, MediaMetadataEntity>,
        shown: Sequence<MetadataTarget>,
    ) {
        val nowMs = System.currentTimeMillis()
        // After a failure (offline, server down) wait before asking again.
        if (nowMs - lastFailureAtMs < FAILURE_BACKOFF_MS) return
        val language = lookupLanguage()
        // Lazy: only the titles that are actually taken get marked as queued.
        val due = shown
            .filter { MetadataPolicy.needsLookup(cached[it.contentId], language, nowMs) }
            .filter { queuedKeys.add(queueKey(sourceId, contentType, it.contentId)) }
            .take(AUTO_LOOKUP_LIMIT)
            .toList()
        if (due.isNotEmpty()) autoLookups.trySend(AutoLookup(sourceId, contentType, due))
    }

    private fun queueKey(sourceId: String, contentType: String, contentId: String) = "$sourceId|$contentType|$contentId"

    private fun LocalMovieEntity.toTarget() = MetadataTarget(id, title, year, tmdbId)

    private fun LocalSeriesEntity.toTarget() = MetadataTarget(id, title, year, tmdbId)

    suspend fun overlayMovie(sourceId: String, movie: LocalMovieEntity?): LocalMovieEntity? =
        movie?.let { overlayMovies(sourceId, listOf(it)).single() }

    suspend fun overlaySeries(sourceId: String, series: LocalSeriesEntity?): LocalSeriesEntity? =
        series?.let { overlaySeries(sourceId, listOf(it)).single() }

    /** Emits once at start and again whenever new metadata for [sourceId] is saved. */
    fun observeChanges(sourceId: String): Flow<Unit> =
        dao.observeVersion(sourceId).distinctUntilChanged().map { }

    /** Returns true when at least one title got new metadata. */
    suspend fun enrichMovies(sourceId: String, movies: List<LocalMovieEntity>): Boolean =
        enrich(
            sourceId = sourceId,
            contentType = MediaMetadataEntity.TYPE_MOVIE,
            targets = movies.map { it.toTarget() },
        )

    suspend fun enrichSeries(sourceId: String, series: List<LocalSeriesEntity>): Boolean =
        enrich(
            sourceId = sourceId,
            contentType = MediaMetadataEntity.TYPE_SERIES,
            targets = series.map { it.toTarget() },
        )

    private suspend fun enrich(
        sourceId: String,
        contentType: String,
        targets: List<MetadataTarget>,
    ): Boolean {
        if (targets.isEmpty()) return false
        val language = lookupLanguage()
        val nowMs = System.currentTimeMillis()
        val cached = load(sourceId, contentType, targets.map { it.contentId })
        val due = targets.distinctBy { it.contentId }
            .filter { MetadataPolicy.needsLookup(cached[it.contentId], language, nowMs) }
        if (due.isEmpty()) return false

        var changed = false
        for (chunk in due.chunked(TmdbMetadataClient.MAX_ITEMS)) {
            val results = try {
                client.lookup(language, chunk.map { it.toLookupItem(contentType) }) ?: return changed
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Metadata is a bonus: log and keep the provider data, never fail the caller.
                Log.w(TAG, "TMDB lookup failed for ${chunk.size} $contentType titles: ${error.message}")
                lastFailureAtMs = System.currentTimeMillis()
                return changed
            }
            val byIndex = results.associateBy { it.index }
            // A title the server left out is stored as a miss, so it is not asked for every run.
            val rows = chunk.mapIndexed { index, target ->
                val result = byIndex[index] ?: TmdbLookupResult(index = index, matched = false)
                MetadataPolicy.toEntity(sourceId, contentType, target.contentId, language, result, nowMs)
            }
            if (rows.isNotEmpty()) {
                dao.upsertAll(rows)
                changed = changed || rows.any { it.matched }
            }
        }
        return changed
    }

    private suspend fun load(
        sourceId: String,
        contentType: String,
        ids: List<String>,
    ): Map<String, MediaMetadataEntity> =
        ids.distinct()
            .chunked(SQL_IN_CHUNK)
            .flatMap { dao.getFor(sourceId, contentType, it) }
            .associateBy { it.contentId }

    private fun lookupLanguage(): String =
        if (AppLocaleHelper.currentLanguageTag(context) == AppLocaleHelper.LANGUAGE_AR) {
            AppLocaleHelper.LANGUAGE_AR
        } else {
            AppLocaleHelper.LANGUAGE_EN
        }

    private fun MetadataTarget.toLookupItem(contentType: String): TmdbLookupItem {
        val clean = TitleCleaner.clean(title, knownYear = year)
        return TmdbLookupItem(
            kind = if (contentType == MediaMetadataEntity.TYPE_SERIES) TmdbLookupItem.KIND_TV else TmdbLookupItem.KIND_MOVIE,
            title = clean.title,
            year = clean.year,
            tmdbId = tmdbId,
            altTitle = clean.altTitle,
        )
    }

    companion object {
        private const val TAG = "MetadataRepository"
        // SQLite caps bound parameters; stay well under it.
        private const val SQL_IN_CHUNK = 500
        // Enough for every card a screen shows at once; the rest come as the user scrolls.
        private const val AUTO_LOOKUP_LIMIT = 80
        private const val FAILURE_BACKOFF_MS = 2L * 60 * 1000
    }
}

/** Pure rules for when to look a title up and how a result becomes a row. */
object MetadataPolicy {
    const val HIT_TTL_MS = 30L * 24 * 60 * 60 * 1000
    const val MISS_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private const val IMAGE_BASE = "https://image.tmdb.org/t/p"
    private const val POSTER_SIZE = "w500"
    private const val BACKDROP_SIZE = "w1280"
    private const val MAX_CAST = 10

    // Misses saved before Arabic names were searched in Arabic (2026-11-27) get one more try.
    const val MISS_RULES_CHANGED_AT_MS = 1_795_747_800_000L

    fun needsLookup(cached: MediaMetadataEntity?, language: String, nowMs: Long): Boolean {
        if (cached == null || cached.language != language) return true
        if (!cached.matched && cached.fetchedAtMs < MISS_RULES_CHANGED_AT_MS) return true
        val ttl = if (cached.matched) HIT_TTL_MS else MISS_TTL_MS
        return nowMs - cached.fetchedAtMs > ttl
    }

    fun toEntity(
        sourceId: String,
        contentType: String,
        contentId: String,
        language: String,
        result: TmdbLookupResult,
        nowMs: Long,
    ): MediaMetadataEntity = MediaMetadataEntity(
        sourceId = sourceId,
        contentType = contentType,
        contentId = contentId,
        language = language,
        matched = result.matched && result.tmdbId != null,
        tmdbId = result.tmdbId,
        overview = result.overview?.trim()?.takeIf { it.isNotEmpty() },
        posterUrl = imageUrl(POSTER_SIZE, result.posterPath),
        backdropUrl = imageUrl(BACKDROP_SIZE, result.backdropPath),
        voteAverage = result.voteAverage,
        releaseYear = result.releaseYear,
        runtimeMinutes = result.runtime?.takeIf { it > 0 },
        genres = result.genres.filter { it.isNotBlank() }.joinToString(", ").ifEmpty { null },
        cast = result.cast.take(MAX_CAST).map { it.name.trim() }.filter { it.isNotEmpty() }
            .joinToString(", ").ifEmpty { null },
        trailerKey = result.trailerKey?.trim()?.takeIf { it.isNotEmpty() },
        fetchedAtMs = nowMs,
    )

    private fun imageUrl(size: String, path: String?): String? =
        path?.trim()?.takeIf { it.startsWith("/") }?.let { "$IMAGE_BASE/$size$it" }
}
