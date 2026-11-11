package com.iptvcinema.tv.core.player

import androidx.media3.common.MimeTypes
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoftwareAudioDecodingTest {
    private val softwareDecodesEverything: (String) -> Boolean = { true }
    private val softwareDecodesNothing: (String) -> Boolean = { false }

    @Test
    fun surroundFormatsSkipHardwareDecodersWhenSoftwareCanDecode() {
        listOf(
            MimeTypes.AUDIO_AC3,
            MimeTypes.AUDIO_E_AC3,
            MimeTypes.AUDIO_E_AC3_JOC,
            MimeTypes.AUDIO_AC4,
            MimeTypes.AUDIO_DTS,
            MimeTypes.AUDIO_DTS_HD,
            MimeTypes.AUDIO_TRUEHD,
        ).forEach { mime ->
            assertTrue(
                "$mime should use the software decoder",
                SoftwareAudioDecoding.skipsHardwareDecoder(mime, softwareDecodesEverything),
            )
        }
    }

    @Test
    fun surroundFormatKeepsHardwareDecoderWhenSoftwareCannotDecode() {
        assertFalse(SoftwareAudioDecoding.skipsHardwareDecoder(MimeTypes.AUDIO_DTS, softwareDecodesNothing))
    }

    @Test
    fun onlyTheUnsupportedSurroundFormatKeepsHardwareDecoder() {
        val decodesDolbyOnly: (String) -> Boolean = { it != MimeTypes.AUDIO_DTS }
        assertTrue(SoftwareAudioDecoding.skipsHardwareDecoder(MimeTypes.AUDIO_E_AC3, decodesDolbyOnly))
        assertFalse(SoftwareAudioDecoding.skipsHardwareDecoder(MimeTypes.AUDIO_DTS, decodesDolbyOnly))
    }

    @Test
    fun commonFormatsKeepHardwareDecoders() {
        listOf(
            MimeTypes.AUDIO_AAC,
            MimeTypes.AUDIO_MPEG,
            MimeTypes.AUDIO_OPUS,
            MimeTypes.VIDEO_H264,
            MimeTypes.VIDEO_H265,
        ).forEach { mime ->
            assertFalse(
                "$mime should keep the hardware decoder",
                SoftwareAudioDecoding.skipsHardwareDecoder(mime, softwareDecodesEverything),
            )
        }
    }

    @Test
    fun missingMimeTypeKeepsHardwareDecoders() {
        assertFalse(SoftwareAudioDecoding.skipsHardwareDecoder("", softwareDecodesEverything))
    }
}
