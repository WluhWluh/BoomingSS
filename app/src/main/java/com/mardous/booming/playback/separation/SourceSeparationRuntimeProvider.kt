package com.mardous.booming.playback.separation

import java.io.File

interface SourceSeparationInferenceSession : AutoCloseable {
    val actualCpuThreads: Int

    /**
     * Adjusts the active inference slot pool (`1..24`) without recreating the underlying delegate.
     * Existing slot caches are cleared when the active slot count changes.
     */
    fun configurePairCount(pairCount: Int)

    /** Must be called sequentially on the same worker thread that created this session. */
    fun runPair(
        pairIndex: Int,
        packedInput: FloatArray,
        envInput: FloatArray,
        vocalOutput: FloatArray,
    )

    /** Clears the causal cache of a single slot (used for per-slot NaN self-healing). */
    fun resetPairCache(pairIndex: Int)

    fun resetCaches()

    override fun close()
}

interface SourceSeparationRuntimeProvider {
    /** Null lets the runtime pick the default CPU thread count. */
    suspend fun createSession(
        modelFile: File,
        numThreads: Int? = null,
    ): Result<SourceSeparationInferenceSession>

    fun release() = Unit
}