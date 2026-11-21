package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.SourceSeparationCapability
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import kotlinx.coroutines.flow.StateFlow
import java.io.File

interface SourceSeparationInferenceSession : AutoCloseable {
    val backendId: RuntimeBackendId
    val actualCpuThreads: Int

    /** Must be called sequentially on the same worker thread that created this session */
    fun runPair(
        pairIndex: Int,
        packedInput: FloatArray,
        envInput: FloatArray,
        vocalOutput: FloatArray,
    )

    fun resetCaches()

    override fun close()
}

interface SourceSeparationRuntimeProvider {
    val capability: SourceSeparationCapability
    val state: StateFlow<SourceSeparationRuntimeState>

    /** Inspects availability without triggering downloads or blocking the main thread */
    suspend fun probe(): SourceSeparationRuntimeState

    suspend fun ensureReady(allowDownload: Boolean = true): Result<RuntimeBackendId>

    /** Null lets the active backend pick an ABI-safe CPU thread count */
    suspend fun createSession(
        modelFile: File,
        numThreads: Int? = null,
    ): Result<SourceSeparationInferenceSession>

    fun release()
}