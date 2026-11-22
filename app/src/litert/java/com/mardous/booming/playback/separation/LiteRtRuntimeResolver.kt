package com.mardous.booming.playback.separation

import android.content.Context
import com.google.ai.edge.litert.Environment
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.RuntimeUnavailableReason
import com.mardous.booming.core.model.separation.SessionCreationException
import com.mardous.booming.core.model.separation.SessionCreationFailureReason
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
    context: Context? = null,
    private val backends: List<LiteRtEnvironmentBackend>,
    override val capability: SourceSeparationCapability,
    private val abiChecker: () -> AbiGateResult = SourceSeparationAbiGate::checkCurrentProcess,
    private val sessionFactory: (
        backendId: RuntimeBackendId,
        environment: AutoCloseable,
        modelFile: File,
        numThreads: Int,
        onClosed: () -> Unit,
    ) -> SourceSeparationInferenceSession = { backendId, environment, modelFile, numThreads, onClosed ->
        LiteRtCpuInferenceSession.create(
            backendId = backendId,
            environment = environment as Environment,
            modelFile = modelFile,
            numThreads = numThreads,
            onClosed = onClosed,
        )
    },
) : SourceSeparationRuntimeProvider {

    private val appContext: Context? = context?.applicationContext

    private val initMutex = Mutex()
    private val envLock = Any()

    private var cachedEnv: AutoCloseable? = null
    private var cachedBackend: LiteRtEnvironmentBackend? = null
    private var activeSessions = 0
    private var releaseRequested = false

    private val _state = MutableStateFlow<SourceSeparationRuntimeState>(SourceSeparationRuntimeState.Idle)
    override val state: StateFlow<SourceSeparationRuntimeState> = _state.asStateFlow()

    override suspend fun probe(): SourceSeparationRuntimeState = initMutex.withLock {
        val abiGate = abiChecker()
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
        val abiGate = abiChecker()
        if (!abiGate.allowed) {
            val reason = RuntimeUnavailableReason.UNSUPPORTED_ABI
            updateState(SourceSeparationRuntimeState.Unavailable(reason, abiGate.reason))
            return@withContext Result.failure(
                SessionCreationException(
                    reason = SessionCreationFailureReason.RUNTIME_UNAVAILABLE,
                    message = abiGate.reason ?: reason.name,
                )
            )
        }

        // Preflight I/O contract before initializing LiteRT Environment or touching native JNI
        try {
            LiteRtCpuInferenceSession.validateModelContractOrThrow(modelFile)
        } catch (preflightError: SessionCreationException) {
            return@withContext Result.failure(preflightError)
        }

        val readyBackendId = ensureReady(allowDownload = true).getOrElse { cause ->
            return@withContext Result.failure(
                SessionCreationException(
                    reason = SessionCreationFailureReason.RUNTIME_UNAVAILABLE,
                    message = cause.message ?: "LiteRT runtime unavailable",
                    cause = cause,
                )
            )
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
            return@withContext Result.failure(
                SessionCreationException(
                    reason = SessionCreationFailureReason.RUNTIME_UNAVAILABLE,
                    message = "LiteRT environment was released concurrently",
                )
            )
        }

        val threads = numThreads ?: backend.recommendedCpuThreads(
            processAbi = abiGate.processAbi,
            availableProcessors = Runtime.getRuntime().availableProcessors(),
        )

        return@withContext try {
            val session = sessionFactory(
                backend.id,
                env,
                modelFile,
                threads,
                ::onSessionClosed,
            )
            Result.success(session)
        } catch (t: Throwable) {
            onSessionClosed()
            if (t is CancellationException) throw t
            val wrapped = t as? SessionCreationException ?: SessionCreationException(
                reason = SessionCreationFailureReason.DELEGATE_INIT_FAILED,
                message = t.message ?: "Failed to initialize LiteRT session",
                cause = t,
            )
            Result.failure(wrapped)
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
        val abiGate = abiChecker()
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