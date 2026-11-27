package com.mardous.booming.core.model.separation

/**
 * Immutable UI-layer state snapshot aggregating playback separation status, persisted mix blend,
 * local model availability and transfer progress, and inference runtime readiness.
 */
data class SourceSeparationUiState(
    val isFeatureAvailable: Boolean = false,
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
    val runtimeState: SourceSeparationRuntimeState = SourceSeparationRuntimeState.Disabled,
    val runtimeCapability: SourceSeparationCapability = SourceSeparationCapability(
        isVariantSupported = false,
        supportsDownloadableRuntime = false,
    ),
    val bitPerfectBlocked: Boolean = false,
    val isHydrating: Boolean = true,
) {
    /** Whether a local model artifact exists on disk and can be passed to session creation. */
    val isModelReady: Boolean
        get() = localModelState.isAvailableForSession

    /** Whether an inference runtime backend is currently ready for session creation. */
    val isRuntimeReady: Boolean
        get() = runtimeState is SourceSeparationRuntimeState.Ready

    /** Whether both the local model and inference runtime are ready to enable separation. */
    val isReadyToEnable: Boolean
        get() = isFeatureAvailable && isModelReady && isRuntimeReady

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