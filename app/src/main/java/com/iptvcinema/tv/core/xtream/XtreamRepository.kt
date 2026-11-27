package com.iptvcinema.tv.core.xtream

import com.iptvcinema.tv.core.data.local.LocalCredentialsStore
import com.iptvcinema.tv.core.model.SourceStatus
import com.iptvcinema.tv.core.model.XtreamCredentials
import com.iptvcinema.tv.core.network.XtreamRetrofitFactory
import com.iptvcinema.tv.core.network.ConditionalFetchResult
import com.iptvcinema.tv.core.network.HttpValidators
import java.io.IOException
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import com.iptvcinema.tv.core.network.StreamingDownloader
import com.iptvcinema.tv.core.network.MaybeGzip
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeToSequence
import okhttp3.ResponseBody
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException
import retrofit2.Response

sealed class XtreamAuthResult {
    data class Success(val response: XtreamAuthResponse) : XtreamAuthResult()
    data class InvalidCredentials(val message: String) : XtreamAuthResult()
    data class Expired(val message: String) : XtreamAuthResult()
    data class Unreachable(val message: String, val retryable: Boolean = true) : XtreamAuthResult()
    data class Error(val message: String) : XtreamAuthResult()
}

@Singleton
class XtreamRepository @Inject constructor(
    private val retrofitFactory: XtreamRetrofitFactory,
    private val localCredentialsStore: LocalCredentialsStore,
    private val streamingDownloader: StreamingDownloader,
    private val json: Json,
) {
    private val serverZones = ConcurrentHashMap<String, ZoneId>()

    fun getCredentials(sourceId: String): XtreamCredentials? =
        localCredentialsStore.getXtreamCredentials(sourceId)

    suspend fun validateAndAuthenticate(credentials: XtreamCredentials): XtreamAuthResult {
        val serverUrl = XtreamUrlNormalizer.normalize(credentials.serverUrl).getOrElse { error ->
            return XtreamAuthResult.Error(error.message ?: "Invalid server URL")
        }
        return runCatching {
            val api = retrofitFactory.create(serverUrl)
            val response = api.authenticate(
                username = credentials.username,
                password = credentials.password,
            )
            when {
                response.userInfo?.status?.equals("Expired", ignoreCase = true) == true ->
                    XtreamAuthResult.Expired("IPTV account expired")
                response.userInfo?.isAuthenticated() != true ->
                    XtreamAuthResult.InvalidCredentials(
                        response.userInfo?.message ?: "Invalid username or password",
                    )
                else -> XtreamAuthResult.Success(response)
            }
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            mapThrowable(error)
        }
    }

    suspend fun fetchLiveCategories(
        credentials: XtreamCredentials,
        validators: HttpValidators = HttpValidators(),
    ): ConditionalFetchResult<List<XtreamCategoryDto>> = withApi(credentials) {
        it.getLiveCategories(
            credentials.username,
            credentials.password,
            ifNoneMatch = validators.etag,
            ifModifiedSince = validators.lastModified,
        ).toConditionalResult(validators)
    }

    suspend fun fetchLiveStreams(
        credentials: XtreamCredentials,
        validators: HttpValidators = HttpValidators(),
    ): ConditionalFetchResult<File> = withApi(credentials) {
        it.getLiveStreams(
            credentials.username,
            credentials.password,
            ifNoneMatch = validators.etag,
            ifModifiedSince = validators.lastModified,
        ).toConditionalFile(validators)
    }

    suspend fun fetchVodCategories(
        credentials: XtreamCredentials,
        validators: HttpValidators = HttpValidators(),
    ): ConditionalFetchResult<List<XtreamCategoryDto>> = withApi(credentials) {
        it.getVodCategories(
            credentials.username,
            credentials.password,
            ifNoneMatch = validators.etag,
            ifModifiedSince = validators.lastModified,
        ).toConditionalResult(validators)
    }

    suspend fun fetchVodStreams(
        credentials: XtreamCredentials,
        validators: HttpValidators = HttpValidators(),
    ): ConditionalFetchResult<File> = withApi(credentials) {
        it.getVodStreams(
            credentials.username,
            credentials.password,
            ifNoneMatch = validators.etag,
            ifModifiedSince = validators.lastModified,
        ).toConditionalFile(validators)
    }

    suspend fun fetchSeriesCategories(
        credentials: XtreamCredentials,
        validators: HttpValidators = HttpValidators(),
    ): ConditionalFetchResult<List<XtreamCategoryDto>> = withApi(credentials) {
        it.getSeriesCategories(
            credentials.username,
            credentials.password,
            ifNoneMatch = validators.etag,
            ifModifiedSince = validators.lastModified,
        ).toConditionalResult(validators)
    }

    suspend fun fetchSeries(
        credentials: XtreamCredentials,
        validators: HttpValidators = HttpValidators(),
    ): ConditionalFetchResult<File> = withApi(credentials) {
        it.getSeries(
            credentials.username,
            credentials.password,
            ifNoneMatch = validators.etag,
            ifModifiedSince = validators.lastModified,
        ).toConditionalFile(validators)
    }

    /**
     * Decodes a downloaded JSON array one item at a time and deletes the file afterwards, so the
     * full response and the full list of DTOs never sit in memory. [block] must consume the
     * sequence before it returns.
     */
    suspend fun <T, R> readJsonArray(
        file: File,
        deserializer: DeserializationStrategy<T>,
        block: (Sequence<T>) -> R,
    ): R = withContext(Dispatchers.IO) {
        try {
            MaybeGzip.open(file).use { input ->
                block(json.decodeToSequence(input, deserializer, DecodeSequenceMode.ARRAY_WRAPPED))
            }
        } finally {
            file.delete()
        }
    }

    suspend fun fetchSeriesInfo(credentials: XtreamCredentials, seriesId: String): XtreamSeriesInfoResponse =
        withApi(credentials) {
            it.getSeriesInfo(
                username = credentials.username,
                password = credentials.password,
                seriesId = seriesId,
            )
        }

    /** Streams the provider's XMLTV to a temp file the caller must delete. */
    suspend fun fetchXmltv(credentials: XtreamCredentials): File {
        val serverUrl = normalizedServer(credentials)
        val api = retrofitFactory.create(serverUrl)
        return streamingDownloader.saveBody(api.getXmltv(credentials.username, credentials.password))
    }

    /**
     * The server's timezone from server_info, needed to format timeshift start times.
     * Cached per server; falls back to UTC when the provider does not report a valid zone.
     */
    suspend fun serverZone(credentials: XtreamCredentials): ZoneId {
        val serverUrl = normalizedServer(credentials)
        serverZones[serverUrl]?.let { return it }
        val zone = runCatching {
            retrofitFactory.create(serverUrl)
                .authenticate(username = credentials.username, password = credentials.password)
                .serverInfo?.timezone
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            null
        }.let(::parseZoneOrNull)
        return (zone ?: ZoneOffset.UTC).also { serverZones[serverUrl] = it }
    }

    fun normalizedServer(credentials: XtreamCredentials): String =
        XtreamUrlNormalizer.normalize(credentials.serverUrl).getOrThrow()

    private suspend fun <T> withApi(
        credentials: XtreamCredentials,
        block: suspend (XtreamApi) -> T,
    ): T {
        val serverUrl = normalizedServer(credentials)
        val api = retrofitFactory.create(serverUrl)
        return block(api)
    }

    private fun mapThrowable(error: Throwable): XtreamAuthResult = when (error) {
        is HttpException -> when (error.code()) {
            401, 403 -> XtreamAuthResult.InvalidCredentials("Invalid username or password")
            else -> XtreamAuthResult.Unreachable(
                message = "Server returned HTTP ${error.code()}",
                retryable = error.code() == 408 || error.code() == 429 || error.code() >= 500,
            )
        }
        is IOException -> XtreamAuthResult.Unreachable(
            "Unable to reach server. Check the URL, network connection, and that the provider is online.",
        )
        is IllegalArgumentException -> XtreamAuthResult.Error(error.message ?: "Invalid request")
        else -> XtreamAuthResult.Error(error.message ?: "Connection failed")
    }

    fun isRetryable(error: Throwable): Boolean = when (error) {
        is IOException -> true
        is HttpException -> error.code() == 408 || error.code() == 429 || error.code() >= 500
        else -> false
    }

    /** Large catalog lists go to a temp file the caller must delete (see [readJsonArray]). */
    private suspend fun Response<ResponseBody>.toConditionalFile(
        previous: HttpValidators,
    ): ConditionalFetchResult<File> = when (val result = toConditionalResult(previous)) {
        is ConditionalFetchResult.Modified -> ConditionalFetchResult.Modified(
            streamingDownloader.saveBody(result.body),
            result.validators,
        )
        is ConditionalFetchResult.NotModified -> result
    }

    private fun <T> Response<T>.toConditionalResult(
        previous: HttpValidators,
    ): ConditionalFetchResult<T> {
        val current = HttpValidators(
            etag = headers()["ETag"],
            lastModified = headers()["Last-Modified"],
        )
        if (code() == 304) {
            return ConditionalFetchResult.NotModified(current.mergedWith(previous))
        }
        if (!isSuccessful) throw HttpException(this)
        val responseBody = body() ?: throw IOException("Provider returned an empty catalog response")
        return ConditionalFetchResult.Modified(responseBody, current)
    }

    fun authResultToStatus(result: XtreamAuthResult): SourceStatus = when (result) {
        is XtreamAuthResult.Success -> SourceStatus.ACTIVE
        is XtreamAuthResult.Expired -> SourceStatus.EXPIRED
        is XtreamAuthResult.InvalidCredentials -> SourceStatus.FAILED
        is XtreamAuthResult.Unreachable -> SourceStatus.NEEDS_ATTENTION
        is XtreamAuthResult.Error -> SourceStatus.FAILED
    }
}

internal fun parseZoneOrNull(value: String?): ZoneId? =
    value?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { ZoneId.of(it) }.getOrNull() }
