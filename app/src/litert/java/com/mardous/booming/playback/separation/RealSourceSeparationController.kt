package com.mardous.booming.playback.separation

import android.content.SharedPreferences
import android.net.Uri
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.ModelTransferState
import com.mardous.booming.core.model.separation.SeparationSessionPhase
import com.mardous.booming.core.model.separation.SourceSeparationMixCurve
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import com.mardous.booming.core.model.separation.SourceSeparationUiState
import com.mardous.booming.data.preferences.SourceSeparationPreferencesStore
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal interface QuickControlsPreferenceSource {
    fun readVisible(): Boolean
    fun registerListener(onChanged: (Boolean) -> Unit): () -> Unit
}

internal class SharedPreferencesQuickControlsSource(
    private val sharedPreferences: SharedPreferences,
) : QuickControlsPreferenceSource {

    override fun readVisible(): Boolean =
        sharedPreferences.getBoolean(SourceSeparationController.PREF_QUICK_CONTROLS_VISIBLE, true)

    override fun registerListener(onChanged: (Boolean) -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key == null || key == SourceSeparationController.PREF_QUICK_CONTROLS_VISIBLE) {
                onChanged(
                    prefs.getBoolean(
                        SourceSeparationController.PREF_QUICK_CONTROLS_VISIBLE,
                        true,
                    ),
                )
            }
        }
        sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
        return { sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}

/**
 * Production [SourceSeparationController] aggregating [PlaybackSeparationCoordinator],
 * [SourceSeparationModelRepository], [SourceSeparationRuntimeProvider],
 * [SourceSeparationPreferencesStore], and the quick-control visibility preference.
 */
class RealSourceSeparationController internal constructor(
    private val coordinator: PlaybackSeparationCoordinator,
    private val modelRepository: SourceSeparationModelRepository,
    private val runtimeProvider: SourceSeparationRuntimeProvider,
    private val preferencesStore: SourceSeparationPreferencesStore,
    private val quickControlsPreferenceSource: QuickControlsPreferenceSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SourceSeparationController {

    constructor(
        coordinator: PlaybackSeparationCoordinator,
        modelRepository: SourceSeparationModelRepository,
        runtimeProvider: SourceSeparationRuntimeProvider,
        preferencesStore: SourceSeparationPreferencesStore,
        sharedPreferences: SharedPreferences,
    ) : this(
        coordinator = coordinator,
        modelRepository = modelRepository,
        runtimeProvider = runtimeProvider,
        preferencesStore = preferencesStore,
        quickControlsPreferenceSource = SharedPreferencesQuickControlsSource(sharedPreferences),
        ioDispatcher = Dispatchers.IO,
    )

    private data class LocalControllerState(
        val localModelState: LocalModelState = LocalModelState.Missing,
        val quickControlsVisible: Boolean = true,
        val isHydrating: Boolean = true,
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val _localState = MutableStateFlow(LocalControllerState())

    private val lifecycleLock = Any()
    private val modelOpLock = Any()
    private val runtimeOpLock = Any()
    private val persistBlendMutex = Mutex()

    private val closed = AtomicBoolean(false)
    private val hasLocalBlendMutation = AtomicBoolean(false)
    private val hasExplicitQuickControlsUpdate = AtomicBoolean(false)
    private val latestBlendToPersist = AtomicReference<Float?>(null)

    private var lastPersistedBlend: Float? = null
    private var activeModelOpJob: Job? = null
    private var activeRuntimeOpJob: Job? = null
    private var unregisterQuickControlsListener: (() -> Unit)? = null

    override val isFeatureAvailable: Boolean
        get() = runtimeProvider.capability.isVariantSupported

    override val uiState: StateFlow<SourceSeparationUiState> = combine(
        coordinator.snapshot,
        modelRepository.transferState,
        runtimeProvider.state,
        _localState,
        ::buildUiState,
    ).stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = buildUiState(
            playback = coordinator.snapshot.value,
            transfer = modelRepository.transferState.value,
            runtime = runtimeProvider.state.value,
            local = _localState.value,
        ),
    )

    init {
        scope.launch(ioDispatcher) {
            val unregister = runCatching {
                quickControlsPreferenceSource.registerListener { visible ->
                    applyQuickControlsVisibility(visible)
                }
            }.getOrNull()

            val shouldAbort = synchronized(lifecycleLock) {
                if (closed.get()) {
                    true
                } else {
                    unregisterQuickControlsListener = unregister
                    false
                }
            }
            if (shouldAbort) {
                runCatching { unregister?.invoke() }
                return@launch
            }

            val initialQuickControlsVisible = runCatching {
                quickControlsPreferenceSource.readVisible()
            }.getOrDefault(true)
            if (!hasExplicitQuickControlsUpdate.get()) {
                applyQuickControlsVisibility(initialQuickControlsVisible)
            }

            val persistedBlend = runCatching {
                preferencesStore.readSavedBlend()
            }.getOrDefault(SourceSeparationMixCurve.DEFAULT_BLEND)
            if (!hasLocalBlendMutation.get()) {
                coordinator.restoreSavedBlend(persistedBlend)
            }

            val initialModelState = runCatching {
                modelRepository.inspectLocalModel()
            }.getOrDefault(LocalModelState.Missing)
            _localState.update { it.copy(localModelState = initialModelState) }

            runCatching { runtimeProvider.probe() }

            _localState.update { it.copy(isHydrating = false) }
        }
    }

    override fun setEnabled(enabled: Boolean) {
        if (!enabled) {
            coordinator.setEnabled(false)
            return
        }
        if (!isEnvironmentReadyNow()) {
            return
        }
        coordinator.setEnabled(true)
    }

    override fun previewBlend(blend: Float) {
        hasLocalBlendMutation.set(true)
        coordinator.previewBlend(blend)
    }

    override fun commitBlend(blend: Float) {
        val sanitized = SourceSeparationMixCurve.sanitizeBlend(blend)
        hasLocalBlendMutation.set(true)
        latestBlendToPersist.set(sanitized)
        coordinator.commitBlend(sanitized)
        if (closed.get()) return
        scope.launch(ioDispatcher) {
            persistBlendMutex.withLock {
                val target = latestBlendToPersist.get() ?: return@withLock
                if (lastPersistedBlend == target) return@withLock
                runCatching {
                    preferencesStore.writeSavedBlend(target)
                    lastPersistedBlend = target
                }
            }
        }
    }

    override fun resetBlend() {
        commitBlend(SourceSeparationMixCurve.DEFAULT_BLEND)
    }

    override fun forceDisableNow() {
        coordinator.forceDisableNow()
    }

    override fun onQuickControlsVisibilityChanged(visible: Boolean) {
        hasExplicitQuickControlsUpdate.set(true)
        applyQuickControlsVisibility(visible)
    }

    override fun refreshEnvironment() {
        if (closed.get()) return
        scope.launch(ioDispatcher) {
            val modelState = runCatching { modelRepository.inspectLocalModel() }
                .getOrElse { _localState.value.localModelState }
            _localState.update { it.copy(localModelState = modelState) }
            if (runtimeProvider.state.value !is SourceSeparationRuntimeState.Preparing) {
                runCatching { runtimeProvider.probe() }
            }
        }
    }

    override fun prepareRuntime() {
        synchronized(runtimeOpLock) {
            if (closed.get() || activeRuntimeOpJob?.isActive == true) return
            activeRuntimeOpJob = scope.launch(ioDispatcher) {
                runCatching { runtimeProvider.ensureReady(allowDownload = true) }
            }
        }
    }

    override fun downloadOfficialModel() {
        launchModelTransfer { modelRepository.downloadOfficialModel() }
    }

    override fun downloadModelFromUrl(url: String) {
        launchModelTransfer { modelRepository.downloadModelFromUrl(url) }
    }

    override fun importLocalModel(uri: Uri) {
        launchModelTransfer { modelRepository.importLocalModel(uri) }
    }

    override fun cancelModelTransfer() {
        modelRepository.cancelTransfer()
    }

    override fun deleteModel() {
        coordinator.forceDisableNow()
        modelRepository.cancelTransfer()
        synchronized(modelOpLock) {
            if (closed.get()) return
            val previous = activeModelOpJob
            activeModelOpJob = scope.launch(ioDispatcher) {
                previous?.cancelAndJoin()
                runCatching { modelRepository.deleteLocalModel() }
                val updatedModel = runCatching {
                    modelRepository.inspectLocalModel()
                }.getOrElse { LocalModelState.Missing }
                _localState.update { it.copy(localModelState = updatedModel) }
            }
        }
    }

    internal fun close() {
        val unregister = synchronized(lifecycleLock) {
            if (closed.getAndSet(true)) return
            val handle = unregisterQuickControlsListener
            unregisterQuickControlsListener = null
            handle
        }
        runCatching { unregister?.invoke() }
        scope.cancel()
    }

    private fun isEnvironmentReadyNow(): Boolean {
        return isFeatureAvailable &&
            _localState.value.localModelState.isAvailableForSession &&
            runtimeProvider.state.value is SourceSeparationRuntimeState.Ready
    }

    private fun applyQuickControlsVisibility(visible: Boolean) {
        _localState.update { it.copy(quickControlsVisible = visible) }
        if (!visible) {
            coordinator.forceDisableNow()
        }
    }

    private fun launchModelTransfer(block: suspend () -> Result<LocalModelState.Present>) {
        synchronized(modelOpLock) {
            if (closed.get() || activeModelOpJob?.isActive == true) return
            activeModelOpJob = scope.launch(ioDispatcher) {
                var succeeded = false
                var presentModel: LocalModelState.Present? = null
                try {
                    val result = block()
                    succeeded = result.isSuccess
                    presentModel = result.getOrNull()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } finally {
                    if (!closed.get()) {
                        withContext(NonCancellable) {
                            if (succeeded &&
                                coordinator.snapshot.value.sessionPhase != SeparationSessionPhase.IDLE
                            ) {
                                coordinator.forceDisableNow()
                            }
                            val updatedModel = presentModel ?: runCatching {
                                modelRepository.inspectLocalModel()
                            }.getOrElse { _localState.value.localModelState }
                            _localState.update { it.copy(localModelState = updatedModel) }
                        }
                    }
                }
            }
        }
    }

    private fun buildUiState(
        playback: PlaybackSeparationSnapshot,
        transfer: ModelTransferState,
        runtime: SourceSeparationRuntimeState,
        local: LocalControllerState,
    ): SourceSeparationUiState = SourceSeparationUiState(
        isFeatureAvailable = runtimeProvider.capability.isVariantSupported,
        quickControlsVisible = local.quickControlsVisible,
        enabled = playback.userEnabled,
        isPlaying = playback.isPlaying,
        sessionPhase = playback.sessionPhase,
        unsupportedReason = playback.unsupportedReason,
        performanceLoadPercent = playback.performanceLoadPercent,
        savedBlend = playback.savedBlend,
        liveBlend = playback.liveBlend,
        localModelState = local.localModelState,
        transferState = transfer,
        runtimeState = runtime,
        runtimeCapability = runtimeProvider.capability,
        bitPerfectBlocked = playback.bitPerfectBlocked,
        isHydrating = local.isHydrating,
    )
}