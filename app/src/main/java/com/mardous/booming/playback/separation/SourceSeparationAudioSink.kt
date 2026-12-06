package com.mardous.booming.playback.separation

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.EngineFormatFailureReason
import com.mardous.booming.core.model.separation.PcmEncoding
import com.mardous.booming.core.model.separation.SeparationAudioFormat
import com.mardous.booming.core.model.separation.SeparationSessionPhase
import com.mardous.booming.core.model.separation.SeparationUnsupportedReason
import com.mardous.booming.core.model.separation.SourceSeparationMixCurve
import com.mardous.booming.core.model.separation.StemMixGains
import com.mardous.booming.core.model.separation.UnsupportedNoticeTrigger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil

/**
 * State and transient-event observer notified by [SourceSeparationAudioSink].
 */
internal interface SeparationSinkCallbacks {
    fun onSessionPhaseChanged(phase: SeparationSessionPhase, isAudioOffloadBlocked: Boolean) {}
    fun onPlaybackActiveChanged(isPlaying: Boolean) {}
    fun onUnsupportedTrackBypassed(
        reason: SeparationUnsupportedReason,
        trigger: UnsupportedNoticeTrigger,
    ) {}
    fun onOverloadDetected(
        consecutiveCount: Int,
        lastElapsedMs: Double,
        effectiveBudgetMs: Double,
    ) {}
}

/**
 * Real-time causal source-separation decorator wrapping Media3's `DefaultAudioSink`.
 *
 * Sits upstream of `Balance`, `ReplayGain`, `SkipSilence`, `Sonic`, and system `AudioEffect`
 * chains while remaining natively compatible with `audioFloatOutput` Hi-Res PCM pipelines.
 */
@OptIn(UnstableApi::class)
internal class SourceSeparationAudioSink(
    private val inner: AudioSink,
    private val trackBridge: SeparationTrackBridge,
    private val passthroughProbe: PassthroughFallbackProbe,
    private val workerExecutor: SeparationWorkerExecutor,
    private val wetStemRingBuffer: WetStemRingBuffer,
    private val overloadTracker: SeparationOverloadTracker,
    private val calibrator: DownstreamLatencyCalibrator = DownstreamLatencyCalibrator(),
    private val callbacks: SeparationSinkCallbacks = object : SeparationSinkCallbacks {},
    private val isPausedRefillEligible: () -> Boolean = { false },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val prefillMaxMs: Long = DEFAULT_PREFILL_MAX_MS,
    private val absorbLeadWaitMaxMs: Long = DEFAULT_ABSORB_LEAD_WAIT_MAX_MS,
    private val eosHardTimeoutMs: Long = DEFAULT_EOS_HARD_TIMEOUT_MS,
    private val pausedRefillTargetUs: Long = DEFAULT_PAUSED_REFILL_TARGET_US,
    private val graceReleaseDelayMs: Long = SeparationWorkerExecutor.DEFAULT_GRACE_RELEASE_DELAY_MS,
) : ForwardingAudioSink(inner) {

    internal enum class SinkState {
        BYPASS,
        BYPASS_UNSUPPORTED,
        PREFILL_WET,
        ABSORB_LEAD,
        PRIME_DRY,
        RUN_WET,
        GRACE_UNITY,
        DRAIN_TO_BYPASS,
    }

    private enum class DrainTarget {
        BYPASS,
        BYPASS_UNSUPPORTED,
    }

    private sealed interface ControlCommand {
        data object Enable : ControlCommand
        data object ManualDisable : ControlCommand
        data object ForceDisable : ControlCommand
        data object GraceExpired : ControlCommand
        data class FormatRejected(
            val generation: Long,
            val unsupportedReason: SeparationUnsupportedReason,
            val alreadyNotified: Boolean,
        ) : ControlCommand
    }

    private data class FormatEvaluation(
        val audioSinkConfig: AudioSink.AudioSinkConfig,
        val periodUid: Any?,
        val separationFormat: SeparationAudioFormat?,
        val unsupportedReason: SeparationUnsupportedReason?,
    ) {
        val isSupported: Boolean
            get() = separationFormat != null && unsupportedReason == null
    }

    private sealed interface BoundaryEvent {
        val boundaryFrame: Long

        data class OutputStreamOffset(
            override val boundaryFrame: Long,
            val offsetUs: Long,
        ) : BoundaryEvent

        data class Discontinuity(
            override val boundaryFrame: Long,
            var newAnchorPtsUs: Long = DownstreamLatencyCalibrator.TIME_UNSET,
        ) : BoundaryEvent

        data class SameFormatConfig(
            override val boundaryFrame: Long,
            val config: AudioSink.AudioSinkConfig,
        ) : BoundaryEvent
    }

    private data class PendingCrossFormatTransition(
        val evaluation: FormatEvaluation,
        val outputStreamOffsetUs: Long?,
        val eosStartMs: Long,
    )

    // Audio-thread owned DSP bridge buffers.
    private val dryRing = DryHistoryRingBuffer()
    private val gainMixer = StemGainRampMixer()
    private var wetVocalScratch: FloatArray = EMPTY_FLOATS
    private var wetAccompScratch: FloatArray = EMPTY_FLOATS
    private var outputByteBuffer: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())

    // Single outer listener wrapper preserved across MediaCodecAudioRenderer <-> FfmpegAudioRenderer swaps.
    @Volatile
    private var downstreamListener: AudioSink.Listener? = null
    private val interceptingListener = InterceptingSinkListener()

    // Cross-thread control signals (written by coordinator/worker, applied safely on audio thread).
    @Volatile
    private var desiredEnabled: Boolean = false

    @Volatile
    private var userTargetGains: StemMixGains = SourceSeparationMixCurve.UNITY_GAINS

    private val graceActive = AtomicBoolean(false)
    private val sessionReadyVersion = AtomicLong(0L)
    private val pausedRefillPendingOnSessionReady = AtomicBoolean(false)
    private val pendingRouteRecalibration = AtomicBoolean(false)

    @Volatile
    private var workerEosCompletedGeneration: Long = -1L

    @Volatile
    var currentState: SinkState = SinkState.BYPASS
        private set

    @Volatile
    var currentPhase: SeparationSessionPhase = SeparationSessionPhase.IDLE
        private set

    @Volatile
    var currentUnsupportedReason: SeparationUnsupportedReason? = null
        private set

    private val pendingControlCommand = AtomicReference<ControlCommand?>(null)

    // Audio-thread playback & state-machine state (fields read across threads are @Volatile).
    @Volatile
    private var activeEval: FormatEvaluation? = null
    private var latestOutputStreamOffsetUs: Long? = null
    @Volatile
    private var isPlaying: Boolean = false
    private var playbackSpeed: Float = 1.0f
    @Volatile
    private var drainTarget: DrainTarget = DrainTarget.BYPASS

    // Stream frame & PTS tracking.
    @Volatile
    private var activeGeneration: Long = 0L
    private var enginePreparedForGeneration: Boolean = false
    private var preparedSessionVersion: Long = -1L
    private var engineSubmittedCursor: Long = 0L
    private var engineEosSubmitted: Boolean = false

    private var outputAnchorFrame: Long = 0L
    private var outputAnchorPtsUs: Long = DownstreamLatencyCalibrator.TIME_UNSET
    private var firstWrittenPtsUs: Long = DownstreamLatencyCalibrator.TIME_UNSET
    private var lastWrittenEndPtsUs: Long = DownstreamLatencyCalibrator.TIME_UNSET
    @Volatile
    private var writtenFramesSinceReset: Long = 0L

    // Preserved across inner.handleBuffer() == false retries for reference-identity compliance.
    private var bypassInnerPendingBuffer: ByteBuffer? = null
    private var innerPendingBuffer: ByteBuffer? = null
    private var innerPendingPtsUs: Long = 0L
    private var innerPendingFrameCount: Int = 0
    private var innerPendingWasDry: Boolean = false

    // Ordered track-boundary events queued at inputCursor and executed at writeCursor.
    private val boundaryQueue = ArrayDeque<BoundaryEvent>()
    private var pendingDiscontinuityForNextInput: BoundaryEvent.Discontinuity? = null
    private var pendingCrossFormatTransition: PendingCrossFormatTransition? = null

    // Prefill, lead absorption, paused refill, EOS, and throttling telemetry.
    private var prefillFirstFrameMs: Long = TIME_UNSET_MS
    private var absorbLeadStartMs: Long = TIME_UNSET_MS
    @Volatile
    private var pausedRefillActive: Boolean = false
    @Volatile
    private var pausedRefillWrittenFrames: Long = 0L
    @Volatile
    private var hasBufferedDryInInner: Boolean = false
    private var eosRequested: Boolean = false
    private var eosForwardedToInner: Boolean = false
    private var eosStartMs: Long = TIME_UNSET_MS
    private var lastThrottledWallMs: Long = TIME_UNSET_MS
    private var lastWetUnderrunMarkedMs: Long = TIME_UNSET_MS

    val isAudioOffloadBlocked: Boolean
        get() = isSeparationEffectivelyActive()

    // -------------------------------------------------------------------------
    // External Control API (called by coordinator / UI / worker callbacks)
    // -------------------------------------------------------------------------

    /**
     * Enables or manually disables separation with the user's persisted [blend].
     * Manual disable enters the unity-gain grace period unless currently in `BYPASS_UNSUPPORTED`.
     */
    fun setSeparationEnabled(enabled: Boolean, blend: Float) {
        val gains = SourceSeparationMixCurve.gainsForBlend(blend)
        userTargetGains = gains
        if (enabled) {
            desiredEnabled = true
            graceActive.set(false)
            workerExecutor.cancelGraceRelease()
            pendingControlCommand.set(ControlCommand.Enable)

            val eval = activeEval
            if (eval != null && !eval.isSupported) {
                pausedRefillPendingOnSessionReady.set(false)
                currentUnsupportedReason = eval.unsupportedReason
                if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
                    transitionState(SinkState.BYPASS_UNSUPPORTED)
                }
                eval.unsupportedReason?.let { reason ->
                    callbacks.onUnsupportedTrackBypassed(
                        reason = reason,
                        trigger = UnsupportedNoticeTrigger.ENABLED_ON_UNSUPPORTED_TRACK,
                    )
                }
                return
            }

            val pausedEligibleNow = shouldTriggerPausedZeroOffsetRefillNow()
            pausedRefillPendingOnSessionReady.set(pausedEligibleNow)
            workerExecutor.ensureSessionStarted()
            if (pausedEligibleNow &&
                workerExecutor.isSessionReady &&
                pausedRefillPendingOnSessionReady.compareAndSet(true, false)
            ) {
                armPausedZeroOffsetRefillAndTrigger()
            } else {
                publishPhase()
            }
        } else {
            desiredEnabled = false
            pausedRefillPendingOnSessionReady.set(false)
            pausedRefillActive = false
            if (currentState == SinkState.BYPASS_UNSUPPORTED || currentState == SinkState.BYPASS) {
                graceActive.set(false)
                pendingControlCommand.set(ControlCommand.ForceDisable)
                workerExecutor.releaseSessionNow()
                if (currentState == SinkState.BYPASS_UNSUPPORTED) {
                    currentUnsupportedReason = null
                    transitionState(SinkState.BYPASS)
                }
                return
            }
            graceActive.set(true)
            pendingControlCommand.set(ControlCommand.ManualDisable)
            workerExecutor.scheduleGraceRelease(delayMs = graceReleaseDelayMs) {
                onGracePeriodExpired()
            }
            if (!isPlaying) {
                currentPhase = SeparationSessionPhase.GRACE_UNITY
                callbacks.onSessionPhaseChanged(
                    phase = SeparationSessionPhase.GRACE_UNITY,
                    isAudioOffloadBlocked = true,
                )
            }
        }
    }

    /** Updates the live target blend while separation is active. */
    fun setUserBlend(blend: Float) {
        userTargetGains = SourceSeparationMixCurve.gainsForBlend(blend)
    }

    /**
     * Immediately disables separation, skips the unity-gain grace period, and releases the
     * inference session (used for overload, initialization/runtime fault, or Bit-Perfect).
     */
    fun forceDisableImmediately() {
        desiredEnabled = false
        graceActive.set(false)
        pausedRefillPendingOnSessionReady.set(false)
        pausedRefillActive = false
        pendingControlCommand.set(ControlCommand.ForceDisable)
        workerExecutor.releaseSessionNow()
        if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
            currentUnsupportedReason = null
            transitionState(SinkState.BYPASS)
        } else if (!isPlaying) {
            currentPhase = SeparationSessionPhase.IDLE
            callbacks.onSessionPhaseChanged(
                phase = SeparationSessionPhase.IDLE,
                isAudioOffloadBlocked = false,
            )
        }
    }

    /**
     * Thread-safe signal that the active audio output route changed (e.g. speaker, wired, or
     * Bluetooth); consumed on the audio thread to re-arm latency calibration without flushing.
     */
    fun notifyAudioRouteChanged() {
        pendingRouteRecalibration.set(true)
    }

    /** Invoked when background session initialization finishes. */
    fun onWorkerSessionReady() {
        sessionReadyVersion.incrementAndGet()
        if (!desiredEnabled) return
        if (pausedRefillPendingOnSessionReady.compareAndSet(true, false) &&
            shouldTriggerPausedZeroOffsetRefillNow()
        ) {
            armPausedZeroOffsetRefillAndTrigger()
        } else {
            publishPhase()
        }
    }

    /** Invoked when the worker's format validation rejects a stream asynchronously. */
    fun onWorkerFormatRejected(generation: Long, reason: EngineFormatFailureReason) {
        if (generation != activeGeneration || !desiredEnabled) return
        val unsupportedReason = when (reason) {
            EngineFormatFailureReason.UNSUPPORTED_SAMPLE_RATE,
            EngineFormatFailureReason.UNSUPPORTED_CHANNEL_COUNT,
            EngineFormatFailureReason.INVALID_CHANNEL_MAPPING,
            -> SeparationUnsupportedReason.FORMAT_OR_CHANNEL_UNSUPPORTED
        }
        val notifyNow = !isPlaying && currentState != SinkState.BYPASS_UNSUPPORTED
        pendingControlCommand.set(
            ControlCommand.FormatRejected(
                generation = generation,
                unsupportedReason = unsupportedReason,
                alreadyNotified = notifyNow,
            ),
        )
        if (notifyNow) {
            currentUnsupportedReason = unsupportedReason
            currentPhase = SeparationSessionPhase.BYPASS_UNSUPPORTED
            callbacks.onSessionPhaseChanged(
                phase = SeparationSessionPhase.BYPASS_UNSUPPORTED,
                isAudioOffloadBlocked = isSeparationEffectivelyActive(),
            )
            callbacks.onUnsupportedTrackBypassed(
                reason = unsupportedReason,
                trigger = UnsupportedNoticeTrigger.TRACK_CHANGED_TO_UNSUPPORTED,
            )
        }
    }

    /** Invoked when background `drainEos()` finishes writing all tail frames into `WetStemRingBuffer`. */
    fun onWorkerEosDrained(generation: Long) {
        workerEosCompletedGeneration = generation
    }

    /** Invoked when the 15-second unity-gain grace timer expires. */
    fun onGracePeriodExpired() {
        if (desiredEnabled) return
        graceActive.set(false)
        while (true) {
            if (desiredEnabled) return
            val existing = pendingControlCommand.get()
            if (existing is ControlCommand.Enable || existing is ControlCommand.ForceDisable) return
            if (pendingControlCommand.compareAndSet(existing, ControlCommand.GraceExpired)) break
        }
        if (!isPlaying && currentState != SinkState.BYPASS) {
            // While paused, handleBuffer() is idle; immediately release offload lock on phase observers.
            currentPhase = SeparationSessionPhase.IDLE
            callbacks.onSessionPhaseChanged(
                phase = SeparationSessionPhase.IDLE,
                isAudioOffloadBlocked = false,
            )
        }
    }

    // -------------------------------------------------------------------------
    // Media3 AudioSink Overrides
    // -------------------------------------------------------------------------

    override fun setListener(listener: AudioSink.Listener) {
        downstreamListener = listener
        super.setListener(interceptingListener)
    }

    override fun supportsFormat(format: Format): Boolean {
        return getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED
    }

    override fun getFormatSupport(format: Format): Int {
        val baseSupport = super.getFormatSupport(format)
        if (baseSupport == AudioSink.SINK_FORMAT_UNSUPPORTED) return baseSupport
        if (!isSeparationEffectivelyActive()) return baseSupport

        val mime = format.sampleMimeType
        if (mime != null && !MimeTypes.AUDIO_RAW.equals(mime, ignoreCase = true)) {
            // Only block compressed passthrough when a local PCM decoder fallback exists.
            if (passthroughProbe.hasLocalPcmDecoder(mime)) {
                return AudioSink.SINK_FORMAT_UNSUPPORTED
            }
        }
        return baseSupport
    }

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport {
        if (isSeparationEffectivelyActive()) {
            return AudioOffloadSupport.DEFAULT_UNSUPPORTED
        }
        return super.getFormatOffloadSupport(format)
    }

    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        latestOutputStreamOffsetUs = outputStreamOffsetUs
        val pendingCross = pendingCrossFormatTransition
        if (pendingCross != null) {
            pendingCrossFormatTransition = pendingCross.copy(outputStreamOffsetUs = outputStreamOffsetUs)
            return
        }
        val pipelineHasPendingAudio =
            currentState != SinkState.BYPASS &&
                currentState != SinkState.BYPASS_UNSUPPORTED &&
                (dryRing.bufferedLeadFrames > 0 || innerPendingBuffer != null)
        if (!pipelineHasPendingAudio) {
            super.setOutputStreamOffsetUs(outputStreamOffsetUs)
        } else {
            boundaryQueue.addLast(
                BoundaryEvent.OutputStreamOffset(
                    boundaryFrame = dryRing.totalWrittenFrames,
                    offsetUs = outputStreamOffsetUs,
                ),
            )
        }
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        val newSpeed = if (playbackParameters.speed.isFinite() && playbackParameters.speed > 0f) {
            playbackParameters.speed
        } else {
            1.0f
        }
        val speedChanged = kotlin.math.abs(newSpeed - playbackSpeed) > 1e-4f
        playbackSpeed = newSpeed
        if (speedChanged) {
            calibrator.onPlaybackSpeedChanged()
        }
        super.setPlaybackParameters(playbackParameters)
    }

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        applyPendingControlCommands(inHandleBuffer = false)
        val newEval = evaluateConfig(audioSinkConfig)
        val prevEval = activeEval

        // Fast path when separation is completely bypassed or no active frames are buffered yet.
        val pipelineHasPendingAudio =
            currentState != SinkState.BYPASS &&
                currentState != SinkState.BYPASS_UNSUPPORTED &&
                (dryRing.bufferedLeadFrames > 0 || innerPendingBuffer != null)

        if (!pipelineHasPendingAudio) {
            val isSamePeriod = prevEval != null && prevEval.periodUid == newEval.periodUid
            val isSameFormatAndSupport =
                prevEval != null &&
                    prevEval.separationFormat == newEval.separationFormat &&
                    prevEval.unsupportedReason == newEval.unsupportedReason

            // Duplicate configure() on the same periodUid (e.g. MP2 double configure): idempotent update.
            if (isSamePeriod && isSameFormatAndSupport) {
                activeEval = newEval
                super.configure(audioSinkConfig)
                return
            }

            super.configure(audioSinkConfig)
            calibrator.onStreamReset()
            installActiveFormatImmediately(
                newEval = newEval,
                isNewTrack = prevEval == null || prevEval.periodUid != newEval.periodUid,
                fromCrossFormatTransition = false,
            )
            return
        }

        // Active pipeline with buffered audio: 3-way dispatch by (periodUid, PCM/channel layout, support).
        val samePeriod = prevEval != null && prevEval.periodUid == newEval.periodUid
        val samePcmAndSupport =
            prevEval != null &&
                prevEval.separationFormat == newEval.separationFormat &&
                prevEval.unsupportedReason == newEval.unsupportedReason

        when {
            // Path A: duplicate configure() for the exact same periodUid and PCM layout -> idempotent.
            samePeriod && samePcmAndSupport -> {
                activeEval = newEval
                if (prevEval.audioSinkConfig != audioSinkConfig) {
                    boundaryQueue.addLast(
                        BoundaryEvent.SameFormatConfig(
                            boundaryFrame = dryRing.totalWrittenFrames,
                            config = audioSinkConfig,
                        ),
                    )
                }
            }

            // Path B: same-format gapless transition (new periodUid, identical PCM & supported) ->
            // preserve causal engine continuity and forward config at writeCursor in arrival order.
            !samePeriod && samePcmAndSupport && newEval.isSupported -> {
                activeEval = newEval
                boundaryQueue.addLast(
                    BoundaryEvent.SameFormatConfig(
                        boundaryFrame = dryRing.totalWrittenFrames,
                        config = audioSinkConfig,
                    ),
                )
            }

            // Path C: cross-format or support-status change -> drain old track before reconfiguring.
            else -> {
                val boundary = dryRing.totalWrittenFrames
                boundaryQueue.removeAll {
                    it is BoundaryEvent.OutputStreamOffset && it.boundaryFrame == boundary
                }
                pendingCrossFormatTransition = PendingCrossFormatTransition(
                    evaluation = newEval,
                    outputStreamOffsetUs = latestOutputStreamOffsetUs,
                    eosStartMs = clockMs(),
                )
                submitTrailingFramesAndEos()
            }
        }
    }

    override fun play() {
        val playbackStateChanged = !isPlaying
        isPlaying = true
        pausedRefillPendingOnSessionReady.set(false)
        if (pausedRefillActive) {
            pausedRefillActive = false
            if (currentState == SinkState.PREFILL_WET && pausedRefillWrittenFrames > 0L) {
                gainMixer.snapToGains(userTargetGains)
                transitionState(SinkState.RUN_WET)
            }
        }
        if (playbackStateChanged) {
            callbacks.onPlaybackActiveChanged(isPlaying = true)
        }
        super.play()
    }

    override fun pause() {
        val playbackStateChanged = isPlaying
        isPlaying = false
        if (playbackStateChanged) {
            callbacks.onPlaybackActiveChanged(isPlaying = false)
        }
        super.pause()
    }

    override fun handleDiscontinuity() {
        // Never reset the causal engine or dry/wet ring buffers on handleDiscontinuity():
        // Media3 invokes handleDiscontinuity() on every gapless track transition.
        if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
            super.handleDiscontinuity()
            return
        }
        if (dryRing.bufferedLeadFrames == 0 && innerPendingBuffer == null) {
            outputAnchorPtsUs = DownstreamLatencyCalibrator.TIME_UNSET
            super.handleDiscontinuity()
        } else {
            val event = BoundaryEvent.Discontinuity(boundaryFrame = dryRing.totalWrittenFrames)
            boundaryQueue.addLast(event)
            pendingDiscontinuityForNextInput = event
        }
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        if (bypassInnerPendingBuffer != null) {
            val accepted = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            if (accepted) {
                bypassInnerPendingBuffer = null
                hasBufferedDryInInner = true
                writtenFramesSinceReset++
            } else {
                bypassInnerPendingBuffer = buffer
            }
            return accepted
        }

        applyPendingControlCommands(inHandleBuffer = true)

        // If a cross-format transition is pending, drain the previous track completely first.
        val crossTransition = pendingCrossFormatTransition
        if (crossTransition != null) {
            if (!driveCrossFormatDrain(crossTransition)) {
                return false
            }
        }

        if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
            val accepted = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            if (accepted) {
                hasBufferedDryInInner = true
                writtenFramesSinceReset++
            } else {
                bypassInnerPendingBuffer = buffer
            }
            return accepted
        }

        val format = activeEval?.separationFormat ?: run {
            val accepted = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            if (!accepted) {
                bypassInnerPendingBuffer = buffer
            }
            return accepted
        }

        // Anchor stream PTS on the very first incoming buffer or right after a queued discontinuity.
        if (buffer.hasRemaining()) {
            val disc = pendingDiscontinuityForNextInput
            if (disc != null) {
                disc.newAnchorPtsUs = presentationTimeUs
                pendingDiscontinuityForNextInput = null
            }
            if (outputAnchorPtsUs == DownstreamLatencyCalibrator.TIME_UNSET) {
                outputAnchorFrame = dryRing.totalWrittenFrames
                outputAnchorPtsUs = presentationTimeUs
            }
            // Network TTFB guard: start the 60 ms prefill budget only when first non-empty PCM arrives.
            if (currentState == SinkState.PREFILL_WET &&
                !pausedRefillActive &&
                prefillFirstFrameMs == TIME_UNSET_MS
            ) {
                prefillFirstFrameMs = clockMs()
            }
        }

        // First pump downstream output so room opens up in dryRing and wetRing.
        pumpDownstream(format)

        if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
            val accepted = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            if (accepted) {
                hasBufferedDryInInner = true
                writtenFramesSinceReset++
            } else {
                bypassInnerPendingBuffer = buffer
            }
            return accepted
        }
        if (currentState == SinkState.DRAIN_TO_BYPASS) {
            return false
        }

        // Absorb incoming PCM into dryRing (all-or-nothing when buffer fits lead capacity).
        val incomingFrames = PcmFloatConverter.availableFrames(buffer, format)
        var consumedAll = !buffer.hasRemaining()
        if (incomingFrames > 0) {
            val canAbsorb = if (incomingFrames <= dryRing.leadCapacityFrames) {
                dryRing.availableAppendFrames >= incomingFrames
            } else {
                dryRing.availableAppendFrames > 0
            }
            if (canAbsorb) {
                dryRing.appendFromPcm(buffer)
                consumedAll = !buffer.hasRemaining()
            }
        }

        // Prepare and feed worker chunks if the session is hot.
        ensureEnginePreparedAndFeed(format)

        // Advance state transitions and pump downstream once more with freshly absorbed/produced audio.
        advanceStateTransitions(format)
        pumpDownstream(format)

        return consumedAll
    }

    override fun playToEndOfStream() {
        applyPendingControlCommands(inHandleBuffer = false)
        if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
            super.playToEndOfStream()
            return
        }

        // Idempotent across Media3's 9-11 consecutive playToEndOfStream() polling calls.
        if (!eosRequested) {
            eosRequested = true
            eosStartMs = clockMs()
            lastThrottledWallMs = TIME_UNSET_MS
            submitTrailingFramesAndEos()
        } else if (!engineEosSubmitted) {
            submitTrailingFramesAndEos()
        }

        val format = activeEval?.separationFormat
        if (format != null) {
            advanceStateTransitions(format)
            pumpDownstream(format)
            if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
                super.playToEndOfStream()
                return
            }
            if (eosRequested &&
                !eosForwardedToInner &&
                innerPendingBuffer == null &&
                dryRing.bufferedLeadFrames == 0
            ) {
                eosForwardedToInner = true
                super.playToEndOfStream()
            }
        } else if (!eosForwardedToInner) {
            eosForwardedToInner = true
            super.playToEndOfStream()
        }
    }

    override fun isEnded(): Boolean {
        if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
            return super.isEnded()
        }
        return eosForwardedToInner &&
            innerPendingBuffer == null &&
            dryRing.bufferedLeadFrames == 0 &&
            super.isEnded()
    }

    override fun hasPendingData(): Boolean {
        if (currentState == SinkState.PREFILL_WET) {
            // Keep ExoPlayer in fast ~10 ms STATE_BUFFERING polling until paused wet refill fills
            // target duration (avoids Media3's 1000 ms paused sleep trap) or first wet block writes.
            if (pausedRefillActive && !isPlaying) {
                return false
            }
            if (writtenFramesSinceReset == 0L) {
                return false
            }
        }
        if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
            return super.hasPendingData()
        }
        return innerPendingBuffer != null ||
            dryRing.bufferedLeadFrames > 0 ||
            super.hasPendingData()
    }

    override fun getAudioTrackBufferSizeUs(): Long {
        val innerUs = super.getAudioTrackBufferSizeUs()
        return when (currentState) {
            SinkState.BYPASS,
            SinkState.BYPASS_UNSUPPORTED,
            -> innerUs

            SinkState.PREFILL_WET,
            SinkState.ABSORB_LEAD,
            SinkState.PRIME_DRY,
            SinkState.DRAIN_TO_BYPASS,
            -> calibrator.effectiveAudioTrackBufferSizeUs(
                innerBufferSizeUs = innerUs,
                isSteadyThrottledPhase = false,
                isTransitionPhase = true,
            )

            SinkState.RUN_WET,
            SinkState.GRACE_UNITY,
            -> calibrator.effectiveAudioTrackBufferSizeUs(
                innerBufferSizeUs = innerUs,
                isSteadyThrottledPhase = !eosRequested && pendingCrossFormatTransition == null,
                isTransitionPhase = false,
            )
        }
    }

    override fun flush() {
        bypassInnerPendingBuffer = null
        applyPendingControlCommands(inHandleBuffer = false)
        super.flush()
        clearStreamPipelineState(preservePausedRefill = pausedRefillActive)
        calibrator.onStreamReset()

        // If a cross-format transition was waiting for old audio to drain, apply it cleanly now.
        val pending = pendingCrossFormatTransition
        if (pending != null) {
            pendingCrossFormatTransition = null
            pending.outputStreamOffsetUs?.let { super.setOutputStreamOffsetUs(it) }
            super.configure(pending.evaluation.audioSinkConfig)
            installActiveFormatImmediately(
                newEval = pending.evaluation,
                isNewTrack = true,
                fromCrossFormatTransition = true,
            )
            return
        }

        val eval = activeEval
        when {
            pausedRefillActive && desiredEnabled && eval?.isSupported == true -> {
                // Single paused zero-offset refill fires 3 consecutive flush() calls within ~1-9 ms;
                // remain in PREFILL_WET until wet target fills or playback resumes.
                prepareDryAndWetRingsForCurrentFormat(eval.separationFormat!!)
                transitionState(SinkState.PREFILL_WET)
            }

            currentState == SinkState.GRACE_UNITY -> {
                // Seeking during the unity-gain grace period skips prefill delay via PRIME_DRY.
                eval?.separationFormat?.let { prepareDryAndWetRingsForCurrentFormat(it) }
                transitionState(SinkState.PRIME_DRY)
            }

            currentState == SinkState.DRAIN_TO_BYPASS -> {
                val target = drainTarget
                if (target == DrainTarget.BYPASS_UNSUPPORTED && desiredEnabled) {
                    transitionState(SinkState.BYPASS_UNSUPPORTED)
                } else {
                    currentUnsupportedReason = null
                    transitionState(SinkState.BYPASS)
                }
            }

            desiredEnabled && eval != null -> {
                if (eval.isSupported) {
                    prepareDryAndWetRingsForCurrentFormat(eval.separationFormat!!)
                    transitionState(SinkState.PREFILL_WET)
                } else {
                    currentUnsupportedReason = eval.unsupportedReason
                    transitionState(SinkState.BYPASS_UNSUPPORTED)
                }
            }

            else -> {
                currentUnsupportedReason = null
                transitionState(SinkState.BYPASS)
            }
        }
    }

    override fun reset() {
        val wasPlaying = isPlaying
        isPlaying = false
        pendingRouteRecalibration.set(false)
        graceActive.set(false)
        pausedRefillActive = false
        pausedRefillPendingOnSessionReady.set(false)
        pendingCrossFormatTransition = null
        activeEval = null
        latestOutputStreamOffsetUs = null
        currentUnsupportedReason = null
        clearStreamPipelineState(preservePausedRefill = false)
        calibrator.onStreamReset()
        super.reset()
        if (wasPlaying) {
            callbacks.onPlaybackActiveChanged(isPlaying = false)
        }
        if (currentState != SinkState.BYPASS) {
            transitionState(SinkState.BYPASS)
        }
    }

    override fun release() {
        isPlaying = false
        pendingRouteRecalibration.set(false)
        graceActive.set(false)
        pausedRefillActive = false
        pausedRefillPendingOnSessionReady.set(false)
        pendingCrossFormatTransition = null
        activeEval = null
        latestOutputStreamOffsetUs = null
        currentUnsupportedReason = null
        clearStreamPipelineState(preservePausedRefill = false)
        calibrator.resetSession()
        workerExecutor.shutdownBlocking()
        currentState = SinkState.BYPASS
        currentPhase = SeparationSessionPhase.IDLE
        super.release()
    }

    // -------------------------------------------------------------------------
    // Internal State Machine & Data Pumping
    // -------------------------------------------------------------------------

    private fun applyPendingControlCommands(inHandleBuffer: Boolean) {
        if (pendingRouteRecalibration.getAndSet(false) && !pausedRefillActive) {
            lastThrottledWallMs = TIME_UNSET_MS
            calibrator.onAudioRouteChanged()
        }
        if (bypassInnerPendingBuffer != null) {
            return
        }
        val cmd = pendingControlCommand.getAndSet(null) ?: return
        val eval = activeEval
        when (cmd) {
            ControlCommand.Enable -> {
                if (eval != null && !eval.isSupported) {
                    currentUnsupportedReason = eval.unsupportedReason
                    if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
                        transitionState(SinkState.BYPASS_UNSUPPORTED)
                    } else {
                        beginDrainTo(DrainTarget.BYPASS_UNSUPPORTED)
                    }
                    return
                }
                currentUnsupportedReason = null
                when (currentState) {
                    SinkState.GRACE_UNITY -> {
                        // Re-enabled within the 15-second grace period: instant gain restore!
                        gainMixer.setTargetGains(userTargetGains)
                        transitionState(SinkState.RUN_WET)
                    }

                    SinkState.DRAIN_TO_BYPASS -> {
                        // Re-enabled before dry drain finished: resume active pipeline immediately.
                        gainMixer.setTargetGains(userTargetGains)
                        if (eval?.isSupported == true) {
                            transitionState(SinkState.PRIME_DRY)
                        }
                    }

                    SinkState.BYPASS,
                    SinkState.BYPASS_UNSUPPORTED,
                    -> {
                        val format = eval?.separationFormat ?: return
                        prepareDryAndWetRingsForCurrentFormat(format)
                        gainMixer.snapToGains(userTargetGains)
                        if (pausedRefillActive) {
                            transitionState(SinkState.PREFILL_WET)
                        } else if (inHandleBuffer && hasBufferedDryInInner) {
                            // Mid-playback enable: keep AudioTrack playing existing dry audio while
                            // bursting lead frames into dryRing without flushing.
                            absorbLeadStartMs = clockMs()
                            transitionState(SinkState.ABSORB_LEAD)
                        } else {
                            transitionState(SinkState.PREFILL_WET)
                        }
                    }

                    SinkState.PREFILL_WET,
                    SinkState.ABSORB_LEAD,
                    SinkState.PRIME_DRY,
                    SinkState.RUN_WET,
                    -> {
                        val sessionRestarted = activeGeneration != workerExecutor.currentGeneration() ||
                            preparedSessionVersion != sessionReadyVersion.get()
                        if (sessionRestarted && !workerExecutor.isSessionReady) {
                            enginePreparedForGeneration = false
                            transitionState(SinkState.PRIME_DRY)
                        } else {
                            gainMixer.setTargetGains(userTargetGains)
                            publishPhase()
                        }
                    }
                }
            }

            ControlCommand.ManualDisable -> {
                pausedRefillActive = false
                when (currentState) {
                    SinkState.BYPASS -> Unit
                    SinkState.BYPASS_UNSUPPORTED -> {
                        currentUnsupportedReason = null
                        workerExecutor.releaseSessionNow()
                        transitionState(SinkState.BYPASS)
                    }

                    SinkState.RUN_WET -> {
                        gainMixer.setTargetGains(SourceSeparationMixCurve.UNITY_GAINS)
                        transitionState(SinkState.GRACE_UNITY)
                    }

                    SinkState.PREFILL_WET,
                    SinkState.ABSORB_LEAD,
                    SinkState.PRIME_DRY,
                    -> {
                        gainMixer.setTargetGains(SourceSeparationMixCurve.UNITY_GAINS)
                        transitionState(SinkState.GRACE_UNITY)
                    }

                    SinkState.GRACE_UNITY -> Unit
                    SinkState.DRAIN_TO_BYPASS -> Unit
                }
            }

            ControlCommand.GraceExpired -> {
                if (desiredEnabled) return
                graceActive.set(false)
                pausedRefillActive = false
                currentUnsupportedReason = null
                if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
                    calibrator.resetSession()
                    transitionState(SinkState.BYPASS)
                } else {
                    beginDrainTo(DrainTarget.BYPASS)
                }
            }

            ControlCommand.ForceDisable -> {
                graceActive.set(false)
                pausedRefillActive = false
                currentUnsupportedReason = null
                if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
                    calibrator.resetSession()
                    transitionState(SinkState.BYPASS)
                } else {
                    beginDrainTo(DrainTarget.BYPASS)
                }
            }

            is ControlCommand.FormatRejected -> {
                if (cmd.generation != activeGeneration || !desiredEnabled) return
                pausedRefillActive = false
                currentUnsupportedReason = cmd.unsupportedReason
                if (!cmd.alreadyNotified) {
                    callbacks.onUnsupportedTrackBypassed(
                        reason = cmd.unsupportedReason,
                        trigger = UnsupportedNoticeTrigger.TRACK_CHANGED_TO_UNSUPPORTED,
                    )
                }
                if (currentState == SinkState.BYPASS || currentState == SinkState.BYPASS_UNSUPPORTED) {
                    transitionState(SinkState.BYPASS_UNSUPPORTED)
                } else {
                    beginDrainTo(DrainTarget.BYPASS_UNSUPPORTED)
                }
            }
        }
    }

    private fun beginDrainTo(target: DrainTarget) {
        drainTarget = target
        lastThrottledWallMs = TIME_UNSET_MS
        workerExecutor.invalidateGeneration()
        enginePreparedForGeneration = false
        if (dryRing.bufferedLeadFrames == 0 && innerPendingBuffer == null) {
            completeDrainToBypass()
        } else {
            transitionState(SinkState.DRAIN_TO_BYPASS)
        }
    }

    private fun completeDrainToBypass() {
        val target = drainTarget
        boundaryQueue.clear()
        pendingDiscontinuityForNextInput = null
        dryRing.reset()
        outputAnchorFrame = 0L
        outputAnchorPtsUs = DownstreamLatencyCalibrator.TIME_UNSET
        firstWrittenPtsUs = DownstreamLatencyCalibrator.TIME_UNSET
        lastWrittenEndPtsUs = DownstreamLatencyCalibrator.TIME_UNSET
        eosRequested = false
        eosForwardedToInner = false
        engineEosSubmitted = false
        prefillFirstFrameMs = TIME_UNSET_MS
        absorbLeadStartMs = TIME_UNSET_MS
        lastThrottledWallMs = TIME_UNSET_MS
        lastWetUnderrunMarkedMs = TIME_UNSET_MS
        if (target == DrainTarget.BYPASS_UNSUPPORTED && desiredEnabled) {
            transitionState(SinkState.BYPASS_UNSUPPORTED)
        } else {
            graceActive.set(false)
            currentUnsupportedReason = null
            calibrator.resetSession()
            transitionState(SinkState.BYPASS)
        }
    }

    private fun driveCrossFormatDrain(transition: PendingCrossFormatTransition): Boolean {
        val format = activeEval?.separationFormat
        if (format != null) {
            if (!engineEosSubmitted) {
                submitTrailingFramesAndEos()
            }
            advanceStateTransitions(format)
            pumpDownstream(format)
            if (innerPendingBuffer != null || dryRing.bufferedLeadFrames > 0) {
                return false
            }
        }
        pendingCrossFormatTransition = null
        transition.outputStreamOffsetUs?.let { super.setOutputStreamOffsetUs(it) }
        super.configure(transition.evaluation.audioSinkConfig)
        calibrator.onStreamReset()
        clearStreamPipelineState(preservePausedRefill = false)
        installActiveFormatImmediately(
            newEval = transition.evaluation,
            isNewTrack = true,
            fromCrossFormatTransition = true,
        )
        return true
    }

    private fun installActiveFormatImmediately(
        newEval: FormatEvaluation,
        isNewTrack: Boolean,
        fromCrossFormatTransition: Boolean,
    ) {
        activeEval = newEval
        val format = newEval.separationFormat
        if (!desiredEnabled && currentState != SinkState.GRACE_UNITY) {
            currentUnsupportedReason = null
            transitionState(SinkState.BYPASS)
            return
        }

        if (!newEval.isSupported || format == null) {
            currentUnsupportedReason = newEval.unsupportedReason
            val wasAlreadyBypassUnsupportedSameTrack =
                currentState == SinkState.BYPASS_UNSUPPORTED && !isNewTrack
            transitionState(SinkState.BYPASS_UNSUPPORTED)
            if (desiredEnabled && !wasAlreadyBypassUnsupportedSameTrack) {
                newEval.unsupportedReason?.let { reason ->
                    callbacks.onUnsupportedTrackBypassed(
                        reason = reason,
                        trigger = UnsupportedNoticeTrigger.TRACK_CHANGED_TO_UNSUPPORTED,
                    )
                }
            }
            return
        }

        currentUnsupportedReason = null
        prepareDryAndWetRingsForCurrentFormat(format)
        if (currentState == SinkState.GRACE_UNITY || (!desiredEnabled && fromCrossFormatTransition)) {
            gainMixer.snapToGains(SourceSeparationMixCurve.UNITY_GAINS)
            transitionState(SinkState.PRIME_DRY)
        } else {
            gainMixer.snapToGains(userTargetGains)
            workerExecutor.ensureSessionStarted()
            transitionState(SinkState.PREFILL_WET)
        }
    }

    private fun prepareDryAndWetRingsForCurrentFormat(format: SeparationAudioFormat) {
        dryRing.configure(format)
        val gen = workerExecutor.invalidateGeneration()
        activeGeneration = gen
        wetStemRingBuffer.configure(
            channelCount = format.channelCount,
            capacityFrames = WetStemRingBuffer.defaultCapacityFrames(format.sampleRateHz),
            generation = gen,
            startFrame = 0L,
        )
        gainMixer.configure(
            format = format,
            initialGains = if (currentState == SinkState.GRACE_UNITY || !desiredEnabled) {
                SourceSeparationMixCurve.UNITY_GAINS
            } else {
                userTargetGains
            },
        )
        enginePreparedForGeneration = false
        engineSubmittedCursor = 0L
        engineEosSubmitted = false
        workerEosCompletedGeneration = -1L
        prefillFirstFrameMs = TIME_UNSET_MS
    }

    private fun ensureEnginePreparedAndFeed(format: SeparationAudioFormat) {
        if (currentState == SinkState.DRAIN_TO_BYPASS ||
            currentState == SinkState.BYPASS ||
            currentState == SinkState.BYPASS_UNSUPPORTED
        ) {
            return
        }
        if (!workerExecutor.isSessionReady) return

        val ch = format.channelCount
        val currentSessionVer = sessionReadyVersion.get()
        val needsPrepare = !enginePreparedForGeneration ||
            activeGeneration != workerExecutor.currentGeneration() ||
            preparedSessionVersion != currentSessionVer
        if (needsPrepare) {
            // Anchor inference at current writeCursor W (0 on fresh stream, or live W after cold load / ABSORB_LEAD).
            val anchorFrame = dryRing.writeCursorFrames
            val gen = workerExecutor.invalidateGeneration()
            activeGeneration = gen
            wetStemRingBuffer.resetForGeneration(gen, startFrame = anchorFrame)

            var historyBuf: FloatArray? = null
            var historyFrames = 0
            if (anchorFrame > 0L && dryRing.historyFrames > 0) {
                val borrowed = workerExecutor.acquireInputBuffer(dryRing.historyFrames * ch)
                val copied = dryRing.copyHistoryEndingAt(anchorFrame, borrowed, dryRing.historyFrames)
                if (copied > 0) {
                    historyBuf = borrowed
                    historyFrames = copied
                } else {
                    workerExecutor.recycleInputBuffer(borrowed)
                }
            }

            if (workerExecutor.submitPrepareStream(gen, format, historyBuf, historyFrames)) {
                enginePreparedForGeneration = true
                preparedSessionVersion = currentSessionVer
                engineSubmittedCursor = anchorFrame
                engineEosSubmitted = false
                workerEosCompletedGeneration = -1L
            }
        }

        if (!enginePreparedForGeneration || engineEosSubmitted) return

        val chunkFrames = sourceChunkFramesForRate(format.sampleRateHz)
        while (dryRing.totalWrittenFrames - engineSubmittedCursor >= chunkFrames.toLong()) {
            val buf = workerExecutor.acquireInputBuffer(chunkFrames * ch)
            val copied = dryRing.copyRange(engineSubmittedCursor, chunkFrames, buf)
            if (!copied) {
                workerExecutor.recycleInputBuffer(buf)
                break
            }
            if (workerExecutor.submitProcessChunk(activeGeneration, buf, chunkFrames, playbackSpeed)) {
                engineSubmittedCursor += chunkFrames.toLong()
            } else {
                break
            }
        }
    }

    private fun submitTrailingFramesAndEos() {
        val format = activeEval?.separationFormat ?: return
        if (!workerExecutor.isSessionReady) return
        ensureEnginePreparedAndFeed(format)
        if (!enginePreparedForGeneration || engineEosSubmitted) return

        val remaining = (dryRing.totalWrittenFrames - engineSubmittedCursor).toInt()
        if (remaining > 0) {
            val buf = workerExecutor.acquireInputBuffer(remaining * format.channelCount)
            if (dryRing.copyRange(engineSubmittedCursor, remaining, buf)) {
                if (workerExecutor.submitProcessChunk(activeGeneration, buf, remaining, playbackSpeed)) {
                    engineSubmittedCursor += remaining.toLong()
                }
            } else {
                workerExecutor.recycleInputBuffer(buf)
            }
        }
        if (workerExecutor.submitDrainEos(activeGeneration, playbackSpeed)) {
            engineEosSubmitted = true
        }
    }

    private fun advanceStateTransitions(format: SeparationAudioFormat) {
        val w = dryRing.writeCursorFrames
        val availableWet = if (enginePreparedForGeneration) {
            wetStemRingBuffer.availableFramesFrom(activeGeneration, w)
        } else {
            0
        }

        when (currentState) {
            SinkState.PREFILL_WET -> {
                if (pausedRefillActive && !isPlaying) {
                    // Stay in PREFILL_WET until paused wet buffer fills target duration (checked after pumping).
                    return
                }
                if (availableWet > 0) {
                    gainMixer.snapToGains(userTargetGains)
                    transitionState(SinkState.RUN_WET)
                    return
                }
                // Bounded 60 ms prefill budget measured from first non-empty handleBuffer() (TTFB-safe).
                if (prefillFirstFrameMs != TIME_UNSET_MS && (clockMs() - prefillFirstFrameMs) >= prefillMaxMs) {
                    transitionState(SinkState.PRIME_DRY)
                }
            }

            SinkState.ABSORB_LEAD -> {
                val isDrainingEos = eosRequested || pendingCrossFormatTransition != null
                val targetLead = targetLeadFramesForRate(format.sampleRateHz)
                if (availableWet > 0 && (dryRing.bufferedLeadFrames >= targetLead / 2 || isDrainingEos)) {
                    gainMixer.snapToGains(userTargetGains)
                    transitionState(SinkState.RUN_WET)
                    return
                }
                val waitedMs = if (absorbLeadStartMs == TIME_UNSET_MS) 0L else (clockMs() - absorbLeadStartMs)
                if (waitedMs >= absorbLeadWaitMaxMs) {
                    transitionState(if (availableWet > 0) SinkState.RUN_WET else SinkState.PRIME_DRY)
                }
            }

            SinkState.PRIME_DRY -> {
                // Switch at exact frame W once wet frames cover W with at least half a block headroom
                // (or full remaining tail at EOS / cross-format drain).
                val isDrainingEos = eosRequested || pendingCrossFormatTransition != null
                val minSwitchHeadroom = maxOf(1, sourceChunkFramesForRate(format.sampleRateHz) / 2)
                val eosReady = isDrainingEos && availableWet >= dryRing.bufferedLeadFrames && availableWet > 0
                if (availableWet >= minSwitchHeadroom || eosReady) {
                    val targetState = if (desiredEnabled) SinkState.RUN_WET else SinkState.GRACE_UNITY
                    gainMixer.snapToGains(
                        if (targetState == SinkState.GRACE_UNITY) {
                            SourceSeparationMixCurve.UNITY_GAINS
                        } else {
                            userTargetGains
                        },
                    )
                    transitionState(targetState)
                }
            }

            SinkState.RUN_WET -> {
                gainMixer.setTargetGains(userTargetGains)
            }

            SinkState.GRACE_UNITY -> {
                gainMixer.setTargetGains(SourceSeparationMixCurve.UNITY_GAINS)
            }

            SinkState.DRAIN_TO_BYPASS,
            SinkState.BYPASS,
            SinkState.BYPASS_UNSUPPORTED,
            -> Unit
        }
    }

    private fun pumpDownstream(format: SeparationAudioFormat) {
        val sr = format.sampleRateHz

        while (true) {
            // 1. Always retry exact innerPendingBuffer reference before allocating or overwriting.
            val pending = innerPendingBuffer
            if (pending != null) {
                val accepted = super.handleBuffer(pending, innerPendingPtsUs, 1)
                if (!accepted) {
                    recordInnerBufferFull(sr)
                    return
                }
                onInnerChunkAccepted(
                    frameCount = innerPendingFrameCount,
                    ptsUs = innerPendingPtsUs,
                    sampleRateHz = sr,
                    wasDry = innerPendingWasDry,
                )
                innerPendingBuffer = null
                innerPendingFrameCount = 0
            }

            // 2. Execute any track-boundary events aligned to the current writeCursor.
            dispatchDueBoundaries(sr)

            // 3. Complete DRAIN_TO_BYPASS once all buffered dry frames are written.
            if (currentState == SinkState.DRAIN_TO_BYPASS) {
                if (dryRing.bufferedLeadFrames == 0) {
                    completeDrainToBypass()
                    return
                }
                val toWrite = clampFramesToNextBoundary(
                    minOf(dryRing.bufferedLeadFrames, MAX_OUT_CHUNK_FRAMES),
                )
                if (toWrite <= 0) return
                if (!writeDryChunkToInner(format, toWrite)) return
                continue
            }

            val leadFrames = dryRing.bufferedLeadFrames
            if (leadFrames <= 0) return

            val isDrainingEos = eosRequested || pendingCrossFormatTransition != null
            val eosTimedOut = isDrainingEos &&
                ((eosRequested && (clockMs() - eosStartMs) >= eosHardTimeoutMs) ||
                    (pendingCrossFormatTransition != null &&
                        (clockMs() - pendingCrossFormatTransition!!.eosStartMs) >= eosHardTimeoutMs))

            // 4. EOS hard timeout guard: flush remaining dry frames from ANY state so track end never hangs.
            if (eosTimedOut) {
                lastThrottledWallMs = TIME_UNSET_MS
                val toWrite = clampFramesToNextBoundary(minOf(leadFrames, MAX_OUT_CHUNK_FRAMES))
                if (toWrite <= 0) return
                if (!writeDryChunkToInner(format, toWrite)) return
                continue
            }

            // 5. Do not emit audio during ABSORB_LEAD or playing PREFILL_WET before Block 0 arrives.
            if (currentState == SinkState.ABSORB_LEAD) return
            if (currentState == SinkState.PREFILL_WET && !pausedRefillActive) return

            // 6. Paused zero-offset refill inside PREFILL_WET: write wet audio without throttling
            //    until paused target duration fills (or inner becomes physically full).
            if (currentState == SinkState.PREFILL_WET && pausedRefillActive) {
                val w = dryRing.writeCursorFrames
                val availWet = if (enginePreparedForGeneration) {
                    wetStemRingBuffer.availableFramesFrom(activeGeneration, w)
                } else {
                    0
                }
                if (availWet <= 0) return
                val toWrite = clampFramesToNextBoundary(minOf(availWet, leadFrames, MAX_OUT_CHUNK_FRAMES))
                if (toWrite <= 0) return
                val accepted = writeWetChunkToInner(format, toWrite)
                if (!accepted) {
                    // Inner AudioTrack is physically full with separated wet audio -> refill complete!
                    if (pausedRefillWrittenFrames > 0L) {
                        completePausedRefill()
                    }
                    return
                }
                val innerBufUs = super.getAudioTrackBufferSizeUs().takeIf { it > 0L } ?: pausedRefillTargetUs
                val targetUs = minOf(pausedRefillTargetUs, innerBufUs)
                if (framesToDurationUs(pausedRefillWrittenFrames, sr) >= targetUs ||
                    (eosRequested && dryRing.bufferedLeadFrames == 0)
                ) {
                    completePausedRefill()
                    return
                }
                continue
            }

            // 7. PRIME_DRY: unthrottled dry fallback while preserving lead headroom once the session
            //    is hot so the causal engine reliably overtakes writeCursor into RUN_WET.
            if (currentState == SinkState.PRIME_DRY) {
                lastThrottledWallMs = TIME_UNSET_MS
                val writableLead = if (!isDrainingEos && workerExecutor.isSessionReady && writtenFramesSinceReset > 0L) {
                    (leadFrames - targetLeadFramesForRate(sr)).coerceAtLeast(0)
                } else {
                    leadFrames
                }
                val toWrite = clampFramesToNextBoundary(minOf(writableLead, MAX_OUT_CHUNK_FRAMES))
                if (toWrite <= 0) return
                if (!writeDryChunkToInner(format, toWrite)) return
                advanceStateTransitions(format)
                continue
            }

            // 8. Steady-state RUN_WET / GRACE_UNITY: apply calibrated soft-queue throttle.
            if (!isDrainingEos && shouldThrottleSteadyWrite()) {
                lastThrottledWallMs = clockMs()
                return
            }

            val w = dryRing.writeCursorFrames
            val availWet = if (enginePreparedForGeneration) {
                wetStemRingBuffer.availableFramesFrom(activeGeneration, w)
            } else {
                0
            }

            if (availWet <= 0) {
                // Upstream starvation guard: only count wet underrun when dryRing still holds
                // substantial unconsumed frames (proving upstream is not stalled by a slow network).
                val minInputForOverload = sourceChunkFramesForRate(sr)
                if (!isDrainingEos &&
                    leadFrames >= minInputForOverload &&
                    workerExecutor.isSessionReady &&
                    overloadTracker.isWarmupComplete
                ) {
                    val now = clockMs()
                    val blockIntervalMs = SeparationOverloadTracker.effectiveBlockBudgetMs(playbackSpeed).toLong()
                    if (lastWetUnderrunMarkedMs == TIME_UNSET_MS || (now - lastWetUnderrunMarkedMs) >= blockIntervalMs) {
                        lastWetUnderrunMarkedMs = now
                        val triggered = overloadTracker.recordWetUnderrun(playbackSpeed)
                        if (triggered) {
                            val count = overloadTracker.consecutiveOverloadCount
                            val budgetMs = overloadTracker.lastEffectiveBudgetMs
                            desiredEnabled = false
                            graceActive.set(false)
                            pausedRefillPendingOnSessionReady.set(false)
                            pausedRefillActive = false
                            workerExecutor.releaseSessionNow()
                            callbacks.onOverloadDetected(
                                consecutiveCount = count,
                                lastElapsedMs = budgetMs,
                                effectiveBudgetMs = budgetMs,
                            )
                            beginDrainTo(DrainTarget.BYPASS)
                            continue
                        }
                    }
                }
                return
            }

            val toWrite = clampFramesToNextBoundary(minOf(availWet, leadFrames, MAX_OUT_CHUNK_FRAMES))
            if (toWrite <= 0) return
            if (!writeWetChunkToInner(format, toWrite)) return
        }
    }

    private fun completePausedRefill() {
        pausedRefillActive = false
        gainMixer.snapToGains(userTargetGains)
        transitionState(SinkState.RUN_WET)
    }

    private fun writeDryChunkToInner(format: SeparationAudioFormat, frameCount: Int): Boolean {
        val w = dryRing.writeCursorFrames
        val ptsUs = computeOutPtsUs(w, format.sampleRateHz)
        val outBuf = prepareOutputByteBuffer(frameCount * format.frameSizeBytes)
        val ok = dryRing.writeRangeToPcm(w, frameCount, outBuf)
        if (!ok) return false
        outBuf.flip()

        innerPendingBuffer = outBuf
        innerPendingPtsUs = ptsUs
        innerPendingFrameCount = frameCount
        innerPendingWasDry = true

        val accepted = super.handleBuffer(outBuf, ptsUs, 1)
        if (!accepted) {
            recordInnerBufferFull(format.sampleRateHz)
            return false
        }
        onInnerChunkAccepted(frameCount, ptsUs, format.sampleRateHz, wasDry = true)
        innerPendingBuffer = null
        innerPendingFrameCount = 0
        return true
    }

    private fun writeWetChunkToInner(format: SeparationAudioFormat, frameCount: Int): Boolean {
        val w = dryRing.writeCursorFrames
        val ch = format.channelCount
        val requiredFloats = frameCount * ch
        if (wetVocalScratch.size < requiredFloats) {
            wetVocalScratch = FloatArray(requiredFloats)
            wetAccompScratch = FloatArray(requiredFloats)
        }

        val copied = wetStemRingBuffer.readStems(
            generation = activeGeneration,
            startFrame = w,
            maxFrames = frameCount,
            outVocal = wetVocalScratch,
            outAccomp = wetAccompScratch,
            advanceReadCursor = true,
        )
        if (copied <= 0) return false

        val ptsUs = computeOutPtsUs(w, format.sampleRateHz)
        val outBuf = prepareOutputByteBuffer(copied * format.frameSizeBytes)
        gainMixer.mixToPcm(
            vocalInterleaved = wetVocalScratch,
            accompInterleaved = wetAccompScratch,
            frameCount = copied,
            destPcm = outBuf,
        )
        outBuf.flip()

        innerPendingBuffer = outBuf
        innerPendingPtsUs = ptsUs
        innerPendingFrameCount = copied
        innerPendingWasDry = false

        val accepted = super.handleBuffer(outBuf, ptsUs, 1)
        if (!accepted) {
            recordInnerBufferFull(format.sampleRateHz)
            return false
        }
        onInnerChunkAccepted(copied, ptsUs, format.sampleRateHz, wasDry = false)
        innerPendingBuffer = null
        innerPendingFrameCount = 0
        return true
    }

    private fun onInnerChunkAccepted(
        frameCount: Int,
        ptsUs: Long,
        sampleRateHz: Int,
        wasDry: Boolean,
    ) {
        dryRing.advanceWriteCursorBy(frameCount)
        if (wasDry) {
            hasBufferedDryInInner = true
            // Release any wet frames behind W so producer ring stays clear during PRIME_DRY.
            wetStemRingBuffer.advanceReadCursorTo(activeGeneration, dryRing.writeCursorFrames)
        } else {
            hasBufferedDryInInner = false
            lastWetUnderrunMarkedMs = clockMs()
            overloadTracker.recordHealthyOutput()
            if (pausedRefillActive) {
                pausedRefillWrittenFrames += frameCount.toLong()
            }
        }
        if (firstWrittenPtsUs == DownstreamLatencyCalibrator.TIME_UNSET) {
            firstWrittenPtsUs = ptsUs
        }
        lastWrittenEndPtsUs = ptsUs + framesToDurationUs(frameCount.toLong(), sampleRateHz)
        writtenFramesSinceReset += frameCount.toLong()
    }

    private fun dispatchDueBoundaries(sampleRateHz: Int) {
        val w = dryRing.writeCursorFrames
        while (boundaryQueue.isNotEmpty() && boundaryQueue.first().boundaryFrame <= w) {
            when (val event = boundaryQueue.removeFirst()) {
                is BoundaryEvent.OutputStreamOffset -> {
                    super.setOutputStreamOffsetUs(event.offsetUs)
                }

                is BoundaryEvent.Discontinuity -> {
                    super.handleDiscontinuity()
                    if (event.newAnchorPtsUs != DownstreamLatencyCalibrator.TIME_UNSET) {
                        outputAnchorFrame = w
                        outputAnchorPtsUs = event.newAnchorPtsUs
                    } else {
                        // Fallback continuity anchor if no subsequent buffer provided a new PTS yet.
                        outputAnchorFrame = w
                        outputAnchorPtsUs = lastWrittenEndPtsUs.takeIf {
                            it != DownstreamLatencyCalibrator.TIME_UNSET
                        } ?: DownstreamLatencyCalibrator.TIME_UNSET
                    }
                }

                is BoundaryEvent.SameFormatConfig -> {
                    super.configure(event.config)
                }
            }
        }
    }

    private fun clampFramesToNextBoundary(requestedFrames: Int): Int {
        if (boundaryQueue.isEmpty()) return requestedFrames
        val nextBoundary = boundaryQueue.first().boundaryFrame
        val remainingToBoundary = (nextBoundary - dryRing.writeCursorFrames)
            .coerceAtLeast(0L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        return minOf(requestedFrames, remainingToBoundary)
    }

    private fun shouldThrottleSteadyWrite(): Boolean {
        if (currentState != SinkState.RUN_WET && currentState != SinkState.GRACE_UNITY) {
            return false
        }
        if (lastWrittenEndPtsUs == DownstreamLatencyCalibrator.TIME_UNSET) return false
        val innerPosUs = normalizedInnerPositionUs()
        return calibrator.shouldThrottle(
            lastWrittenEndPtsUs = lastWrittenEndPtsUs,
            firstWrittenPtsUs = firstWrittenPtsUs,
            innerPosUs = innerPosUs,
            playbackSpeed = playbackSpeed,
            isPlaying = isPlaying,
        )
    }

    private fun recordInnerBufferFull(sampleRateHz: Int) {
        if (lastWrittenEndPtsUs == DownstreamLatencyCalibrator.TIME_UNSET) return
        val innerBufUs = super.getAudioTrackBufferSizeUs()
        val innerPosUs = normalizedInnerPositionUs()
        val nowWallUs = clockMs() * 1_000L
        calibrator.onInnerBufferFull(
            lastWrittenEndPtsUs = lastWrittenEndPtsUs,
            firstWrittenPtsUs = firstWrittenPtsUs,
            innerPosUs = innerPosUs,
            innerBufferSizeUs = innerBufUs,
            playbackSpeed = playbackSpeed,
            isPlaying = isPlaying,
            nowWallUs = nowWallUs,
        )
    }

    private fun normalizedInnerPositionUs(): Long {
        val raw = super.getCurrentPositionUs(/* sourceEnded = */ false)
        return if (raw == AudioSink.CURRENT_POSITION_NOT_SET || raw == C.TIME_UNSET) {
            DownstreamLatencyCalibrator.TIME_UNSET
        } else {
            raw
        }
    }

    private fun computeOutPtsUs(frameIndex: Long, sampleRateHz: Int): Long {
        val anchorPts = if (outputAnchorPtsUs == DownstreamLatencyCalibrator.TIME_UNSET) 0L else outputAnchorPtsUs
        val deltaFrames = (frameIndex - outputAnchorFrame).coerceAtLeast(0L)
        return anchorPts + framesToDurationUs(deltaFrames, sampleRateHz)
    }

    private fun prepareOutputByteBuffer(requiredBytes: Int): ByteBuffer {
        if (outputByteBuffer.capacity() < requiredBytes) {
            outputByteBuffer = ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder())
        }
        outputByteBuffer.clear()
        outputByteBuffer.limit(requiredBytes)
        return outputByteBuffer
    }

    private fun clearStreamPipelineState(preservePausedRefill: Boolean) {
        bypassInnerPendingBuffer = null
        innerPendingBuffer = null
        innerPendingFrameCount = 0
        innerPendingPtsUs = 0L
        innerPendingWasDry = false
        boundaryQueue.clear()
        pendingDiscontinuityForNextInput = null
        dryRing.reset()
        outputAnchorFrame = 0L
        outputAnchorPtsUs = DownstreamLatencyCalibrator.TIME_UNSET
        firstWrittenPtsUs = DownstreamLatencyCalibrator.TIME_UNSET
        lastWrittenEndPtsUs = DownstreamLatencyCalibrator.TIME_UNSET
        writtenFramesSinceReset = 0L
        hasBufferedDryInInner = false
        eosRequested = false
        eosForwardedToInner = false
        eosStartMs = TIME_UNSET_MS
        lastThrottledWallMs = TIME_UNSET_MS
        lastWetUnderrunMarkedMs = TIME_UNSET_MS
        prefillFirstFrameMs = TIME_UNSET_MS
        absorbLeadStartMs = TIME_UNSET_MS
        pausedRefillWrittenFrames = 0L
        if (!preservePausedRefill) {
            pausedRefillActive = false
        }
        val nextGen = workerExecutor.invalidateGeneration()
        activeGeneration = nextGen
        wetStemRingBuffer.resetForGeneration(nextGen, startFrame = 0L)
        enginePreparedForGeneration = false
        engineSubmittedCursor = 0L
        engineEosSubmitted = false
        workerEosCompletedGeneration = -1L
    }

    private fun shouldTriggerPausedZeroOffsetRefillNow(): Boolean {
        val eval = activeEval ?: return false
        if (!eval.isSupported) return false
        if (!isPausedRefillEligible()) return false
        // Require previously written audio in inner (non-IDLE / non-reset) so we only flush stale dry buffer.
        return writtenFramesSinceReset > 0L && (hasBufferedDryInInner || currentState == SinkState.GRACE_UNITY)
    }

    private fun armPausedZeroOffsetRefillAndTrigger() {
        val listener = downstreamListener ?: return
        pausedRefillActive = true
        pausedRefillWrittenFrames = 0L
        trackBridge.triggerPausedZeroOffsetRefill(listener)
    }

    private fun evaluateConfig(config: AudioSink.AudioSinkConfig): FormatEvaluation {
        val format = config.format
        val periodUid = config.mediaPeriodId?.periodUid

        if (!MimeTypes.AUDIO_RAW.equals(format.sampleMimeType, ignoreCase = true)) {
            return FormatEvaluation(
                audioSinkConfig = config,
                periodUid = periodUid,
                separationFormat = null,
                unsupportedReason = SeparationUnsupportedReason.PASSTHROUGH_NO_PCM_FALLBACK,
            )
        }

        val snooped = trackBridge.findSnoopedAudioFormat(periodUid)
        if (snooped?.isOpusAmbisonics == true) {
            return FormatEvaluation(
                audioSinkConfig = config,
                periodUid = periodUid,
                separationFormat = null,
                unsupportedReason = SeparationUnsupportedReason.OPUS_AMBISONICS,
            )
        }

        val pcmEncoding = mapMedia3PcmEncoding(format.pcmEncoding)
        if (pcmEncoding == null) {
            return FormatEvaluation(
                audioSinkConfig = config,
                periodUid = periodUid,
                separationFormat = null,
                unsupportedReason = SeparationUnsupportedReason.FORMAT_OR_CHANNEL_UNSUPPORTED,
            )
        }

        val channelMask = if (format.channelMask == Format.NO_VALUE) {
            SeparationAudioFormat.NO_CHANNEL_MASK
        } else {
            format.channelMask
        }
        val outputMapping = config.outputChannelMapping?.toArray()
        val sepFormat = SeparationAudioFormat(
            sampleRateHz = format.sampleRate,
            channelCount = format.channelCount,
            encoding = pcmEncoding,
            channelMask = channelMask,
            outputChannelMapping = outputMapping,
        )

        return when (AudioFormatGate.validate(sepFormat)) {
            is AudioFormatValidationResult.Supported -> FormatEvaluation(
                audioSinkConfig = config,
                periodUid = periodUid,
                separationFormat = sepFormat,
                unsupportedReason = null,
            )

            is AudioFormatValidationResult.Unsupported -> FormatEvaluation(
                audioSinkConfig = config,
                periodUid = periodUid,
                separationFormat = null,
                unsupportedReason = SeparationUnsupportedReason.FORMAT_OR_CHANNEL_UNSUPPORTED,
            )
        }
    }

    private fun isSeparationEffectivelyActive(): Boolean {
        return desiredEnabled ||
            graceActive.get() ||
            (currentState == SinkState.DRAIN_TO_BYPASS && drainTarget == DrainTarget.BYPASS_UNSUPPORTED)
    }

    private fun transitionState(newState: SinkState) {
        if (currentState != newState) {
            currentState = newState
        }
        publishPhase()
    }

    private fun publishPhase() {
        val phase = when (currentState) {
            SinkState.BYPASS -> SeparationSessionPhase.IDLE
            SinkState.BYPASS_UNSUPPORTED -> SeparationSessionPhase.BYPASS_UNSUPPORTED
            SinkState.PREFILL_WET,
            SinkState.ABSORB_LEAD,
            -> if (workerExecutor.isSessionLoading) {
                SeparationSessionPhase.LOADING_MODEL
            } else {
                SeparationSessionPhase.PREFILLING
            }

            SinkState.PRIME_DRY -> when {
                !desiredEnabled -> SeparationSessionPhase.GRACE_UNITY
                workerExecutor.isSessionLoading -> SeparationSessionPhase.LOADING_MODEL
                else -> SeparationSessionPhase.PREFILLING
            }

            SinkState.RUN_WET -> SeparationSessionPhase.RUNNING_WET
            SinkState.GRACE_UNITY -> SeparationSessionPhase.GRACE_UNITY
            SinkState.DRAIN_TO_BYPASS -> if (drainTarget == DrainTarget.BYPASS_UNSUPPORTED) {
                SeparationSessionPhase.BYPASS_UNSUPPORTED
            } else {
                SeparationSessionPhase.IDLE
            }
        }
        currentPhase = phase
        callbacks.onSessionPhaseChanged(
            phase = phase,
            isAudioOffloadBlocked = isSeparationEffectivelyActive(),
        )
    }

    // -------------------------------------------------------------------------
    // Outer Intercepting AudioSink.Listener (preserved across renderer swaps)
    // -------------------------------------------------------------------------

    private inner class InterceptingSinkListener : AudioSink.Listener {
        override fun onPositionDiscontinuity() {
            downstreamListener?.onPositionDiscontinuity()
        }

        override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) {
            downstreamListener?.onPositionAdvancing(playoutStartSystemTimeMs)
        }

        override fun onUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
            // Upstream network-starvation guard: attribute underrun to throttling if throttling
            // recently held back buffered audio (DefaultAudioSink fires onUnderrun synchronously
            // inside the next handleBuffer() write after waking from throttle).
            val now = clockMs()
            val recentlyThrottled = lastThrottledWallMs != TIME_UNSET_MS &&
                (now - lastThrottledWallMs) <= UNDERRUN_THROTTLE_ATTRIBUTION_WINDOW_MS
            val wasThrottledWithInput =
                (currentState == SinkState.RUN_WET || currentState == SinkState.GRACE_UNITY) &&
                    recentlyThrottled &&
                    dryRing.bufferedLeadFrames > 0
            if (wasThrottledWithInput) {
                calibrator.onUnderrun()
                lastThrottledWallMs = TIME_UNSET_MS
            }
            downstreamListener?.onUnderrun(bufferSize, bufferSizeMs, elapsedSinceLastFeedMs)
        }

        override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) {
            downstreamListener?.onSkipSilenceEnabledChanged(skipSilenceEnabled)
        }

        override fun onOffloadBufferEmptying() {
            downstreamListener?.onOffloadBufferEmptying()
        }

        override fun onOffloadBufferFull() {
            downstreamListener?.onOffloadBufferFull()
        }

        override fun onAudioSinkError(audioSinkError: Exception) {
            downstreamListener?.onAudioSinkError(audioSinkError)
        }

        override fun onAudioCapabilitiesChanged() {
            // Real route update (e.g., speaker <-> Bluetooth): re-arm calibration without flushing.
            if (!pausedRefillActive) {
                lastThrottledWallMs = TIME_UNSET_MS
                calibrator.onAudioRouteChanged()
            }
            downstreamListener?.onAudioCapabilitiesChanged()
        }

        override fun onAudioTrackInitialized(audioTrackConfig: AudioSink.AudioTrackConfig) {
            calibrator.onStreamReset()
            downstreamListener?.onAudioTrackInitialized(audioTrackConfig)
        }

        override fun onAudioTrackReleased(audioTrackConfig: AudioSink.AudioTrackConfig) {
            downstreamListener?.onAudioTrackReleased(audioTrackConfig)
        }

        override fun onSilenceSkipped() {
            downstreamListener?.onSilenceSkipped()
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            downstreamListener?.onAudioSessionIdChanged(audioSessionId)
        }
    }

    internal fun diagnosticTelemetry(): String {
        val innerPos = normalizedInnerPositionUs()
        val diffMs = if (lastWrittenEndPtsUs != DownstreamLatencyCalibrator.TIME_UNSET &&
            innerPos != DownstreamLatencyCalibrator.TIME_UNSET
        ) {
            (lastWrittenEndPtsUs - innerPos) / 1_000L
        } else {
            -1L
        }
        return "state=$currentState calib=${calibrator.isCalibrated} armed=${calibrator.isCalibrationArmed} " +
            "downMs=${calibrator.calibratedDownstreamWallUs / 1_000L} tier=${calibrator.throttleTier} " +
            "calUnderruns=${calibrator.underrunCount} diffMs=$diffMs lead=${dryRing.bufferedLeadFrames}"
    }

    companion object {
        const val DEFAULT_PREFILL_MAX_MS: Long = 60L
        const val DEFAULT_ABSORB_LEAD_WAIT_MAX_MS: Long = 50L
        const val DEFAULT_EOS_HARD_TIMEOUT_MS: Long = 2_000L
        const val DEFAULT_PAUSED_REFILL_TARGET_US: Long = 500_000L
        private const val TARGET_LEAD_AT_44K_FRAMES: Int = CausalBand5ModelContract.BLOCK_SAMPLES * 2 // 8,192
        private const val MAX_OUT_CHUNK_FRAMES: Int = 2_048
        private const val TIME_UNSET_MS: Long = Long.MIN_VALUE
        private const val UNDERRUN_THROTTLE_ATTRIBUTION_WINDOW_MS: Long = 1_000L
        private val EMPTY_FLOATS = FloatArray(0)

        internal fun mapMedia3PcmEncoding(media3Encoding: Int): PcmEncoding? = when (media3Encoding) {
            C.ENCODING_PCM_8BIT -> PcmEncoding.PCM_8BIT
            C.ENCODING_PCM_16BIT -> PcmEncoding.PCM_16BIT
            C.ENCODING_PCM_16BIT_BIG_ENDIAN -> PcmEncoding.PCM_16BIT_BE
            C.ENCODING_PCM_24BIT -> PcmEncoding.PCM_24BIT
            C.ENCODING_PCM_24BIT_BIG_ENDIAN -> PcmEncoding.PCM_24BIT_BE
            C.ENCODING_PCM_32BIT -> PcmEncoding.PCM_32BIT
            C.ENCODING_PCM_32BIT_BIG_ENDIAN -> PcmEncoding.PCM_32BIT_BE
            C.ENCODING_PCM_FLOAT -> PcmEncoding.PCM_FLOAT
            C.ENCODING_PCM_DOUBLE -> PcmEncoding.PCM_64BIT_FLOAT
            else -> null
        }

        internal fun sourceChunkFramesForRate(sampleRateHz: Int): Int {
            if (sampleRateHz == CausalBand5ModelContract.SAMPLE_RATE_HZ) {
                return CausalBand5ModelContract.BLOCK_SAMPLES
            }
            return ceil(
                CausalBand5ModelContract.BLOCK_SAMPLES.toDouble() *
                    sampleRateHz.toDouble() /
                    CausalBand5ModelContract.SAMPLE_RATE_HZ.toDouble(),
            ).toInt()
        }

        internal fun targetLeadFramesForRate(sampleRateHz: Int): Int {
            if (sampleRateHz == CausalBand5ModelContract.SAMPLE_RATE_HZ) {
                return TARGET_LEAD_AT_44K_FRAMES
            }
            return ceil(
                TARGET_LEAD_AT_44K_FRAMES.toDouble() *
                    sampleRateHz.toDouble() /
                    CausalBand5ModelContract.SAMPLE_RATE_HZ.toDouble(),
            ).toInt()
        }

        internal fun framesToDurationUs(frames: Long, sampleRateHz: Int): Long {
            if (frames <= 0L || sampleRateHz <= 0) return 0L
            return (frames * 1_000_000L) / sampleRateHz.toLong()
        }
    }
}