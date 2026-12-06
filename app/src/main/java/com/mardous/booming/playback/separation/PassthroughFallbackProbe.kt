package com.mardous.booming.playback.separation

import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Probes whether a compressed audio MIME type has a local PCM decoder fallback (via Jellyfin
 * FFmpeg or a non-passthrough `MediaCodec` decoder) so `SourceSeparationAudioSink` never breaks
 * passthrough-only playback on Android TV / HDMI receivers.
 */
internal interface PassthroughFallbackProbe {
    /**
     * Returns `true` if [sampleMimeType] is already linear PCM (`audio/raw`) or can be decoded to
     * local PCM on this device, and `false` if blocking passthrough would make the track unplayable.
     */
    fun hasLocalPcmDecoder(sampleMimeType: String?): Boolean
}

/**
 * Default cached implementation combining Jellyfin [FfmpegLibrary] and Media3 [MediaCodecSelector].
 */
@OptIn(UnstableApi::class)
internal class DefaultPassthroughFallbackProbe(
    private val ffmpegSupports: (String) -> Boolean = ::defaultFfmpegSupports,
    private val mediaCodecHasPcmDecoder: (String) -> Boolean = ::defaultMediaCodecHasPcmDecoder,
) : PassthroughFallbackProbe {

    private val cache = ConcurrentHashMap<String, Boolean>()

    override fun hasLocalPcmDecoder(sampleMimeType: String?): Boolean {
        if (sampleMimeType.isNullOrBlank()) return false
        if (MimeTypes.AUDIO_RAW.equals(sampleMimeType, ignoreCase = true)) return true

        val normalized = sampleMimeType.lowercase(Locale.ROOT)
        return cache.computeIfAbsent(normalized) { mime ->
            probeMimeWithFallbacks(mime)
        }
    }

    private fun probeMimeWithFallbacks(mime: String): Boolean {
        if (hasDecoderForExactMime(mime)) return true
        // Dolby Atmos E-AC-3 JOC decodes via base E-AC-3 core when a JOC-specific decoder is absent.
        if (mime == MimeTypes.AUDIO_E_AC3_JOC) {
            return hasDecoderForExactMime(MimeTypes.AUDIO_E_AC3)
        }
        return false
    }

    private fun hasDecoderForExactMime(mime: String): Boolean {
        val ffmpegOk = runCatching { ffmpegSupports(mime) }.getOrDefault(false)
        if (ffmpegOk) return true
        return runCatching { mediaCodecHasPcmDecoder(mime) }.getOrDefault(false)
    }

    companion object {
        private fun defaultFfmpegSupports(mime: String): Boolean {
            return FfmpegLibrary.isAvailable() && FfmpegLibrary.supportsFormat(mime)
        }

        private fun defaultMediaCodecHasPcmDecoder(mime: String): Boolean {
            val infos = MediaCodecSelector.DEFAULT.getDecoderInfos(
                mime,
                /* requiresSecureDecoder = */ false,
                /* requiresTunnelingDecoder = */ false,
            )
            return infos.any { info ->
                !info.name.contains("passthrough", ignoreCase = true)
            }
        }
    }
}