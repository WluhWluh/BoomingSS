package com.mardous.booming.playback.separation

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.HashMatchStatus
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.ModelTransferState
import com.mardous.booming.core.model.separation.PcmEncoding
import com.mardous.booming.core.model.separation.PinnedReleaseModelSpec
import com.mardous.booming.core.model.separation.SeparationSessionPhase
import com.mardous.booming.core.model.separation.SeparationUnsupportedReason
import com.mardous.booming.core.model.separation.UnsupportedNoticeTrigger
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(UnstableApi::class)
class SourceSeparationAudioSinkTest {

    // -------------------------------------------------------------------------
    // Deterministic Test Doubles
    // -------------------------------------------------------------------------

    private class FakeInnerAudioSink : AudioSink {
        var activeListener: AudioSink.Listener? = null
        var configuredConfigs = mutableListOf<AudioSink.AudioSinkConfig>()
        var outputStreamOffsets = mutableListOf<Long>()
        var events = mutableListOf<String>()
        var playToEosCount = 0
        var flushCount = 0
        var discontinuityCount = 0
        var writtenBytesTotal = 0L
        var writtenChunks = mutableListOf<Pair<Long, ByteArray>>() // (ptsUs, bytes)

        var bufferSizeUs: Long = 500_000L
        var currentPositionUs: Long = AudioSink.CURRENT_POSITION_NOT_SET
        var rejectNextHandleBufferCount: Int = 0
        var lastRejectedBufferRef: ByteBuffer? = null
        var enforceReferenceIdentity: Boolean = true
        var playing: Boolean = false
        var ended: Boolean = false
        var supportedDirectMimes: MutableSet<String> = mutableSetOf(
            MimeTypes.AUDIO_RAW,
            MimeTypes.AUDIO_AC3,
            MimeTypes.AUDIO_AC4,
        )

        private var playbackParams: PlaybackParameters = PlaybackParameters.DEFAULT
        private var skipSilence: Boolean = false
        private var audioAttrs: AudioAttributes = AudioAttributes.DEFAULT

        override fun setListener(listener: AudioSink.Listener) {
            this.activeListener = listener
        }

        override fun supportsFormat(format: Format): Boolean =
            getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

        override fun getFormatSupport(format: Format): Int {
            return if (format.sampleMimeType in supportedDirectMimes) {
                AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
            } else {
                AudioSink.SINK_FORMAT_UNSUPPORTED
            }
        }

        override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
            AudioOffloadSupport.Builder()
                .setIsFormatSupported(true)
                .setIsGaplessSupported(true)
                .setIsSpeedChangeSupported(true)
                .build()

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = currentPositionUs

        override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
            configuredConfigs.add(audioSinkConfig)
            events.add("configure:${audioSinkConfig.mediaPeriodId?.periodUid}:${audioSinkConfig.format.sampleRate}:${audioSinkConfig.format.channelCount}")
        }

        override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
            outputStreamOffsets.add(outputStreamOffsetUs)
            events.add("offset:$outputStreamOffsetUs")
        }

        override fun play() {
            playing = true
        }

        override fun pause() {
            playing = false
        }

        override fun handleDiscontinuity() {
            discontinuityCount++
            events.add("discontinuity")
        }

        override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int,
        ): Boolean {
            val prevRejected = lastRejectedBufferRef
            if (enforceReferenceIdentity && prevRejected != null) {
                assertSame("DefaultAudioSink requires exact same ByteBuffer on retry", prevRejected, buffer)
            }
            if (rejectNextHandleBufferCount > 0) {
                rejectNextHandleBufferCount--
                lastRejectedBufferRef = buffer
                return false
            }
            lastRejectedBufferRef = null
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            writtenBytesTotal += bytes.size
            writtenChunks.add(presentationTimeUs to bytes)
            events.add("write:$presentationTimeUs:${bytes.size}")
            return true
        }

        override fun playToEndOfStream() {
            playToEosCount++
            ended = true
            events.add("eos")
        }

        override fun isEnded(): Boolean = ended

        override fun hasPendingData(): Boolean = writtenBytesTotal > 0L

        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
            playbackParams = playbackParameters
        }

        override fun getPlaybackParameters(): PlaybackParameters = playbackParams
        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
            skipSilence = skipSilenceEnabled
        }

        override fun getSkipSilenceEnabled(): Boolean = skipSilence
        override fun setAudioAttributes(audioAttributes: AudioAttributes) {
            audioAttrs = audioAttributes
        }

        override fun getAudioAttributes(): AudioAttributes = audioAttrs
        override fun setAudioSessionId(audioSessionId: Int) = Unit
        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) = Unit
        override fun getAudioTrackBufferSizeUs(): Long = bufferSizeUs
        override fun enableTunnelingV21() = Unit
        override fun disableTunneling() = Unit
        override fun setVolume(volume: Float) = Unit

        override fun flush() {
            flushCount++
            lastRejectedBufferRef = null
            writtenBytesTotal = 0L
            ended = false
            events.add("flush")
        }

        override fun reset() {
            flush()
        }
    }

    private class FakeTrackBridge : SeparationTrackBridge {
        val snoopedByUid = mutableMapOf<Any, SnoopedAudioFormat>()
        var refillTriggers = 0
        var onRefillTriggered: ((AudioSink.Listener?) -> Unit)? = null

        override fun findSnoopedAudioFormat(periodUid: Any?): SnoopedAudioFormat? =
            if (periodUid == null) null else snoopedByUid[periodUid]

        override fun triggerPausedZeroOffsetRefill(listener: AudioSink.Listener?) {
            refillTriggers++
            onRefillTriggered?.invoke(listener)
        }
    }

    private class FakeGraceScheduler : GraceTimerScheduler {
        var lastAction: (() -> Unit)? = null
        var cancelled: Boolean = false

        override fun schedule(delayMs: Long, action: () -> Unit): GraceTimerHandle {
            cancelled = false
            lastAction = action
            return GraceTimerHandle { cancelled = true }
        }

        fun fire() {
            if (!cancelled) lastAction?.invoke()
        }
    }

    private class FakeInferenceSession(
        private val runHook: (() -> Unit)? = null,
    ) : SourceSeparationInferenceSession {
        override val actualCpuThreads = 4
        val closed = AtomicBoolean(false)
        val resetCount = AtomicInteger(0)
        val runCount = AtomicInteger(0)

        override fun configurePairCount(pairCount: Int) = Unit
        override fun runPair(
            pairIndex: Int,
            packedInput: FloatArray,
            envInput: FloatArray,
            vocalOutput: FloatArray,
        ) {
            runHook?.invoke()
            // Emit half-amplitude spectrum as vocal so vocal & accomp are both clearly non-zero.
            val n = minOf(packedInput.size, vocalOutput.size)
            for (i in 0 until n) {
                vocalOutput[i] = packedInput[i] * 0.5f
            }
            runCount.incrementAndGet()
        }

        override fun resetPairCache(pairIndex: Int) = Unit
        override fun resetCaches() {
            resetCount.incrementAndGet()
        }

        override fun close() {
            closed.set(true)
        }
    }

    private class FakeModelRepo : SourceSeparationModelRepository {
        override val pinnedSpec: PinnedReleaseModelSpec = CausalBand5ModelContract.OFFICIAL_MODEL_SPEC
        override val transferState: StateFlow<ModelTransferState> = MutableStateFlow(ModelTransferState.Idle)
        override suspend fun inspectLocalModel(): LocalModelState = LocalModelState.Present(
            file = File("test-model.tflite"),
            byteSize = 2_608_148L,
            sha256 = pinnedSpec.expectedSha256,
            hashMatchStatus = HashMatchStatus.MATCHES_PINNED,
        )

        override suspend fun downloadOfficialModel() = Result.failure<LocalModelState.Present>(UnsupportedOperationException())
        override suspend fun downloadModelFromUrl(url: String) = Result.failure<LocalModelState.Present>(UnsupportedOperationException())
        override suspend fun importLocalModel(uri: Uri) = Result.failure<LocalModelState.Present>(UnsupportedOperationException())
        override fun cancelTransfer() = Unit
        override suspend fun deleteLocalModel() = Unit
    }

    private class FakeRuntimeProvider(
        private val createSessionHook: () -> Result<FakeInferenceSession>,
    ) : SourceSeparationRuntimeProvider {
        val createdSessions = CopyOnWriteArrayList<FakeInferenceSession>()

        override suspend fun createSession(modelFile: File, numThreads: Int?): Result<SourceSeparationInferenceSession> {
            return createSessionHook().onSuccess { createdSessions.add(it) }
        }

        override fun release() = Unit
    }

    private class Harness(
        val sessionRunHook: (() -> Unit)? = null,
        val createSessionHook: (() -> Result<FakeInferenceSession>)? = null,
        val passthroughProbe: PassthroughFallbackProbe = DefaultPassthroughFallbackProbe(
            ffmpegSupports = { it == MimeTypes.AUDIO_AC3 },
            mediaCodecHasPcmDecoder = { false },
        ),
        var pausedEligible: Boolean = false,
    ) {
        val inner = FakeInnerAudioSink()
        val trackBridge = FakeTrackBridge()
        val wetRing = WetStemRingBuffer()
        val overloadTracker = SeparationOverloadTracker()
        val calibrator = DownstreamLatencyCalibrator()
        val graceScheduler = FakeGraceScheduler()
        val clockMs = AtomicLong(1_000L)
        val fakeClockNs = AtomicLong(0L)

        val readyLatch = AtomicInteger(0)
        var lastReadyLatch = CountDownLatch(1)
        val stemsProducedCount = AtomicInteger(0)
        val unsupportedEvents = CopyOnWriteArrayList<Pair<SeparationUnsupportedReason, UnsupportedNoticeTrigger>>()
        val overloadEvents = CopyOnWriteArrayList<Int>()
        val phaseHistory = CopyOnWriteArrayList<SeparationSessionPhase>()

        val runtimeProvider = FakeRuntimeProvider {
            createSessionHook?.invoke() ?: Result.success(FakeInferenceSession(sessionRunHook))
        }

        private var sinkRef: SourceSeparationAudioSink? = null
        val sink: SourceSeparationAudioSink
        val executor: SeparationWorkerExecutor = SeparationWorkerExecutor(
            runtimeProvider = runtimeProvider,
            modelRepository = FakeModelRepo(),
            wetStemRingBuffer = wetRing,
            overloadTracker = overloadTracker,
            listener = object : SeparationWorkerListener {
                override fun onSessionReady() {
                    readyLatch.incrementAndGet()
                    sinkRef?.onWorkerSessionReady()
                    lastReadyLatch.countDown()
                }

                override fun onStemsProduced(generation: Long, wetReadyCursor: Long) {
                    stemsProducedCount.incrementAndGet()
                }

                override fun onEosDrained(generation: Long, wetReadyCursor: Long) {
                    sinkRef?.onWorkerEosDrained(generation)
                }

                override fun onOverloadDetected(
                    consecutiveCount: Int,
                    lastElapsedMs: Double,
                    effectiveBudgetMs: Double,
                ) {
                    overloadEvents.add(consecutiveCount)
                    sinkRef?.forceDisableImmediately()
                }
            },
            graceTimerScheduler = graceScheduler,
            nanoTimeProvider = fakeClockNs::get,
            threadPrioritySetter = {},
        )

        init {
            sink = SourceSeparationAudioSink(
                inner = inner,
                trackBridge = trackBridge,
                passthroughProbe = passthroughProbe,
                workerExecutor = executor,
                wetStemRingBuffer = wetRing,
                overloadTracker = overloadTracker,
                calibrator = calibrator,
                callbacks = object : SeparationSinkCallbacks {
                    override fun onSessionPhaseChanged(phase: SeparationSessionPhase, isAudioOffloadBlocked: Boolean) {
                        phaseHistory.add(phase)
                    }

                    override fun onUnsupportedTrackBypassed(
                        reason: SeparationUnsupportedReason,
                        trigger: UnsupportedNoticeTrigger,
                    ) {
                        unsupportedEvents.add(reason to trigger)
                    }

                    override fun onOverloadDetected(
                        consecutiveCount: Int,
                        lastElapsedMs: Double,
                        effectiveBudgetMs: Double,
                    ) {
                        overloadEvents.add(consecutiveCount)
                    }
                },
                isPausedRefillEligible = { pausedEligible },
                clockMs = clockMs::get,
            )
            sinkRef = sink
        }

        fun waitForSessionReady() {
            assertTrue("Session must become ready", lastReadyLatch.await(3, TimeUnit.SECONDS))
        }

        fun waitForWetFrames(minFrames: Int) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline) {
                val gen = executor.currentGeneration()
                if (wetRing.wetReadyCursor(gen) >= minFrames.toLong()) return
                Thread.sleep(5)
            }
            throw AssertionError("Timed out waiting for $minFrames wet frames")
        }

        fun shutdown() {
            sink.release()
        }
    }

    private fun pcmConfig(
        periodUid: Any = "track-1",
        sampleRateHz: Int = 44_100,
        channelCount: Int = 2,
        pcmEncoding: Int = C.ENCODING_PCM_16BIT,
        mime: String = MimeTypes.AUDIO_RAW,
    ): AudioSink.AudioSinkConfig {
        val fmt = Format.Builder()
            .setSampleMimeType(mime)
            .setSampleRate(sampleRateHz)
            .setChannelCount(channelCount)
            .setPcmEncoding(pcmEncoding)
            .build()
        return AudioSink.AudioSinkConfig.Builder(fmt)
            .setMediaPeriodId(MediaSource.MediaPeriodId(periodUid))
            .build()
    }

    private fun makePcm16Buffer(frames: Int, channelCount: Int = 2, amplitude: Float = 0.4f): ByteBuffer {
        val shorts = ShortArray(frames * channelCount) { (amplitude * 32_767f).toInt().toShort() }
        val buf = ByteBuffer.allocate(shorts.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in shorts) buf.putShort(s)
        buf.flip()
        return buf
    }

    // -------------------------------------------------------------------------
    // Tests covering all real-time playback state-machine contracts
    // -------------------------------------------------------------------------

    @Test
    fun hotPrefillEmitsWetOnFirstBlockAndSlowColdStartFallsBackToPrimeDryAt60Ms() {
        // Part 1: hot session enters RUN_WET cleanly without leaking dry audio.
        val hot = Harness()
        try {
            hot.sink.configure(pcmConfig("hot-1"))
            hot.sink.setSeparationEnabled(enabled = true, blend = 0.0f)
            hot.waitForSessionReady()
            hot.sink.play()
            hot.sink.flush()

            assertEquals(SourceSeparationAudioSink.SinkState.PREFILL_WET, hot.sink.currentState)
            assertFalse("hasPendingData must stay false before Block 0 writes", hot.sink.hasPendingData())

            assertTrue(hot.sink.handleBuffer(makePcm16Buffer(4_096), 0L, 1))
            hot.waitForWetFrames(2_560)
            // Next handleBuffer transitions PREFILL_WET -> RUN_WET and emits wet frames.
            assertTrue(hot.sink.handleBuffer(makePcm16Buffer(1_024), 92_879L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.RUN_WET, hot.sink.currentState)
            assertTrue(hot.inner.writtenBytesTotal > 0L)
        } finally {
            hot.shutdown()
        }

        // Part 2: slow cold load (> 60 ms) falls back to PRIME_DRY so startup never stalls.
        val blockCreate = CountDownLatch(1)
        val slow = Harness(
            createSessionHook = {
                blockCreate.await(3, TimeUnit.SECONDS)
                Result.success(FakeInferenceSession())
            },
        )
        try {
            slow.sink.configure(pcmConfig("slow-1"))
            slow.sink.setSeparationEnabled(enabled = true, blend = 0.0f)
            slow.sink.play()
            slow.sink.flush()

            assertTrue(slow.sink.handleBuffer(makePcm16Buffer(2_048), 0L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.PREFILL_WET, slow.sink.currentState)

            // Advance 65 ms after first non-empty frame -> must degrade to PRIME_DRY immediately.
            slow.clockMs.addAndGet(65L)
            assertTrue(slow.sink.handleBuffer(makePcm16Buffer(2_048), 46_439L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.PRIME_DRY, slow.sink.currentState)
            assertTrue("PRIME_DRY must write dry audio immediately", slow.inner.writtenBytesTotal > 0L)
        } finally {
            blockCreate.countDown()
            slow.shutdown()
        }
    }

    @Test
    fun networkTtfbDelayAfterFlushDoesNotPrematurelyExpire60MsPrefillBudget() {
        val runGate = CountDownLatch(1)
        val h = Harness(
            sessionRunHook = { runGate.await(5, TimeUnit.SECONDS) },
        )
        try {
            h.sink.configure(pcmConfig("remote-track"))
            h.sink.setSeparationEnabled(enabled = true, blend = 0.0f)
            h.waitForSessionReady()
            h.sink.play()
            h.sink.flush()

            // Simulate 300 ms HTTP Range TTFB delay BEFORE any non-empty PCM arrives.
            h.clockMs.addAndGet(300L)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 5_000_000L, 1))

            // Still within 60 ms of first non-empty frame arrival -> must remain in PREFILL_WET!
            assertEquals(SourceSeparationAudioSink.SinkState.PREFILL_WET, h.sink.currentState)
            runGate.countDown()
            h.waitForWetFrames(2_560)
            h.clockMs.addAndGet(15L)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(1_024), 5_092_879L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.RUN_WET, h.sink.currentState)
        } finally {
            runGate.countDown()
            h.shutdown()
        }
    }

    @Test
    fun pausedZeroOffsetRefillToleratesThreeFlushesAndGuardsHasPendingDataUntilFilled() {
        val h = Harness(pausedEligible = false)
        try {
            val rendererListener = object : AudioSink.Listener {
                override fun onPositionDiscontinuity() = Unit
                override fun onUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) = Unit
                override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) = Unit
            }
            h.sink.setListener(rendererListener)
            h.sink.configure(pcmConfig("paused-track"))
            // Buffer some dry audio into inner before pausing.
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(2_048), 0L, 1))
            h.sink.pause()

            // Guard check: when not paused-ready-seekable (e.g., IDLE/ENDED/non-seekable), NEVER trigger refill.
            h.pausedEligible = false
            h.sink.setSeparationEnabled(enabled = true, blend = 0.0f)
            h.waitForSessionReady()
            assertEquals(0, h.trackBridge.refillTriggers)

            // Disable back to BYPASS, then enable while paused-ready-seekable!
            h.sink.forceDisableImmediately()
            h.sink.flush()
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(2_048), 0L, 1))
            h.sink.pause()

            // Simulate Media3 seekToCurrentPosition(true) firing 3 consecutive flush() calls!
            h.trackBridge.onRefillTriggered = {
                h.sink.flush()
                h.sink.flush()
                h.sink.flush()
            }
            h.lastReadyLatch = CountDownLatch(1)
            h.pausedEligible = true
            h.sink.setSeparationEnabled(enabled = true, blend = 0.0f)
            h.waitForSessionReady()
            // Force ready callback check if session became ready asynchronously.
            assertEquals(1, h.trackBridge.refillTriggers)
            assertEquals(SourceSeparationAudioSink.SinkState.PREFILL_WET, h.sink.currentState)
            assertFalse(
                "hasPendingData must remain false during paused wet prefill to avoid 1000 ms sleep trap",
                h.sink.hasPendingData(),
            )

            // Feed enough frames so wet output fills the 500 ms paused target (~22,050 frames @ 44.1 kHz).
            // Retry on dryRing backpressure (600 ms lead window = 26,460 frames < 7 * 4,096 = 28,672)
            // just like Media3's MediaCodecAudioRenderer polling loop while the worker drains wet frames.
            var ptsUs = 0L
            for (block in 0 until 7) {
                val buf = makePcm16Buffer(4_096)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (!h.sink.handleBuffer(buf, ptsUs, 1)) {
                    assertTrue("Timed out feeding paused refill block $block", System.nanoTime() < deadline)
                    Thread.sleep(5)
                }
                ptsUs += SourceSeparationAudioSink.framesToDurationUs(4_096L, 44_100)
                if (block == 1) {
                    // Midway check: even after some wet frames (< 500 ms) reach inner, hasPendingData()
                    // must remain false until the full paused refill target is satisfied.
                    h.waitForWetFrames(4_096)
                    assertFalse(
                        "hasPendingData must remain false while paused refill is still below target",
                        h.sink.hasPendingData(),
                    )
                }
            }
            h.waitForWetFrames(23_000)

            // Pump once more so wet frames are written to inner until target 500 ms fills.
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(1_024), ptsUs, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.RUN_WET, h.sink.currentState)
            assertTrue("Once wet buffer filled, hasPendingData releases STATE_READY", h.sink.hasPendingData())
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun midPlaybackEnableAbsorbsLeadAndManualDisableEnters15sGraceUnityThenDrains() {
        val h = Harness()
        try {
            h.sink.configure(pcmConfig("mid-enable"))
            h.sink.play()
            // Play in BYPASS first so dry audio is already in inner.
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(2_048), 0L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.BYPASS, h.sink.currentState)

            // Enable mid-playback without flushing inner AudioTrack.
            h.sink.setSeparationEnabled(enabled = true, blend = 0.0f)
            h.waitForSessionReady()
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 46_439L, 1))
            assertEquals(0, h.inner.flushCount)
            assertEquals(SourceSeparationAudioSink.SinkState.ABSORB_LEAD, h.sink.currentState)

            // Burst enough lead (~8192 frames) and wait for wet frames -> transitions to RUN_WET.
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 139_319L, 1))
            h.waitForWetFrames(2_560)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 232_199L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.RUN_WET, h.sink.currentState)

            // Manual disable -> enters GRACE_UNITY (session stays hot, offload still blocked).
            h.sink.setSeparationEnabled(enabled = false, blend = 0.0f)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(1_024), 325_079L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.GRACE_UNITY, h.sink.currentState)
            assertTrue(h.sink.isAudioOffloadBlocked)
            assertTrue(h.executor.isSessionReady)

            // Reopen within 15 s -> cancels grace timer and returns immediately to RUN_WET.
            h.sink.setSeparationEnabled(enabled = true, blend = 0.0f)
            assertTrue(h.graceScheduler.cancelled)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(1_024), 348_299L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.RUN_WET, h.sink.currentState)
            assertEquals(1, h.runtimeProvider.createdSessions.size)

            // Disable again and let 15 s grace expire -> drains dry frames cleanly into BYPASS & releases session.
            h.sink.setSeparationEnabled(enabled = false, blend = 0.0f)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(1_024), 371_519L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.GRACE_UNITY, h.sink.currentState)

            h.graceScheduler.fire()
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(1_024), 394_739L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.BYPASS, h.sink.currentState)
            assertFalse(h.sink.isAudioOffloadBlocked)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun calibratedThrottlingRespectsAdvancingAndIgnoresUpstreamStarvationUnderruns() {
        val h = Harness()
        try {
            val rendererListener = object : AudioSink.Listener {
                override fun onPositionDiscontinuity() = Unit
                override fun onUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) = Unit
                override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) = Unit
            }
            h.sink.setListener(rendererListener)
            h.sink.configure(pcmConfig("throttle-track"))
            h.sink.setSeparationEnabled(enabled = true, blend = 0.25f)
            h.waitForSessionReady()
            h.sink.play()
            h.sink.flush()

            // Enter RUN_WET.
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 0L, 1))
            h.waitForWetFrames(2_560)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 92_879L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.RUN_WET, h.sink.currentState)

            // Before advancing, getAudioTrackBufferSizeUs() is NOT capped to 80 ms.
            assertEquals(500_000L, h.sink.getAudioTrackBufferSizeUs())

            // Simulate 4 full-buffer samples spanning 300 ms with 200 ms downstream latency.
            for (i in 0 until 4) {
                h.clockMs.addAndGet(200L)
                h.inner.currentPositionUs = 500_000L
                // Make lastWrittenEndPtsUs - innerPosUs = 700 ms (innerBuf 500 ms + downstream 200 ms).
                h.inner.rejectNextHandleBufferCount = 1
                h.sink.handleBuffer(makePcm16Buffer(2_048), 185_759L + i * 46_439L, 1)
                h.waitForWetFrames(2_560 + (i + 1) * 2_048)
                h.inner.rejectNextHandleBufferCount = 0
                h.sink.handleBuffer(makePcm16Buffer(1_024), 400_000L + i * 23_219L, 1)
            }
            // Once advancing, steady-state buffer size cap drops to 80 ms.
            assertTrue(h.calibrator.hasStartedAdvancing)
            assertEquals(40_000L, h.sink.getAudioTrackBufferSizeUs())

            // Upstream empty-input starvation: fire onUnderrun while NOT actively throttled -> calibrator ignores it!
            val underrunsBefore = h.calibrator.underrunCount
            h.inner.activeListener!!.onUnderrun(88_200, 500L, 600L)
            assertEquals("Unthrottled / starvation underrun must not relax calibrator", underrunsBefore, h.calibrator.underrunCount)
            assertTrue("Empty-input starvation must not trigger CPU overload", h.overloadEvents.isEmpty())
            // Cross-thread output route change must re-arm calibration safely on the next audio call.
            h.sink.notifyAudioRouteChanged()
            h.sink.handleBuffer(makePcm16Buffer(1_024), 700_000L, 1)
            assertTrue(h.calibrator.isCalibrationArmed)
            assertFalse(h.calibrator.isCalibrated)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun innerPendingBufferPreservesExactReferenceAndPlayToEndOfStreamIsIdempotentWithHardTimeout() {
        val h = Harness()
        try {
            h.sink.configure(pcmConfig("eos-track"))
            h.sink.setSeparationEnabled(enabled = true, blend = 0.5f)
            h.waitForSessionReady()
            h.sink.play()
            h.sink.flush()

            // Feed 4096 frames and wait for Block 0.
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 0L, 1))
            h.waitForWetFrames(2_560)

            // Reject first inner.handleBuffer() -> FakeInnerAudioSink asserts exact `===` same ByteBuffer on retry!
            h.inner.rejectNextHandleBufferCount = 1
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(1_024), 92_879L, 1))
            assertNotNull(h.inner.lastRejectedBufferRef)

            // Repeatedly invoke playToEndOfStream() 10 times (matching Media3 end-of-playlist behavior).
            repeat(10) {
                h.sink.playToEndOfStream()
                Thread.sleep(10)
            }
            assertTrue("Track must finish EOS cleanly", h.sink.isEnded())
            assertEquals("inner.playToEndOfStream() must be forwarded exactly once", 1, h.inner.playToEosCount)
        } finally {
            h.shutdown()
        }

        // Verify 2000 ms EOS hard timeout flushes remaining dry frames without hanging even if worker stalls.
        val stallWorker = CountDownLatch(1)
        val stalled = Harness(sessionRunHook = { stallWorker.await(5, TimeUnit.SECONDS) })
        try {
            stalled.sink.configure(pcmConfig("eos-timeout"))
            stalled.sink.setSeparationEnabled(enabled = true, blend = 0.5f)
            stalled.waitForSessionReady()
            stalled.sink.play()
            stalled.sink.flush()

            assertTrue(stalled.sink.handleBuffer(makePcm16Buffer(4_096), 0L, 1))
            stalled.sink.playToEndOfStream()
            assertFalse(stalled.sink.isEnded())

            // Advance past 2000 ms hard timeout -> dry remainder flushes immediately and EOS completes.
            stalled.clockMs.addAndGet(2_100L)
            stalled.sink.playToEndOfStream()
            assertTrue(stalled.sink.isEnded())
            assertEquals(1, stalled.inner.playToEosCount)
            assertTrue(stalled.inner.writtenBytesTotal > 0L)
        } finally {
            stallWorker.countDown()
            stalled.shutdown()
        }
    }

    @Test
    fun gaplessThreeWayConfigureDispatchPreservesCausalStateAndSetListenerContinuity() {
        val h = Harness()
        try {
            val listener1Underruns = AtomicInteger(0)
            val listener2Underruns = AtomicInteger(0)
            val l1 = object : AudioSink.Listener {
                override fun onPositionDiscontinuity() = Unit
                override fun onUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                    listener1Underruns.incrementAndGet()
                }

                override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) = Unit
            }
            val l2 = object : AudioSink.Listener {
                override fun onPositionDiscontinuity() = Unit
                override fun onUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                    listener2Underruns.incrementAndGet()
                }

                override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) = Unit
            }

            h.sink.setListener(l1)
            val cfgA = pcmConfig("track-A", sampleRateHz = 44_100, channelCount = 2)
            h.sink.configure(cfgA)
            h.sink.setSeparationEnabled(enabled = true, blend = 0.5f)
            h.waitForSessionReady()
            h.sink.play()
            h.sink.flush()

            val session = h.runtimeProvider.createdSessions.single()
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 0L, 1))
            h.waitForWetFrames(2_560)
            val resetsAfterTrackA = session.resetCount.get()

            // Path A: duplicate configure() on same periodUid ("track-A") must NOT reset causal engine.
            h.sink.configure(cfgA)
            assertEquals(resetsAfterTrackA, session.resetCount.get())

            // Path B: same-format gapless transition (offset -> handleDiscontinuity -> configure track-B).
            val cfgB = pcmConfig("track-B", sampleRateHz = 44_100, channelCount = 2)
            h.sink.setOutputStreamOffsetUs(10_000_000L)
            h.sink.handleDiscontinuity()
            h.sink.configure(cfgB)

            // Feed track-B frames so writeCursor crosses track-A -> track-B boundary.
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 10_000_000L, 1))
            h.waitForWetFrames(6_656)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(2_048), 10_092_879L, 1))

            assertEquals("Same-format gapless must never reset causal engine", resetsAfterTrackA, session.resetCount.get())
            assertTrue("Paired offset must be forwarded at boundary", 10_000_000L in h.inner.outputStreamOffsets)
            assertTrue("Track B config must be forwarded at boundary", h.inner.configuredConfigs.any { it.mediaPeriodId?.periodUid == "track-B" })
            assertEquals(1, h.inner.discontinuityCount)

            val offsetIdx = h.inner.events.indexOf("offset:10000000")
            val discIdx = h.inner.events.indexOf("discontinuity")
            val cfgBIdx = h.inner.events.indexOf("configure:track-B:44100:2")
            assertTrue("Offset must precede discontinuity", offsetIdx in 0 until discIdx)
            assertTrue("Discontinuity must precede same-format configure", discIdx in 0 until cfgBIdx)

            // Duplicate configure on track-B preceded by a new offset must still forward the offset.
            h.sink.setOutputStreamOffsetUs(10_500_000L)
            h.sink.configure(cfgB)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 10_139_318L, 1))
            h.waitForWetFrames(10_752)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(1_024), 10_232_197L, 1))
            assertTrue("Duplicate configure must preserve preceding offset", 10_500_000L in h.inner.outputStreamOffsets)

            // Path C: cross-format gapless transition (44.1k 2ch -> 48k 6ch) drains track-B before configuring track-C.
            val cfgC = pcmConfig("track-C", sampleRateHz = 48_000, channelCount = 6)
            h.sink.setOutputStreamOffsetUs(20_000_000L)
            h.sink.configure(cfgC)

            // Wait for track-B EOS drain to complete on worker, then feed track-C first buffer.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            var trackCAccepted = false
            while (System.nanoTime() < deadline && !trackCAccepted) {
                trackCAccepted = h.sink.handleBuffer(makePcm16Buffer(1_024, channelCount = 6), 20_000_000L, 1)
                if (!trackCAccepted) Thread.sleep(10)
            }
            assertTrue("Cross-format transition must complete and accept track C", trackCAccepted)
            assertTrue(h.inner.configuredConfigs.any { it.mediaPeriodId?.periodUid == "track-C" })

            // setListener swap across renderers preserves outer wrapper and routes callbacks to l2.
            val outerWrapper = h.inner.activeListener
            h.sink.setListener(l2)
            assertSame("Outer intercepting listener wrapper must stay continuous", outerWrapper, h.inner.activeListener)
            outerWrapper!!.onUnderrun(88_200, 500L, 500L)
            assertEquals(0, listener1Underruns.get())
            assertEquals(1, listener2Underruns.get())
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun opusAmbisonicsEntersBypassUnsupportedAutoRecoversAndPassthroughFallbackRespectsTvFormats() {
        val h = Harness()
        try {
            // Snoop Opus FOA Ambisonics (mapping_family = 2) before configure() arrives.
            h.trackBridge.snoopedByUid["opus-foa"] = SnoopedAudioFormat(
                sampleMimeType = MimeTypes.AUDIO_OPUS,
                opusMappingFamily = 2,
                isOpusAmbisonics = true,
            )

            h.sink.configure(pcmConfig("opus-foa", sampleRateHz = 48_000, channelCount = 4))
            h.sink.setSeparationEnabled(enabled = true, blend = 0.0f)

            assertEquals(SourceSeparationAudioSink.SinkState.BYPASS_UNSUPPORTED, h.sink.currentState)
            assertEquals(SeparationSessionPhase.BYPASS_UNSUPPORTED, h.sink.currentPhase)
            assertTrue("Offload stays blocked while switch remains ON", h.sink.isAudioOffloadBlocked)
            assertEquals(
                SeparationUnsupportedReason.OPUS_AMBISONICS to UnsupportedNoticeTrigger.ENABLED_ON_UNSUPPORTED_TRACK,
                h.unsupportedEvents.last(),
            )

            // While active: FFmpeg-backed AC-3 is intercepted for PCM decode; TV passthrough-only AC-4 stays playable!
            val ac3Fmt = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).build()
            val ac4Fmt = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC4).build()
            assertFalse("AC-3 with FFmpeg PCM fallback must block passthrough", h.sink.supportsFormat(ac3Fmt))
            assertTrue("AC-4 without local PCM fallback must keep passthrough", h.sink.supportsFormat(ac4Fmt))
            assertEquals(AudioOffloadSupport.DEFAULT_UNSUPPORTED, h.sink.getFormatOffloadSupport(ac3Fmt))

            // Switching to a supported stereo FLAC automatically recovers into PREFILL_WET!
            h.sink.flush()
            h.sink.configure(pcmConfig("stereo-flac", sampleRateHz = 44_100, channelCount = 2))
            assertEquals(SourceSeparationAudioSink.SinkState.PREFILL_WET, h.sink.currentState)
            h.waitForSessionReady()

            // Force disable skips GRACE_UNITY and immediately returns to BYPASS.
            h.sink.forceDisableImmediately()
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(1_024), 0L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.BYPASS, h.sink.currentState)
            assertFalse(h.sink.isAudioOffloadBlocked)
            assertTrue("In BYPASS, passthrough AC-3 is restored", h.sink.supportsFormat(ac3Fmt))
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun pausedDisableGraceExpiryAndForceDisableImmediatelyPublishPhaseAndReleaseOffload() {
        val h = Harness()
        try {
            h.sink.configure(pcmConfig("paused-grace"))
            h.sink.setSeparationEnabled(enabled = true, blend = 0.0f)
            h.waitForSessionReady()
            h.sink.play()
            h.sink.flush()

            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 0L, 1))
            h.waitForWetFrames(2_560)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(2_048), 92_879L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.RUN_WET, h.sink.currentState)

            // Pause while in RUN_WET, then manually disable -> immediately reflects GRACE_UNITY while paused.
            h.sink.pause()
            h.sink.setSeparationEnabled(enabled = false, blend = 0.0f)
            assertEquals(SeparationSessionPhase.GRACE_UNITY, h.sink.currentPhase)
            assertTrue("Offload stays blocked during paused 15 s grace", h.sink.isAudioOffloadBlocked)

            // 15 s grace expires while still paused -> immediately releases offload and publishes IDLE.
            h.graceScheduler.fire()
            assertEquals(SeparationSessionPhase.IDLE, h.sink.currentPhase)
            assertFalse("Offload lock must release immediately on paused grace expiry", h.sink.isAudioOffloadBlocked)

            // Re-enable, resume into RUN_WET, pause again, then forceDisableImmediately -> instant release.
            h.lastReadyLatch = CountDownLatch(1)
            h.sink.play()
            h.sink.setSeparationEnabled(enabled = true, blend = 0.0f)
            h.waitForSessionReady()
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 139_318L, 1))
            h.waitForWetFrames(4_096)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(2_048), 232_197L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.RUN_WET, h.sink.currentState)

            h.sink.pause()
            h.sink.forceDisableImmediately()
            assertEquals(SeparationSessionPhase.IDLE, h.sink.currentPhase)
            assertFalse("forceDisableImmediately must release offload while paused", h.sink.isAudioOffloadBlocked)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun coldEnableWhileBypassInnerBufferIsPendingFinishesRetryBeforeEnteringAbsorbLead() {
        val sessionGate = CountDownLatch(1)
        val h = Harness(
            createSessionHook = {
                sessionGate.await(5, TimeUnit.SECONDS)
                Result.success(FakeInferenceSession())
            },
        )
        try {
            h.sink.configure(pcmConfig("cold-pending-bypass"))
            h.sink.play()

            // First buffer accepted so inner AudioTrack holds buffered dry audio.
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(2_048), 0L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.BYPASS, h.sink.currentState)

            // Steady-state full AudioTrack: inner rejects codecBuf twice, caching inputBuffer === codecBuf.
            h.inner.rejectNextHandleBufferCount = 2
            val pendingCodecBuf = makePcm16Buffer(2_048)
            assertFalse(h.sink.handleBuffer(pendingCodecBuf, 46_439L, 1))
            assertSame(pendingCodecBuf, h.inner.lastRejectedBufferRef)

            // Cold-enable separation while inner still holds pendingCodecBuf (session compiling in background).
            h.sink.setSeparationEnabled(enabled = true, blend = 0.0f)

            // Retry #1 still rejected -> must forward exact pendingCodecBuf to inner and stay in BYPASS.
            assertFalse(h.sink.handleBuffer(pendingCodecBuf, 46_439L, 1))
            assertSame(pendingCodecBuf, h.inner.lastRejectedBufferRef)
            assertEquals(SourceSeparationAudioSink.SinkState.BYPASS, h.sink.currentState)

            // Retry #2 accepted -> inner clears inputBuffer without flushing.
            assertTrue(h.sink.handleBuffer(pendingCodecBuf, 46_439L, 1))
            assertEquals(null, h.inner.lastRejectedBufferRef)

            // Next fresh codec buffer consumes deferred Enable -> ABSORB_LEAD -> timeout to PRIME_DRY
            // writes outputByteBuffer to inner with zero DefaultAudioSink reference-identity failure.
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 92_879L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.ABSORB_LEAD, h.sink.currentState)
            assertEquals(0, h.inner.flushCount)

            h.clockMs.addAndGet(SourceSeparationAudioSink.DEFAULT_ABSORB_LEAD_WAIT_MAX_MS + 10L)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 185_759L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.PRIME_DRY, h.sink.currentState)
            assertEquals(0, h.inner.flushCount)

            // Once cold session finishes compiling, wet frames anchor at writeCursor (8192) and promote to RUN_WET.
            sessionGate.countDown()
            h.waitForSessionReady()
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 278_639L, 1))
            h.waitForWetFrames(8_192 + 2_560)
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 371_519L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.RUN_WET, h.sink.currentState)
        } finally {
            sessionGate.countDown()
            h.shutdown()
        }
    }

    @Test
    fun drainToBypassCompletesPromptlyWithoutReabsorbingNewInput() {
        val sessionGate = CountDownLatch(1)
        val h = Harness(
            createSessionHook = {
                sessionGate.await(5, TimeUnit.SECONDS)
                Result.success(FakeInferenceSession())
            },
        )
        try {
            h.sink.configure(pcmConfig("drain-track"))
            h.sink.play()
            // Write one dry buffer first so enabling separation enters mid-playback ABSORB_LEAD.
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(2_048), 0L, 1))
            h.sink.setSeparationEnabled(enabled = true, blend = 0.0f)

            // Buffer dry frames in ABSORB_LEAD, then force-disable while inner temporarily rejects writes.
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 46_439L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.ABSORB_LEAD, h.sink.currentState)

            h.inner.rejectNextHandleBufferCount = 1
            h.sink.forceDisableImmediately()

            val nextCodecBuf = makePcm16Buffer(2_048)
            val beforeRemaining = nextCodecBuf.remaining()
            assertFalse(h.sink.handleBuffer(nextCodecBuf, 139_319L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.DRAIN_TO_BYPASS, h.sink.currentState)
            assertEquals(
                "Incoming buffer must not be re-absorbed into dryRing while draining",
                beforeRemaining,
                nextCodecBuf.remaining(),
            )

            // Once inner accepts writes again, dryRing drains completely to BYPASS and forwards nextCodecBuf.
            assertTrue(h.sink.handleBuffer(nextCodecBuf, 139_319L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.BYPASS, h.sink.currentState)
            assertEquals(0, nextCodecBuf.remaining())
        } finally {
            sessionGate.countDown()
            h.shutdown()
        }
    }

    @Test
    fun playToEndOfStreamDrainsDrainToBypassAndForwardsEosOnce() {
        val sessionGate = CountDownLatch(1)
        val h = Harness(
            createSessionHook = {
                sessionGate.await(5, TimeUnit.SECONDS)
                Result.success(FakeInferenceSession())
            },
        )
        try {
            h.sink.configure(pcmConfig("drain-eos-track"))
            h.sink.play()
            assertTrue(h.sink.handleBuffer(makePcm16Buffer(2_048), 0L, 1))
            h.sink.setSeparationEnabled(enabled = true, blend = 0.0f)

            assertTrue(h.sink.handleBuffer(makePcm16Buffer(4_096), 46_439L, 1))
            assertEquals(SourceSeparationAudioSink.SinkState.ABSORB_LEAD, h.sink.currentState)

            h.inner.rejectNextHandleBufferCount = 1
            h.sink.forceDisableImmediately()

            // First playToEndOfStream() cannot finish while inner still rejects writes.
            h.sink.playToEndOfStream()
            assertEquals(SourceSeparationAudioSink.SinkState.DRAIN_TO_BYPASS, h.sink.currentState)
            assertEquals(0, h.inner.playToEosCount)

            // Next call drains remaining dryRing into BYPASS and forwards EOS exactly once.
            h.sink.playToEndOfStream()
            assertEquals(SourceSeparationAudioSink.SinkState.BYPASS, h.sink.currentState)
            assertEquals(1, h.inner.playToEosCount)
            assertTrue(h.sink.isEnded())
        } finally {
            sessionGate.countDown()
            h.shutdown()
        }
    }
}