package com.mardous.booming.core.model.separation

import io.github.wluhwluh.separation.core.model.LocalModelState
import io.github.wluhwluh.separation.core.model.ModelTransferState
import io.github.wluhwluh.separation.media3.model.SeparationSessionPhase
import io.github.wluhwluh.separation.media3.model.SeparationUnsupportedReason
import io.github.wluhwluh.separation.media3.model.SourceSeparationState

/**
 * Booming Music UI state combining [SourceSeparationState] from `:separation-media3`
 * with the app's Now Playing quick-controls visibility preference.
 */
data class SourceSeparationUiState(
    val quickControlsVisible: Boolean = true,
    val state: SourceSeparationState = SourceSeparationState(),
    val isQuickControlsHydrating: Boolean = false,
) {
    val enabled: Boolean get() = state.enabled
    val isPlaying: Boolean get() = state.isPlaying
    val sessionPhase: SeparationSessionPhase get() = state.sessionPhase
    val unsupportedReason: SeparationUnsupportedReason? get() = state.unsupportedReason
    val performanceLoadPercent: Int? get() = state.performanceLoadPercent
    val savedBlend: Float get() = state.savedBlend
    val liveBlend: Float get() = state.liveBlend
    val localModelState: LocalModelState get() = state.localModelState
    val transferState: ModelTransferState get() = state.transferState
    val bitPerfectBlocked: Boolean get() = state.bitPerfectBlocked
    val isHydrating: Boolean get() = state.isHydrating || isQuickControlsHydrating

    val isModelReady: Boolean get() = state.isModelReady
    val isReadyToEnable: Boolean get() = state.isReadyToEnable
    val hasCustomModelHashMismatch: Boolean get() = state.hasCustomModelHashMismatch
    val isTransferringModel: Boolean get() = state.isTransferringModel
    val isUnsupportedTrack: Boolean get() = state.isUnsupportedTrack
}
