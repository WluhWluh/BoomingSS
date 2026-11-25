package com.mardous.booming.core.model.separation

enum class RuntimeBackendId {
    NONE,
    PLAY_SERVICES_CPU,
    DOWNLOADED_TRIMMED_CPU, // Reserved for an optional downloadable trimmed runtime on the github flavor
}

enum class RuntimeUnavailableReason {
    VARIANT_DISABLED,
    UNSUPPORTED_ABI,
    PLAY_SERVICES_UNAVAILABLE,
    PLAY_MODULE_NOT_INSTALLED,
    PLAY_MODULE_INIT_FAILED,
    DOWNLOADABLE_RUNTIME_REQUIRED,
    DOWNLOADABLE_RUNTIME_PENDING_RESTART,
}

sealed interface SourceSeparationRuntimeState {
    data object Disabled : SourceSeparationRuntimeState
    data object Idle : SourceSeparationRuntimeState
    data object Probing : SourceSeparationRuntimeState
    data class Preparing(val backendId: RuntimeBackendId) : SourceSeparationRuntimeState
    data class Ready(val backendId: RuntimeBackendId) : SourceSeparationRuntimeState
    data class Unavailable(
        val reason: RuntimeUnavailableReason,
        val detail: String? = null,
    ) : SourceSeparationRuntimeState
}

enum class SessionCreationFailureReason {
    MODEL_FILE_MISSING,
    INVALID_TFLITE_FORMAT,
    MODEL_CONTRACT_MISMATCH,
    RUNTIME_UNAVAILABLE,
    DELEGATE_INIT_FAILED,
}

class SessionCreationException(
    val reason: SessionCreationFailureReason,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)