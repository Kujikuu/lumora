package com.iptvcinema.tv.core.network

import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Opens a downloaded file, unzipping it on the fly when it is gzip. Providers often serve EPG as
 * `.xml.gz` with `application/gzip`, which OkHttp does not unzip, so we check the magic bytes.
 */
object MaybeGzip {
    private const val MAGIC_FIRST = 0x1f
    private const val MAGIC_SECOND = 0x8b
    private const val BUFFER_BYTES = 64 * 1024

    fun open(file: File): InputStream = wrap(file.inputStream())

    fun wrap(input: InputStream): InputStream {
        val buffered = BufferedInputStream(input, BUFFER_BYTES)
        buffered.mark(2)
        val first = buffered.read()
        val second = buffered.read()
        buffered.reset()
        return if (first == MAGIC_FIRST && second == MAGIC_SECOND) {
            BufferedInputStream(GZIPInputStream(buffered, BUFFER_BYTES), BUFFER_BYTES)
        } else {
            buffered
        }
    }
}
