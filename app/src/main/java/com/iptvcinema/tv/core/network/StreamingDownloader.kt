package com.iptvcinema.tv.core.network

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import okio.Buffer
import okio.buffer
import okio.sink

/** Headers a provider may need on a playlist or EPG request. */
data class DownloadRequest(
    val url: String,
    val userAgent: String? = null,
    val referer: String? = null,
    val customHeaders: Map<String, String> = emptyMap(),
    val validators: HttpValidators = HttpValidators(),
)

sealed class DownloadException(message: String) : IOException(message) {
    class Unreachable(message: String) : DownloadException(message)
    class HttpError(val code: Int, message: String) : DownloadException(message)
    class EmptyResponse(message: String) : DownloadException(message)
    class InvalidRequest(message: String) : DownloadException(message)
}

/**
 * Downloads a response body straight to a temp file, so a 200 MB playlist or EPG never sits in
 * the Java heap. The caller owns the returned file and must delete it.
 */
@Singleton
class StreamingDownloader internal constructor(
    private val okHttpClient: OkHttpClient,
    private val tempDir: () -> File,
) {
    @Inject
    constructor(
        okHttpClient: OkHttpClient,
        @ApplicationContext context: Context,
    ) : this(okHttpClient, { File(context.cacheDir, TEMP_DIR_NAME) })

    suspend fun download(request: DownloadRequest): ConditionalFetchResult<File> =
        withContext(Dispatchers.IO) {
            try {
                okHttpClient.newCall(buildRequest(request)).execute().use { response ->
                    val validators = HttpValidators(
                        etag = response.header("ETag"),
                        lastModified = response.header("Last-Modified"),
                    )
                    if (response.code == HTTP_NOT_MODIFIED) {
                        return@withContext ConditionalFetchResult.NotModified(
                            validators.mergedWith(request.validators),
                        )
                    }
                    if (!response.isSuccessful) {
                        throw DownloadException.HttpError(response.code, "HTTP ${response.code}")
                    }
                    val body = response.body ?: throw DownloadException.EmptyResponse("Empty response")
                    ConditionalFetchResult.Modified(writeToTempFile(body), validators)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: DownloadException) {
                throw error
            } catch (error: IllegalArgumentException) {
                throw DownloadException.InvalidRequest(error.message ?: "Invalid request")
            } catch (error: IOException) {
                throw DownloadException.Unreachable(error.message ?: "Unable to reach server")
            }
        }

    /** Copies an already-open body (for example a Retrofit `@Streaming` call) to a temp file. */
    suspend fun saveBody(body: ResponseBody): File = withContext(Dispatchers.IO) {
        body.use { writeToTempFile(it) }
    }

    /**
     * Removes files left behind by a sync that was killed mid-download. Only stale files go, so
     * a sync that started at the same time as the app keeps its file.
     */
    fun sweepLeftovers(nowMs: Long = System.currentTimeMillis()) {
        tempDir().listFiles()
            ?.filter { nowMs - it.lastModified() > STALE_AFTER_MS }
            ?.forEach { it.delete() }
    }

    private suspend fun writeToTempFile(body: ResponseBody): File {
        val dir = tempDir().apply { mkdirs() }
        val file = File.createTempFile("dl-", ".tmp", dir)
        try {
            val source = body.source()
            file.sink().buffer().use { sink ->
                val chunk = Buffer()
                while (source.read(chunk, CHUNK_BYTES) != -1L) {
                    currentCoroutineContext().ensureActive()
                    sink.write(chunk, chunk.size)
                }
            }
            if (file.length() == 0L) throw DownloadException.EmptyResponse("Empty response")
            return file
        } catch (error: Throwable) {
            file.delete()
            throw error
        }
    }

    private fun buildRequest(request: DownloadRequest): Request {
        val builder = Request.Builder().url(request.url)
        request.userAgent?.takeIf { it.isNotBlank() }?.let { builder.header("User-Agent", it) }
        request.referer?.takeIf { it.isNotBlank() }?.let { builder.header("Referer", it) }
        request.customHeaders.forEach { (key, value) ->
            if (key.isNotBlank() && value.isNotBlank() && !key.isConditionalHeader()) {
                builder.header(key, value)
            }
        }
        request.validators.etag?.let { builder.header("If-None-Match", it) }
        request.validators.lastModified?.let { builder.header("If-Modified-Since", it) }
        return builder.build()
    }

    private fun String.isConditionalHeader(): Boolean =
        equals("If-None-Match", ignoreCase = true) || equals("If-Modified-Since", ignoreCase = true)

    companion object {
        const val TEMP_DIR_NAME = "sync"
        private const val HTTP_NOT_MODIFIED = 304
        private const val CHUNK_BYTES = 64L * 1024
        private const val STALE_AFTER_MS = 60L * 60 * 1000
    }
}
