package com.mardous.booming.playback.separation

import android.content.Context
import com.google.ai.edge.litert.Environment
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.RuntimeUnavailableReason
import com.mardous.booming.core.model.separation.SourceSeparationCapability
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

internal class LiteRtRuntimeResolver(
    context: Context,
    private val backends: List<LiteRtEnvironmentBackend>,
    override val capability: SourceSeparationCapability,
) : SourceSeparationRuntimeProvider {

    private val appContext = context.applicationContext

    private val initMutex = Mutex()
    private val envLock = Any()

    private var cachedEnv: Environment? = null
    private var cachedBackend: LiteRtEnvironmentBackend? = null
    private var activeSessions = 0
    private var releaseRequested = false

    private val _state = MutableStateFlow<SourceSeparationRuntimeState>(SourceSeparationRuntimeState.Idle)
    override val state: StateFlow<SourceSeparationRuntimeState> = _state.asStateFlow()

    override suspend fun probe(): SourceSeparationRuntimeState = initMutex.withLock {
        val abiGate = SourceSeparationAbiGate.checkCurrentProcess()
        if (!abiGate.allowed) {
            return@withLock updateState(
                SourceSeparationRuntimeState.Unavailable(RuntimeUnavailableReason.UNSUPPORTED_ABI, abiGate.reason)
            )
        }

        val currentBackend = synchronized(envLock) {
            releaseRequested = false
            if (cachedEnv != null) cachedBackend else null
        }
        if (currentBackend != null) {
            return@withLock updateState(SourceSeparationRuntimeState.Ready(currentBackend.id))
        }

        _state.value = SourceSeparationRuntimeState.Probing
        var firstFailure: SourceSeparationRuntimeState.Unavailable? = null
        for (backend in backends) {
            val result = backend.probe(appContext)
            if (result is SourceSeparationRuntimeState.Ready) {
                return@withLock updateState(result)
            }
            if (firstFailure == null && result is SourceSeparationRuntimeState.Unavailable) {
                firstFailure = result
            }
        }
        return@withLock updateState(
            firstFailure ?: SourceSeparationRuntimeState.Unavailable(RuntimeUnavailableReason.PLAY_SERVICES_UNAVAILABLE)
        )
    }

    override suspend fun ensureReady(allowDownload: Boolean): Result<RuntimeBackendId> =
        initMutex.withLock { ensureReadyLocked(allowDownload) }

    override suspend fun createSession(
        modelFile: File,
        numThreads: Int?,
    ): Result<SourceSeparationInferenceSession> = withContext(Dispatchers.IO) {
        val readyBackendId = ensureReady(allowDownload = true).getOrElse {
            return@withContext Result.failure(it)
        }

        // Retain env under refcount before opening CompiledModel so release() cannot free it mid-flight
        val (env, backend) = synchronized(envLock) {
            releaseRequested = false
            val env = cachedEnv
            val backend = cachedBackend
            if (env == null || backend == null || backend.id != readyBackendId) {
                null to null
            } else {
                activeSessions++
                env to backend
            }
        }
        if (env == null || backend == null) {
            return@withContext Result.failure(IllegalStateException("LiteRT environment was released concurrently"))
        }

        val processAbi = SourceSeparationAbiGate.checkCurrentProcess().processAbi
        val threads = numThreads ?: backend.recommendedCpuThreads(
            processAbi = processAbi,
            availableProcessors = Runtime.getRuntime().availableProcessors(),
        )

        return@withContext try {
            val session = LiteRtCpuInferenceSession.create(
                backendId = backend.id,
                environment = env,
                modelFile = modelFile,
                numThreads = threads,
                onClosed = ::onSessionClosed,
            )
            Result.success(session)
        } catch (t: Throwable) {
            onSessionClosed()
            if (t is CancellationException) throw t
            Result.failure(t)
        }
    }

    override fun release() {
        val envToClose = synchronized(envLock) {
            if (activeSessions > 0) {
                // Defer teardown until the active CompiledModel closes to avoid native UAF
                releaseRequested = true
                null
            } else {
                releaseRequested = false
                cachedBackend = null
                val env = cachedEnv
                cachedEnv = null
                env
            }
        }
        if (envToClose != null) {
            runCatching { envToClose.close() }
            updateState(SourceSeparationRuntimeState.Idle)
        }
    }

    private suspend fun ensureReadyLocked(allowDownload: Boolean): Result<RuntimeBackendId> {
        val abiGate = SourceSeparationAbiGate.checkCurrentProcess()
        if (!abiGate.allowed) {
            val reason = RuntimeUnavailableReason.UNSUPPORTED_ABI
            updateState(SourceSeparationRuntimeState.Unavailable(reason, abiGate.reason))
            return Result.failure(RuntimeBackendException(reason, abiGate.reason ?: reason.name))
        }

        val existing = synchronized(envLock) {
            releaseRequested = false
            if (cachedEnv != null) cachedBackend?.id else null
        }
        if (existing != null) {
            updateState(SourceSeparationRuntimeState.Ready(existing))
            return Result.success(existing)
        }

        var lastError: Throwable? = null
        for (backend in backends) {
            _state.value = SourceSeparationRuntimeState.Preparing(backend.id)
            val envResult = backend.createEnvironment(appContext, allowDownload)
            if (envResult.isSuccess) {
                val env = envResult.getOrThrow()
                synchronized(envLock) {
                    cachedEnv = env
                    cachedBackend = backend
                    releaseRequested = false
                }
                updateState(SourceSeparationRuntimeState.Ready(backend.id))
                return Result.success(backend.id)
            }
            lastError = envResult.exceptionOrNull()
        }

        val failure = lastError ?: RuntimeBackendException(
            reason = RuntimeUnavailableReason.PLAY_MODULE_INIT_FAILED,
            message = "No LiteRT runtime backend succeeded",
        )
        val reason = (failure as? RuntimeBackendException)?.reason
            ?: RuntimeUnavailableReason.PLAY_MODULE_INIT_FAILED
        updateState(SourceSeparationRuntimeState.Unavailable(reason, failure.message))
        return Result.failure(failure)
    }

    private fun onSessionClosed() {
        val envToClose = synchronized(envLock) {
            activeSessions = (activeSessions - 1).coerceAtLeast(0)
            if (activeSessions == 0 && releaseRequested) {
                releaseRequested = false
                cachedBackend = null
                val env = cachedEnv
                cachedEnv = null
                env
            } else {
                null
            }
        }
        if (envToClose != null) {
            runCatching { envToClose.close() }
            updateState(SourceSeparationRuntimeState.Idle)
        }
    }

    private fun updateState(newState: SourceSeparationRuntimeState): SourceSeparationRuntimeState {
        _state.value = newState
        return newState
    }
}