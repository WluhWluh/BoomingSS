package com.mardous.booming.playback.separation

import android.os.Process
import com.mardous.booming.core.model.separation.BlockProcessMetrics
import com.mardous.booming.core.model.separation.EngineFormatFailureReason
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.SeparationAudioFormat
import com.mardous.booming.core.model.separation.SessionCreationException
import com.mardous.booming.core.model.separation.SessionCreationFailureReason
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Cancellable handle returned by [GraceTimerScheduler.schedule].
 */
internal fun interface GraceTimerHandle {
    fun cancel()
}

/**
 * Minimal delayed-task scheduler driving the unity-gain grace release window.
 */
internal interface GraceTimerScheduler {
    fun schedule(delayMs: Long, action: () -> Unit): GraceTimerHandle
    fun shutdown() {}
}

/**
 * Default [GraceTimerScheduler] backed by a single daemon thread.
 */
internal class DefaultGraceTimerScheduler : GraceTimerScheduler {
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, GRACE_TIMER_THREAD_NAME).apply { isDaemon = true }
    }

    override fun schedule(delayMs: Long, action: () -> Unit): GraceTimerHandle {
        val future = executor.schedule(action, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        return GraceTimerHandle { future.cancel(false) }
    }

    override fun shutdown() {
        executor.shutdownNow()
    }

    private companion object {
        const val GRACE_TIMER_THREAD_NAME = "Booming-SepGraceTimer"
    }
}

/**
 * Lifecycle and processing observer invoked from the separation worker thread.
 */
internal interface SeparationWorkerListener {
    fun onSessionReady() {}
    fun onSessionInitFailed(reason: SessionCreationFailureReason, detail: String?) {}
    fun onFormatRejected(generation: Long, reason: EngineFormatFailureReason) {}
    fun onStemsProduced(generation: Long, wetReadyCursor: Long) {}
    fun onEosDrained(generation: Long, wetReadyCursor: Long) {}
    fun onPerformanceLoadUpdated(loadPercent: Int?) {}
    fun onOverloadDetected(consecutiveCount: Int, lastElapsedMs: Double, effectiveBudgetMs: Double) {}
    fun onRuntimeFault(detail: String?) {}
}

/**
 * Single-threaded background inference executor and session lifecycle manager.
 *
 * All disk inspection, native session initialization, streaming DSP execution, and native handle
 * teardown are strictly confined to a dedicated lazy-started `Booming-SepWorker` thread so neither
 * the main thread nor the ExoPlayer audio thread ever performs blocking I/O or inference.
 */
internal class SeparationWorkerExecutor(
    private val runtimeProvider: SourceSeparationRuntimeProvider,
    private val modelRepository: SourceSeparationModelRepository,
    private val wetStemRingBuffer: WetStemRingBuffer,
    private val overloadTracker: SeparationOverloadTracker,
    private val listener: SeparationWorkerListener = object : SeparationWorkerListener {},
    private val graceTimerScheduler: GraceTimerScheduler = DefaultGraceTimerScheduler(),
    private val ownsGraceTimerScheduler: Boolean = true,
    private val nanoTimeProvider: () -> Long = System::nanoTime,
    private val threadPrioritySetter: () -> Unit = {
        runCatching { Process.setThreadPriority(WORKER_THREAD_PRIORITY) }
    },
) {
    enum class SessionState {
        IDLE,
        LOADING,
        READY,
    }

    private sealed interface WorkerCommand {
        data class StartSession(val epoch: Long) : WorkerCommand
        data class PrepareStream(
            val generation: Long,
            val format: SeparationAudioFormat,
            val historyInterleaved: FloatArray?,
            val historyFrameCount: Int,
        ) : WorkerCommand

        data class ProcessChunk(
            val generation: Long,
            val interleavedInput: FloatArray,
            val frameCount: Int,
            val playbackSpeed: Float,
        ) : WorkerCommand

        data class DrainEos(
            val generation: Long,
            val playbackSpeed: Float,
        ) : WorkerCommand

        data object ReleaseSession : WorkerCommand
        data object Shutdown : WorkerCommand
    }

    private val lock = ReentrantLock()
    private val hasWork = lock.newCondition()
    private val commandQueue = ArrayDeque<WorkerCommand>()
    private val bufferPool = ArrayDeque<FloatArray>(MAX_POOLED_BUFFERS)

    private val generationCounter = AtomicLong(0L)

    @Volatile
    private var activeEngine: CausalStreamingSeparationEngine? = null

    @Volatile
    var sessionState: SessionState = SessionState.IDLE
        private set

    // Guarded by [lock].
    private var workerThread: Thread? = null
    private var sessionEpoch: Long = 0L
    private var desiredSessionActive: Boolean = false
    private var shutdownRequested: Boolean = false
    private var activeGraceTimer: GraceTimerHandle? = null
    private var graceToken: Long = 0L

    // Confined strictly to the worker thread.
    private var configuredFormat: SeparationAudioFormat? = null
    private var preparedGeneration: Long = UNPREPARED_GENERATION
    private var preparedEngineGeneration: Long = 0L

    val isSessionReady: Boolean
        get() = sessionState == SessionState.READY

    val isSessionLoading: Boolean
        get() = sessionState == SessionState.LOADING

    val isWorkerAlive: Boolean
        get() = lock.withLock { workerThread?.isAlive == true }

    fun currentGeneration(): Long = generationCounter.get()

    /**
     * Borrows a reusable [FloatArray] of at least [requiredFloats] elements for passing audio
     * chunks from the playback thread to the worker without steady-state heap allocations.
     */
    fun acquireInputBuffer(requiredFloats: Int): FloatArray {
        require(requiredFloats >= 0) { "requiredFloats must be >= 0, got $requiredFloats" }
        if (requiredFloats == 0) return EMPTY_FLOATS
        lock.withLock {
            val iter = bufferPool.iterator()
            while (iter.hasNext()) {
                val candidate = iter.next()
                if (candidate.size >= requiredFloats) {
                    iter.remove()
                    return candidate
                }
            }
        }
        return FloatArray(requiredFloats)
    }

    /** Returns a borrowed input buffer to the bounded pool if it was not submitted. */
    fun recycleInputBuffer(buffer: FloatArray?) {
        if (buffer == null || buffer.isEmpty()) return
        lock.withLock {
            if (bufferPool.size < MAX_POOLED_BUFFERS) {
                bufferPool.addLast(buffer)
            }
        }
    }

    /**
     * Ensures the background worker and native inference session are starting or already hot.
     * Cancels any pending grace-release timer. Non-blocking; returns `false` if already shut down.
     */
    fun ensureSessionStarted(): Boolean = lock.withLock {
        if (shutdownRequested) return false
        cancelGraceReleaseLocked()
        if (desiredSessionActive && workerThread != null) {
            return true
        }
        desiredSessionActive = true
        val epoch = ++sessionEpoch
        sessionState = SessionState.LOADING
        commandQueue.addLast(WorkerCommand.StartSession(epoch))
        startWorkerLocked()
        hasWork.signalAll()
        return true
    }

    /**
     * Atomically advances the stream generation, preempts any multi-slot inference block in flight,
     * and purges stale stream commands from the worker queue.
     */
    fun invalidateGeneration(): Long = lock.withLock {
        invalidateGenerationLocked()
    }

    /**
     * Enqueues stream preparation (`reconfigure` or `reset`, plus optional causal history priming)
     * for [generation]. Ownership of [historyInterleaved] transfers to the executor for recycling.
     */
    fun submitPrepareStream(
        generation: Long,
        format: SeparationAudioFormat,
        historyInterleaved: FloatArray? = null,
        historyFrameCount: Int = 0,
    ): Boolean {
        val accepted = lock.withLock {
            if (shutdownRequested || !desiredSessionActive || generation != generationCounter.get()) {
                false
            } else {
                commandQueue.addLast(
                    WorkerCommand.PrepareStream(
                        generation = generation,
                        format = format,
                        historyInterleaved = historyInterleaved,
                        historyFrameCount = historyFrameCount,
                    ),
                )
                hasWork.signalAll()
                true
            }
        }
        if (!accepted) {
            recycleInputBuffer(historyInterleaved)
        }
        return accepted
    }

    /**
     * Enqueues [frameCount] interleaved source-rate frames for [generation]. Ownership of
     * [interleavedInput] transfers to the executor and is returned to the buffer pool on completion.
     */
    fun submitProcessChunk(
        generation: Long,
        interleavedInput: FloatArray,
        frameCount: Int,
        playbackSpeed: Float = 1.0f,
    ): Boolean {
        val accepted = lock.withLock {
            if (shutdownRequested || !desiredSessionActive || generation != generationCounter.get()) {
                false
            } else {
                commandQueue.addLast(
                    WorkerCommand.ProcessChunk(
                        generation = generation,
                        interleavedInput = interleavedInput,
                        frameCount = frameCount,
                        playbackSpeed = playbackSpeed,
                    ),
                )
                hasWork.signalAll()
                true
            }
        }
        if (!accepted) {
            recycleInputBuffer(interleavedInput)
        }
        return accepted
    }

    /** Enqueues end-of-stream zero-padded draining for [generation]. */
    fun submitDrainEos(
        generation: Long,
        playbackSpeed: Float = 1.0f,
    ): Boolean = lock.withLock {
        if (shutdownRequested || !desiredSessionActive || generation != generationCounter.get()) {
            return false
        }
        commandQueue.addLast(
            WorkerCommand.DrainEos(
                generation = generation,
                playbackSpeed = playbackSpeed,
            ),
        )
        hasWork.signalAll()
        return true
    }

    /**
     * Schedules delayed session reclamation after [delayMs] (defaults to 15 seconds).
     * When the timer fires without being cancelled, invokes [onExpired] and releases the session.
     */
    fun scheduleGraceRelease(
        delayMs: Long = DEFAULT_GRACE_RELEASE_DELAY_MS,
        onExpired: () -> Unit,
    ) {
        lock.withLock {
            if (shutdownRequested) return
            cancelGraceReleaseLocked()
            val token = ++graceToken
            activeGraceTimer = graceTimerScheduler.schedule(delayMs) {
                handleGraceTimerExpired(token, onExpired)
            }
        }
    }

    /** Cancels any pending grace-release timer (used when re-enabling within the grace window). */
    fun cancelGraceRelease() {
        lock.withLock {
            cancelGraceReleaseLocked()
        }
    }

    /**
     * Immediately cancels any grace timer, preempts in-flight inference, and schedules teardown of
     * the native session and worker thread (used for overload, init/runtime fault, or Bit-Perfect).
     */
    fun releaseSessionNow() {
        lock.withLock {
            cancelGraceReleaseLocked()
            if (!desiredSessionActive && sessionState == SessionState.IDLE && workerThread == null) {
                return
            }
            desiredSessionActive = false
            sessionEpoch++
            sessionState = SessionState.IDLE
            invalidateGenerationLocked()
            if (workerThread != null) {
                commandQueue.addLast(WorkerCommand.ReleaseSession)
                hasWork.signalAll()
            }
        }
    }

    /**
     * Permanently shuts down the executor, cancels timers, preempts in-flight work, and waits up
     * to [timeoutMs] for the worker thread to close all native session handles cleanly.
     *
     * @return `true` if the worker thread terminated cleanly within [timeoutMs].
     */
    fun shutdownBlocking(timeoutMs: Long = DEFAULT_SHUTDOWN_TIMEOUT_MS): Boolean {
        val threadToJoin: Thread? = lock.withLock {
            cancelGraceReleaseLocked()
            shutdownRequested = true
            desiredSessionActive = false
            sessionEpoch++
            sessionState = SessionState.IDLE
            invalidateGenerationLocked()
            val thread = workerThread
            if (thread != null) {
                commandQueue.addLast(WorkerCommand.Shutdown)
                hasWork.signalAll()
            }
            thread
        }

        if (ownsGraceTimerScheduler) {
            runCatching { graceTimerScheduler.shutdown() }
        }

        if (threadToJoin == null || threadToJoin === Thread.currentThread()) {
            return true
        }
        return try {
            threadToJoin.join(timeoutMs.coerceAtLeast(1L))
            !threadToJoin.isAlive
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            !threadToJoin.isAlive
        }
    }

    private fun handleGraceTimerExpired(token: Long, onExpired: () -> Unit) {
        val shouldExpire = lock.withLock {
            if (shutdownRequested || token != graceToken) {
                false
            } else {
                activeGraceTimer = null
                true
            }
        }
        if (!shouldExpire) return
        onExpired()
        releaseSessionNow()
    }

    private fun cancelGraceReleaseLocked() {
        graceToken++
        activeGraceTimer?.cancel()
        activeGraceTimer = null
    }

    private fun invalidateGenerationLocked(): Long {
        val nextGen = generationCounter.incrementAndGet()
        activeEngine?.cancelPending()
        purgeStaleStreamCommandsLocked(nextGen)
        return nextGen
    }

    private fun purgeStaleStreamCommandsLocked(validGeneration: Long) {
        if (commandQueue.isEmpty()) return
        val iter = commandQueue.iterator()
        while (iter.hasNext()) {
            when (val cmd = iter.next()) {
                is WorkerCommand.PrepareStream -> {
                    if (cmd.generation != validGeneration) {
                        iter.remove()
                        recycleInputBufferLocked(cmd.historyInterleaved)
                    }
                }

                is WorkerCommand.ProcessChunk -> {
                    if (cmd.generation != validGeneration) {
                        iter.remove()
                        recycleInputBufferLocked(cmd.interleavedInput)
                    }
                }

                is WorkerCommand.DrainEos -> {
                    if (cmd.generation != validGeneration) {
                        iter.remove()
                    }
                }

                is WorkerCommand.StartSession,
                WorkerCommand.ReleaseSession,
                WorkerCommand.Shutdown,
                -> Unit
            }
        }
    }

    private fun recycleInputBufferLocked(buffer: FloatArray?) {
        if (buffer == null || buffer.isEmpty()) return
        if (bufferPool.size < MAX_POOLED_BUFFERS) {
            bufferPool.addLast(buffer)
        }
    }

    private fun startWorkerLocked() {
        if (workerThread != null) return
        val thread = Thread(::workerLoop, WORKER_THREAD_NAME).apply {
            isDaemon = true
        }
        workerThread = thread
        thread.start()
    }

    private fun workerLoop() {
        threadPrioritySetter()
        try {
            while (true) {
                val cmd: WorkerCommand = lock.withLock {
                    while (commandQueue.isEmpty()) {
                        if (shutdownRequested || !desiredSessionActive) {
                            workerThread = null
                            return
                        }
                        try {
                            hasWork.await()
                        } catch (_: InterruptedException) {
                            if (shutdownRequested) {
                                workerThread = null
                                return
                            }
                        }
                    }
                    commandQueue.removeFirst()
                }

                when (cmd) {
                    is WorkerCommand.StartSession -> handleStartSession(cmd.epoch)
                    is WorkerCommand.PrepareStream -> handlePrepareStream(cmd)
                    is WorkerCommand.ProcessChunk -> handleProcessChunk(cmd)
                    is WorkerCommand.DrainEos -> handleDrainEos(cmd)
                    WorkerCommand.ReleaseSession -> {
                        closeActiveEngine()
                        overloadTracker.reset()
                        listener.onPerformanceLoadUpdated(null)
                    }

                    WorkerCommand.Shutdown -> {
                        closeActiveEngine()
                        overloadTracker.reset()
                        listener.onPerformanceLoadUpdated(null)
                        lock.withLock {
                            purgeAllRemainingCommandsLocked()
                            workerThread = null
                        }
                        return
                    }
                }
            }
        } finally {
            closeActiveEngine()
            lock.withLock {
                if (workerThread === Thread.currentThread()) {
                    workerThread = null
                }
            }
        }
    }

    private fun handleStartSession(epoch: Long) {
        val stillWanted = lock.withLock {
            !shutdownRequested && desiredSessionActive && sessionEpoch == epoch
        }
        if (!stillWanted) return

        // Close any leftover engine before creating a fresh session.
        closeActiveEngine()
        overloadTracker.reset()
        listener.onPerformanceLoadUpdated(null)

        val modelState = try {
            runBlocking { modelRepository.inspectLocalModel() }
        } catch (t: Throwable) {
            failSessionInit(
                epoch = epoch,
                reason = SessionCreationFailureReason.MODEL_FILE_MISSING,
                detail = t.message ?: t.javaClass.simpleName,
            )
            return
        }

        val presentModel = modelState as? LocalModelState.Present
        if (presentModel == null) {
            failSessionInit(
                epoch = epoch,
                reason = SessionCreationFailureReason.MODEL_FILE_MISSING,
                detail = "Local separation model file is missing",
            )
            return
        }

        val sessionResult = try {
            runBlocking { runtimeProvider.createSession(presentModel.file) }
        } catch (t: Throwable) {
            Result.failure(t)
        }

        val session = sessionResult.getOrElse { error ->
            val failureReason = (error as? SessionCreationException)?.reason
                ?: SessionCreationFailureReason.DELEGATE_INIT_FAILED
            failSessionInit(
                epoch = epoch,
                reason = failureReason,
                detail = error.message ?: error.javaClass.simpleName,
            )
            return
        }

        // Guard against concurrent release or shutdown that arrived while createSession() ran.
        val committed = lock.withLock {
            if (shutdownRequested || !desiredSessionActive || sessionEpoch != epoch) {
                false
            } else {
                activeEngine = CausalStreamingSeparationEngine(
                    session = session,
                    closeSessionOnClose = true,
                    nanoTimeProvider = nanoTimeProvider,
                )
                configuredFormat = null
                preparedGeneration = UNPREPARED_GENERATION
                sessionState = SessionState.READY
                true
            }
        }

        if (!committed) {
            runCatching { session.close() }
            return
        }

        listener.onSessionReady()
    }

    private fun failSessionInit(
        epoch: Long,
        reason: SessionCreationFailureReason,
        detail: String?,
    ) {
        val shouldNotify = lock.withLock {
            if (shutdownRequested || sessionEpoch != epoch) {
                false
            } else {
                desiredSessionActive = false
                sessionState = SessionState.IDLE
                invalidateGenerationLocked()
                true
            }
        }
        if (shouldNotify) {
            listener.onSessionInitFailed(reason, detail)
        }
    }

    private fun handlePrepareStream(cmd: WorkerCommand.PrepareStream) {
        try {
            if (cmd.generation != generationCounter.get()) return
            val engine = activeEngine ?: return

            if (configuredFormat != cmd.format) {
                overloadTracker.reset()
                listener.onPerformanceLoadUpdated(null)
                when (val result = engine.reconfigure(cmd.format)) {
                    is AudioFormatValidationResult.Unsupported -> {
                        configuredFormat = null
                        preparedGeneration = UNPREPARED_GENERATION
                        listener.onFormatRejected(cmd.generation, result.reason)
                        return
                    }

                    is AudioFormatValidationResult.Supported -> {
                        configuredFormat = cmd.format
                    }
                }
            } else {
                engine.reset()
            }

            if (cmd.historyInterleaved != null && cmd.historyFrameCount > 0) {
                engine.primeHistory(cmd.historyInterleaved, cmd.historyFrameCount)
            }
            preparedGeneration = cmd.generation
            preparedEngineGeneration = engine.currentGeneration()
        } catch (t: Throwable) {
            handleUnexpectedRuntimeFault(t)
        } finally {
            recycleInputBuffer(cmd.historyInterleaved)
        }
    }

    private fun handleProcessChunk(cmd: WorkerCommand.ProcessChunk) {
        try {
            if (cmd.generation != generationCounter.get() || cmd.generation != preparedGeneration) {
                return
            }
            val engine = activeEngine ?: return
            if (configuredFormat == null) return

            engine.process(
                interleavedInput = cmd.interleavedInput,
                frameCount = cmd.frameCount,
                inputOffsetFrames = 0,
                expectedGeneration = preparedEngineGeneration,
                playbackSpeed = cmd.playbackSpeed,
                onMetrics = { metrics -> onBlockMetrics(cmd.generation, metrics, cmd.playbackSpeed) },
                onOutput = { vocal, accomp, outFrames ->
                    emitStemsToRing(cmd.generation, vocal, accomp, outFrames)
                },
            )
        } catch (t: Throwable) {
            handleUnexpectedRuntimeFault(t)
        } finally {
            recycleInputBuffer(cmd.interleavedInput)
        }
    }

    private fun handleDrainEos(cmd: WorkerCommand.DrainEos) {
        try {
            if (cmd.generation != generationCounter.get() || cmd.generation != preparedGeneration) {
                return
            }
            val engine = activeEngine ?: return
            if (configuredFormat == null) return

            val completed = engine.drainEos(
                expectedGeneration = preparedEngineGeneration,
                playbackSpeed = cmd.playbackSpeed,
                onMetrics = { metrics -> onBlockMetrics(cmd.generation, metrics, cmd.playbackSpeed) },
                onOutput = { vocal, accomp, outFrames ->
                    emitStemsToRing(cmd.generation, vocal, accomp, outFrames)
                },
            )
            if (completed && cmd.generation == generationCounter.get()) {
                listener.onEosDrained(cmd.generation, wetStemRingBuffer.wetReadyCursor(cmd.generation))
            }
        } catch (t: Throwable) {
            handleUnexpectedRuntimeFault(t)
        }
    }

    private fun onBlockMetrics(
        generation: Long,
        metrics: BlockProcessMetrics,
        playbackSpeed: Float,
    ) {
        if (generation != generationCounter.get()) return
        val overloaded = overloadTracker.recordBlock(metrics, playbackSpeed)
        listener.onPerformanceLoadUpdated(overloadTracker.smoothedLoadPercent)
        if (overloaded) {
            listener.onOverloadDetected(
                consecutiveCount = overloadTracker.consecutiveOverloadCount,
                lastElapsedMs = metrics.elapsedMs,
                effectiveBudgetMs = overloadTracker.lastEffectiveBudgetMs,
            )
        }
    }

    private fun emitStemsToRing(
        generation: Long,
        vocalInterleaved: FloatArray,
        accompInterleaved: FloatArray,
        frameCount: Int,
    ) {
        if (frameCount <= 0) return
        while (generation == generationCounter.get() && !shutdownRequested && desiredSessionActive) {
            when (
                wetStemRingBuffer.writeStems(
                    generation = generation,
                    vocalInterleaved = vocalInterleaved,
                    accompInterleaved = accompInterleaved,
                    frameCount = frameCount,
                )
            ) {
                WetStemRingBuffer.WriteStatus.WRITTEN -> {
                    listener.onStemsProduced(generation, wetStemRingBuffer.wetReadyCursor(generation))
                    return
                }

                WetStemRingBuffer.WriteStatus.STALE_GENERATION -> return
                WetStemRingBuffer.WriteStatus.BUFFER_FULL -> {
                    try {
                        Thread.sleep(RING_FULL_BACKOFF_MS)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
            }
        }
    }

    private fun handleUnexpectedRuntimeFault(error: Throwable) {
        closeActiveEngine()
        overloadTracker.reset()
        listener.onPerformanceLoadUpdated(null)
        val shouldNotify = lock.withLock {
            if (shutdownRequested) {
                false
            } else {
                desiredSessionActive = false
                sessionEpoch++
                sessionState = SessionState.IDLE
                invalidateGenerationLocked()
                true
            }
        }
        if (shouldNotify) {
            listener.onRuntimeFault(error.message ?: error.javaClass.simpleName)
        }
    }

    private fun closeActiveEngine() {
        val engine = activeEngine
        activeEngine = null
        configuredFormat = null
        preparedGeneration = UNPREPARED_GENERATION
        preparedEngineGeneration = 0L
        if (engine != null) {
            runCatching { engine.close() }
        }
    }

    private fun purgeAllRemainingCommandsLocked() {
        while (commandQueue.isNotEmpty()) {
            when (val cmd = commandQueue.removeFirst()) {
                is WorkerCommand.PrepareStream -> recycleInputBufferLocked(cmd.historyInterleaved)
                is WorkerCommand.ProcessChunk -> recycleInputBufferLocked(cmd.interleavedInput)
                else -> Unit
            }
        }
    }

    companion object {
        const val WORKER_THREAD_NAME: String = "Booming-SepWorker"

        /**
         * Urgent audio-DSP scheduling priority (`nice = -19`): high CFS weight relative to
         * 60-120 Hz UI/RenderThread (`-10`) prevents XNNPACK `pthreadpool` barrier convoys on
         * 4-core devices while the `availableProcessors - 1` thread cap keeps at least one core
         * free for `Booming-ExoPlayer` and UI.
         */
        const val WORKER_THREAD_PRIORITY: Int = Process.THREAD_PRIORITY_URGENT_AUDIO
        const val DEFAULT_GRACE_RELEASE_DELAY_MS: Long = 15_000L
        const val DEFAULT_SHUTDOWN_TIMEOUT_MS: Long = 2_000L
        private const val MAX_POOLED_BUFFERS: Int = 8
        private const val RING_FULL_BACKOFF_MS: Long = 2L
        private const val UNPREPARED_GENERATION: Long = -1L
        private val EMPTY_FLOATS = FloatArray(0)
    }
}