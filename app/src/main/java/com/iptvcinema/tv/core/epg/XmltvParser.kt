package com.iptvcinema.tv.core.epg

import com.iptvcinema.tv.core.database.entity.LocalChannelEntity
import com.iptvcinema.tv.core.database.entity.LocalProgramEntity
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

/**
 * Reads XMLTV from a stream and hands programs back in batches, so the whole file and the whole
 * program list never sit in memory together. Only programs for known channels inside the ingest
 * window are kept.
 */
@Singleton
class XmltvParser internal constructor(
    private val newParser: () -> XmlPullParser,
) {
    @Inject
    constructor() : this({ XmlPullParserFactory.newInstance().newPullParser() })

    /** Returns how many programs were handed to [onBatch]. */
    suspend fun parse(
        sourceId: String,
        input: InputStream,
        channels: List<LocalChannelEntity>,
        nowMs: Long = System.currentTimeMillis(),
        batchSize: Int = DEFAULT_BATCH_SIZE,
        deviceZone: ZoneId = ZoneId.systemDefault(),
        onBatch: suspend (List<LocalProgramEntity>) -> Unit,
    ): Int {
        val channelLookup = buildChannelLookup(channels)
        val parser = newParser().apply { setInput(input, null) }
        val batch = ArrayList<LocalProgramEntity>(batchSize)
        var total = 0
        var current: ProgrammeDraft? = null

        suspend fun flush() {
            if (batch.isEmpty()) return
            currentCoroutineContext().ensureActive()
            onBatch(batch.toList())
            total += batch.size
            batch.clear()
        }

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "programme" -> current = ProgrammeDraft(
                        channelXmlId = parser.getAttributeValue(null, "channel"),
                        startMs = parseXmltvDate(parser.getAttributeValue(null, "start"), deviceZone),
                        endMs = parseXmltvDate(parser.getAttributeValue(null, "stop"), deviceZone),
                    )
                    "title" -> if (current != null) {
                        current = current.copy(title = parser.nextText().trim())
                    }
                    "desc" -> if (current != null) {
                        current = current.copy(description = parser.nextText().trim())
                    }
                }
                XmlPullParser.END_TAG -> if (parser.name == "programme") {
                    current?.toEntity(sourceId, channelLookup, nowMs)?.let { batch += it }
                    current = null
                    if (batch.size >= batchSize) flush()
                }
            }
            eventType = parser.next()
        }
        flush()
        return total
    }

    private data class ProgrammeDraft(
        val channelXmlId: String?,
        val startMs: Long?,
        val endMs: Long?,
        val title: String? = null,
        val description: String? = null,
    ) {
        fun toEntity(
            sourceId: String,
            channelLookup: Map<String, String>,
            nowMs: Long,
        ): LocalProgramEntity? {
            val channelId = channelXmlId?.let { channelLookup[it] } ?: return null
            val start = startMs ?: return null
            val end = endMs ?: return null
            if (!isProgramInIngestWindow(start, end, nowMs)) return null
            return LocalProgramEntity(
                id = "${channelId}_$start",
                sourceId = sourceId,
                channelId = channelId,
                title = title?.takeIf { it.isNotBlank() } ?: "Unknown",
                description = description?.takeIf { it.isNotBlank() },
                startEpochMs = start,
                endEpochMs = end,
            )
        }
    }

    companion object {
        const val DEFAULT_BATCH_SIZE = 2_000
        private const val WINDOW_PAST_MS = EpgRetention.PAST_MS
        private const val WINDOW_FUTURE_MS = 48L * 60 * 60 * 1000
        private val DATE_PATTERN = Regex("""^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})?\s*([+-]\d{2}:?\d{2})?""")

        /**
         * XMLTV times look like `20240101203000 +0200`. The offset wins when present; the device
         * zone is only a fallback for feeds that leave it out.
         */
        internal fun parseXmltvDate(value: String?, deviceZone: ZoneId): Long? {
            val match = value?.trim()?.let { DATE_PATTERN.find(it) } ?: return null
            val parts = match.groupValues
            return runCatching {
                val local = LocalDateTime.of(
                    parts[1].toInt(),
                    parts[2].toInt(),
                    parts[3].toInt(),
                    parts[4].toInt(),
                    parts[5].toInt(),
                    parts[6].ifEmpty { "0" }.toInt(),
                )
                val zone: ZoneId = parts[7].takeIf { it.isNotEmpty() }
                    ?.let { ZoneOffset.of(it.withOffsetColon()) }
                    ?: deviceZone
                local.atZone(zone).toInstant().toEpochMilli()
            }.getOrNull()
        }

        private fun String.withOffsetColon(): String =
            if (contains(':')) this else "${substring(0, 3)}:${substring(3)}"

        internal fun isProgramInIngestWindow(startMs: Long, endMs: Long, nowMs: Long): Boolean {
            val windowStartMs = nowMs - WINDOW_PAST_MS
            val windowEndMs = nowMs + WINDOW_FUTURE_MS
            return endMs > windowStartMs && startMs < windowEndMs
        }

        internal fun buildChannelLookup(channels: List<LocalChannelEntity>): Map<String, String> {
            val lookup = mutableMapOf<String, String>()
            channels.forEach { channel ->
                channel.tvgId?.let { lookup[it] = channel.id }
                lookup[channel.id] = channel.id
                lookup[normalizeName(channel.name)] = channel.id
            }
            return lookup
        }

        internal fun normalizeName(value: String): String =
            value.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "")
    }
}
