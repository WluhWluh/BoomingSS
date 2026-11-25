package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.BlockProcessMetrics
import com.mardous.booming.core.model.separation.CausalBand5ModelContract

/**
 * Thread-safe consecutive real-time overload tracker (`K = 5` blocks by default).
 */
internal class SeparationOverloadTracker(
    private val consecutiveLimit: Int = DEFAULT_CONSECUTIVE_LIMIT,
) {
    init {
        require(consecutiveLimit > 0) { "consecutiveLimit must be > 0, got $consecutiveLimit" }
    }

    private var consecutiveSlowBlockCount: Int = 0
    private var consecutiveWetUnderrunCount: Int = 0

    @Volatile
    var consecutiveOverloadCount: Int = 0
        private set

    @Volatile
    var lastEffectiveBudgetMs: Double = NOMINAL_BLOCK_DURATION_MS
        private set

    @Volatile
    var lastElapsedMs: Double = 0.0
        private set

    /**
     * Evaluates one processed inference block against the speed-adjusted real-time budget.
     * Returns `true` once [consecutiveOverloadCount] reaches [consecutiveLimit].
     */
    @Synchronized
    fun recordBlock(metrics: BlockProcessMetrics, playbackSpeed: Float = 1.0f): Boolean {
        val budgetMs = effectiveBlockBudgetMs(playbackSpeed)
        lastEffectiveBudgetMs = budgetMs
        lastElapsedMs = metrics.elapsedMs
        if (metrics.elapsedMs > budgetMs) {
            consecutiveSlowBlockCount++
        } else {
            consecutiveSlowBlockCount = 0
        }
        consecutiveOverloadCount = consecutiveSlowBlockCount + consecutiveWetUnderrunCount
        return consecutiveOverloadCount >= consecutiveLimit
    }

    /**
     * Records a post-prefill wet underrun (`R < W`) observed on the audio thread.
     * Returns `true` once [consecutiveOverloadCount] reaches [consecutiveLimit].
     */
    @Synchronized
    fun recordWetUnderrun(playbackSpeed: Float = 1.0f): Boolean {
        lastEffectiveBudgetMs = effectiveBlockBudgetMs(playbackSpeed)
        consecutiveWetUnderrunCount++
        consecutiveOverloadCount = consecutiveSlowBlockCount + consecutiveWetUnderrunCount
        return consecutiveOverloadCount >= consecutiveLimit
    }

    /**
     * Clears the audio-thread wet-underrun streak after a healthy wet output write without
     * erasing the background worker's consecutive slow-block timing streak.
     */
    @Synchronized
    fun recordHealthyOutput() {
        consecutiveWetUnderrunCount = 0
        consecutiveOverloadCount = consecutiveSlowBlockCount
    }

    /** Resets all counters on stream flush, format switch, or session restart. */
    @Synchronized
    fun reset() {
        consecutiveSlowBlockCount = 0
        consecutiveWetUnderrunCount = 0
        consecutiveOverloadCount = 0
        lastEffectiveBudgetMs = NOMINAL_BLOCK_DURATION_MS
        lastElapsedMs = 0.0
    }

    companion object {
        const val DEFAULT_CONSECUTIVE_LIMIT: Int = 5
        const val NOMINAL_BLOCK_DURATION_MS: Double =
            CausalBand5ModelContract.BLOCK_SAMPLES.toDouble() * 1_000.0 /
                CausalBand5ModelContract.SAMPLE_RATE_HZ.toDouble()

        fun effectiveBlockBudgetMs(playbackSpeed: Float): Double {
            val clampedSpeed = if (playbackSpeed.isFinite() && playbackSpeed > 1.0f) {
                playbackSpeed.toDouble()
            } else {
                1.0
            }
            return NOMINAL_BLOCK_DURATION_MS / clampedSpeed
        }
    }
}