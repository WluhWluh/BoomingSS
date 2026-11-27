package com.mardous.booming.playback.separation

import android.net.Uri
import com.mardous.booming.core.model.separation.SourceSeparationUiState
import kotlinx.coroutines.flow.StateFlow

/**
 * Process-scoped UI controller contract for real-time vocal/accompaniment source separation.
 *
 * Build flavors without a separation runtime leave this interface unbound in Koin so upstream
 * UI entry points can degrade cleanly via nullable lookup.
 */
interface SourceSeparationController {
    /** Whether this build flavor ships real-time source separation support. */
    val isFeatureAvailable: Boolean

    /** Unified observable UI state combining playback, model, runtime, and preference state. */
    val uiState: StateFlow<SourceSeparationUiState>

    /** Enables separation when ready, or manually disables it into the grace release window. */
    fun setEnabled(enabled: Boolean)

    /** Applies a live mix-slider drag preview without writing to persistent storage. */
    fun previewBlend(blend: Float)

    /** Commits a final mix-slider value to both playback and persistent storage. */
    fun commitBlend(blend: Float)

    /** Resets the mix slider to unity balance (`0.5f`) and persists it. */
    fun resetBlend()

    /** Immediately disables separation and releases the active session without grace delay. */
    fun forceDisableNow()

    /** Synchronizes changes to the Now Playing quick-control visibility preference. */
    fun onQuickControlsVisibilityChanged(visible: Boolean)

    /** Re-inspects local model storage and re-probes runtime availability off the main thread. */
    fun refreshEnvironment()

    /** Triggers interactive runtime preparation or module download when supported. */
    fun prepareRuntime()

    /** Starts downloading the pinned official model artifact. */
    fun downloadOfficialModel()

    /** Starts downloading a custom model artifact directly from a user-provided URL. */
    fun downloadModelFromUrl(url: String)

    /** Imports a user-selected local `.tflite` model via Storage Access Framework. */
    fun importLocalModel(uri: Uri)

    /** Cancels any in-flight model download or local import. */
    fun cancelModelTransfer()

    /** Immediately disables separation, cancels active transfers, and deletes the local model. */
    fun deleteModel()

    companion object {
        /** SharedPreferences key for toggling cover-lyrics quick separation controls. */
        const val PREF_QUICK_CONTROLS_VISIBLE: String = "source_separation.quick_controls_visible"
    }
}