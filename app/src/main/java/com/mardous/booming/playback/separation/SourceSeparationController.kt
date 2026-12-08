package com.mardous.booming.playback.separation

import android.net.Uri
import com.mardous.booming.core.model.separation.SourceSeparationUiState
import kotlinx.coroutines.flow.StateFlow

/**
 * App-facing controller contract consumed by Booming Music UI screens and preference fragments,
 * extending the headless separation controller with Booming's quick-controls visibility setting
 * ([PREF_QUICK_CONTROLS_VISIBLE]).
 */
interface SourceSeparationController {
    val uiState: StateFlow<SourceSeparationUiState>

    fun setEnabled(enabled: Boolean)
    fun previewBlend(blend: Float)
    fun commitBlend(blend: Float)
    fun resetBlend()
    fun forceDisableNow()

    fun refreshModelState()
    fun downloadOfficialModel()
    fun downloadModelFromUrl(url: String)
    fun importLocalModel(uri: Uri)
    fun cancelModelTransfer()
    fun deleteModel()

    fun onQuickControlsVisibilityChanged(visible: Boolean)

    companion object {
        const val PREF_QUICK_CONTROLS_VISIBLE = "source_separation.quick_controls_visible"
    }
}
