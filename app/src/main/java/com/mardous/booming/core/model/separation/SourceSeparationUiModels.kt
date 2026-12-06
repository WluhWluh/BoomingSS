package com.mardous.booming.core.model.separation

/**
 * Immutable UI-layer state snapshot aggregating playback separation status, persisted mix blend,
 * and local model availability and transfer progress.
 */
data class SourceSeparationUiState(
    val quickControlsVisible: Boolean = true,
    val enabled: Boolean = false,
    val isPlaying: Boolean = false,
    val sessionPhase: SeparationSessionPhase = SeparationSessionPhase.IDLE,
    val unsupportedReason: SeparationUnsupportedReason? = null,
    val performanceLoadPercent: Int? = null,
    val savedBlend: Float = SourceSeparationMixCurve.DEFAULT_BLEND,
    val liveBlend: Float = SourceSeparationMixCurve.DEFAULT_BLEND,
    val localModelState: LocalModelState = LocalModelState.Missing,
    val transferState: ModelTransferState = ModelTransferState.Idle,
    val bitPerfectBlocked: Boolean = false,
    val isHydrating: Boolean = true,
) {
    /** Whether a local model artifact exists on disk and can be passed to session creation. */
    val isModelReady: Boolean
        get() = localModelState.isAvailableForSession

    /** Whether separation can currently be enabled. */
    val isReadyToEnable: Boolean
        get() = isModelReady

    /**
     * Whether the installed local model SHA-256 differs from the pinned official release digest
     * (informational only; never blocks using a custom compatible model).
     */
    val hasCustomModelHashMismatch: Boolean
        get() = (localModelState as? LocalModelState.Present)?.hashMatchStatus ==
            HashMatchStatus.MISMATCH_WITH_PINNED

    /** Whether a model download or local file import is currently in progress. */
    val isTransferringModel: Boolean
        get() = transferState is ModelTransferState.Transferring

    /** Whether separation is enabled while the current track is bypassed as unsupported. */
    val isUnsupportedTrack: Boolean
        get() = enabled && sessionPhase == SeparationSessionPhase.BYPASS_UNSUPPORTED
}