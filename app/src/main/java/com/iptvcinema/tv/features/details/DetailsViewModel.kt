package com.iptvcinema.tv.features.details

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.iptvcinema.tv.R
import com.iptvcinema.tv.core.data.fake.FakeDataProvider
import com.iptvcinema.tv.core.data.mapper.CatalogUiMapper
import com.iptvcinema.tv.core.data.repository.CatalogRepository
import com.iptvcinema.tv.core.data.repository.FavoritesRepository
import com.iptvcinema.tv.core.data.repository.ParentalControlsRepository
import com.iptvcinema.tv.core.data.repository.WatchHistoryRepository
import com.iptvcinema.tv.core.datastore.AppSessionRepository
import com.iptvcinema.tv.core.model.CastMember
import com.iptvcinema.tv.core.model.FavoriteContentType
import com.iptvcinema.tv.core.model.MovieItem
import com.iptvcinema.tv.core.model.SeasonItem
import com.iptvcinema.tv.core.model.SeriesItem
import com.iptvcinema.tv.core.model.catalog.CatalogMovie
import com.iptvcinema.tv.core.model.catalog.CatalogSeries
import com.iptvcinema.tv.core.model.WatchHistoryContentType
import com.iptvcinema.tv.core.parental.ParentalGate
import com.iptvcinema.tv.core.player.ContinueWatchingResolver
import com.iptvcinema.tv.core.player.EpisodeCatalogRepository
import com.iptvcinema.tv.core.player.WatchHistoryResumePolicy
import com.iptvcinema.tv.core.util.AppStrings
import com.iptvcinema.tv.core.util.CastParser
import com.iptvcinema.tv.core.util.RatingFormatter
import com.iptvcinema.tv.core.util.safeSummary
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class DetailsLoadState {
    Loading,
    Ready,
    Error,
}

data class DetailsContinueWatching(
    val contentId: String,
    val resumePositionMs: Long = 0L,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
)

data class MovieDetailsUiState(
    val loadState: DetailsLoadState = DetailsLoadState.Loading,
    val movie: MovieItem? = null,
    val catalogMovie: CatalogMovie? = null,
    val cast: List<CastMember> = emptyList(),
    val relatedMovies: List<MovieItem> = emptyList(),
    val continueWatching: DetailsContinueWatching? = null,
    val isDemoMode: Boolean = false,
    val message: String? = null,
    val playbackBlocked: Boolean = false,
)

data class SeriesDetailsUiState(
    val loadState: DetailsLoadState = DetailsLoadState.Loading,
    val series: SeriesItem? = null,
    val catalogSeries: CatalogSeries? = null,
    val seasons: List<SeasonItem> = emptyList(),
    val cast: List<CastMember> = emptyList(),
    val relatedSeries: List<SeriesItem> = emptyList(),
    val continueWatching: DetailsContinueWatching? = null,
    val episodesLoading: Boolean = false,
    val isDemoMode: Boolean = false,
    val message: String? = null,
    val playbackBlocked: Boolean = false,
)

@HiltViewModel
class DetailsViewModel @Inject constructor(
    private val appSessionRepository: AppSessionRepository,
    private val favoritesRepository: FavoritesRepository,
    private val catalogRepository: CatalogRepository,
    private val episodeCatalogRepository: EpisodeCatalogRepository,
    private val continueWatchingResolver: ContinueWatchingResolver,
    private val watchHistoryRepository: WatchHistoryRepository,
    private val parentalControlsRepository: ParentalControlsRepository,
    private val parentalGate: ParentalGate,
    private val appStrings: AppStrings,
) : ViewModel() {
    private val _isFavorite = MutableStateFlow(false)
    private var favoriteToggleJob: Job? = null
    val isFavorite: StateFlow<Boolean> = _isFavorite.asStateFlow()

    private val _movieUiState = MutableStateFlow(MovieDetailsUiState())
    val movieUiState: StateFlow<MovieDetailsUiState> = _movieUiState.asStateFlow()

    private val _seriesUiState = MutableStateFlow(SeriesDetailsUiState())
    val seriesUiState: StateFlow<SeriesDetailsUiState> = _seriesUiState.asStateFlow()

    fun loadMovieDetails(movieId: String) {
        viewModelScope.launch {
            _movieUiState.value = MovieDetailsUiState(loadState = DetailsLoadState.Loading)
            val session = appSessionRepository.sessionState.first()
            if (session.isDemoMode) {
                val movie = FakeDataProvider.movieById(movieId) ?: FakeDataProvider.movies.firstOrNull()
                _movieUiState.value = if (movie == null) {
                    MovieDetailsUiState(loadState = DetailsLoadState.Error, message = appStrings.get(R.string.error_movie_not_found))
                } else {
                    MovieDetailsUiState(
                        loadState = DetailsLoadState.Ready,
                        movie = movie,
                        isDemoMode = true,
                    )
                }
                return@launch
            }
            val sourceId = session.currentSourceId
            if (sourceId == null) {
                _movieUiState.value = MovieDetailsUiState(
                    loadState = DetailsLoadState.Error,
                    message = appStrings.get(R.string.msg_no_source_connected),
                )
                return@launch
            }
            val catalogMovie = catalogRepository.getMovie(sourceId, movieId)
            if (catalogMovie == null) {
                _movieUiState.value = MovieDetailsUiState(
                    loadState = DetailsLoadState.Error,
                    message = appStrings.get(R.string.error_movie_not_found),
                )
                return@launch
            }
            val related = catalogRepository.getRelatedMovies(
                sourceId = sourceId,
                categoryId = catalogMovie.categoryId,
                excludeMovieId = movieId,
            ).map { with(CatalogUiMapper) { it.toMovieItem() } }
            val controls = session.currentProfileId?.let { parentalControlsRepository.getControls(it) }
            val movieItem = catalogMovie.toMovieItem()
            val filteredRelated = if (controls != null) {
                related.filter { movie ->
                    !parentalGate.isContentBlocked(movie.categoryName ?: movie.genres.firstOrNull(), movie.rating, controls)
                }
            } else {
                related
            }
            val continueWatching = session.currentProfileId?.let { profileId ->
                loadMovieContinueWatching(profileId, movieId, catalogMovie)
            }
            _movieUiState.value = MovieDetailsUiState(
                loadState = DetailsLoadState.Ready,
                movie = movieItem,
                catalogMovie = catalogMovie,
                cast = CastParser.parseCastMembers(catalogMovie.cast),
                relatedMovies = filteredRelated,
                continueWatching = continueWatching,
                // Blocks are per provider category; the genre is only a fallback.
                playbackBlocked = controls != null &&
                    parentalGate.isContentBlocked(
                        catalogMovie.categoryName ?: movieItem.genres.firstOrNull(),
                        movieItem.rating,
                        controls,
                    ),
            )
            refreshMovieMetadata(sourceId, movieId)
        }
    }

    /** Shows provider data at once, then swaps in TMDB art and text if they arrive. */
    private fun refreshMovieMetadata(sourceId: String, movieId: String) {
        viewModelScope.launch {
            if (!catalogRepository.enrichMovieMetadata(sourceId, movieId)) return@launch
            val updated = catalogRepository.getMovie(sourceId, movieId) ?: return@launch
            _movieUiState.update { state ->
                if (state.catalogMovie?.id != movieId) return@update state
                val item = updated.toMovieItem()
                state.copy(
                    // Keep the rating the parental check used; only art and text change.
                    movie = item.copy(rating = state.movie?.rating ?: item.rating),
                    catalogMovie = updated,
                    cast = CastParser.parseCastMembers(updated.cast),
                )
            }
        }
    }

    private fun refreshSeriesMetadata(sourceId: String, seriesId: String) {
        viewModelScope.launch {
            if (!catalogRepository.enrichSeriesMetadata(sourceId, seriesId)) return@launch
            val updated = catalogRepository.getSeries(sourceId, seriesId) ?: return@launch
            _seriesUiState.update { state ->
                val current = state.series
                if (state.catalogSeries?.id != seriesId || current == null) return@update state
                state.copy(
                    series = current.copy(
                        imageUrl = updated.posterUrl ?: current.imageUrl,
                        backdropUrl = updated.backdropUrl ?: current.backdropUrl,
                        plot = current.plot.ifBlank { updated.plot.orEmpty() },
                        year = if (current.year > 0) current.year else updated.year ?: 0,
                    ),
                    catalogSeries = updated,
                    cast = state.cast.ifEmpty { CastParser.parseCastMembers(updated.cast) },
                )
            }
        }
    }

    fun loadSeriesDetails(seriesId: String) {
        viewModelScope.launch {
            _seriesUiState.value = SeriesDetailsUiState(
                loadState = DetailsLoadState.Loading,
                episodesLoading = true,
            )
            val session = appSessionRepository.sessionState.first()
            if (session.isDemoMode) {
                val series = FakeDataProvider.seriesById(seriesId) ?: FakeDataProvider.seriesList.firstOrNull()
                _seriesUiState.value = if (series == null) {
                    SeriesDetailsUiState(loadState = DetailsLoadState.Error, message = appStrings.get(R.string.error_series_not_found))
                } else {
                    SeriesDetailsUiState(
                        loadState = DetailsLoadState.Ready,
                        series = series,
                        seasons = series.seasons,
                        isDemoMode = true,
                    )
                }
                return@launch
            }
            val sourceId = session.currentSourceId
            if (sourceId == null) {
                _seriesUiState.value = SeriesDetailsUiState(
                    loadState = DetailsLoadState.Error,
                    message = appStrings.get(R.string.msg_no_source_connected),
                )
                return@launch
            }
            val catalogSeries = catalogRepository.getSeries(sourceId, seriesId)
            if (catalogSeries == null) {
                _seriesUiState.value = SeriesDetailsUiState(
                    loadState = DetailsLoadState.Error,
                    message = appStrings.get(R.string.error_series_not_found),
                )
                return@launch
            }
            _seriesUiState.value = SeriesDetailsUiState(
                loadState = DetailsLoadState.Ready,
                series = catalogSeries.toSeriesItem(seasons = emptyList()),
                catalogSeries = catalogSeries,
                episodesLoading = true,
            )
            val catalogResult = episodeCatalogRepository.getSeriesEpisodeCatalog(
                sourceId = sourceId,
                seriesId = seriesId,
                forceRefresh = true,
            )
            val seasons = DetailsSeasonGrouping.toSeasonItems(
                episodes = catalogResult.episodes,
                seriesId = seriesId,
                additionalSeasonNumbers = catalogResult.seasonNumbers,
            )
            val genres = catalogResult.genres.ifEmpty {
                listOfNotNull(catalogSeries.categoryName?.takeIf { it.isNotBlank() })
            }
            val seriesItem = catalogSeries.toSeriesItem(
                seasons = seasons,
                plotOverride = catalogResult.plot,
                ratingOverride = catalogResult.rating,
                genres = genres,
            )
            val controls = session.currentProfileId?.let { parentalControlsRepository.getControls(it) }
            val relatedSeries = catalogRepository.getRelatedSeries(
                sourceId = sourceId,
                categoryId = catalogSeries.categoryId,
                excludeSeriesId = seriesId,
            ).map { with(CatalogUiMapper) { it.toSeriesItem() } }
            val filteredRelatedSeries = if (controls != null) {
                relatedSeries.filter { item ->
                    !parentalGate.isContentBlocked(item.categoryName ?: item.genres.firstOrNull(), item.rating, controls)
                }
            } else {
                relatedSeries
            }
            val continueWatching = session.currentProfileId?.let { profileId ->
                loadSeriesContinueWatching(profileId, sourceId, seriesId, seasons)
            }
            _seriesUiState.value = SeriesDetailsUiState(
                loadState = DetailsLoadState.Ready,
                series = seriesItem,
                catalogSeries = catalogSeries,
                seasons = seasons,
                cast = catalogResult.cast,
                relatedSeries = filteredRelatedSeries,
                continueWatching = continueWatching,
                episodesLoading = false,
                // The Xtream genres come first in seriesItem.genres; blocks are per category.
                playbackBlocked = controls != null &&
                    parentalGate.isContentBlocked(
                        catalogSeries.categoryName ?: seriesItem.genres.firstOrNull(),
                        seriesItem.rating,
                        controls,
                    ),
            )
            refreshSeriesMetadata(sourceId, seriesId)
        }
    }

    fun loadFavoriteState(contentId: String, contentType: FavoriteContentType) {
        viewModelScope.launch {
            val profileId = appSessionRepository.sessionState.first().currentProfileId ?: return@launch
            _isFavorite.value = favoritesRepository.isFavorite(profileId, contentId, contentType)
        }
    }

    fun toggleFavorite(
        contentId: String,
        contentType: FavoriteContentType,
        title: String,
        posterUrl: String?,
        onResult: (Boolean) -> Unit = {},
    ) {
        // A second press while the first is saving would toggle it straight back.
        if (favoriteToggleJob?.isActive == true) return
        favoriteToggleJob = viewModelScope.launch {
            val session = appSessionRepository.sessionState.first()
            val profileId = session.currentProfileId ?: return@launch
            try {
                val isFavorite = favoritesRepository.toggleFavorite(
                    profileId = profileId,
                    contentId = contentId,
                    contentType = contentType,
                    title = title,
                    posterUrl = posterUrl,
                    sourceId = session.currentSourceId,
                    currentlyFavorite = _isFavorite.value,
                )
                _isFavorite.value = isFavorite
                onResult(isFavorite)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Favorite toggle failed: ${error.safeSummary()}")
            }
        }
    }

    private suspend fun loadMovieContinueWatching(
        profileId: String,
        movieId: String,
        catalogMovie: CatalogMovie,
    ): DetailsContinueWatching? {
        val history = watchHistoryRepository.getProgress(
            profileId = profileId,
            contentId = movieId,
            contentType = WatchHistoryContentType.MOVIE,
        ) ?: return null
        val durationMs = history.durationMs ?: catalogMovie.durationMinutes?.times(60_000L) ?: return null
        if (!WatchHistoryResumePolicy.isContinueWatching(history.positionMs, durationMs)) return null
        val resumeMs = WatchHistoryResumePolicy.resumePositionMs(history.positionMs, durationMs)
        if (resumeMs <= 0L) return null
        return DetailsContinueWatching(
            contentId = movieId,
            resumePositionMs = resumeMs,
        )
    }

    private suspend fun loadSeriesContinueWatching(
        profileId: String,
        sourceId: String,
        seriesId: String,
        seasons: List<SeasonItem>,
    ): DetailsContinueWatching? {
        val historyItems = watchHistoryRepository.observeHistory(profileId, limit = 50).first()
        val resolved = continueWatchingResolver.resolve(
            history = historyItems,
            sourceId = sourceId,
            limit = 10,
        ).firstOrNull { item ->
            item.contentType == WatchHistoryContentType.EPISODE && item.seriesId == seriesId
        } ?: return null

        val durationMs = resolved.durationMs ?: return null
        val resumeMs = if (resolved.positionMs == 0L) {
            0L
        } else {
            WatchHistoryResumePolicy.resumePositionMs(resolved.positionMs, durationMs)
        }
        if (resolved.positionMs > 0L && resumeMs <= 0L) return null

        val catalogEpisode = catalogRepository.getEpisode(sourceId, resolved.contentId)
        val seasonMatch = if (catalogEpisode == null) {
            seasons.firstNotNullOfOrNull { season ->
                season.episodes.find { it.id == resolved.contentId }?.let {
                    season.seasonNumber to it.episodeNumber
                }
            }
        } else {
            null
        }
        return DetailsContinueWatching(
            contentId = resolved.contentId,
            resumePositionMs = resumeMs,
            seasonNumber = catalogEpisode?.seasonNumber ?: seasonMatch?.first,
            episodeNumber = catalogEpisode?.episodeNumber ?: seasonMatch?.second,
        )
    }
}

private const val TAG = "DetailsViewModel"

private fun CatalogMovie.toMovieItem(): MovieItem = MovieItem(
    id = id,
    title = title,
    year = year ?: 0,
    runtimeMinutes = durationMinutes ?: 0,
    rating = RatingFormatter.formatForDisplay(rating).orEmpty(),
    plot = plot.orEmpty(),
    genres = genres,
    is4K = false,
    imageUrl = posterUrl,
    backdropUrl = backdropUrl ?: posterUrl,
)

private fun CatalogSeries.toSeriesItem(
    seasons: List<SeasonItem>,
    plotOverride: String? = null,
    ratingOverride: String? = null,
    genres: List<String> = emptyList(),
): SeriesItem = SeriesItem(
    id = id,
    title = title,
    year = year ?: 0,
    rating = RatingFormatter.formatForDisplay(
        ratingOverride?.takeIf { it.isNotBlank() } ?: rating,
    ).orEmpty(),
    plot = plotOverride?.takeIf { it.isNotBlank() } ?: plot.orEmpty(),
    genres = genres,
    seasonCount = seasons.size,
    is4K = false,
    imageUrl = posterUrl,
    backdropUrl = backdropUrl ?: posterUrl,
    seasons = seasons,
)
