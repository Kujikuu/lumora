package com.iptvcinema.tv.core.network

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class StreamingDownloaderTest {
    private val tempDir: File = Files.createTempDirectory("dl-test").toFile()

    @After
    fun cleanUp() {
        tempDir.deleteRecursively()
    }

    private fun downloaderReturning(
        code: Int,
        body: ByteArray = ByteArray(0),
        headers: Map<String, String> = emptyMap(),
        onRequest: (okhttp3.Request) -> Unit = {},
    ): StreamingDownloader {
        val client = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    onRequest(chain.request())
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message("test")
                        .apply { headers.forEach { (k, v) -> header(k, v) } }
                        .body(body.toResponseBody("application/octet-stream".toMediaType()))
                        .build()
                },
            )
            .build()
        return StreamingDownloader(client) { tempDir }
    }

    @Test
    fun `200 writes the body to a temp file with validators`() = runTest {
        val downloader = downloaderReturning(200, "hello".toByteArray(), mapOf("ETag" to "\"v1\""))

        val result = downloader.download(DownloadRequest("http://example.com/a.m3u"))

        result as ConditionalFetchResult.Modified
        assertEquals("hello", result.body.readText())
        assertEquals("\"v1\"", result.validators.etag)
        assertEquals(tempDir, result.body.parentFile)
    }

    @Test
    fun `304 returns not modified with the old validators kept`() = runTest {
        val downloader = downloaderReturning(304)

        val result = downloader.download(
            DownloadRequest("http://example.com/a.m3u", validators = HttpValidators(etag = "\"old\"")),
        )

        assertTrue(result is ConditionalFetchResult.NotModified)
        assertEquals("\"old\"", result.validators.etag)
    }

    @Test
    fun `sends conditional and custom headers but drops custom conditional ones`() = runTest {
        var seen: okhttp3.Request? = null
        val downloader = downloaderReturning(200, "x".toByteArray()) { seen = it }

        downloader.download(
            DownloadRequest(
                url = "http://example.com/a.m3u",
                userAgent = "UA",
                referer = "http://ref",
                customHeaders = mapOf("X-Token" to "t", "If-None-Match" to "\"bad\""),
                validators = HttpValidators(etag = "\"good\""),
            ),
        )

        val request = checkNotNull(seen)
        assertEquals("UA", request.header("User-Agent"))
        assertEquals("http://ref", request.header("Referer"))
        assertEquals("t", request.header("X-Token"))
        assertEquals("\"good\"", request.header("If-None-Match"))
    }

    @Test
    fun `http error maps to HttpError and leaves no file`() = runTest {
        val downloader = downloaderReturning(404, "missing".toByteArray())

        try {
            downloader.download(DownloadRequest("http://example.com/a.m3u"))
            fail("expected HttpError")
        } catch (error: DownloadException.HttpError) {
            assertEquals(404, error.code)
        }
        assertTrue(tempDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `empty body is an EmptyResponse and the file is removed`() = runTest {
        val downloader = downloaderReturning(200, ByteArray(0))

        try {
            downloader.download(DownloadRequest("http://example.com/a.m3u"))
            fail("expected EmptyResponse")
        } catch (_: DownloadException.EmptyResponse) {
        }
        assertTrue(tempDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `network failure maps to Unreachable`() = runTest {
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { throw IOException("no route") })
            .build()
        val downloader = StreamingDownloader(client) { tempDir }

        try {
            downloader.download(DownloadRequest("http://example.com/a.m3u"))
            fail("expected Unreachable")
        } catch (error: DownloadException.Unreachable) {
            assertTrue(error.message.orEmpty().contains("no route"))
        }
    }

    @Test
    fun `sweepLeftovers deletes stale temp files and keeps fresh ones`() {
        val now = System.currentTimeMillis()
        val stale = File(tempDir, "dl-old.tmp").apply {
            writeText("stale")
            setLastModified(now - 2 * 60 * 60 * 1000)
        }
        val fresh = File(tempDir, "dl-new.tmp").apply {
            writeText("fresh")
            setLastModified(now)
        }

        downloaderReturning(200).sweepLeftovers(now)

        assertTrue(!stale.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun `MaybeGzip reads plain and gzip files the same`() {
        val plain = File(tempDir, "plain.xml").apply { writeText("<tv/>") }
        val zipped = File(tempDir, "zipped.xml.gz").apply {
            val bytes = ByteArrayOutputStream()
            GZIPOutputStream(bytes).use { it.write("<tv/>".toByteArray()) }
            writeBytes(bytes.toByteArray())
        }

        assertEquals("<tv/>", MaybeGzip.open(plain).use { it.readBytes().decodeToString() })
        assertEquals("<tv/>", MaybeGzip.open(zipped).use { it.readBytes().decodeToString() })
    }

    @Test
    fun `MaybeGzip handles a one byte file`() {
        val tiny = File(tempDir, "tiny").apply { writeText("a") }

        assertEquals("a", MaybeGzip.open(tiny).use { it.readBytes().decodeToString() })
    }
}
