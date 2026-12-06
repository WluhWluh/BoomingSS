package com.mardous.booming.playback.separation

/**
 * Multi-point full-buffer upper-envelope calibrator and adaptive soft-queue throttle controller
 * governing `SourceSeparationAudioSink`'s steady-state write pacing.
 */
internal class DownstreamLatencyCalibrator(
    private val minCalibrationSamples: Int = DEFAULT_MIN_CALIBRATION_SAMPLES,
    private val minCalibrationSpanUs: Long = DEFAULT_MIN_CALIBRATION_SPAN_US,
    private val minAdvancingMarginUs: Long = DEFAULT_MIN_ADVANCING_MARGIN_US,
    private val maxDownstreamWallUs: Long = DEFAULT_MAX_DOWNSTREAM_WALL_US,
    private val initialTargetInnerQueueWallUs: Long = DEFAULT_TARGET_INNER_QUEUE_WALL_US,
    private val relaxedTargetInnerQueueWallUs: Long = DEFAULT_RELAXED_INNER_QUEUE_WALL_US,
    private val underrunBumpWallUs: Long = DEFAULT_UNDERRUN_BUMP_WALL_US,
    private val lowHeadroomThresholdWallUs: Long = DEFAULT_LOW_HEADROOM_THRESHOLD_WALL_US,
    private val steadyAudioTrackBufferCapUs: Long = DEFAULT_STEADY_BUFFER_CAP_US,
    private val transitionAudioTrackBufferCapUs: Long = DEFAULT_TRANSITION_BUFFER_CAP_US,
    private val routeSettleDelayUs: Long = DEFAULT_ROUTE_SETTLE_DELAY_US,
) {
    enum class ThrottleTier {
        NORMAL_150MS,
        RELAXED_250MS,
        UNTHROTTLED,
    }

    var isCalibrationArmed: Boolean = true
        private set

    var isCalibrated: Boolean = false
        private set

    var calibratedDownstreamWallUs: Long = 0L
        private set

    var hasStartedAdvancing: Boolean = false
        private set

    var throttleTier: ThrottleTier = ThrottleTier.NORMAL_150MS
        private set

    var underrunCount: Int = 0
        private set

    private var sampleCount: Int = 0
    private var firstSampleWallUs: Long = TIME_UNSET
    private var maxSampleDownstreamWallUs: Long = 0L
    private var sampleFloorWallUs: Long = 0L
    private var needsRouteSettle: Boolean = false
    private var routeSettleStartWallUs: Long = TIME_UNSET

    /** Full session reset when leaving separation completely into `BYPASS`. */
    fun resetSession() {
        throttleTier = ThrottleTier.NORMAL_150MS
        underrunCount = 0
        calibratedDownstreamWallUs = 0L
        sampleFloorWallUs = 0L
        hasStartedAdvancing = false
        needsRouteSettle = false
        routeSettleStartWallUs = TIME_UNSET
        armCalibration(keepFloor = false)
    }

    /**
     * Called on `flush()`, format-changing `configure()`, or `onAudioTrackInitialized()`: clears
     * advancing state and arms fresh full-buffer calibration without resetting session tier.
     */
    fun onStreamReset() {
        hasStartedAdvancing = false
        needsRouteSettle = false
        routeSettleStartWallUs = TIME_UNSET
        armCalibration(keepFloor = false)
    }

    /**
     * Called when the active audio output route changes (e.g. speaker, wired headset, Bluetooth):
     * resets route-specific throttle degradation and waits through a brief HAL settle window before
     * sampling the new output route.
     */
    fun onAudioRouteChanged() {
        throttleTier = ThrottleTier.NORMAL_150MS
        underrunCount = 0
        needsRouteSettle = true
        routeSettleStartWallUs = TIME_UNSET
        armCalibration(keepFloor = false)
    }

    /**
     * Called when playback speed changes (e.g. `1.0x <-> 1.5x`): keeps playback advancing smoothly
     * while waiting through the speed-processor transition before re-sampling downstream latency.
     */
    fun onPlaybackSpeedChanged() {
        needsRouteSettle = true
        routeSettleStartWallUs = TIME_UNSET
        armCalibration(keepFloor = false)
    }

    /** Updates [hasStartedAdvancing] from the latest `inner.getCurrentPositionUs()` reading. */
    fun observePlaybackPosition(
        firstWrittenPtsUs: Long,
        innerPosUs: Long,
        isPlaying: Boolean,
    ) {
        if (isPlaying && firstWrittenPtsUs != TIME_UNSET && innerPosUs != TIME_UNSET && innerPosUs > firstWrittenPtsUs) {
            hasStartedAdvancing = true
        }
    }

    /**
     * Records a physically-full inner buffer observation (`inner.handleBuffer() == false`).
     * Returns `true` on the exact call that locks the multi-point upper-envelope calibration.
     */
    fun onInnerBufferFull(
        lastWrittenEndPtsUs: Long,
        firstWrittenPtsUs: Long,
        innerPosUs: Long,
        innerBufferSizeUs: Long,
        playbackSpeed: Float,
        isPlaying: Boolean,
        nowWallUs: Long,
    ): Boolean {
        observePlaybackPosition(firstWrittenPtsUs, innerPosUs, isPlaying)
        if (!isPlaying || throttleTier == ThrottleTier.UNTHROTTLED) {
            return false
        }
        if (firstWrittenPtsUs == TIME_UNSET || innerPosUs == TIME_UNSET || innerBufferSizeUs <= 0L) {
            return false
        }
        if (innerPosUs < firstWrittenPtsUs + minAdvancingMarginUs) {
            return false
        }
        if (needsRouteSettle) {
            if (routeSettleStartWallUs == TIME_UNSET) {
                routeSettleStartWallUs = nowWallUs
                return false
            }
            if ((nowWallUs - routeSettleStartWallUs).coerceAtLeast(0L) < routeSettleDelayUs) {
                return false
            }
            needsRouteSettle = false
            routeSettleStartWallUs = TIME_UNSET
        }

        val diffWallUs = computeDiffWallUs(lastWrittenEndPtsUs, innerPosUs, playbackSpeed)
        val downstreamSampleUs = (diffWallUs - innerBufferSizeUs).coerceAtLeast(0L)

        if (!isCalibrationArmed) {
            if (isCalibrated && downstreamSampleUs > calibratedDownstreamWallUs) {
                val raised = downstreamSampleUs.coerceAtMost(maxDownstreamWallUs)
                calibratedDownstreamWallUs = raised
                sampleFloorWallUs = maxOf(sampleFloorWallUs, raised)
            }
            return false
        }

        if (sampleCount == 0) {
            firstSampleWallUs = nowWallUs
            maxSampleDownstreamWallUs = maxOf(sampleFloorWallUs, downstreamSampleUs)
        } else {
            maxSampleDownstreamWallUs = maxOf(maxSampleDownstreamWallUs, downstreamSampleUs)
        }
        sampleCount++

        val spanUs = (nowWallUs - firstSampleWallUs).coerceAtLeast(0L)
        if (sampleCount >= minCalibrationSamples && spanUs >= minCalibrationSpanUs) {
            calibratedDownstreamWallUs = maxSampleDownstreamWallUs.coerceIn(0L, maxDownstreamWallUs)
            isCalibrationArmed = false
            isCalibrated = true
            return true
        }
        return false
    }

    /**
     * Evaluates whether steady-state writes to `inner` should pause to preserve slider
     * responsiveness without starving the hardware `AudioTrack`.
     */
    fun shouldThrottle(
        lastWrittenEndPtsUs: Long,
        firstWrittenPtsUs: Long,
        innerPosUs: Long,
        playbackSpeed: Float,
        isPlaying: Boolean,
    ): Boolean {
        observePlaybackPosition(firstWrittenPtsUs, innerPosUs, isPlaying)
        if (!isPlaying || !hasStartedAdvancing || !isCalibrated || isCalibrationArmed) {
            return false
        }
        val targetQueueUs = currentTargetInnerQueueWallUs() ?: return false
        if (innerPosUs == TIME_UNSET) {
            return false
        }

        val diffWallUs = computeDiffWallUs(lastWrittenEndPtsUs, innerPosUs, playbackSpeed)
        val estimatedInnerQueueUs = diffWallUs - calibratedDownstreamWallUs
        if (estimatedInnerQueueUs < lowHeadroomThresholdWallUs) {
            escalateThrottleTier()
            return false
        }
        return diffWallUs >= calibratedDownstreamWallUs + targetQueueUs
    }

    /**
     * Self-heals upon an unexpected `AudioSink.Listener.onUnderrun()` callback.
     */
    fun onUnderrun() {
        underrunCount++
        val bumped = (calibratedDownstreamWallUs + underrunBumpWallUs).coerceAtMost(maxDownstreamWallUs)
        calibratedDownstreamWallUs = bumped
        sampleFloorWallUs = bumped

        if (underrunCount >= 2) {
            escalateThrottleTier()
        }
        if (throttleTier != ThrottleTier.UNTHROTTLED) {
            armCalibration(keepFloor = true)
        } else {
            isCalibrationArmed = false
            isCalibrated = false
        }
    }

    /** Returns the active soft inner queue target in wall microseconds, or `null` when unthrottled. */
    fun currentTargetInnerQueueWallUs(): Long? = when (throttleTier) {
        ThrottleTier.NORMAL_150MS -> initialTargetInnerQueueWallUs
        ThrottleTier.RELAXED_250MS -> relaxedTargetInnerQueueWallUs
        ThrottleTier.UNTHROTTLED -> null
    }

    /**
     * Computes the `getAudioTrackBufferSizeUs()` value reported to Media3's renderers to tune
     * wake-up cadence without modifying the global `DefaultAudioTrackBufferSizeProvider`.
     */
    fun effectiveAudioTrackBufferSizeUs(
        innerBufferSizeUs: Long,
        isSteadyThrottledPhase: Boolean,
        isTransitionPhase: Boolean,
    ): Long {
        if (isTransitionPhase) {
            return if (innerBufferSizeUs > 0L) {
                minOf(innerBufferSizeUs, transitionAudioTrackBufferCapUs)
            } else {
                transitionAudioTrackBufferCapUs
            }
        }
        if (isSteadyThrottledPhase && hasStartedAdvancing && throttleTier != ThrottleTier.UNTHROTTLED) {
            return if (innerBufferSizeUs > 0L) {
                minOf(innerBufferSizeUs, steadyAudioTrackBufferCapUs)
            } else {
                steadyAudioTrackBufferCapUs
            }
        }
        return innerBufferSizeUs
    }

    private fun armCalibration(keepFloor: Boolean) {
        isCalibrationArmed = true
        isCalibrated = false
        sampleCount = 0
        firstSampleWallUs = TIME_UNSET
        maxSampleDownstreamWallUs = if (keepFloor) sampleFloorWallUs else 0L
        if (!keepFloor) {
            sampleFloorWallUs = 0L
        }
    }

    private fun escalateThrottleTier() {
        throttleTier = when (throttleTier) {
            ThrottleTier.NORMAL_150MS -> ThrottleTier.RELAXED_250MS
            ThrottleTier.RELAXED_250MS -> ThrottleTier.UNTHROTTLED
            ThrottleTier.UNTHROTTLED -> ThrottleTier.UNTHROTTLED
        }
    }

    companion object {
        /** Matches Media3 `C.TIME_UNSET` without coupling this primitive to Media3 classes. */
        const val TIME_UNSET: Long = Long.MIN_VALUE + 1L

        const val DEFAULT_MIN_CALIBRATION_SAMPLES: Int = 4
        const val DEFAULT_MIN_CALIBRATION_SPAN_US: Long = 600_000L
        const val DEFAULT_MIN_ADVANCING_MARGIN_US: Long = 450_000L
        const val DEFAULT_ROUTE_SETTLE_DELAY_US: Long = 350_000L
        const val DEFAULT_MAX_DOWNSTREAM_WALL_US: Long = 600_000L
        const val DEFAULT_TARGET_INNER_QUEUE_WALL_US: Long = 150_000L
        const val DEFAULT_RELAXED_INNER_QUEUE_WALL_US: Long = 250_000L
        const val DEFAULT_UNDERRUN_BUMP_WALL_US: Long = 80_000L
        const val DEFAULT_LOW_HEADROOM_THRESHOLD_WALL_US: Long = 30_000L
        const val DEFAULT_STEADY_BUFFER_CAP_US: Long = 40_000L
        const val DEFAULT_TRANSITION_BUFFER_CAP_US: Long = 20_000L
        private const val MIN_PLAYBACK_SPEED: Float = 0.1f

        fun computeDiffWallUs(
            lastWrittenEndPtsUs: Long,
            innerPosUs: Long,
            playbackSpeed: Float,
        ): Long {
            val diffMediaUs = (lastWrittenEndPtsUs - innerPosUs).coerceAtLeast(0L)
            val safeSpeed = if (playbackSpeed.isFinite()) {
                playbackSpeed.coerceAtLeast(MIN_PLAYBACK_SPEED)
            } else {
                1.0f
            }
            return (diffMediaUs.toDouble() / safeSpeed.toDouble()).toLong()
        }
    }
}