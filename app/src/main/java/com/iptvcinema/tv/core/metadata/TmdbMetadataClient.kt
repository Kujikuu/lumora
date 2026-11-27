package com.iptvcinema.tv.core.metadata

import com.iptvcinema.tv.BuildConfig
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
data class TmdbLookupItem(
    val kind: String,
    val title: String,
    val year: Int? = null,
    val tmdbId: Int? = null,
    val altTitle: String? = null,
) {
    companion object {
        const val KIND_MOVIE = "movie"
        const val KIND_TV = "tv"
    }
}

@Serializable
data class TmdbCast(val name: String, val character: String? = null, val profilePath: String? = null)

@Serializable
data class TmdbLookupResult(
    val index: Int,
    val matched: Boolean,
    val tmdbId: Int? = null,
    val title: String? = null,
    val overview: String? = null,
    val posterPath: String? = null,
    val backdropPath: String? = null,
    val voteAverage: Double? = null,
    val releaseYear: Int? = null,
    val runtime: Int? = null,
    val genres: List<String> = emptyList(),
    val cast: List<TmdbCast> = emptyList(),
    val trailerKey: String? = null,
)

@Serializable
private data class TmdbLookupRequest(val language: String, val items: List<TmdbLookupItem>)

@Serializable
private data class TmdbLookupResponse(
    val success: Boolean,
    val data: List<TmdbLookupResult>? = null,
    val error: String? = null,
)

class TmdbLookupException(message: String, val retryLater: Boolean) : IOException(message)

/**
 * Calls the `tmdb-metadata` Supabase edge function. The TMDB key lives on the server; this only
 * sends the signed-in user's token.
 */
@Singleton
class TmdbMetadataClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val supabaseClient: SupabaseClient,
    private val json: Json,
) {
    /** Null when nobody is signed in, so there is no token to call the function with. */
    suspend fun lookup(language: String, items: List<TmdbLookupItem>): List<TmdbLookupResult>? {
        require(items.size <= MAX_ITEMS) { "At most $MAX_ITEMS items per call" }
        val token = supabaseClient.auth.currentAccessTokenOrNull() ?: return null
        val body = json.encodeToString(TmdbLookupRequest.serializer(), TmdbLookupRequest(language, items))
        val request = Request.Builder()
            .url("${BuildConfig.SUPABASE_URL.trimEnd('/')}/functions/v1/$FUNCTION_NAME")
            .header("Authorization", "Bearer $token")
            .header("apikey", BuildConfig.SUPABASE_ANON_KEY)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val call = okHttpClient.newCall(request)
        return withContext(Dispatchers.IO) {
            // Cancelling the caller cancels the request instead of waiting for a timeout.
            val handle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            try {
                call.execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw TmdbLookupException(
                            "tmdb-metadata failed (${response.code})",
                            retryLater = response.code == 429 || response.code >= 500,
                        )
                    }
                    val parsed = json.decodeFromString(TmdbLookupResponse.serializer(), text)
                    if (!parsed.success) {
                        throw TmdbLookupException(parsed.error ?: "tmdb-metadata failed", retryLater = false)
                    }
                    parsed.data.orEmpty()
                }
            } finally {
                handle?.dispose()
            }
        }
    }

    companion object {
        const val MAX_ITEMS = 40
        private const val FUNCTION_NAME = "tmdb-metadata"
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}
