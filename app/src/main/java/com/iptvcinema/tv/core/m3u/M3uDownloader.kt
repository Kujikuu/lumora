package com.iptvcinema.tv.core.m3u

import com.iptvcinema.tv.core.network.ConditionalFetchResult
import com.iptvcinema.tv.core.network.HttpValidators
import com.iptvcinema.tv.core.network.DownloadException
import com.iptvcinema.tv.core.network.DownloadRequest
import com.iptvcinema.tv.core.network.StreamingDownloader
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class M3uRequestOptions(
    val userAgent: String? = null,
    val referer: String? = null,
    val customHeaders: Map<String, String> = emptyMap(),
)

sealed class M3uDownloadException(message: String) : IOException(message) {
    class Unreachable(message: String) : M3uDownloadException(message)
    class HttpError(val code: Int, message: String) : M3uDownloadException(message)
    class EmptyResponse(message: String) : M3uDownloadException(message)
    class InvalidRequest(message: String) : M3uDownloadException(message)
}

internal fun isValidM3uHttpUrl(url: String): Boolean {
    val normalized = url.trim()
    if (!normalized.startsWith("http://", ignoreCase = true) &&
        !normalized.startsWith("https://", ignoreCase = true)
    ) {
        return false
    }
    return normalized.toHttpUrlOrNull()?.host?.isNotBlank() == true
}

@Singleton
class M3uDownloader @Inject constructor(
    private val streamingDownloader: StreamingDownloader,
) {
    /** Downloads to a temp file the caller must delete. Used for EPG URLs. */
    suspend fun downloadFile(url: String, options: M3uRequestOptions = M3uRequestOptions()): File =
        when (val result = downloadConditional(url, options)) {
            is ConditionalFetchResult.Modified -> result.body
            is ConditionalFetchResult.NotModified -> throw M3uDownloadException.EmptyResponse(
                "Playlist returned not modified without cached content",
            )
        }

    /** On [ConditionalFetchResult.Modified] the body is a temp file the caller must delete. */
    suspend fun downloadConditional(
        url: String,
        options: M3uRequestOptions = M3uRequestOptions(),
        validators: HttpValidators = HttpValidators(),
    ): ConditionalFetchResult<File> =
        try {
            streamingDownloader.download(
                DownloadRequest(
                    url = url,
                    userAgent = options.userAgent,
                    referer = options.referer,
                    customHeaders = options.customHeaders,
                    validators = validators,
                ),
            )
        } catch (error: DownloadException) {
            throw error.toPlaylistError()
        }

    private fun DownloadException.toPlaylistError(): M3uDownloadException = when (this) {
        is DownloadException.HttpError -> M3uDownloadException.HttpError(
            code = code,
            message = when (code) {
                403 -> "Playlist access denied (403)"
                404 -> "Playlist not found (404)"
                else -> "Playlist download failed ($code)"
            },
        )
        is DownloadException.EmptyResponse -> M3uDownloadException.EmptyResponse("Playlist is empty")
        is DownloadException.InvalidRequest -> M3uDownloadException.InvalidRequest(
            message ?: "Invalid playlist request",
        )
        is DownloadException.Unreachable -> M3uDownloadException.Unreachable(
            message?.let { "Unable to reach playlist: $it" } ?: "Unable to reach playlist",
        )
    }

    companion object {
        fun parseCustomHeaders(raw: String): Map<String, String> =
            raw.lineSequence()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .mapNotNull { line ->
                    val separator = line.indexOf(':')
                    if (separator <= 0) return@mapNotNull null
                    val key = line.substring(0, separator).trim()
                    val value = line.substring(separator + 1).trim()
                    if (key.isBlank() || value.isBlank()) null else key to value
                }
                .toMap()
    }
}
