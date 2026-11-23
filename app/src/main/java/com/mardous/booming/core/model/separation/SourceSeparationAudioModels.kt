package com.mardous.booming.core.model.separation

/**
 * Pure-Kotlin linear PCM encoding descriptors mirroring Android/Media3 PCM formats
 * without coupling `src/main` DSP code to Android framework or Media3 classes.
 */
enum class PcmEncoding(val bytesPerSample: Int) {
    PCM_8BIT(bytesPerSample = 1),
    PCM_16BIT(bytesPerSample = 2),
    PCM_16BIT_BE(bytesPerSample = 2),
    PCM_24BIT(bytesPerSample = 3),
    PCM_24BIT_BE(bytesPerSample = 3),
    PCM_32BIT(bytesPerSample = 4),
    PCM_32BIT_BE(bytesPerSample = 4),
    PCM_FLOAT(bytesPerSample = 4),
    PCM_64BIT_FLOAT(bytesPerSample = 8),
}

/**
 * Stream format snapshot entering the separation engine from the audio sink boundary.
 *
 * @property channelMask Android `AudioFormat.CHANNEL_OUT_*` position bitmask when provided
 *   by Media3 `Format.channelMask`, or [NO_CHANNEL_MASK] when unspecified.
 * @property outputChannelMapping Optional permutation from Media3 `AudioSinkConfig.outputChannelMapping`
 *   where logical Android output slot `i` reads from physical input slot `outputChannelMapping[i]`.
 */
data class SeparationAudioFormat(
    val sampleRateHz: Int,
    val channelCount: Int,
    val encoding: PcmEncoding,
    val channelMask: Int = NO_CHANNEL_MASK,
    val outputChannelMapping: IntArray? = null,
) {
    val frameSizeBytes: Int
        get() = channelCount * encoding.bytesPerSample

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SeparationAudioFormat) return false
        return sampleRateHz == other.sampleRateHz &&
            channelCount == other.channelCount &&
            encoding == other.encoding &&
            channelMask == other.channelMask &&
            outputChannelMapping.contentEquals(other.outputChannelMapping)
    }

    override fun hashCode(): Int {
        var result = sampleRateHz
        result = 31 * result + channelCount
        result = 31 * result + encoding.hashCode()
        result = 31 * result + channelMask
        result = 31 * result + (outputChannelMapping?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        /** Matches Media3 `Format.NO_VALUE`. */
        const val NO_CHANNEL_MASK = -1
    }
}

enum class EngineFormatFailureReason {
    UNSUPPORTED_SAMPLE_RATE,
    UNSUPPORTED_CHANNEL_COUNT,
    INVALID_CHANNEL_MAPPING,
}

/** Per-block processing telemetry emitted by the streaming engine for overload detection. */
data class BlockProcessMetrics(
    val elapsedMs: Double,
    val budgetMs: Double,
    val rtf: Double,
    val pairCount: Int,
    val nonFiniteRecovered: Boolean,
) {
    val isOverBudget: Boolean
        get() = elapsedMs > budgetMs
}