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
import com.mardous.booming.core.model.separation.ModelTransferSource
import com.mardous.booming.core.model.separation.ModelTransferState
import com.mardous.booming.core.model.separation.PinnedReleaseModelSpec
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.RuntimeUnavailableReason
import com.mardous.booming.core.model.separation.SeparationPlaybackEvent
import com.mardous.booming.core.model.separation.SeparationSessionPhase
import com.mardous.booming.core.model.separation.SourceSeparationCapability
import com.mardous.booming.core.model.separation.SourceSeparationMixCurve
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import com.mardous.booming.data.preferences.SourceSeparationPreferencesStore
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(UnstableApi::class)
class RealSourceSeparationControllerTest {

    // -------------------------------------------------------------------------
    // Test Doubles
    // -------------------------------------------------------------------------

    private class InMemoryPreferencesStore(
        private var storedBlend: Float = SourceSeparationMixCurve.DEFAULT_BLEND,
        private val readGate: CompletableDeferred<Unit>? = null,
    ) : SourceSeparationPreferencesStore {
        val writes = CopyOnWriteArrayList<Float>()

        override suspend fun readSavedBlend(): Float {
            readGate?.await()
            return storedBlend
        }

        override suspend fun writeSavedBlend(blend: Float) {
            storedBlend = blend
            writes.add(blend)
        }
    }

    private class FakeQuickControlsPreferenceSource(
        initialVisible: Boolean = true,
    ) : QuickControlsPreferenceSource {
        @Volatile
        private var visible = initialVisible
        private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

        override fun readVisible(): Boolean = visible

        override fun registerListener(onChanged: (Boolean) -> Unit): () -> Unit {
            listeners.add(onChanged)
            return { listeners.remove(onChanged) }
        }

        fun emitExternalChange(newVisible: Boolean) {
            visible = newVisible
            listeners.forEach { it(newVisible) }
        }
    }

    private class FakeInnerAudioSink : AudioSink {
        private var playbackParams = PlaybackParameters.DEFAULT
        private var audioAttrs = AudioAttributes.DEFAULT
        private var skipSilence = false
        private var writtenBytes = 0L

        override fun setListener(listener: AudioSink.Listener) = Unit
        override fun supportsFormat(format: Format): Boolean = true
        override fun getFormatSupport(format: Format): Int = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
            AudioOffloadSupport.DEFAULT_UNSUPPORTED

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = AudioSink.CURRENT_POSITION_NOT_SET
        override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) = Unit
        override fun play() = Unit
        override fun pause() = Unit
        override fun handleDiscontinuity() = Unit
        override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int,
        ): Boolean {
            writtenBytes += buffer.remaining()
            buffer.position(buffer.limit())
            return true
        }

        override fun playToEndOfStream() = Unit
        override fun isEnded(): Boolean = false
        override fun hasPendingData(): Boolean = writtenBytes > 0L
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
            writtenBytes = 0L
        }

        override fun reset() = flush()
    }

    private class FakeTrackBridge : SeparationTrackBridge {
        val snoopedByUid = mutableMapOf<Any, SnoopedAudioFormat>()
        override fun findSnoopedAudioFormat(periodUid: Any?): SnoopedAudioFormat? =
            if (periodUid == null) null else snoopedByUid[periodUid]

        override fun triggerPausedZeroOffsetRefill(listener: AudioSink.Listener?) = Unit
    }

    private class FakeGraceScheduler : GraceTimerScheduler {
        override fun schedule(delayMs: Long, action: () -> Unit): GraceTimerHandle = GraceTimerHandle {}
    }

    private class FakeInferenceSession : SourceSeparationInferenceSession {
        override val backendId = RuntimeBackendId.PLAY_SERVICES_CPU
        override val actualCpuThreads = 4
        override fun configurePairCount(pairCount: Int) = Unit
        override fun runPair(
            pairIndex: Int,
            packedInput: FloatArray,
            envInput: FloatArray,
            vocalOutput: FloatArray,
        ) {
            val n = minOf(packedInput.size, vocalOutput.size)
            for (i in 0 until n) {
                vocalOutput[i] = packedInput[i] * 0.5f
            }
        }

        override fun resetPairCache(pairIndex: Int) = Unit
        override fun resetCaches() = Unit
        override fun close() = Unit
    }

    private class ConfigurableModelRepository(
        initialModel: LocalModelState,
    ) : SourceSeparationModelRepository {
        override val pinnedSpec: PinnedReleaseModelSpec = CausalBand5ModelContract.OFFICIAL_MODEL_SPEC

        private val _transferState = MutableStateFlow<ModelTransferState>(ModelTransferState.Idle)
        override val transferState: StateFlow<ModelTransferState> = _transferState

        @Volatile
        var currentModel: LocalModelState = initialModel

        @Volatile
        var pendingTransferGate: CompletableDeferred<Unit>? = null

        val deleteCount = AtomicInteger(0)

        fun officialPresent(): LocalModelState.Present = LocalModelState.Present(
            file = File("official-model.tflite"),
            byteSize = pinnedSpec.expectedByteSize,
            sha256 = pinnedSpec.expectedSha256,
            hashMatchStatus = HashMatchStatus.MATCHES_PINNED,
        )

        fun customMismatchPresent(): LocalModelState.Present = LocalModelState.Present(
            file = File("custom-model.tflite"),
            byteSize = 2_000_000L,
            sha256 = "0".repeat(64),
            hashMatchStatus = HashMatchStatus.MISMATCH_WITH_PINNED,
        )

        override suspend fun inspectLocalModel(): LocalModelState = currentModel

        override suspend fun downloadOfficialModel(): Result<LocalModelState.Present> {
            val gate = pendingTransferGate
            if (gate != null) {
                _transferState.value = ModelTransferState.Transferring(
                    source = ModelTransferSource.OFFICIAL,
                    usingMirror = false,
                    downloadedBytes = 1024L,
                    totalBytes = pinnedSpec.expectedByteSize,
                )
                try {
                    gate.await()
                } catch (cancelled: CancellationException) {
                    _transferState.value = ModelTransferState.Idle
                    throw cancelled
                }
            }
            val present = officialPresent()
            currentModel = present
            _transferState.value = ModelTransferState.Idle
            return Result.success(present)
        }

        override suspend fun downloadModelFromUrl(url: String): Result<LocalModelState.Present> {
            val present = customMismatchPresent()
            currentModel = present
            _transferState.value = ModelTransferState.Idle
            return Result.success(present)
        }

        override suspend fun importLocalModel(uri: Uri): Result<LocalModelState.Present> {
            val present = customMismatchPresent()
            currentModel = present
            _transferState.value = ModelTransferState.Idle
            return Result.success(present)
        }

        override fun cancelTransfer() {
            pendingTransferGate?.cancel(CancellationException("cancelled"))
        }

        override suspend fun deleteLocalModel() {
            deleteCount.incrementAndGet()
            currentModel = LocalModelState.Missing
            _transferState.value = ModelTransferState.Idle
        }
    }

    private class ConfigurableRuntimeProvider(
        initialState: SourceSeparationRuntimeState,
        private val probeResult: () -> SourceSeparationRuntimeState = { initialState },
    ) : SourceSeparationRuntimeProvider {
        override val capability = SourceSeparationCapability(
            isVariantSupported = true,
            supportsDownloadableRuntime = false,
        )

        val mutableState = MutableStateFlow(initialState)
        override val state: StateFlow<SourceSeparationRuntimeState> = mutableState

        val probeCount = AtomicInteger(0)
        val ensureReadyCount = AtomicInteger(0)

        override suspend fun probe(): SourceSeparationRuntimeState {
            probeCount.incrementAndGet()
            val next = probeResult()
            mutableState.value = next
            return next
        }

        override suspend fun ensureReady(allowDownload: Boolean): Result<RuntimeBackendId> {
            ensureReadyCount.incrementAndGet()
            mutableState.value = SourceSeparationRuntimeState.Ready(RuntimeBackendId.PLAY_SERVICES_CPU)
            return Result.success(RuntimeBackendId.PLAY_SERVICES_CPU)
        }

        override suspend fun createSession(
            modelFile: File,
            numThreads: Int?,
        ): Result<SourceSeparationInferenceSession> = Result.success(FakeInferenceSession())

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
        runtimeProvider: SourceSeparationRuntimeProvider,
        modelRepository: SourceSeparationModelRepository,
    ): PlaybackSeparationCoordinator {
        val clockMs = AtomicLong(1_000L)
        val nanoClock = AtomicLong(0L)
        return PlaybackSeparationCoordinator(
            runtimeProvider = runtimeProvider,
            modelRepository = modelRepository,
            passthroughProbe = DefaultPassthroughFallbackProbe(
                ffmpegSupports = { false },
                mediaCodecHasPcmDecoder = { false },
            ),
            graceTimerSchedulerFactory = { FakeGraceScheduler() },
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
    fun startupHydratesSavedBlendModelRuntimeAndQuickControls() {
        val repo = ConfigurableModelRepository(LocalModelState.Missing)
        repo.currentModel = repo.officialPresent()
        val runtime = ConfigurableRuntimeProvider(
            initialState = SourceSeparationRuntimeState.Idle,
            probeResult = { SourceSeparationRuntimeState.Ready(RuntimeBackendId.PLAY_SERVICES_CPU) },
        )
        val store = InMemoryPreferencesStore(storedBlend = 0.30f)
        val prefSource = FakeQuickControlsPreferenceSource(initialVisible = true)
        val coordinator = createCoordinator(runtime, repo)
        val controller = RealSourceSeparationController(
            coordinator = coordinator,
            modelRepository = repo,
            runtimeProvider = runtime,
            preferencesStore = store,
            quickControlsPreferenceSource = prefSource,
            ioDispatcher = Dispatchers.Default,
        )
        try {
            waitUntil("initial hydration completes") { !controller.uiState.value.isHydrating }
            val state = controller.uiState.value
            assertTrue(state.isFeatureAvailable)
            assertTrue(state.quickControlsVisible)
            assertTrue(state.isModelReady)
            assertTrue(state.isRuntimeReady)
            assertTrue(state.isReadyToEnable)
            assertFalse(state.hasCustomModelHashMismatch)
            assertEquals(0.30f, state.savedBlend, 1e-6f)
            assertEquals(0.30f, state.liveBlend, 1e-6f)
            assertEquals(1, runtime.probeCount.get())
        } finally {
            controller.close()
            coordinator.release()
        }
    }

    @Test
    fun earlyUserBlendCommitIsNotOverwrittenByDelayedStartupHydration() {
        val gate = CompletableDeferred<Unit>()
        val repo = ConfigurableModelRepository(LocalModelState.Missing)
        val runtime = ConfigurableRuntimeProvider(SourceSeparationRuntimeState.Ready(RuntimeBackendId.PLAY_SERVICES_CPU))
        val store = InMemoryPreferencesStore(storedBlend = 0.20f, readGate = gate)
        val coordinator = createCoordinator(runtime, repo)
        val controller = RealSourceSeparationController(
            coordinator = coordinator,
            modelRepository = repo,
            runtimeProvider = runtime,
            preferencesStore = store,
            quickControlsPreferenceSource = FakeQuickControlsPreferenceSource(),
            ioDispatcher = Dispatchers.Default,
        )
        try {
            controller.commitBlend(0.85f)
            gate.complete(Unit)

            waitUntil("startup hydration completes") { !controller.uiState.value.isHydrating }
            waitUntil("committed blend persisted") { store.writes.contains(0.85f) }
            assertEquals(0.85f, controller.uiState.value.savedBlend, 1e-6f)
            assertEquals(0.85f, controller.uiState.value.liveBlend, 1e-6f)
        } finally {
            controller.close()
            coordinator.release()
        }
    }

    @Test
    fun setEnabledGuardsUnreadyEnvironmentAndDelegatesBitPerfectConflict() = runBlocking {
        val repo = ConfigurableModelRepository(LocalModelState.Missing)
        val runtime = ConfigurableRuntimeProvider(
            initialState = SourceSeparationRuntimeState.Unavailable(
                reason = RuntimeUnavailableReason.PLAY_MODULE_NOT_INSTALLED,
            ),
        )
        val coordinator = createCoordinator(runtime, repo)
        val events = CopyOnWriteArrayList<SeparationPlaybackEvent>()
        val collectJob = launch(Dispatchers.Unconfined) {
            coordinator.playbackEvents.collect { events.add(it) }
        }
        val controller = RealSourceSeparationController(
            coordinator = coordinator,
            modelRepository = repo,
            runtimeProvider = runtime,
            preferencesStore = InMemoryPreferencesStore(),
            quickControlsPreferenceSource = FakeQuickControlsPreferenceSource(),
            ioDispatcher = Dispatchers.Default,
        )
        try {
            waitUntil("initial hydration completes") { !controller.uiState.value.isHydrating }

            // Model missing + runtime unavailable -> blocked silently.
            controller.setEnabled(true)
            assertFalse(controller.uiState.value.enabled)
            assertTrue(events.isEmpty())

            // Model present but runtime still unavailable -> still blocked.
            repo.currentModel = repo.officialPresent()
            controller.refreshEnvironment()
            waitUntil("model ready") { controller.uiState.value.isModelReady }
            controller.setEnabled(true)
            assertFalse(controller.uiState.value.enabled)
            assertTrue(events.isEmpty())

            // Prepare runtime -> becomes ready; Bit-Perfect active -> delegates to emit conflict notice.
            controller.prepareRuntime()
            waitUntil("runtime ready") { controller.uiState.value.isReadyToEnable }
            coordinator.onBitPerfectStateChanged(active = true)
            waitUntil("bit-perfect reflected") { controller.uiState.value.bitPerfectBlocked }

            controller.setEnabled(true)
            assertFalse(controller.uiState.value.enabled)
            assertEquals(listOf(SeparationPlaybackEvent.BitPerfectConflictDisabled), events)
        } finally {
            collectJob.cancel()
            controller.close()
            coordinator.release()
        }
    }

    @Test
    fun blendPersistenceGracePreservationAndUnsupportedTrackBehavior() {
        val repo = ConfigurableModelRepository(LocalModelState.Missing)
        repo.currentModel = repo.officialPresent()
        val runtime = ConfigurableRuntimeProvider(SourceSeparationRuntimeState.Ready(RuntimeBackendId.PLAY_SERVICES_CPU))
        val store = InMemoryPreferencesStore(storedBlend = 0.30f)
        val coordinator = createCoordinator(runtime, repo)
        val trackBridge = FakeTrackBridge().apply {
            snoopedByUid["opus-foa"] = SnoopedAudioFormat(
                sampleMimeType = MimeTypes.AUDIO_OPUS,
                opusMappingFamily = 2,
                isOpusAmbisonics = true,
            )
        }
        coordinator.attachTrackBridgeForTesting(trackBridge)
        val controller = RealSourceSeparationController(
            coordinator = coordinator,
            modelRepository = repo,
            runtimeProvider = runtime,
            preferencesStore = store,
            quickControlsPreferenceSource = FakeQuickControlsPreferenceSource(),
            ioDispatcher = Dispatchers.Default,
        )
        try {
            waitUntil("hydrated ready") { !controller.uiState.value.isHydrating && controller.uiState.value.isReadyToEnable }
            val sink = coordinator.wrapAudioSink(FakeInnerAudioSink())
            sink.configure(pcmConfig("stereo-1"))
            sink.play()
            sink.flush()

            controller.setEnabled(true)
            pumpIntoRunningWet(coordinator, sink)
            waitUntil("uiState reflects RUNNING_WET") {
                controller.uiState.value.enabled &&
                    controller.uiState.value.sessionPhase == SeparationSessionPhase.RUNNING_WET
            }

            // previewBlend does not persist; commitBlend persists.
            controller.previewBlend(0.75f)
            waitUntil("liveBlend updated") { controller.uiState.value.liveBlend == 0.75f }
            assertTrue(store.writes.isEmpty())

            controller.commitBlend(0.75f)
            waitUntil("commit persisted") { store.writes.lastOrNull() == 0.75f }

            // Manual disable enters GRACE_UNITY with enabled=false while keeping savedBlend=0.75f.
            controller.setEnabled(false)
            sink.handleBuffer(makePcm16Buffer(1_024), 500_000L, 1)
            waitUntil("grace unity active") {
                !controller.uiState.value.enabled &&
                    controller.uiState.value.sessionPhase == SeparationSessionPhase.GRACE_UNITY
            }
            assertEquals(0.75f, controller.uiState.value.savedBlend, 1e-6f)

            // Re-enable on unsupported track keeps enabled=true and allows commit + reset persistence.
            sink.flush()
            sink.configure(pcmConfig("opus-foa", sampleRateHz = 48_000, channelCount = 4))
            controller.setEnabled(true)
            waitUntil("unsupported track state") { controller.uiState.value.isUnsupportedTrack }

            controller.commitBlend(0.15f)
            waitUntil("unsupported blend persisted") {
                store.writes.lastOrNull() == 0.15f &&
                    controller.uiState.value.savedBlend == 0.15f
            }
            assertEquals(0.15f, controller.uiState.value.savedBlend, 1e-6f)

            controller.resetBlend()
            waitUntil("reset persisted") {
                store.writes.lastOrNull() == SourceSeparationMixCurve.DEFAULT_BLEND &&
                    controller.uiState.value.savedBlend == SourceSeparationMixCurve.DEFAULT_BLEND
            }
            assertEquals(SourceSeparationMixCurve.DEFAULT_BLEND, controller.uiState.value.savedBlend, 1e-6f)
        } finally {
            controller.close()
            coordinator.release()
        }
    }

    @Test
    fun hidingQuickControlsDeletingModelAndReplacingModelForceDisableImmediately() {
        val repo = ConfigurableModelRepository(LocalModelState.Missing)
        repo.currentModel = repo.officialPresent()
        val runtime = ConfigurableRuntimeProvider(SourceSeparationRuntimeState.Ready(RuntimeBackendId.PLAY_SERVICES_CPU))
        val prefSource = FakeQuickControlsPreferenceSource(initialVisible = true)
        val coordinator = createCoordinator(runtime, repo)
        val controller = RealSourceSeparationController(
            coordinator = coordinator,
            modelRepository = repo,
            runtimeProvider = runtime,
            preferencesStore = InMemoryPreferencesStore(),
            quickControlsPreferenceSource = prefSource,
            ioDispatcher = Dispatchers.Default,
        )
        try {
            waitUntil("hydrated ready") { !controller.uiState.value.isHydrating && controller.uiState.value.isReadyToEnable }
            val sink = coordinator.wrapAudioSink(FakeInnerAudioSink())
            sink.configure(pcmConfig("track-1"))
            sink.play()
            sink.flush()

            // 1. Turning quickControlsVisible off via preference forces immediate disable (skips grace).
            controller.setEnabled(true)
            pumpIntoRunningWet(coordinator, sink)
            prefSource.emitExternalChange(false)
            sink.handleBuffer(makePcm16Buffer(1_024), 500_000L, 1)
            waitUntil("hidden quick controls force-disabled separation") {
                !controller.uiState.value.quickControlsVisible &&
                    !controller.uiState.value.enabled &&
                    controller.uiState.value.sessionPhase == SeparationSessionPhase.IDLE
            }

            // 2. Re-enable, then replace model with a custom URL -> forces disable & flags hash mismatch.
            controller.downloadModelFromUrl("https://example.invalid/custom.tflite")
            var replacePts = 900_000L
            waitUntil("custom model installed and old session dropped") {
                sink.handleBuffer(makePcm16Buffer(1_024), replacePts, 1)
                replacePts += SourceSeparationAudioSink.framesToDurationUs(1_024L, 44_100)
                controller.uiState.value.hasCustomModelHashMismatch &&
                    !controller.uiState.value.enabled &&
                    controller.uiState.value.sessionPhase == SeparationSessionPhase.IDLE
            }

            // 3. Re-enable with custom model (non-blocking mismatch), then deleteModel -> forces disable & deletes file.
            controller.setEnabled(true)
            pumpIntoRunningWet(coordinator, sink, startPtsUs = 1_200_000L)
            controller.deleteModel()
            var deletePts = 1_500_000L
            waitUntil("model deleted and session stopped") {
                sink.handleBuffer(makePcm16Buffer(1_024), deletePts, 1)
                deletePts += SourceSeparationAudioSink.framesToDurationUs(1_024L, 44_100)
                !controller.uiState.value.isModelReady &&
                    !controller.uiState.value.enabled &&
                    controller.uiState.value.sessionPhase == SeparationSessionPhase.IDLE &&
                    repo.deleteCount.get() == 1
            }

            // 4. Cancel an in-flight official download cleanly and preserve Missing state, then complete one.
            repo.pendingTransferGate = CompletableDeferred()
            controller.downloadOfficialModel()
            waitUntil("transferring state visible") { controller.uiState.value.isTransferringModel }
            controller.cancelModelTransfer()
            waitUntil("transfer cancelled back to idle") { !controller.uiState.value.isTransferringModel }
            assertFalse(controller.uiState.value.isModelReady)

            repo.pendingTransferGate = null
            controller.downloadOfficialModel()
            waitUntil("official model downloaded") {
                controller.uiState.value.isModelReady && !controller.uiState.value.hasCustomModelHashMismatch
            }
        } finally {
            controller.close()
            coordinator.release()
        }
    }
}