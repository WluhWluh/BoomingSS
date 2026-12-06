package com.mardous.booming.playback.separation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/**
 * Creates native CPU sessions directly on the caller's background worker thread so XNNPACK
 * `pthreadpool` workers inherit the worker thread's audio-DSP scheduling priority and maintain
 * single-thread session affinity.
 */
internal class BundledCpuRuntimeProvider(
    private val nativeBridge: BsTfcTdfNativeBridge = DefaultBsTfcTdfNativeBridge,
    private val availableProcessorsProvider: () -> Int = { Runtime.getRuntime().availableProcessors() },
) : SourceSeparationRuntimeProvider {

    override suspend fun createSession(
        modelFile: File,
        numThreads: Int?,
    ): Result<SourceSeparationInferenceSession> {
        currentCoroutineContext().ensureActive()
        val targetThreads = numThreads?.coerceAtLeast(1)
            ?: recommendedCpuThreads(availableProcessorsProvider())
        return try {
            Result.success(
                BundledCpuInferenceSession.create(
                    modelFile = modelFile,
                    numThreads = targetThreads,
                    nativeBridge = nativeBridge,
                ),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    companion object {
        const val MAX_DEFAULT_CPU_THREADS = 4

        fun recommendedCpuThreads(availableProcessors: Int): Int =
            (availableProcessors.coerceAtLeast(1) - 1).coerceIn(1, MAX_DEFAULT_CPU_THREADS)
    }
}