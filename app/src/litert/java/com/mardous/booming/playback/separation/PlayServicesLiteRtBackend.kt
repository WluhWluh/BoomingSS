package com.mardous.booming.playback.separation

import android.content.Context
import com.google.ai.edge.litert.Environment
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.litert.LiteRt
import com.google.android.gms.litert.client.LiteRtInitializationOptions
import com.google.android.gms.tasks.Tasks
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.RuntimeUnavailableReason
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

internal class PlayServicesLiteRtBackend : LiteRtEnvironmentBackend {
    override val id: RuntimeBackendId = RuntimeBackendId.PLAY_SERVICES_CPU

    override fun recommendedCpuThreads(
        processAbi: String?,
        availableProcessors: Int,
    ): Int {
        // GMS pthreadpool regresses 2T-4T on unpatched 32-bit ARM due to lock contention
        if (processAbi == "armeabi-v7a") return 1
        return (availableProcessors.coerceAtLeast(1) - 1).coerceIn(1, 4)
    }

    override suspend fun probe(context: Context?): SourceSeparationRuntimeState = withContext(Dispatchers.IO) {
        val appContext = requireNotNull(context) { "Android Context is required" }.applicationContext
        val unavailable = checkGmsPrerequisites(appContext)
        if (unavailable != null) return@withContext unavailable

        try {
            val availability = Tasks.await(
                ModuleInstall.getClient(appContext)
                    .areModulesAvailable(LiteRt.getCompiledModelClient(appContext)),
                MODULE_CHECK_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
            if (availability.areModulesAvailable()) {
                SourceSeparationRuntimeState.Ready(id)
            } else {
                SourceSeparationRuntimeState.Unavailable(
                    reason = RuntimeUnavailableReason.PLAY_MODULE_NOT_INSTALLED,
                    detail = "Play Services LiteRT module requires download",
                )
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            SourceSeparationRuntimeState.Unavailable(
                reason = RuntimeUnavailableReason.PLAY_MODULE_INIT_FAILED,
                detail = unwrapTaskCause(t).message,
            )
        }
    }

    override suspend fun createEnvironment(
        context: Context?,
        allowDownload: Boolean,
    ): Result<AutoCloseable> = withContext(Dispatchers.IO) {
        val appContext = requireNotNull(context) { "Android Context is required" }.applicationContext
        val precheck = probe(appContext)
        if (precheck is SourceSeparationRuntimeState.Unavailable &&
            !(allowDownload && precheck.reason == RuntimeUnavailableReason.PLAY_MODULE_NOT_INSTALLED)
        ) {
            return@withContext Result.failure(
                RuntimeBackendException(
                    reason = precheck.reason,
                    message = precheck.detail ?: precheck.reason.name,
                )
            )
        }

        try {
            // Use Java builder directly; LiteRtDsl hits a Kotlin 2.3.21 compiler error on 17.0.0
            val options = LiteRtInitializationOptions.builder()
                .setEnableGpu(false)
                .setEnableAutomaticDownload(allowDownload)
                .build()
            val env = Tasks.await(
                LiteRt.initialize(appContext, options),
                INIT_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
            Result.success(env)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            val cause = unwrapTaskCause(t)
            val reason = if (!allowDownload) {
                RuntimeUnavailableReason.PLAY_MODULE_NOT_INSTALLED
            } else {
                RuntimeUnavailableReason.PLAY_MODULE_INIT_FAILED
            }
            Result.failure(
                RuntimeBackendException(
                    reason = reason,
                    message = cause.message ?: "LiteRt.initialize failed",
                    cause = cause,
                )
            )
        }
    }

    private fun checkGmsPrerequisites(appContext: Context): SourceSeparationRuntimeState.Unavailable? {
        // Check ABI gate before touching LiteRT classes
        val abiGate = SourceSeparationAbiGate.checkCurrentProcess()
        if (!abiGate.allowed) {
            return SourceSeparationRuntimeState.Unavailable(
                reason = RuntimeUnavailableReason.UNSUPPORTED_ABI,
                detail = abiGate.reason,
            )
        }

        val gmsStatus = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(appContext)
        if (gmsStatus != ConnectionResult.SUCCESS) {
            return SourceSeparationRuntimeState.Unavailable(
                reason = RuntimeUnavailableReason.PLAY_SERVICES_UNAVAILABLE,
                detail = "Google Play Services unavailable (status=$gmsStatus)",
            )
        }
        return null
    }

    private fun unwrapTaskCause(t: Throwable): Throwable =
        if (t is ExecutionException && t.cause != null) t.cause!! else t

    private companion object {
        private const val MODULE_CHECK_TIMEOUT_MS = 10_000L
        private const val INIT_TIMEOUT_MS = 60_000L
    }
}