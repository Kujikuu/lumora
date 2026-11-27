package com.iptvcinema.tv.core.data.repository

import com.iptvcinema.tv.core.metadata.MetadataRepository
import com.iptvcinema.tv.core.data.fake.FakeDataProvider
import com.iptvcinema.tv.core.data.local.CloudUserDataCache
import com.iptvcinema.tv.core.data.mapper.CatalogEntityMapper.toDomain
import com.iptvcinema.tv.core.data.mapper.CatalogUiMapper
import com.iptvcinema.tv.core.data.mapper.CatalogUiMapper.toEpgPrograms
import com.iptvcinema.tv.core.datastore.AppSessionRepository
import com.iptvcinema.tv.core.database.CatalogDaoFacade
import com.iptvcinema.tv.core.epg.EpgSyncRepository
import com.iptvcinema.tv.core.model.ChannelItem
import com.iptvcinema.tv.core.model.EpgProgram
import com.iptvcinema.tv.core.model.MovieItem
import com.iptvcinema.tv.core.model.SeriesItem
import com.iptvcinema.tv.core.model.PlaylistSourceRecord
import com.iptvcinema.tv.core.model.SourceStatus
import com.iptvcinema.tv.core.model.SourceType
import com.iptvcinema.tv.core.model.WatchHistoryContentType
import com.iptvcinema.tv.core.catalog.resolveEpisodeContinueWatchingBackdropUrl
import com.iptvcinema.tv.core.catalog.resolveEpisodeContinueWatchingPosterUrl
import com.iptvcinema.tv.core.catalog.CatalogSyncCoordinator
import com.iptvcinema.tv.core.model.WatchHistoryItem
import com.iptvcinema.tv.core.model.catalog.CatalogChannel
import com.iptvcinema.tv.core.model.catalog.CatalogContentType
import com.iptvcinema.tv.core.model.catalog.CatalogEpisode
import com.iptvcinema.tv.core.model.catalog.CatalogMovie
import com.iptvcinema.tv.core.model.catalog.CatalogSeries
import com.iptvcinema.tv.core.model.catalog.CatalogSyncState
import com.iptvcinema.tv.core.player.ChannelDirection
import com.iptvcinema.tv.R
import com.iptvcinema.tv.core.util.AppStrings
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first

enum class CatalogLoadState {
    Loading,
    Ready,
    Empty,
    Error,
}

data class CatalogBrowseState<T>(
    val loadState: CatalogLoadState,
    val categories: List<String> = emptyList(),
    val items: List<T> = emptyList(),
    val message: String? = null,
    val sourceStatus: SourceStatus? = null,
    val sourceType: SourceType? = null,
)

data class WatchHistoryCardDisplay(
    val title: String,
    val subtitle: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
)

data class CatalogSearchResults(
    val movies: List<MovieItem>,
    val series: List<SeriesItem>,
    val channels: List<ChannelItem>,
)

enum class CatalogSearchFilter {
    All,
    Movies,
    Series,
    Live,
}

@Singleton
class CatalogRepository @Inject constructor(
    private val appSessionRepository: AppSessionRepository,
    private val catalogDaoFacade: CatalogDaoFacade,
    private val playlistSourcesRepository: PlaylistSourcesRepository,
    private val appStrings: AppStrings,
    private val epgSyncRepository: EpgSyncRepository,
    private val catalogSyncCoordinator: Provider<CatalogSyncCoordinator>,
    private val authRepository: AuthRepository,
    private val cloudUserDataCache: CloudUserDataCache,
    private val metadataRepository: MetadataRepository,
) {
    fun observeSyncState(): Flow<CatalogSyncState?> =
        appSessionRepository.sessionState.flatMapLatest { session ->
            val sourceId = session.currentSourceId
            if (session.isDemoMode || sourceId == null) {
                flowOf(null)
            } else {
                catalogDaoFacade.syncState.observe(sourceId).map { it?.toDomain() }
            }
        }

    suspend fun purgeSource(sourceId: String) {
        catalogSyncCoordinator.get().cancel(sourceId)
        epgSyncRepository.cancelSync(sourceId)
        catalogDaoFacade.purgeSource(sourceId)
    }

    suspend fun getTopSeriesIds(sourceId: String, limit: Int): List<String> =
        catalogDaoFacade.series.getTopIds(sourceId, limit)

    fun observeSourceMeta(): Flow<Pair<SourceStatus?, SourceType?>> =
        appSessionRepository.sessionState
            // A profile switch does not change the source; only refetch when the source or
            // the account does.
            .distinctUntilChangedBy { listOf(it.isDemoMode, it.currentSourceId, it.userId, it.isAuthenticated) }
            .flatMapLatest { session ->
                val sourceId = session.currentSourceId
                when {
                    session.isDemoMode -> flowOf(null to SourceType.DEMO)
                    sourceId == null -> flowOf(null to null)
                    // Network call inside: must not crash the UI flow if auth/JWT is expired or
                    // the device is offline. Browsing uses the Room cache, so the cached (or
                    // unknown) metadata stays when the server cannot be reached.
                    else -> sourceMetaFlow(
                        sourceId = sourceId,
                        loadCached = { cachedSource(session.userId, sourceId) },
                        fetchRemote = ::fetchSourcesOrNull,
                    )
                }
            }.distinctUntilChanged()

    private suspend fun cachedSource(userId: String?, sourceId: String): PlaylistSourceRecord? {
        userId ?: return null
        return try {
            cloudUserDataCache.getPlaylistSources(userId)?.find { it.id == sourceId }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            null
        }
    }

    private suspend fun fetchSourcesOrNull(): List<PlaylistSourceRecord>? = try {
        // Startup no longer waits for auth before opening Home, so wait here instead; without
        // a session the sources query fails rather than returning this account's sources.
        authRepository.awaitAuthInitialization()
        playlistSourcesRepository.getSources()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        null
    }

    /**
     * Whether Home has anything to show, without loading it: three one-row queries instead of
     * the catalog itself. Room re-emits on every write to these tables (a sync batch, say),
     * which Home uses as its signal to reload the rails.
     */
    fun observeHomeAvailability(): Flow<CatalogBrowseState<Unit>> =
        observeAvailability(R.string.msg_no_content_synced) { sourceId ->
            combine(
                catalogDaoFacade.movies.observeFeatured(sourceId, 1),
                catalogDaoFacade.series.observeFeatured(sourceId, 1),
                catalogDaoFacade.channels.observeFeatured(sourceId, 1),
            ) { movies, series, channels ->
                movies.isNotEmpty() || series.isNotEmpty() || channels.isNotEmpty()
            }
        }

    /**
     * Whether the Movies tab has anything to show, without loading the catalog. Re-emits whenever
     * the movies table changes (for example during a sync), so callers can reload their rails.
     */
    fun observeMoviesAvailability(): Flow<CatalogBrowseState<Unit>> =
        observeAvailability(R.string.msg_no_movies_synced) { sourceId ->
            catalogDaoFacade.movies.observeFeatured(sourceId, 1).map { it.isNotEmpty() }
        }

    /** Like [observeMoviesAvailability], for the Series tab. */
    fun observeSeriesAvailability(): Flow<CatalogBrowseState<Unit>> =
        observeAvailability(R.string.msg_no_series_synced) { sourceId ->
            catalogDaoFacade.series.observeFeatured(sourceId, 1).map { it.isNotEmpty() }
        }

    private fun observeAvailability(
        emptyMessageRes: Int,
        hasContent: (sourceId: String) -> Flow<Boolean>,
    ): Flow<CatalogBrowseState<Unit>> =
        appSessionRepository.sessionState
            .map { it.isDemoMode to it.currentSourceId }
            .distinctUntilChanged()
            .flatMapLatest<Pair<Boolean, String?>, CatalogBrowseState<Unit>> { (isDemoMode, sourceId) ->
                when {
                    isDemoMode -> flowOf(CatalogBrowseState<Unit>(CatalogLoadState.Ready))
                    sourceId == null -> flowOf(
                        CatalogBrowseState<Unit>(CatalogLoadState.Empty, message = appStrings.get(R.string.msg_no_source_connected)),
                    )
                    else -> hasContent(sourceId).map { available ->
                        if (available) {
                            CatalogBrowseState<Unit>(CatalogLoadState.Ready)
                        } else {
                            CatalogBrowseState<Unit>(CatalogLoadState.Empty, message = appStrings.get(emptyMessageRes))
                        }
                    }
                }
            }
            .withSourceContext()

    fun observeLiveTv(categoryName: String? = null): Flow<CatalogBrowseState<ChannelItem>> =
        appSessionRepository.sessionState.flatMapLatest { session ->
            if (session.isDemoMode) {
                val categories = FakeDataProvider.liveCategories
                val selected = categoryName?.takeIf { it in categories }
                    ?: categories.firstOrNull().orEmpty()
                flowOf(
                    CatalogBrowseState(
                        loadState = CatalogLoadState.Ready,
                        categories = categories,
                        items = FakeDataProvider.channelsForCategory(selected),
                    ),
                )
            } else {
                observeChannelBrowse(session.currentSourceId, categoryName, CatalogContentType.LIVE)
            }
        }.withSourceContext()

    fun observeMovies(categoryName: String? = null): Flow<CatalogBrowseState<MovieItem>> =
        appSessionRepository.sessionState.flatMapLatest { session ->
            if (session.isDemoMode) {
                val categories = FakeDataProvider.movieCategories
                val index = FakeDataProvider.categoryIndex(categories, categoryName.orEmpty())
                flowOf(
                    CatalogBrowseState(
                        loadState = CatalogLoadState.Ready,
                        categories = categories,
                        items = FakeDataProvider.moviesForCategory(categories[index]),
                    ),
                )
            } else {
                observeMovieBrowse(session.currentSourceId, categoryName)
            }
        }.withSourceContext()

    fun observeRecentlyAddedMovies(limit: Int = 20): Flow<List<MovieItem>> =
        appSessionRepository.sessionState.flatMapLatest { session ->
            if (session.isDemoMode) {
                flowOf(FakeDataProvider.recentlyAddedMovies(limit))
            } else {
                val sourceId = session.currentSourceId
                if (sourceId == null) {
                    flowOf(emptyList())
                } else {
                    catalogDaoFacade.movies.observeRecentlyAdded(sourceId, limit).withMetadata(sourceId).map { movies ->
                        metadataRepository.overlayMovies(sourceId, movies).map { movie ->
                            with(CatalogUiMapper) { movie.toDomain().toMovieItem() }
                        }
                    }
                }
            }
        }

    fun observeFeaturedMovie(): Flow<MovieItem?> =
        appSessionRepository.sessionState.flatMapLatest { session ->
            if (session.isDemoMode) {
                flowOf(FakeDataProvider.featuredHero)
            } else {
                val sourceId = session.currentSourceId
                if (sourceId == null) {
                    flowOf(null)
                } else {
                    catalogDaoFacade.movies.observeFeatured(sourceId, limit = 1).withMetadata(sourceId).map { movies ->
                        metadataRepository.overlayMovie(sourceId, movies.firstOrNull())?.let { movie ->
                            with(CatalogUiMapper) { movie.toDomain().toMovieItem() }
                        }
                    }
                }
            }
        }

    fun observeFeaturedSeries(): Flow<SeriesItem?> =
        appSessionRepository.sessionState.flatMapLatest { session ->
            if (session.isDemoMode) {
                flowOf(FakeDataProvider.seriesList.firstOrNull())
            } else {
                val sourceId = session.currentSourceId
                if (sourceId == null) {
                    flowOf(null)
                } else {
                    catalogDaoFacade.series.observeFeatured(sourceId, limit = 1).withMetadata(sourceId).map { series ->
                        metadataRepository.overlaySeries(sourceId, series.firstOrNull())?.let { item ->
                            with(CatalogUiMapper) { item.toDomain().toSeriesItem() }
                        }
                    }
                }
            }
        }

    fun observeSeries(categoryName: String? = null): Flow<CatalogBrowseState<SeriesItem>> =
        appSessionRepository.sessionState.flatMapLatest { session ->
            if (session.isDemoMode) {
                val categories = FakeDataProvider.seriesCategories
                val index = FakeDataProvider.categoryIndex(categories, categoryName.orEmpty())
                flowOf(
                    CatalogBrowseState(
                        loadState = CatalogLoadState.Ready,
                        categories = categories,
                        items = FakeDataProvider.seriesForCategory(categories[index]),
                    ),
                )
            } else {
                observeSeriesBrowse(session.currentSourceId, categoryName)
            }
        }.withSourceContext()

    suspend fun searchCatalog(
        query: String,
        filter: CatalogSearchFilter = CatalogSearchFilter.All,
        limit: Int = 20,
    ): CatalogSearchResults {
        val session = appSessionRepository.sessionState.first()
        if (session.isDemoMode) {
            val results = FakeDataProvider.searchResults(query, filter.name)
            return CatalogSearchResults(
                movies = results.movies,
                series = results.series,
                channels = results.channels,
            )
        }
        val sourceId = session.currentSourceId ?: return CatalogSearchResults(emptyList(), emptyList(), emptyList())
        val trimmed = query.trim()
        if (trimmed.length < 2) {
            return CatalogSearchResults(emptyList(), emptyList(), emptyList())
        }
        val movies = if (filter == CatalogSearchFilter.All || filter == CatalogSearchFilter.Movies) {
            catalogDaoFacade.movies.searchByTitle(sourceId, trimmed, limit).map { movie ->
                with(CatalogUiMapper) { movie.toDomain().toMovieItem() }
            }
        } else {
            emptyList()
        }
        val series = if (filter == CatalogSearchFilter.All || filter == CatalogSearchFilter.Series) {
            catalogDaoFacade.series.searchByTitle(sourceId, trimmed, limit).map { item ->
                with(CatalogUiMapper) { item.toDomain().toSeriesItem() }
            }
        } else {
            emptyList()
        }
        val channels = if (filter == CatalogSearchFilter.All || filter == CatalogSearchFilter.Live) {
            val nowMs = System.currentTimeMillis()
            val channelEntities = catalogDaoFacade.channels.searchByName(sourceId, trimmed, limit)
            val currentPrograms = getCurrentProgramsForChannels(sourceId, channelEntities.map { it.id }, nowMs)
            channelEntities.map { channel ->
                with(CatalogUiMapper) {
                    channel.toDomain().toChannelItem(
                        currentProgram = currentPrograms[channel.id],
                        nowMs = nowMs,
                        noProgramInfoTitle = appStrings.get(R.string.msg_no_program_info),
                    )
                }
            }
        } else {
            emptyList()
        }
        return CatalogSearchResults(movies = movies, series = series, channels = channels)
    }

    suspend fun getCategoryNames(contentType: CatalogContentType): List<String> {
        val session = appSessionRepository.sessionState.first()
        val sourceId = session.currentSourceId ?: return emptyList()
        return catalogDaoFacade.categories.getByType(sourceId, contentType.name).map { it.name }
    }

    suspend fun getEpgForChannels(
        sourceId: String,
        channelIds: List<String>,
        windowStartMs: Long,
        windowEndMs: Long,
    ): List<EpgProgram> {
        if (channelIds.isEmpty()) return emptyList()
        val programs = catalogDaoFacade.programs.getProgramsForChannels(
            sourceId = sourceId,
            channelIds = channelIds,
            windowStartMs = windowStartMs,
            windowEndMs = windowEndMs,
        ).map { it.toDomain() }
        return programs.toEpgPrograms()
    }

    suspend fun getCurrentProgramsForChannels(
        sourceId: String,
        channelIds: List<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): Map<String, com.iptvcinema.tv.core.model.catalog.CatalogProgram> {
        if (channelIds.isEmpty()) return emptyMap()
        return channelIds
            .chunked(CURRENT_PROGRAMS_BATCH_SIZE)
            .flatMap { chunk ->
                catalogDaoFacade.programs.getCurrentProgramsForChannels(sourceId, chunk, nowMs)
            }
            .map { it.toDomain() }
            .associateBy { it.channelId }
    }

    suspend fun getChannel(sourceId: String, channelId: String): CatalogChannel? =
        catalogDaoFacade.channels.getById(sourceId, channelId)?.toDomain()

    suspend fun getChannelsByIds(sourceId: String, channelIds: List<String>): List<CatalogChannel> {
        if (channelIds.isEmpty()) return emptyList()
        return catalogDaoFacade.channels.getByIds(sourceId, channelIds).map { it.toDomain() }
    }

    suspend fun getOrderedChannels(sourceId: String): List<CatalogChannel> =
        catalogDaoFacade.channels.getAllOrdered(sourceId).map { it.toDomain() }

    suspend fun getOrderedChannelsInCategory(
        sourceId: String,
        categoryId: String?,
        categoryName: String?,
    ): List<CatalogChannel> {
        val entities = when {
            !categoryId.isNullOrBlank() -> catalogDaoFacade.channels.getByCategory(sourceId, categoryId)
            !categoryName.isNullOrBlank() -> catalogDaoFacade.channels.getByCategoryName(sourceId, categoryName)
            else -> emptyList()
        }
        return entities.map { it.toDomain() }
    }

    /**
     * The next or previous channel [isAllowed] lets through (parental controls), from one read of
     * the channel list. Null at either end of the list.
     */
    suspend fun getAdjacentChannel(
        sourceId: String,
        currentChannelId: String,
        direction: ChannelDirection,
        isAllowed: (CatalogChannel) -> Boolean = { true },
    ): CatalogChannel? = adjacentChannel(getOrderedChannels(sourceId), currentChannelId, direction, isAllowed)

    suspend fun getMovie(sourceId: String, movieId: String): CatalogMovie? =
        metadataRepository.overlayMovie(sourceId, catalogDaoFacade.movies.getById(sourceId, movieId))?.toDomain()

    suspend fun getSeries(sourceId: String, seriesId: String): CatalogSeries? =
        metadataRepository.overlaySeries(sourceId, catalogDaoFacade.series.getById(sourceId, seriesId))?.toDomain()

    /**
     * Fetches TMDB metadata for one title if it is missing or stale. True when new metadata was
     * saved, so the caller can read the title again.
     */
    suspend fun enrichMovieMetadata(sourceId: String, movieId: String): Boolean {
        val movie = catalogDaoFacade.movies.getById(sourceId, movieId) ?: return false
        return metadataRepository.enrichMovies(sourceId, listOf(movie))
    }

    suspend fun enrichSeriesMetadata(sourceId: String, seriesId: String): Boolean {
        val series = catalogDaoFacade.series.getById(sourceId, seriesId) ?: return false
        return metadataRepository.enrichSeries(sourceId, listOf(series))
    }

    suspend fun getEpisode(sourceId: String, episodeId: String): CatalogEpisode? =
        catalogDaoFacade.episodes.getById(sourceId, episodeId)?.toDomain()

    suspend fun getEpisodesForSeries(sourceId: String, seriesId: String): List<CatalogEpisode> =
        catalogDaoFacade.episodes.getBySeries(sourceId, seriesId).map { it.toDomain() }

    suspend fun getRelatedMovies(
        sourceId: String,
        categoryId: String?,
        excludeMovieId: String,
        limit: Int = 12,
    ): List<CatalogMovie> {
        val fetchLimit = limit + 1
        val movies = if (!categoryId.isNullOrBlank()) {
            catalogDaoFacade.movies.getByCategory(sourceId, categoryId, fetchLimit)
        } else {
            catalogDaoFacade.movies.getFeatured(sourceId, fetchLimit)
        }
        val related = movies.filter { it.id != excludeMovieId }.take(limit)
        return metadataRepository.overlayMovies(sourceId, related).map { it.toDomain() }
    }

    suspend fun getRelatedSeries(
        sourceId: String,
        categoryId: String?,
        excludeSeriesId: String,
        limit: Int = 12,
    ): List<CatalogSeries> {
        val fetchLimit = limit + 1
        val series = if (!categoryId.isNullOrBlank()) {
            catalogDaoFacade.series.getByCategory(sourceId, categoryId, fetchLimit)
        } else {
            catalogDaoFacade.series.getFeatured(sourceId, fetchLimit)
        }
        val related = series.filter { it.id != excludeSeriesId }.take(limit)
        return metadataRepository.overlaySeries(sourceId, related).map { it.toDomain() }
    }

    suspend fun upsertEpisodes(episodes: List<com.iptvcinema.tv.core.database.entity.LocalEpisodeEntity>) {
        if (episodes.isNotEmpty()) {
            catalogDaoFacade.episodes.upsertAll(episodes)
        }
    }

    suspend fun replaceEpisodesForSeries(
        sourceId: String,
        seriesId: String,
        episodes: List<com.iptvcinema.tv.core.database.entity.LocalEpisodeEntity>,
    ) {
        catalogDaoFacade.replaceSeriesEpisodes(sourceId, seriesId, episodes)
    }

    suspend fun resolveWatchHistoryPosterUrl(
        sourceId: String?,
        item: WatchHistoryItem,
        isDemoMode: Boolean = false,
    ): String? = resolveWatchHistoryCardDisplay(sourceId, item, isDemoMode).posterUrl

    suspend fun resolveWatchHistoryCardDisplay(
        sourceId: String?,
        item: WatchHistoryItem,
        isDemoMode: Boolean = false,
    ): WatchHistoryCardDisplay {
        if (isDemoMode) {
            return resolveDemoWatchHistoryCardDisplay(item)
        }
        val catalogSourceId = item.sourceId?.takeIf { it.isNotBlank() } ?: sourceId
        return when (item.contentType) {
            WatchHistoryContentType.MOVIE -> {
                val movie = catalogSourceId?.let { getMovie(it, item.contentId) }
                WatchHistoryCardDisplay(
                    title = movie?.title?.takeIf { it.isNotBlank() } ?: item.title,
                    subtitle = null,
                    posterUrl = movie?.posterUrl?.takeIf { it.isNotBlank() }
                        ?: item.posterUrl?.takeIf { it.isNotBlank() },
                    backdropUrl = movie?.backdropUrl?.takeIf { it.isNotBlank() },
                )
            }
            WatchHistoryContentType.EPISODE -> {
                val episode = catalogSourceId?.let { getEpisode(it, item.contentId) }
                val series = catalogSourceId?.let { sid ->
                    item.seriesId?.let { seriesId -> getSeries(sid, seriesId) }
                        ?: episode?.seriesId?.let { seriesId -> getSeries(sid, seriesId) }
                }
                val episodeTitle = episode?.title?.takeIf { it.isNotBlank() } ?: item.title
                WatchHistoryCardDisplay(
                    title = series?.title?.takeIf { it.isNotBlank() } ?: episodeTitle,
                    subtitle = if (series != null) {
                        formatEpisodeSubtitle(
                            seasonNumber = episode?.seasonNumber,
                            episodeNumber = episode?.episodeNumber,
                            title = episodeTitle,
                        )
                    } else {
                        null
                    },
                    posterUrl = resolveEpisodeContinueWatchingPosterUrl(
                        seriesPosterUrl = series?.posterUrl,
                        episodeThumbnailUrl = episode?.thumbnailUrl,
                        storedPosterUrl = item.posterUrl,
                    ),
                    backdropUrl = resolveEpisodeContinueWatchingBackdropUrl(series?.backdropUrl),
                )
            }
            WatchHistoryContentType.CHANNEL -> {
                val channel = catalogSourceId?.let { getChannel(it, item.contentId) }
                WatchHistoryCardDisplay(
                    title = channel?.name?.takeIf { it.isNotBlank() } ?: item.title,
                    subtitle = null,
                    posterUrl = channel?.logoUrl?.takeIf { it.isNotBlank() }
                        ?: item.posterUrl?.takeIf { it.isNotBlank() },
                )
            }
        }
    }

    private fun resolveDemoWatchHistoryCardDisplay(item: WatchHistoryItem): WatchHistoryCardDisplay = when (item.contentType) {
        WatchHistoryContentType.MOVIE -> {
            val movie = FakeDataProvider.movieById(item.contentId)
            WatchHistoryCardDisplay(
                title = movie?.title ?: item.title,
                posterUrl = item.posterUrl?.takeIf { it.isNotBlank() } ?: movie?.imageUrl,
            )
        }
        WatchHistoryContentType.EPISODE -> {
            val series = item.seriesId?.let { FakeDataProvider.seriesById(it) }
                ?: FakeDataProvider.seriesList.firstOrNull { candidate ->
                    candidate.seasons.any { season ->
                        season.episodes.any { episode -> episode.id == item.contentId }
                    }
                }
            val episodeMatch = series?.seasons?.firstNotNullOfOrNull { season ->
                season.episodes.find { it.id == item.contentId }?.let { episode ->
                    season.seasonNumber to episode
                }
            }
            val episode = episodeMatch?.second
            val episodeTitle = episode?.title?.takeIf { it.isNotBlank() } ?: item.title
            WatchHistoryCardDisplay(
                title = series?.title ?: episodeTitle,
                subtitle = if (series != null) {
                    formatEpisodeSubtitle(
                        seasonNumber = episodeMatch?.first,
                        episodeNumber = episode?.episodeNumber,
                        title = episodeTitle,
                    )
                } else {
                    null
                },
                posterUrl = resolveDemoWatchHistoryPosterUrl(item),
            )
        }
        WatchHistoryContentType.CHANNEL -> {
            val channel = FakeDataProvider.channels.find { it.id == item.contentId }
            WatchHistoryCardDisplay(
                title = channel?.name ?: item.title,
                posterUrl = item.posterUrl?.takeIf { it.isNotBlank() } ?: channel?.logoUrl,
            )
        }
    }

    private fun formatEpisodeSubtitle(
        seasonNumber: Int?,
        episodeNumber: Int?,
        title: String,
    ): String {
        val prefix = if (seasonNumber != null && episodeNumber != null && episodeNumber > 0) {
            "S${seasonNumber}E$episodeNumber"
        } else {
            null
        }
        return when {
            prefix != null && title.isNotBlank() -> "$prefix · $title"
            prefix != null -> prefix
            else -> title
        }
    }

    private fun resolveDemoWatchHistoryPosterUrl(item: WatchHistoryItem): String? = when (item.contentType) {
        WatchHistoryContentType.MOVIE -> FakeDataProvider.movieById(item.contentId)?.imageUrl
        WatchHistoryContentType.EPISODE -> {
            item.seriesId?.let { FakeDataProvider.seriesById(it)?.imageUrl }
                ?: FakeDataProvider.seriesList.firstOrNull { series ->
                    series.seasons.any { season ->
                        season.episodes.any { episode -> episode.id == item.contentId }
                    }
                }?.imageUrl
        }
        WatchHistoryContentType.CHANNEL ->
            FakeDataProvider.channels.find { it.id == item.contentId }?.logoUrl
    }

    suspend fun getCurrentProgram(sourceId: String, channelId: String): com.iptvcinema.tv.core.model.catalog.CatalogProgram? {
        val nowMs = System.currentTimeMillis()
        val upcoming = catalogDaoFacade.programs.getUpcomingForChannel(sourceId, channelId, nowMs)
        return upcoming
            .firstOrNull { it.startEpochMs <= nowMs && it.endEpochMs > nowMs }
            ?.toDomain()
            ?: upcoming.firstOrNull()?.toDomain()
    }

    private fun observeChannelBrowse(
        sourceId: String?,
        categoryName: String?,
        contentType: CatalogContentType,
    ): Flow<CatalogBrowseState<ChannelItem>> {
        if (sourceId == null) {
            return flowOf(CatalogBrowseState(CatalogLoadState.Empty, message = appStrings.get(R.string.msg_no_source_connected)))
        }
        return catalogDaoFacade.categories.observeByType(sourceId, contentType.name).flatMapLatest { categories ->
            val categoryNames = categories.map { it.name }
            val selectedCategory = when {
                categoryName.isNullOrBlank() -> categories.firstOrNull()
                else -> categories.firstOrNull { it.name.equals(categoryName, ignoreCase = true) }
            } ?: categories.firstOrNull()
            val channelFlow = if (selectedCategory == null) {
                catalogDaoFacade.channels.observeAll(sourceId)
            } else {
                catalogDaoFacade.channels.observeByCategory(sourceId, selectedCategory.id)
            }
            channelFlow.flatMapLatest { channels ->
                flow {
                    val state = if (categories.isEmpty() && channels.isEmpty()) {
                        CatalogBrowseState(CatalogLoadState.Empty, message = appStrings.get(R.string.msg_no_live_channels))
                    } else {
                        CatalogBrowseState(
                            loadState = CatalogLoadState.Ready,
                            categories = categoryNames.ifEmpty { listOf("All Channels") },
                            items = channels.map { channel ->
                                with(CatalogUiMapper) {
                                    channel.toDomain().toChannelItem(
                                        noProgramInfoTitle = appStrings.get(R.string.msg_no_program_info),
                                    )
                                }
                            },
                        )
                    }
                    emit(state)
                }
            }
        }
    }

    private fun observeMovieBrowse(
        sourceId: String?,
        categoryName: String?,
    ): Flow<CatalogBrowseState<MovieItem>> {
        if (sourceId == null) {
            return flowOf(CatalogBrowseState(CatalogLoadState.Empty, message = appStrings.get(R.string.msg_no_source_connected)))
        }
        return catalogDaoFacade.categories.observeByType(sourceId, CatalogContentType.VOD.name).flatMapLatest { categories ->
            val categoryNames = categories.map { it.name }
            val selectedCategory = categoryName?.let { name ->
                categories.firstOrNull { it.name.equals(name, ignoreCase = true) }
            } ?: categories.firstOrNull()
            val allMoviesFlow = catalogDaoFacade.movies.observeAllLimited(sourceId, MOVIE_BROWSE_LIMIT)
            // The whole list (up to MOVIE_BROWSE_LIMIT rows) is read only when the category is
            // empty; reading it alongside every category was 2,000 extra rows per sync batch.
            val resolvedMovieFlow = when {
                selectedCategory == null -> allMoviesFlow
                isRecentlyAddedCategory(selectedCategory.name) ->
                    catalogDaoFacade.movies.observeRecentlyAdded(sourceId, LAST_ADDED_BROWSE_LIMIT)
                        .orWhenEmpty(allMoviesFlow)
                else -> catalogDaoFacade.movies
                    .observeByCategoryLimited(sourceId, selectedCategory.id, MOVIE_BROWSE_LIMIT)
                    .orWhenEmpty(allMoviesFlow)
            }
            resolvedMovieFlow.withMetadata(sourceId).map { movies ->
                if (categories.isEmpty() && movies.isEmpty()) {
                    CatalogBrowseState(CatalogLoadState.Empty, message = appStrings.get(R.string.msg_no_movies_synced))
                } else {
                    CatalogBrowseState(
                        loadState = CatalogLoadState.Ready,
                        categories = categoryNames.ifEmpty { listOf("All Movies") },
                        items = metadataRepository.overlayMovies(sourceId, movies).map { movie ->
                            with(CatalogUiMapper) { movie.toDomain().toMovieItem() }
                        },
                    )
                }
            }
        }
    }

    private fun observeSeriesBrowse(
        sourceId: String?,
        categoryName: String?,
    ): Flow<CatalogBrowseState<SeriesItem>> {
        if (sourceId == null) {
            return flowOf(CatalogBrowseState(CatalogLoadState.Empty, message = appStrings.get(R.string.msg_no_source_connected)))
        }
        return catalogDaoFacade.categories.observeByType(sourceId, CatalogContentType.SERIES.name).flatMapLatest { categories ->
            val categoryNames = categories.map { it.name }
            val selectedCategory = categoryName?.let { name ->
                categories.firstOrNull { it.name.equals(name, ignoreCase = true) }
            } ?: categories.firstOrNull()
            val allSeriesFlow = catalogDaoFacade.series.observeAllLimited(sourceId, SERIES_BROWSE_LIMIT)
            val seriesFlow = if (selectedCategory == null) {
                allSeriesFlow
            } else {
                catalogDaoFacade.series.observeByCategory(sourceId, selectedCategory.id).orWhenEmpty(allSeriesFlow)
            }
            seriesFlow.withMetadata(sourceId).map { seriesItems ->
                if (categories.isEmpty() && seriesItems.isEmpty()) {
                    CatalogBrowseState(CatalogLoadState.Empty, message = appStrings.get(R.string.msg_no_series_synced))
                } else {
                    CatalogBrowseState(
                        loadState = CatalogLoadState.Ready,
                        categories = categoryNames.ifEmpty { listOf("All Series") },
                        items = metadataRepository.overlaySeries(sourceId, seriesItems).map { series ->
                            with(CatalogUiMapper) { series.toDomain().toSeriesItem() }
                        },
                    )
                }
            }
        }
    }

    /**
     * Ticks right away and then whenever TMDB metadata for [sourceId] lands, with bursts merged,
     * so one-shot screens (Home, the Movies and Series tabs) can rebuild their cards.
     */
    @OptIn(FlowPreview::class)
    fun observeMetadataChanges(sourceId: String?): Flow<Unit> =
        if (sourceId == null) {
            flowOf(Unit)
        } else {
            metadataRepository.observeChanges(sourceId)
                .withIndex()
                .debounce { if (it.index == 0) 0L else METADATA_SETTLE_MS }
                .map { }
        }

    /** Re-emits the latest rows when TMDB metadata for [sourceId] lands, so open screens update. */
    private fun <T> Flow<T>.withMetadata(sourceId: String): Flow<T> =
        combine(this, metadataRepository.observeChanges(sourceId)) { rows, _ -> rows }

    /** This flow's rows, or [fallback]'s while this one has none; [fallback] is only read then. */
    private fun <T> Flow<List<T>>.orWhenEmpty(fallback: Flow<List<T>>): Flow<List<T>> =
        flatMapLatest { rows -> if (rows.isEmpty()) fallback else flowOf(rows) }

    private fun isRecentlyAddedCategory(name: String): Boolean {
        val normalized = name.trim()
        return normalized.equals("Last Added", ignoreCase = true) ||
            normalized.equals("Recently Added", ignoreCase = true)
    }

    private fun observeSourceMetaInternal(): Flow<Pair<SourceStatus?, SourceType?>> = observeSourceMeta()

    private fun <T> Flow<CatalogBrowseState<T>>.withSourceContext(): Flow<CatalogBrowseState<T>> =
        combine(this, observeSourceMetaInternal()) { state, (status, type) ->
            state.copy(sourceStatus = status, sourceType = type)
        }

    private companion object {
        const val MOVIE_BROWSE_LIMIT = 2000
        private const val METADATA_SETTLE_MS = 1_500L
        const val SERIES_BROWSE_LIMIT = 2000
        const val LAST_ADDED_BROWSE_LIMIT = 20
        const val CURRENT_PROGRAMS_BATCH_SIZE = 400
    }
}

/**
 * The first channel after (or before) [currentChannelId] in [channels] that [isAllowed] lets
 * through; null at either end. When the current channel is missing, the first allowed channel.
 */
internal fun adjacentChannel(
    channels: List<CatalogChannel>,
    currentChannelId: String,
    direction: ChannelDirection,
    isAllowed: (CatalogChannel) -> Boolean,
): CatalogChannel? {
    val index = channels.indexOfFirst { it.id == currentChannelId }
    if (index < 0) return channels.firstOrNull(isAllowed)
    val step = if (direction == ChannelDirection.PREVIOUS) -1 else 1
    var next = index + step
    while (next in channels.indices) {
        if (isAllowed(channels[next])) return channels[next]
        next += step
    }
    return null
}
