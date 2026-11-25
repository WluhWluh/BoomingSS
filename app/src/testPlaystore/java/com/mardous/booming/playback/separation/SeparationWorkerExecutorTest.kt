package com.mardous.booming.playback.separation

import android.net.Uri
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.HashMatchStatus
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.ModelTransferState
import com.mardous.booming.core.model.separation.PcmEncoding
import com.mardous.booming.core.model.separation.PinnedReleaseModelSpec
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.SeparationAudioFormat
import com.mardous.booming.core.model.separation.SessionCreationException
import com.mardous.booming.core.model.separation.SessionCreationFailureReason
import com.mardous.booming.core.model.separation.SourceSeparationCapability
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SeparationWorkerExecutorTest {

    private class FakeGraceTimerScheduler : GraceTimerScheduler {
        data class ScheduledEntry(
            val delayMs: Long,
            val action: () -> Unit,
            var cancelled: Boolean = false,
        )

        val entries = CopyOnWriteArrayList<ScheduledEntry>()
        var shutdownCalled = false

        override fun schedule(delayMs: Long, action: () -> Unit): GraceTimerHandle {
            val entry = ScheduledEntry(delayMs, action)
            entries.add(entry)
            return GraceTimerHandle { entry.cancelled = true }
        }

        override fun shutdown() {
            shutdownCalled = true
        }

        fun fireLatestIfActive() {
            val latest = entries.lastOrNull() ?: return
            if (!latest.cancelled) {
                latest.action()
            }
        }
    }

    private class FakeInferenceSession(
        private val onRunPairHook: ((pairIndex: Int) -> Unit)? = null,
    ) : SourceSeparationInferenceSession {
        override val backendId: RuntimeBackendId = RuntimeBackendId.PLAY_SERVICES_CPU
        override val actualCpuThreads: Int = 4

        val runCalls = AtomicInteger(0)
        val closed = AtomicBoolean(false)
        val closeLatch = CountDownLatch(1)

        override fun configurePairCount(pairCount: Int) = Unit

        override fun runPair(
            pairIndex: Int,
            packedInput: FloatArray,
            envInput: FloatArray,
            vocalOutput: FloatArray,
        ) {
            onRunPairHook?.invoke(pairIndex)
            // Identity-copy input spectrum so WOLA synthesis produces non-zero aligned vocal output.
            System.arraycopy(packedInput, 0, vocalOutput, 0, minOf(packedInput.size, vocalOutput.size))
            runCalls.incrementAndGet()
        }

        override fun resetPairCache(pairIndex: Int) = Unit
        override fun resetCaches() = Unit

        override fun close() {
            closed.set(true)
            closeLatch.countDown()
        }
    }

    private class FakeModelRepository(
        @Volatile var localState: LocalModelState,
    ) : SourceSeparationModelRepository {
        override val pinnedSpec: PinnedReleaseModelSpec = CausalBand5ModelContract.OFFICIAL_MODEL_SPEC
        override val transferState: StateFlow<ModelTransferState> = MutableStateFlow(ModelTransferState.Idle)
        val inspectThreadName = AtomicReference<String?>(null)

        override suspend fun inspectLocalModel(): LocalModelState {
            inspectThreadName.set(Thread.currentThread().name)
            return localState
        }

        override suspend fun downloadOfficialModel(): Result<LocalModelState.Present> =
            Result.failure(UnsupportedOperationException())

        override suspend fun downloadModelFromUrl(url: String): Result<LocalModelState.Present> =
            Result.failure(UnsupportedOperationException())

        override suspend fun importLocalModel(uri: Uri): Result<LocalModelState.Present> =
            Result.failure(UnsupportedOperationException())

        override fun cancelTransfer() = Unit
        override suspend fun deleteLocalModel() = Unit
    }

    private class FakeRuntimeProvider(
        private val sessionBuilder: (File) -> Result<FakeInferenceSession>,
    ) : SourceSeparationRuntimeProvider {
        override val capability = SourceSeparationCapability(
            isVariantSupported = true,
            supportsDownloadableRuntime = false,
        )
        override val state: StateFlow<SourceSeparationRuntimeState> =
            MutableStateFlow(SourceSeparationRuntimeState.Ready(RuntimeBackendId.PLAY_SERVICES_CPU))

        val createCalls = AtomicInteger(0)
        val createdSessions = CopyOnWriteArrayList<FakeInferenceSession>()
        val createThreadName = AtomicReference<String?>(null)

        override suspend fun probe(): SourceSeparationRuntimeState = state.value
        override suspend fun ensureReady(allowDownload: Boolean): Result<RuntimeBackendId> =
            Result.success(RuntimeBackendId.PLAY_SERVICES_CPU)

        override suspend fun createSession(
            modelFile: File,
            numThreads: Int?,
        ): Result<SourceSeparationInferenceSession> {
            createCalls.incrementAndGet()
            createThreadName.set(Thread.currentThread().name)
            return sessionBuilder(modelFile).onSuccess { createdSessions.add(it) }
        }

        override fun release() = Unit
    }

    private fun presentModelState(): LocalModelState.Present = LocalModelState.Present(
        file = File("fake-model.tflite"),
        byteSize = 2_608_148L,
        sha256 = CausalBand5ModelContract.OFFICIAL_MODEL_SPEC.expectedSha256,
        hashMatchStatus = HashMatchStatus.MATCHES_PINNED,
    )

    private val stereo44k = SeparationAudioFormat(
        sampleRateHz = 44_100,
        channelCount = 2,
        encoding = PcmEncoding.PCM_16BIT,
    )

    @Test
    fun coldStartRunsOffCallerThreadProcessesChunksAndConservesEosFrames() {
        val callerThread = Thread.currentThread().name
        val modelRepo = FakeModelRepository(presentModelState())
        val runtimeProvider = FakeRuntimeProvider { Result.success(FakeInferenceSession()) }
        val wetRing = WetStemRingBuffer()
        val readyLatch = CountDownLatch(1)
        val eosLatch = CountDownLatch(1)
        val eosCursor = AtomicLong(-1L)

        val executor = SeparationWorkerExecutor(
            runtimeProvider = runtimeProvider,
            modelRepository = modelRepo,
            wetStemRingBuffer = wetRing,
            overloadTracker = SeparationOverloadTracker(),
            listener = object : SeparationWorkerListener {
                override fun onSessionReady() = readyLatch.countDown()
                override fun onEosDrained(generation: Long, wetReadyCursor: Long) {
                    eosCursor.set(wetReadyCursor)
                    eosLatch.countDown()
                }
            },
            graceTimerScheduler = FakeGraceTimerScheduler(),
            threadPrioritySetter = {},
        )

        try {
            assertTrue(executor.ensureSessionStarted())
            assertTrue("Session should become ready asynchronously", readyLatch.await(3, TimeUnit.SECONDS))
            assertTrue(executor.isSessionReady)
            assertTrue(
                "Expected worker thread prefix, got ${modelRepo.inspectThreadName.get()}",
                modelRepo.inspectThreadName.get()?.startsWith(SeparationWorkerExecutor.WORKER_THREAD_NAME) == true,
            )
            assertNotEquals(callerThread, runtimeProvider.createThreadName.get())

            val gen = executor.invalidateGeneration()
            wetRing.configure(channelCount = 2, capacityFrames = 16_384, generation = gen, startFrame = 0L)
            assertTrue(executor.submitPrepareStream(gen, stereo44k))

            val totalInputFrames = 5_000
            val chunk = executor.acquireInputBuffer(totalInputFrames * 2)
            for (i in 0 until totalInputFrames * 2) {
                chunk[i] = 0.25f
            }
            assertTrue(executor.submitProcessChunk(gen, chunk, totalInputFrames, playbackSpeed = 1.0f))
            assertTrue(executor.submitDrainEos(gen, playbackSpeed = 1.0f))

            assertTrue("EOS drain should finish cleanly", eosLatch.await(3, TimeUnit.SECONDS))
            assertEquals(totalInputFrames.toLong(), eosCursor.get())
            assertEquals(totalInputFrames, wetRing.availableFramesFrom(gen, 0L))
        } finally {
            assertTrue(executor.shutdownBlocking(2_000L))
            assertTrue(runtimeProvider.createdSessions.single().closed.get())
        }
    }

    @Test
    fun coldStartFailuresReportTransientReasonsWithoutPersistingErrorState() {
        val modelRepo = FakeModelRepository(LocalModelState.Missing)
        val failNextCreate = AtomicBoolean(true)
        val runtimeProvider = FakeRuntimeProvider {
            if (failNextCreate.getAndSet(false)) {
                Result.failure(
                    SessionCreationException(
                        reason = SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH,
                        message = "Input tensor shape mismatch",
                    ),
                )
            } else {
                Result.success(FakeInferenceSession())
            }
        }
        val wetRing = WetStemRingBuffer()
        val failures = CopyOnWriteArrayList<SessionCreationFailureReason>()
        val firstFailLatch = CountDownLatch(1)
        val secondFailLatch = CountDownLatch(1)
        val readyLatch = CountDownLatch(1)

        val executor = SeparationWorkerExecutor(
            runtimeProvider = runtimeProvider,
            modelRepository = modelRepo,
            wetStemRingBuffer = wetRing,
            overloadTracker = SeparationOverloadTracker(),
            listener = object : SeparationWorkerListener {
                override fun onSessionInitFailed(reason: SessionCreationFailureReason, detail: String?) {
                    failures.add(reason)
                    if (failures.size == 1) firstFailLatch.countDown()
                    if (failures.size == 2) secondFailLatch.countDown()
                }

                override fun onSessionReady() = readyLatch.countDown()
            },
            graceTimerScheduler = FakeGraceTimerScheduler(),
            threadPrioritySetter = {},
        )

        try {
            // Attempt 1: model file missing.
            assertTrue(executor.ensureSessionStarted())
            assertTrue(firstFailLatch.await(3, TimeUnit.SECONDS))
            assertEquals(SessionCreationFailureReason.MODEL_FILE_MISSING, failures[0])
            assertFalse(executor.isSessionReady)

            // Attempt 2: model present, but FlatBuffer / contract validation fails.
            modelRepo.localState = presentModelState()
            assertTrue(executor.ensureSessionStarted())
            assertTrue(secondFailLatch.await(3, TimeUnit.SECONDS))
            assertEquals(SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH, failures[1])

            // Attempt 3: valid model installed -> recovers immediately with zero persisted fault.
            assertTrue(executor.ensureSessionStarted())
            assertTrue(readyLatch.await(3, TimeUnit.SECONDS))
            assertTrue(executor.isSessionReady)
        } finally {
            assertTrue(executor.shutdownBlocking(2_000L))
        }
    }

    @Test
    fun releasingMidColdStartClosesOrphanSessionWithoutLeak() {
        val enteredCreate = CountDownLatch(1)
        val allowCreateReturn = CountDownLatch(1)
        val readyCount = AtomicInteger(0)

        val runtimeProvider = FakeRuntimeProvider {
            enteredCreate.countDown()
            allowCreateReturn.await(3, TimeUnit.SECONDS)
            Result.success(FakeInferenceSession())
        }
        val executor = SeparationWorkerExecutor(
            runtimeProvider = runtimeProvider,
            modelRepository = FakeModelRepository(presentModelState()),
            wetStemRingBuffer = WetStemRingBuffer(),
            overloadTracker = SeparationOverloadTracker(),
            listener = object : SeparationWorkerListener {
                override fun onSessionReady() {
                    readyCount.incrementAndGet()
                }
            },
            graceTimerScheduler = FakeGraceTimerScheduler(),
            threadPrioritySetter = {},
        )

        try {
            assertTrue(executor.ensureSessionStarted())
            assertTrue(enteredCreate.await(3, TimeUnit.SECONDS))

            // Cancel while createSession() is still compiling on the worker thread.
            executor.releaseSessionNow()
            allowCreateReturn.countDown()

            val orphan = runtimeProvider.createdSessions.firstOrNull()
            // Wait until the worker thread closes the orphaned session.
            val waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (runtimeProvider.createdSessions.isEmpty() && System.nanoTime() < waitDeadline) {
                Thread.sleep(5)
            }
            val created = orphan ?: runtimeProvider.createdSessions.single()
            assertTrue("Orphan session must be closed immediately", created.closeLatch.await(3, TimeUnit.SECONDS))
            assertTrue(created.closed.get())
            assertEquals(0, readyCount.get())
            assertFalse(executor.isSessionReady)
        } finally {
            assertTrue(executor.shutdownBlocking(2_000L))
        }
    }

    @Test
    fun generationPreemptionAbortsMultiPairBlockAndRecoversCleanlyOnNextGeneration() {
        val enteredFirstSlot = CountDownLatch(1)
        val releaseFirstSlot = CountDownLatch(1)
        val firstRunBlocked = AtomicBoolean(true)
        val runtimeFaults = CopyOnWriteArrayList<String>()
        val readyLatch = CountDownLatch(1)
        val gen2EosLatch = CountDownLatch(1)
        val gen2Cursor = AtomicLong(-1L)

        val session = FakeInferenceSession { pairIndex ->
            if (pairIndex == 0 && firstRunBlocked.getAndSet(false)) {
                enteredFirstSlot.countDown()
                releaseFirstSlot.await(3, TimeUnit.SECONDS)
            }
        }
        val wetRing = WetStemRingBuffer()
        val executor = SeparationWorkerExecutor(
            runtimeProvider = FakeRuntimeProvider { Result.success(session) },
            modelRepository = FakeModelRepository(presentModelState()),
            wetStemRingBuffer = wetRing,
            overloadTracker = SeparationOverloadTracker(),
            listener = object : SeparationWorkerListener {
                override fun onSessionReady() = readyLatch.countDown()
                override fun onEosDrained(generation: Long, wetReadyCursor: Long) {
                    gen2Cursor.set(wetReadyCursor)
                    gen2EosLatch.countDown()
                }

                override fun onRuntimeFault(detail: String?) {
                    runtimeFaults.add(detail ?: "unknown")
                }
            },
            graceTimerScheduler = FakeGraceTimerScheduler(),
            threadPrioritySetter = {},
        )

        try {
            assertTrue(executor.ensureSessionStarted())
            assertTrue(readyLatch.await(3, TimeUnit.SECONDS))

            // 5.1 (6ch -> 3 inference pairs) so cancellation happens mid-block between slot 0 and slot 1.
            val surround44k = SeparationAudioFormat(44_100, 6, PcmEncoding.PCM_16BIT)
            val gen1 = executor.invalidateGeneration()
            wetRing.configure(channelCount = 6, capacityFrames = 16_384, generation = gen1, startFrame = 0L)
            assertTrue(executor.submitPrepareStream(gen1, surround44k))
            val chunk1 = executor.acquireInputBuffer(4_096 * 6)
            assertTrue(executor.submitProcessChunk(gen1, chunk1, 4_096))

            assertTrue(enteredFirstSlot.await(3, TimeUnit.SECONDS))

            // Preempt mid-block (seek) and immediately start generation 2 on the same format.
            val gen2 = executor.invalidateGeneration()
            wetRing.resetForGeneration(newGeneration = gen2, startFrame = 0L)
            assertTrue(executor.submitPrepareStream(gen2, surround44k))
            val chunk2 = executor.acquireInputBuffer(4_096 * 6)
            assertTrue(executor.submitProcessChunk(gen2, chunk2, 4_096))
            assertTrue(executor.submitDrainEos(gen2))

            releaseFirstSlot.countDown()

            assertTrue("Generation 2 should recover and drain cleanly", gen2EosLatch.await(3, TimeUnit.SECONDS))
            assertTrue("No dirtyAfterCancel fault should occur: $runtimeFaults", runtimeFaults.isEmpty())
            assertEquals(4_096L, gen2Cursor.get())
        } finally {
            assertTrue(executor.shutdownBlocking(2_000L))
        }
    }

    @Test
    fun fiveConsecutiveOverBudgetBlocksAtSpeedUpTriggerOverloadCallback() {
        val fakeClockNs = AtomicLong(0L)
        // Each runPair advances the fake clock by 70 ms (> 61.92 ms budget at 1.5x speed).
        val slowSession = FakeInferenceSession {
            fakeClockNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(70L))
        }
        val readyLatch = CountDownLatch(1)
        val overloadLatch = CountDownLatch(1)
        val reportedCount = AtomicInteger(0)

        val wetRing = WetStemRingBuffer()
        val executor = SeparationWorkerExecutor(
            runtimeProvider = FakeRuntimeProvider { Result.success(slowSession) },
            modelRepository = FakeModelRepository(presentModelState()),
            wetStemRingBuffer = wetRing,
            overloadTracker = SeparationOverloadTracker(),
            listener = object : SeparationWorkerListener {
                override fun onSessionReady() = readyLatch.countDown()
                override fun onOverloadDetected(
                    consecutiveCount: Int,
                    lastElapsedMs: Double,
                    effectiveBudgetMs: Double,
                ) {
                    reportedCount.set(consecutiveCount)
                    overloadLatch.countDown()
                }
            },
            graceTimerScheduler = FakeGraceTimerScheduler(),
            nanoTimeProvider = fakeClockNs::get,
            threadPrioritySetter = {},
        )

        try {
            assertTrue(executor.ensureSessionStarted())
            assertTrue(readyLatch.await(3, TimeUnit.SECONDS))

            val gen = executor.invalidateGeneration()
            wetRing.configure(channelCount = 2, capacityFrames = 32_768, generation = gen, startFrame = 0L)
            assertTrue(executor.submitPrepareStream(gen, stereo44k))

            repeat(5) {
                val buf = executor.acquireInputBuffer(4_096 * 2)
                assertTrue(executor.submitProcessChunk(gen, buf, 4_096, playbackSpeed = 1.5f))
            }

            assertTrue("Overload callback must fire on the 5th slow block", overloadLatch.await(3, TimeUnit.SECONDS))
            assertEquals(5, reportedCount.get())
        } finally {
            assertTrue(executor.shutdownBlocking(2_000L))
        }
    }

    @Test
    fun graceTimerCancelsOnReopenReleasesOnExpiryAndRestartsCleanly() {
        val timer = FakeGraceTimerScheduler()
        val runtimeProvider = FakeRuntimeProvider { Result.success(FakeInferenceSession()) }
        val readyCount = AtomicInteger(0)
        var readyLatch = CountDownLatch(1)
        val expiredCount = AtomicInteger(0)

        val executor = SeparationWorkerExecutor(
            runtimeProvider = runtimeProvider,
            modelRepository = FakeModelRepository(presentModelState()),
            wetStemRingBuffer = WetStemRingBuffer(),
            overloadTracker = SeparationOverloadTracker(),
            listener = object : SeparationWorkerListener {
                override fun onSessionReady() {
                    readyCount.incrementAndGet()
                    readyLatch.countDown()
                }
            },
            graceTimerScheduler = timer,
            threadPrioritySetter = {},
        )

        try {
            assertTrue(executor.ensureSessionStarted())
            assertTrue(readyLatch.await(3, TimeUnit.SECONDS))
            val session1 = runtimeProvider.createdSessions[0]

            // Manual disable starts 15 s grace window; re-enabling cancels it and keeps hot session.
            executor.scheduleGraceRelease(onExpired = { expiredCount.incrementAndGet() })
            assertEquals(SeparationWorkerExecutor.DEFAULT_GRACE_RELEASE_DELAY_MS, timer.entries.last().delayMs)
            executor.cancelGraceRelease()
            timer.fireLatestIfActive()

            assertEquals(0, expiredCount.get())
            assertFalse(session1.closed.get())
            assertTrue(executor.isSessionReady)
            assertEquals(1, runtimeProvider.createCalls.get())

            // Next grace window expires -> invokes callback, closes session1, and stops idle worker.
            executor.scheduleGraceRelease(onExpired = { expiredCount.incrementAndGet() })
            timer.fireLatestIfActive()

            assertEquals(1, expiredCount.get())
            assertTrue("Session 1 must close when grace expires", session1.closeLatch.await(3, TimeUnit.SECONDS))
            assertTrue(session1.closed.get())
            assertFalse(executor.isSessionReady)

            // Re-enabling after expiry lazily spawns a fresh worker and session.
            readyLatch = CountDownLatch(1)
            assertTrue(executor.ensureSessionStarted())
            assertTrue(readyLatch.await(3, TimeUnit.SECONDS))
            assertEquals(2, runtimeProvider.createCalls.get())
            assertEquals(2, readyCount.get())
            val session2 = runtimeProvider.createdSessions[1]
            assertFalse(session2.closed.get())

            // shutdownBlocking synchronously closes session2, stops worker, and rejects future starts.
            assertTrue(executor.shutdownBlocking(2_000L))
            assertTrue(session2.closed.get())
            assertFalse(executor.isWorkerAlive)
            assertTrue(timer.shutdownCalled)
            assertFalse(executor.ensureSessionStarted())
        } finally {
            executor.shutdownBlocking(1_000L)
        }
    }
}