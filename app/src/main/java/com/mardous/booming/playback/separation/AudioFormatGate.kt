package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.EngineFormatFailureReason
import com.mardous.booming.core.model.separation.SeparationAudioFormat

sealed interface AudioFormatValidationResult {
    data class Supported(
        val format: SeparationAudioFormat,
        val plan: ChannelPairPlan,
    ) : AudioFormatValidationResult

    data class Unsupported(
        val reason: EngineFormatFailureReason,
        val detail: String,
    ) : AudioFormatValidationResult
}

/**
 * Validates incoming linear PCM formats against the causal separation engine's boundaries
 * (`16..192 kHz`, `1..24` channels, valid bijection mapping if present) and resolves the
 * corresponding [ChannelPairPlan].
 */
object AudioFormatGate {
    const val MIN_SAMPLE_RATE_HZ = 16_000
    const val MAX_SAMPLE_RATE_HZ = 192_000
    const val MIN_CHANNEL_COUNT = 1
    const val MAX_CHANNEL_COUNT = 24

    fun validate(format: SeparationAudioFormat): AudioFormatValidationResult {
        if (format.sampleRateHz !in MIN_SAMPLE_RATE_HZ..MAX_SAMPLE_RATE_HZ) {
            return AudioFormatValidationResult.Unsupported(
                reason = EngineFormatFailureReason.UNSUPPORTED_SAMPLE_RATE,
                detail = "Sample rate ${format.sampleRateHz} Hz outside [$MIN_SAMPLE_RATE_HZ, $MAX_SAMPLE_RATE_HZ]",
            )
        }
        if (format.channelCount !in MIN_CHANNEL_COUNT..MAX_CHANNEL_COUNT) {
            return AudioFormatValidationResult.Unsupported(
                reason = EngineFormatFailureReason.UNSUPPORTED_CHANNEL_COUNT,
                detail = "Channel count ${format.channelCount} outside [$MIN_CHANNEL_COUNT, $MAX_CHANNEL_COUNT]",
            )
        }
        val mapping = format.outputChannelMapping
        if (mapping != null && !isValidChannelMapping(format.channelCount, mapping)) {
            return AudioFormatValidationResult.Unsupported(
                reason = EngineFormatFailureReason.INVALID_CHANNEL_MAPPING,
                detail = "outputChannelMapping ${mapping.contentToString()} is not a valid bijection for ${format.channelCount} channels",
            )
        }
        val plan = ChannelPairPlan.resolve(
            channelCount = format.channelCount,
            channelMask = format.channelMask,
            outputChannelMapping = mapping,
        )
        return AudioFormatValidationResult.Supported(format = format, plan = plan)
    }

    internal fun isValidChannelMapping(channelCount: Int, mapping: IntArray): Boolean {
        if (mapping.size != channelCount) return false
        val seen = BooleanArray(channelCount)
        for (phys in mapping) {
            if (phys !in 0 until channelCount || seen[phys]) return false
            seen[phys] = true
        }
        return true
    }
}