package com.iptvcinema.tv.core.player

import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.decoder.ffmpeg.FfmpegLibrary

/**
 * Surround formats are decoded in the app (FFmpeg) instead of by the device.
 *
 * Some TV chips (Realtek RTD28xx, seen on Haier/Toptech sets) decode 5.1 Dolby to six
 * channels and then keep only front left and right, so the centre channel, which carries
 * the dialogue, is lost. Decoding in software hands Android plain multichannel PCM, and the
 * platform mixer folds it down to stereo correctly. Passthrough to an HDMI receiver is not
 * affected: that path never uses a decoder.
 */
@OptIn(UnstableApi::class)
object SoftwareAudioDecoding {
    private val SOFTWARE_DECODED_MIME_TYPES = setOf(
        MimeTypes.AUDIO_AC3,
        MimeTypes.AUDIO_E_AC3,
        MimeTypes.AUDIO_E_AC3_JOC,
        MimeTypes.AUDIO_AC4,
        MimeTypes.AUDIO_DTS,
        MimeTypes.AUDIO_DTS_HD,
        MimeTypes.AUDIO_DTS_EXPRESS,
        MimeTypes.AUDIO_TRUEHD,
    )

    /**
     * True when [mimeType] is a surround format that [softwareCanDecode] handles. A format the
     * software decoder cannot play keeps the device decoder, so it never ends up silent.
     */
    fun skipsHardwareDecoder(mimeType: String, softwareCanDecode: (String) -> Boolean): Boolean =
        mimeType in SOFTWARE_DECODED_MIME_TYPES && softwareCanDecode(mimeType)

    private fun ffmpegCanDecode(mimeType: String): Boolean =
        FfmpegLibrary.isAvailable() && FfmpegLibrary.supportsFormat(mimeType)

    /** Hides the device decoders for surround formats, so the FFmpeg renderer takes them. */
    val codecSelector: MediaCodecSelector =
        MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            if (skipsHardwareDecoder(mimeType, ::ffmpegCanDecode)) {
                emptyList<MediaCodecInfo>()
            } else {
                MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            }
        }
}
