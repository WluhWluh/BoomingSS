package com.mardous.booming.playback.separation

import android.content.SharedPreferences
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.HashMatchStatus
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.ModelTransferState
import com.mardous.booming.core.model.separation.PinnedReleaseModelSpec
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.SeparationPlaybackEvent
import com.mardous.booming.core.model.separation.SeparationSessionPhase
import com.mardous.booming.core.model.separation.SeparationUnsupportedReason
import com.mardous.booming.core.model.separation.SessionCreationException
import com.mardous.booming.core.model.separation.SessionCreationFailureReason
import com.mardous.booming.core.model.separation.SourceSeparationCapability
import com.mardous.booming.core.model.separation.SourceSeparationMixCurve
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import com.mardous.booming.core.model.separation.UnsupportedNoticeTrigger
import com.mardous.booming.data.preferences.SourceSeparationPreferencesStore
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import com.mardous.booming.ui.screen.separation.SourceSeparationUiBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@OptIn(UnstableApi::class)
class PlaybackSeparationCoordinatorTest {

    // -------------------------------------------------------------------------
    // Test Doubles
    // -------------------------------------------------------------------------

    private class FakeInnerAudioSink : AudioSink {
        var activeListener: AudioSink.Listener? = null
        var writtenBytesTotal = 0L
        var playing = false
        private var playbackParams = PlaybackParameters.DEFAULT
        private var skipSilence = false
        private var audioAttrs = AudioAttributes.DEFAULT

        override fun setListener(listener: AudioSink.Listener) {
            activeListener = listener
        }

        override fun supportsFormat(format: Format): Boolean = true
        override fun getFormatSupport(format: Format): Int = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
            AudioOffloadSupport.DEFAULT_UNSUPPORTED

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = AudioSink.CURRENT_POSITION_NOT_SET
        override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) = Unit
        override fun play() {
            playing = true
        }

        override fun pause() {
            playing = false
        }

        override fun handleDiscontinuity() = Unit
        override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int,
        ): Boolean {
            writtenBytesTotal += buffer.remaining()
            buffer.position(buffer.limit())
            return true
        }

        override fun playToEndOfStream() = Unit
        override fun isEnded(): Boolean = false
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
        override fun getAudioTrackBufferSizeUs(): Long = 500_000L
        override fun enableTunnelingV21() = Unit
        override fun disableTunneling() = Unit
        override fun setVolume(volume: Float) = Unit
        override fun flush() {
            writtenBytesTotal = 0L
        }

        override fun reset() {
            flush()
        }
    }

    private class FakeTrackBridge : SeparationTrackBridge {
        val snoopedByUid = mutableMapOf<Any, SnoopedAudioFormat>()
        var refillCount = 0

        override fun findSnoopedAudioFormat(periodUid: Any?): SnoopedAudioFormat? =
            if (periodUid == null) null else snoopedByUid[periodUid]

        override fun triggerPausedZeroOffsetRefill(listener: AudioSink.Listener?) {
            refillCount++
        }
    }

    private class FakeGraceScheduler : GraceTimerScheduler {
        @Volatile
        var lastAction: (() -> Unit)? = null
        @Volatile
        var cancelled: Boolean = false
        @Volatile
        var shutDown: Boolean = false

        override fun schedule(delayMs: Long, action: () -> Unit): GraceTimerHandle {
            cancelled = false
            lastAction = action
            return GraceTimerHandle { cancelled = true }
        }

        override fun shutdown() {
            shutDown = true
        }

        fun fire() {
            if (!cancelled && !shutDown) {
                lastAction?.invoke()
            }
        }
    }

    private class FakeInferenceSession(
        private val onRunPair: (() -> Unit)? = null,
    ) : SourceSeparationInferenceSession {
        override val backendId = RuntimeBackendId.PLAY_SERVICES_CPU
        override val actualCpuThreads = 4
        val closed = AtomicBoolean(false)

        override fun configurePairCount(pairCount: Int) = Unit
        override fun runPair(
            pairIndex: Int,
            packedInput: FloatArray,
            envInput: FloatArray,
            vocalOutput: FloatArray,
        ) {
            onRunPair?.invoke()
            val n = minOf(packedInput.size, vocalOutput.size)
            for (i in 0 until n) {
                vocalOutput[i] = packedInput[i] * 0.5f
            }
        }

        override fun resetPairCache(pairIndex: Int) = Unit
        override fun resetCaches() = Unit
        override fun close() {
            closed.set(true)
        }
    }

    private class FakeModelRepository : SourceSeparationModelRepository {
        override val pinnedSpec: PinnedReleaseModelSpec = CausalBand5ModelContract.OFFICIAL_MODEL_SPEC
        override val transferState: StateFlow<ModelTransferState> = MutableStateFlow(ModelTransferState.Idle)
        override suspend fun inspectLocalModel(): LocalModelState = LocalModelState.Present(
            file = File("coordinator-test-model.tflite"),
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
        private val createSessionHook: () -> Result<SourceSeparationInferenceSession>,
    ) : SourceSeparationRuntimeProvider {
        override val capability = SourceSeparationCapability(
            isVariantSupported = true,
            supportsDownloadableRuntime = false,
        )
        override val state: StateFlow<SourceSeparationRuntimeState> =
            MutableStateFlow(SourceSeparationRuntimeState.Ready(RuntimeBackendId.PLAY_SERVICES_CPU))

        val createdSessions = CopyOnWriteArrayList<FakeInferenceSession>()

        override suspend fun probe() = state.value
        override suspend fun ensureReady(allowDownload: Boolean) = Result.success(RuntimeBackendId.PLAY_SERVICES_CPU)
        override suspend fun createSession(modelFile: File, numThreads: Int?): Result<SourceSeparationInferenceSession> {
            return createSessionHook().onSuccess { session ->
                if (session is FakeInferenceSession) {
                    createdSessions.add(session)
                }
            }
        }

        override fun release() = Unit
    }

    private fun pcmConfig(
        periodUid: Any,
        sampleRateHz: Int = 44_100,
        channelCount: Int = 2,
    ): AudioSink.AudioSinkConfig {
        val fmt = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setSampleRate(sampleRateHz)
            .setChannelCount(channelCount)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .build()
        return AudioSink.AudioSinkConfig.Builder(fmt)
            .setMediaPeriodId(MediaSource.MediaPeriodId(periodUid))
            .build()
    }

    private fun makePcm16Buffer(frames: Int, channels: Int = 2): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until frames * channels) {
            buf.putShort(2_000)
        }
        buf.flip()
        return buf
    }

    private fun waitUntil(description: String, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            Thread.sleep(5)
        }
        throw AssertionError("Timed out waiting for: $description")
    }

    private fun createCoordinator(
        runtimeProvider: FakeRuntimeProvider,
        graceSchedulers: MutableList<FakeGraceScheduler> = mutableListOf(),
        clockMs: AtomicLong = AtomicLong(1_000L),
        nanoClock: AtomicLong = AtomicLong(0L),
    ): PlaybackSeparationCoordinator {
        return PlaybackSeparationCoordinator(
            runtimeProvider = runtimeProvider,
            modelRepository = FakeModelRepository(),
            passthroughProbe = DefaultPassthroughFallbackProbe(
                ffmpegSupports = { false },
                mediaCodecHasPcmDecoder = { false },
            ),
            graceTimerSchedulerFactory = {
                FakeGraceScheduler().also { graceSchedulers.add(it) }
            },
            clockMs = clockMs::get,
            nanoTimeProvider = nanoClock::get,
            threadPrioritySetter = {},
            graceReleaseDelayMs = SeparationWorkerExecutor.DEFAULT_GRACE_RELEASE_DELAY_MS,
            prefillMaxMs = SourceSeparationAudioSink.DEFAULT_PREFILL_MAX_MS,
            absorbLeadWaitMaxMs = SourceSeparationAudioSink.DEFAULT_ABSORB_LEAD_WAIT_MAX_MS,
            eosHardTimeoutMs = SourceSeparationAudioSink.DEFAULT_EOS_HARD_TIMEOUT_MS,
            pausedRefillTargetUs = SourceSeparationAudioSink.DEFAULT_PAUSED_REFILL_TARGET_US,
        )
    }

    private fun pumpIntoRunningWet(
        coordinator: PlaybackSeparationCoordinator,
        sink: AudioSink,
        startPtsUs: Long = 0L,
    ) {
        var pts = startPtsUs
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline &&
            coordinator.snapshot.value.sessionPhase != SeparationSessionPhase.RUNNING_WET
        ) {
            sink.handleBuffer(makePcm16Buffer(4_096), pts, 1)
            pts += SourceSeparationAudioSink.framesToDurationUs(4_096L, 44_100)
            Thread.sleep(10)
        }
        assertEquals(SeparationSessionPhase.RUNNING_WET, coordinator.snapshot.value.sessionPhase)
    }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun playstoreFlavorModuleBindsCoordinatorHooksAndController() {
        val fakeRuntime = FakeRuntimeProvider { Result.success(FakeInferenceSession()) }
        val fakePrefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getBoolean" -> args?.getOrNull(1) ?: true
                else -> null
            }
        } as SharedPreferences
        val fakeStore = object : SourceSeparationPreferencesStore {
            override suspend fun readSavedBlend(): Float = SourceSeparationMixCurve.DEFAULT_BLEND
            override suspend fun writeSavedBlend(blend: Float) = Unit
        }
        val testOverrides = module {
            single<SourceSeparationModelRepository> { FakeModelRepository() }
            single<SourceSeparationRuntimeProvider> { fakeRuntime }
            single<SourceSeparationPreferencesStore> { fakeStore }
            single<SharedPreferences> { fakePrefs }
        }
        val app = koinApplication {
            allowOverride(true)
            modules(sourceSeparationFlavorModule, testOverrides)
        }
        var controller: RealSourceSeparationController? = null
        try {
            val hooks = app.koin.getOrNull<SourceSeparationPlaybackHooks>()
            val coordinator = app.koin.getOrNull<PlaybackSeparationCoordinator>()
            val resolvedController = app.koin.getOrNull<SourceSeparationController>()
            controller = resolvedController as? RealSourceSeparationController
            assertNotNull(hooks)
            assertNotNull(coordinator)
            assertNotNull(resolvedController)
            assertNotNull(app.koin.getOrNull<SourceSeparationUiBridge>())
            assertSame(coordinator, hooks)
            assertTrue(resolvedController!!.isFeatureAvailable)
            hooks?.release()
        } finally {
            controller?.close()
            app.close()
        }
    }

    @Test
    fun effectiveAudioOffloadFlowDeduplicatesUnrelatedUpdatesAndEnforcesSeparationBlock() = runBlocking {
        withTimeout(3_000L) {
            val settingsOffload = MutableSharedFlow<Boolean>(replay = 1)
            val blocked = MutableStateFlow(false)
            val received = Channel<Boolean>(Channel.UNLIMITED)

            val job = launch(Dispatchers.Default) {
                effectiveAudioOffloadFlow(settingsOffload, blocked)
                    .collect { received.send(it) }
            }
            try {
                // Unrelated volume/balance/tempo updates re-emit soundSettings with audioOffload=true;
                // effectiveAudioOffloadFlow must suppress duplicate emissions!
                settingsOffload.emit(true)
                assertEquals(true, received.receive())
                settingsOffload.emit(true)
                settingsOffload.emit(true)

                // Separation turns active/grace -> forces offload false once.
                blocked.value = true
                assertEquals(false, received.receive())
                settingsOffload.emit(true)

                // Separation releases after 15 s grace -> restores offload true once.
                blocked.value = false
                assertEquals(true, received.receive())

                // User turns offload off -> false; toggling separation block must not re-emit false.
                settingsOffload.emit(false)
                assertEquals(false, received.receive())
                blocked.value = true
                blocked.value = false
                delay(50)
                assertTrue("Duplicate offload states must be suppressed", received.tryReceive().isFailure)
            } finally {
                job.cancel()
            }
        }
    }

    @Test
    fun enablePreviewGraceReopenAndExpiryLifecycle() {
        val fakeRuntime = FakeRuntimeProvider { Result.success(FakeInferenceSession()) }
        val schedulers = mutableListOf<FakeGraceScheduler>()
        val coordinator = createCoordinator(fakeRuntime, schedulers)
        try {
            coordinator.restoreSavedBlend(0.25f)
            val sink = coordinator.wrapAudioSink(FakeInnerAudioSink())
            sink.configure(pcmConfig("track-1"))
            sink.play()
            sink.flush()

            coordinator.setEnabled(true)
            pumpIntoRunningWet(coordinator, sink)
            assertTrue(coordinator.snapshot.value.userEnabled)
            assertTrue(coordinator.isAudioOffloadBlocked.value)
            assertEquals(0.25f, coordinator.snapshot.value.savedBlend, 1e-6f)

            // Live slider preview updates liveBlend without mutating persisted savedBlend.
            coordinator.previewBlend(0.8f)
            assertEquals(0.8f, coordinator.snapshot.value.liveBlend, 1e-6f)
            assertEquals(0.25f, coordinator.snapshot.value.savedBlend, 1e-6f)

            // Manual disable: UI switch turns off immediately, but offload stays blocked during 15 s grace.
            coordinator.setEnabled(false)
            sink.handleBuffer(makePcm16Buffer(1_024), 500_000L, 1)
            assertFalse(coordinator.snapshot.value.userEnabled)
            assertEquals(SeparationSessionPhase.GRACE_UNITY, coordinator.snapshot.value.sessionPhase)
            assertTrue(coordinator.isAudioOffloadBlocked.value)

            // Re-enable within 15 s grace cancels timer and restores persisted savedBlend (0.25f).
            coordinator.setEnabled(true)
            sink.handleBuffer(makePcm16Buffer(1_024), 525_000L, 1)
            assertTrue(schedulers.single().cancelled)
            assertEquals(0.25f, coordinator.snapshot.value.liveBlend, 1e-6f)
            assertEquals(SeparationSessionPhase.RUNNING_WET, coordinator.snapshot.value.sessionPhase)

            // Disable again and let 15 s grace expire -> releases offload and closes inference session.
            coordinator.setEnabled(false)
            sink.handleBuffer(makePcm16Buffer(1_024), 550_000L, 1)
            schedulers.single().fire()
            sink.handleBuffer(makePcm16Buffer(1_024), 575_000L, 1)
            waitUntil("grace expiry releases offload") { !coordinator.isAudioOffloadBlocked.value }
            assertEquals(SeparationSessionPhase.IDLE, coordinator.snapshot.value.sessionPhase)
            waitUntil("inference session closed on grace expiry") {
                fakeRuntime.createdSessions.single().closed.get()
            }
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun bitPerfectImmediatelyDisablesActiveAndSilentlyReleasesGrace() = runBlocking {
        val fakeRuntime = FakeRuntimeProvider { Result.success(FakeInferenceSession()) }
        val coordinator = createCoordinator(fakeRuntime)
        val events = CopyOnWriteArrayList<SeparationPlaybackEvent>()
        val collectJob = launch(Dispatchers.Unconfined) {
            coordinator.playbackEvents.collect { events.add(it) }
        }
        try {
            val sink = coordinator.wrapAudioSink(FakeInnerAudioSink())
            sink.configure(pcmConfig("bitperfect-track"))
            sink.play()
            sink.flush()

            coordinator.setEnabled(true)
            pumpIntoRunningWet(coordinator, sink)

            // Bit-Perfect activates while userEnabled=true -> skips 15 s grace and emits conflict event.
            coordinator.onBitPerfectStateChanged(active = true)
            sink.handleBuffer(makePcm16Buffer(1_024), 500_000L, 1)
            assertFalse(coordinator.snapshot.value.userEnabled)
            assertTrue(coordinator.snapshot.value.bitPerfectBlocked)
            assertFalse(coordinator.isAudioOffloadBlocked.value)
            assertEquals(listOf(SeparationPlaybackEvent.BitPerfectConflictDisabled), events)

            // Enabling while Bit-Perfect is active is rejected with conflict notice.
            coordinator.setEnabled(true)
            assertFalse(coordinator.snapshot.value.userEnabled)
            assertEquals(2, events.size)

            // Bit-Perfect deactivates -> user can enable, enter GRACE_UNITY, then Bit-Perfect silently releases.
            coordinator.onBitPerfectStateChanged(active = false)
            coordinator.setEnabled(true)
            pumpIntoRunningWet(coordinator, sink, startPtsUs = 600_000L)
            coordinator.setEnabled(false)
            sink.handleBuffer(makePcm16Buffer(1_024), 1_200_000L, 1)
            assertEquals(SeparationSessionPhase.GRACE_UNITY, coordinator.snapshot.value.sessionPhase)
            assertTrue(coordinator.isAudioOffloadBlocked.value)

            coordinator.onBitPerfectStateChanged(active = true)
            sink.handleBuffer(makePcm16Buffer(1_024), 1_250_000L, 1)
            assertFalse(coordinator.isAudioOffloadBlocked.value)
            assertEquals("Bit-Perfect during grace must not spam extra Toast", 2, events.size)
        } finally {
            collectJob.cancel()
            coordinator.release()
        }
    }

    @Test
    fun unsupportedTrackKeepsSwitchOnAndEmitsAllThreeNoticeTriggers() = runBlocking {
        val fakeRuntime = FakeRuntimeProvider { Result.success(FakeInferenceSession()) }
        val coordinator = createCoordinator(fakeRuntime)
        val trackBridge = FakeTrackBridge()
        trackBridge.snoopedByUid["opus-foa"] = SnoopedAudioFormat(
            sampleMimeType = MimeTypes.AUDIO_OPUS,
            opusMappingFamily = 2,
            isOpusAmbisonics = true,
        )
        coordinator.attachTrackBridgeForTesting(trackBridge)

        val events = CopyOnWriteArrayList<SeparationPlaybackEvent>()
        val collectJob = launch(Dispatchers.Unconfined) {
            coordinator.playbackEvents.collect { events.add(it) }
        }
        try {
            val sink = coordinator.wrapAudioSink(FakeInnerAudioSink())
            sink.configure(pcmConfig("opus-foa", sampleRateHz = 48_000, channelCount = 4))

            // Trigger 1: enabling while on an unsupported track.
            coordinator.setEnabled(true)
            assertTrue(coordinator.snapshot.value.userEnabled)
            assertEquals(SeparationSessionPhase.BYPASS_UNSUPPORTED, coordinator.snapshot.value.sessionPhase)
            assertEquals(SeparationUnsupportedReason.OPUS_AMBISONICS, coordinator.snapshot.value.unsupportedReason)
            assertTrue(coordinator.isAudioOffloadBlocked.value)

            // Previewing slider must NOT emit Toast; releasing slider (commitBlend) emits Trigger 3.
            coordinator.previewBlend(0.15f)
            assertEquals(1, events.size)
            coordinator.commitBlend(0.15f)
            assertEquals(0.15f, coordinator.snapshot.value.savedBlend, 1e-6f)
            assertEquals(2, events.size)

            // Switching to a supported track auto-recovers, then switching back to unsupported emits Trigger 2.
            sink.flush()
            sink.configure(pcmConfig("stereo-flac", sampleRateHz = 44_100, channelCount = 2))
            sink.play()
            pumpIntoRunningWet(coordinator, sink)

            sink.flush()
            sink.configure(pcmConfig("opus-foa", sampleRateHz = 48_000, channelCount = 4))
            assertTrue(coordinator.snapshot.value.userEnabled)
            assertEquals(SeparationSessionPhase.BYPASS_UNSUPPORTED, coordinator.snapshot.value.sessionPhase)

            val triggers = events
                .filterIsInstance<SeparationPlaybackEvent.UnsupportedTrackBypassed>()
                .map { it.trigger }
            assertEquals(
                listOf(
                    UnsupportedNoticeTrigger.ENABLED_ON_UNSUPPORTED_TRACK,
                    UnsupportedNoticeTrigger.BLEND_COMMITTED_WHILE_UNSUPPORTED,
                    UnsupportedNoticeTrigger.TRACK_CHANGED_TO_UNSUPPORTED,
                ),
                triggers,
            )
        } finally {
            collectJob.cancel()
            coordinator.release()
        }
    }

    @Test
    fun faultAutoDisablesOnceAndCoordinatorIsReentrantAcrossServiceRestarts() = runBlocking {
        val nanoClock = AtomicLong(0L)
        val failInit = AtomicBoolean(true)
        val fakeRuntime = FakeRuntimeProvider {
            if (failInit.get()) {
                Result.failure(
                    SessionCreationException(
                        reason = SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH,
                        message = "contract mismatch",
                    ),
                )
            } else {
                Result.success(
                    FakeInferenceSession(onRunPair = {
                        // Advance 150 ms per inference block (> 92.88 ms budget) to trigger K=5 overload.
                        nanoClock.addAndGet(150_000_000L)
                    }),
                )
            }
        }
        val schedulers = mutableListOf<FakeGraceScheduler>()
        val coordinator = createCoordinator(fakeRuntime, schedulers, nanoClock = nanoClock)
        val events = CopyOnWriteArrayList<SeparationPlaybackEvent>()
        val collectJob = launch(Dispatchers.Unconfined) {
            coordinator.playbackEvents.collect { events.add(it) }
        }
        try {
            // 1. Session init failure auto-disables switch and emits SessionInitFailed once.
            val sink1 = coordinator.wrapAudioSink(FakeInnerAudioSink())
            val listenerAdded = AtomicBoolean(false)
            val listenerRemoved = AtomicBoolean(false)
            val fakePlayer = Proxy.newProxyInstance(
                Player::class.java.classLoader,
                arrayOf(Player::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getPlaybackState" -> Player.STATE_READY
                    "getPlayWhenReady" -> false
                    "isCurrentMediaItemSeekable" -> true
                    "addListener" -> {
                        listenerAdded.set(true)
                        null
                    }
                    "removeListener" -> {
                        listenerRemoved.set(true)
                        null
                    }
                    else -> null
                }
            } as Player
            coordinator.attachPlayer(fakePlayer)
            assertTrue(listenerAdded.get())
            assertTrue(coordinator.isPausedRefillEligibleSnapshot())

            sink1.configure(pcmConfig("fail-init"))
            sink1.play()
            sink1.flush()
            coordinator.setEnabled(true)
            waitUntil("session init failure auto-disables") {
                events.any { it is SeparationPlaybackEvent.SessionInitFailed }
            }
            assertFalse(coordinator.snapshot.value.userEnabled)

            // 2. Simulate PlaybackService.onDestroy() -> release() -> second PlaybackService.onCreate()!
            coordinator.release()
            assertTrue(listenerRemoved.get())
            assertTrue(schedulers.first().shutDown)
            assertFalse(coordinator.isPausedRefillEligibleSnapshot())

            // Re-enter with a fresh PlaybackService binding and trigger K=5 overload -> single event.
            failInit.set(false)
            val sink2 = coordinator.wrapAudioSink(FakeInnerAudioSink())
            assertEquals("Second service lifecycle must get fresh grace scheduler", 2, schedulers.size)
            assertFalse(schedulers.last().shutDown)

            sink2.configure(pcmConfig("overload-track"))
            sink2.play()
            sink2.flush()
            coordinator.setEnabled(true)

            var pts = 0L
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline &&
                events.none { it is SeparationPlaybackEvent.OverloadAutoDisabled }
            ) {
                sink2.handleBuffer(makePcm16Buffer(4_096), pts, 1)
                pts += SourceSeparationAudioSink.framesToDurationUs(4_096L, 44_100)
                Thread.sleep(15)
            }
            val overloadEvents = events.filterIsInstance<SeparationPlaybackEvent.OverloadAutoDisabled>()
            assertEquals("Overload must emit exactly once per activation", 1, overloadEvents.size)
            assertFalse(coordinator.snapshot.value.userEnabled)
        } finally {
            collectJob.cancel()
            coordinator.release()
        }
    }

    @Test
    fun performanceLoadPromotesFromPrefillThrottlesDuringWetAndClearsOutsideWet() {
        val clockMs = AtomicLong(1_000L)
        val nanoClock = AtomicLong(0L)
        val blockDurationNanos = AtomicLong(23_220_000L) // ~25% of 92.88 ms block budget
        val fakeRuntime = FakeRuntimeProvider {
            Result.success(
                FakeInferenceSession(onRunPair = {
                    nanoClock.addAndGet(blockDurationNanos.get())
                }),
            )
        }
        val coordinator = createCoordinator(
            runtimeProvider = fakeRuntime,
            clockMs = clockMs,
            nanoClock = nanoClock,
        )
        try {
            val sink = coordinator.wrapAudioSink(FakeInnerAudioSink())
            sink.configure(pcmConfig("perf-load-track"))
            sink.play()
            sink.flush()

            assertNull(coordinator.snapshot.value.performanceLoadPercent)

            coordinator.setEnabled(true)
            pumpIntoRunningWet(coordinator, sink)

            // Prefill blocks promote immediately upon entering RUNNING_WET with zero blank flicker.
            assertEquals(25, coordinator.snapshot.value.performanceLoadPercent)

            // Raise per-block cost to ~60% but advance wall clock by only 100 ms (< 350 ms throttle).
            blockDurationNanos.set(55_728_000L)
            clockMs.addAndGet(100L)
            sink.handleBuffer(makePcm16Buffer(4_096), 1_000_000L, 1)
            Thread.sleep(40)
            assertEquals(25, coordinator.snapshot.value.performanceLoadPercent)

            // Once >= 350 ms have elapsed since the previous publication, updated EMA publishes.
            clockMs.addAndGet(300L)
            var pts = 1_100_000L
            waitUntil("throttled performance load updates above 25%") {
                sink.handleBuffer(makePcm16Buffer(4_096), pts, 1)
                pts += SourceSeparationAudioSink.framesToDurationUs(4_096L, 44_100)
                (coordinator.snapshot.value.performanceLoadPercent ?: 0) > 25
            }
            val steadyLoadBeforePause = coordinator.snapshot.value.performanceLoadPercent
            assertNotNull(steadyLoadBeforePause)
            assertTrue(coordinator.snapshot.value.isPlaying)

            // Pausing keeps RUNNING_WET, reports isPlaying=false, and clears the stale load reading.
            sink.pause()
            assertFalse(coordinator.snapshot.value.isPlaying)
            assertEquals(SeparationSessionPhase.RUNNING_WET, coordinator.snapshot.value.sessionPhase)
            assertNull(coordinator.snapshot.value.performanceLoadPercent)

            // Resuming restores the cached EMA immediately without flashing Starting.
            sink.play()
            assertTrue(coordinator.snapshot.value.isPlaying)
            assertEquals(steadyLoadBeforePause, coordinator.snapshot.value.performanceLoadPercent)

            // Manual disable enters GRACE_UNITY and clears performanceLoadPercent immediately.
            coordinator.setEnabled(false)
            sink.handleBuffer(makePcm16Buffer(1_024), pts, 1)
            assertEquals(SeparationSessionPhase.GRACE_UNITY, coordinator.snapshot.value.sessionPhase)
            assertNull(coordinator.snapshot.value.performanceLoadPercent)
        } finally {
            coordinator.release()
        }
    }
}