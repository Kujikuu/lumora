package com.iptvcinema.tv.core.metadata

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.iptvcinema.tv.core.database.CatalogDaoFacade
import com.iptvcinema.tv.core.datastore.AppSessionRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * Fetches TMDB metadata for the titles Home shows first: the newest movies, the hero candidates
 * and the featured series. It never walks the whole library; other titles are filled in when
 * their details page is opened.
 */
@HiltWorker
class MetadataEnrichWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val appSessionRepository: AppSessionRepository,
    private val catalogDaoFacade: CatalogDaoFacade,
    private val metadataRepository: MetadataRepository,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val session = appSessionRepository.sessionState.first()
        if (session.isDemoMode) return Result.success()
        val sourceId = session.currentSourceId ?: return Result.success()

        val movies = (
            catalogDaoFacade.movies.getNewestWithArtwork(sourceId, HOME_MOVIE_LIMIT) +
                catalogDaoFacade.movies.getNewest(sourceId, HOME_MOVIE_LIMIT)
            ).distinctBy { it.id }
        metadataRepository.enrichMovies(sourceId, movies)
        metadataRepository.enrichSeries(sourceId, catalogDaoFacade.series.getFeatured(sourceId, HOME_SERIES_LIMIT))
        // Failures are logged inside the repository; a later run or a details visit retries.
        return Result.success()
    }

    companion object {
        private const val HOME_MOVIE_LIMIT = 150
        private const val HOME_SERIES_LIMIT = 100
    }
}

@Singleton
class MetadataEnrichScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /** Safe to call often: titles with fresh metadata are skipped, and KEEP drops duplicates. */
    fun schedule() {
        val request = OneTimeWorkRequestBuilder<MetadataEnrichWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    private companion object {
        const val WORK_NAME = "tmdb_metadata_enrich"
    }
}
