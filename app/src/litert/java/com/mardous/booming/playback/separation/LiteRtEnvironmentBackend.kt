package com.mardous.booming.playback.separation

import android.content.Context
import com.google.ai.edge.litert.Environment
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.RuntimeUnavailableReason
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState

internal class RuntimeBackendException(
    val reason: RuntimeUnavailableReason,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Internal strategy boundary separating Play Services and future downloadable trimmed runtimes. */
internal interface LiteRtEnvironmentBackend {
    val id: RuntimeBackendId

    suspend fun probe(context: Context): SourceSeparationRuntimeState

    suspend fun createEnvironment(
        context: Context,
        allowDownload: Boolean,
    ): Result<Environment>

    fun recommendedCpuThreads(
        processAbi: String?,
        availableProcessors: Int,
    ): Int
}