package com.mardous.booming.core.model.separation

/**
 * Linear gain pair applied to aligned `(vocal, accomp)` stems before PCM quantization.
 */
data class StemMixGains(
    val vocalGain: Float,
    val accompGain: Float,
)

/**
 * Bidirectional single-slider mix curve mapping `blend in [0f, 1f]` to `(vocalGain, accompGain)`.
 */
object SourceSeparationMixCurve {
    const val PURE_VOCAL_BLEND: Float = 0.0f
    const val DEFAULT_BLEND: Float = 0.5f
    const val PURE_ACCOMP_BLEND: Float = 1.0f

    val UNITY_GAINS: StemMixGains = StemMixGains(vocalGain = 1.0f, accompGain = 1.0f)

    fun sanitizeBlend(blend: Float): Float {
        if (!blend.isFinite()) return DEFAULT_BLEND
        return blend.coerceIn(PURE_VOCAL_BLEND, PURE_ACCOMP_BLEND)
    }

    fun gainsForBlend(blend: Float): StemMixGains {
        val clamped = sanitizeBlend(blend)
        val vocalGain = if (clamped <= DEFAULT_BLEND) {
            1.0f
        } else {
            (2.0f * (1.0f - clamped)).coerceIn(0.0f, 1.0f)
        }
        val accompGain = if (clamped >= DEFAULT_BLEND) {
            1.0f
        } else {
            (2.0f * clamped).coerceIn(0.0f, 1.0f)
        }
        return StemMixGains(vocalGain = vocalGain, accompGain = accompGain)
    }
}

/**
 * Coarse session phase exposed to UI / playback observers.
 */
enum class SeparationSessionPhase {
    IDLE,
    LOADING_MODEL,
    PREFILLING,
    RUNNING_WET,
    GRACE_UNITY,
    BYPASS_UNSUPPORTED,
    DEGRADED,
}

/**
 * Reason why the current track entered [SeparationSessionPhase.BYPASS_UNSUPPORTED].
 */
enum class SeparationUnsupportedReason {
    FORMAT_OR_CHANNEL_UNSUPPORTED,
    PASSTHROUGH_NO_PCM_FALLBACK,
    OPUS_AMBISONICS,
}

/**
 * Interaction point that triggered an unsupported-track user notification.
 */
enum class UnsupportedNoticeTrigger {
    ENABLED_ON_UNSUPPORTED_TRACK,
    TRACK_CHANGED_TO_UNSUPPORTED,
    BLEND_COMMITTED_WHILE_UNSUPPORTED,
}

/**
 * Transient one-shot playback events consumed on the main thread for user feedback.
 */
sealed interface SeparationPlaybackEvent {
    data class UnsupportedTrackBypassed(
        val reason: SeparationUnsupportedReason,
        val trigger: UnsupportedNoticeTrigger,
    ) : SeparationPlaybackEvent

    data class OverloadAutoDisabled(
        val consecutiveOverloadBlocks: Int,
        val lastElapsedMs: Double,
        val effectiveBudgetMs: Double,
    ) : SeparationPlaybackEvent

    data class SessionInitFailed(
        val reason: SessionCreationFailureReason,
        val detail: String? = null,
    ) : SeparationPlaybackEvent

    data class RuntimeFaultDisabled(
        val detail: String? = null,
    ) : SeparationPlaybackEvent

    data object BitPerfectConflictDisabled : SeparationPlaybackEvent
}