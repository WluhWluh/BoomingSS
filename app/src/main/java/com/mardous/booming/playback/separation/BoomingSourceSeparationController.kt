package com.mardous.booming.playback.separation

import android.content.SharedPreferences
import android.net.Uri
import com.mardous.booming.core.model.separation.SourceSeparationUiState
import io.github.wluhwluh.separation.media3.playback.SourceSeparationController as LibSourceSeparationController
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
        // Keep a strong reference to the listener via the returned unregister closure because
        // SharedPreferences stores listeners in a WeakHashMap. Also handle `key == null`, which
        // Android dispatches on preference clear / settings backup restore.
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
 * Booming Music [SourceSeparationController] implementation combining the headless
 * `:separation-media3` [LibSourceSeparationController] with Booming's `SharedPreferences`
 * quick-controls visibility setting (`source_separation.quick_controls_visible`).
 */
class BoomingSourceSeparationController internal constructor(
    private val delegate: LibSourceSeparationController,
    private val quickControlsPreferenceSource: QuickControlsPreferenceSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SourceSeparationController {

    constructor(
        delegate: LibSourceSeparationController,
        sharedPreferences: SharedPreferences,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        delegate = delegate,
        quickControlsPreferenceSource = SharedPreferencesQuickControlsSource(sharedPreferences),
        ioDispatcher = ioDispatcher,
    )

    private data class QuickControlsState(
        val visible: Boolean = true,
        val isHydrating: Boolean = true,
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val quickControlsState = MutableStateFlow(QuickControlsState())
    private val lifecycleLock = Any()
    private val closed = AtomicBoolean(false)
    private val hasExplicitQuickControlsUpdate = AtomicBoolean(false)
    private var unregisterQuickControlsListener: (() -> Unit)? = null

    override val uiState: StateFlow<SourceSeparationUiState> = combine(
        quickControlsState,
        delegate.state,
    ) { quickControls, libState ->
        SourceSeparationUiState(
            quickControlsVisible = quickControls.visible,
            state = libState,
            isQuickControlsHydrating = quickControls.isHydrating,
        )
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = SourceSeparationUiState(
            quickControlsVisible = quickControlsState.value.visible,
            state = delegate.state.value,
            isQuickControlsHydrating = quickControlsState.value.isHydrating,
        ),
    )

    init {
        // Why IO hydration: Koin often resolves this singleton on the Android main thread when
        // CoverLyricsFragment or Settings first binds to it. Reading SharedPreferences off-thread
        // keeps cold start StrictMode-clean while still observing out-of-band preference changes.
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

            val initialVisible = runCatching {
                quickControlsPreferenceSource.readVisible()
            }.getOrDefault(true)
            if (!hasExplicitQuickControlsUpdate.get()) {
                applyQuickControlsVisibility(initialVisible)
            }
            quickControlsState.update { it.copy(isHydrating = false) }
        }
    }

    override fun setEnabled(enabled: Boolean) = delegate.setEnabled(enabled)
    override fun previewBlend(blend: Float) = delegate.previewBlend(blend)
    override fun commitBlend(blend: Float) = delegate.commitBlend(blend)
    override fun resetBlend() = delegate.resetBlend()
    override fun forceDisableNow() = delegate.forceDisableNow()

    override fun refreshModelState() = delegate.refreshModelState()
    override fun downloadOfficialModel() = delegate.downloadOfficialModel()
    override fun downloadModelFromUrl(url: String) = delegate.downloadModelFromUrl(url)
    override fun importLocalModel(uri: Uri) = delegate.importLocalModel(uri)
    override fun cancelModelTransfer() = delegate.cancelModelTransfer()
    override fun deleteModel() = delegate.deleteModel()

    override fun onQuickControlsVisibilityChanged(visible: Boolean) {
        hasExplicitQuickControlsUpdate.set(true)
        applyQuickControlsVisibility(visible)
    }

    fun close() {
        val unregister = synchronized(lifecycleLock) {
            if (closed.getAndSet(true)) return
            val handle = unregisterQuickControlsListener
            unregisterQuickControlsListener = null
            handle
        }
        runCatching { unregister?.invoke() }
        scope.cancel()
    }

    private fun applyQuickControlsVisibility(visible: Boolean) {
        quickControlsState.update { it.copy(visible = visible) }
        // Why forceDisableNow on hide: when the user hides the Now Playing quick control entry,
        // leaving separation active would keep processing audio invisibly with no in-player toggle.
        if (!visible) {
            delegate.forceDisableNow()
        }
    }
}
