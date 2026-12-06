package com.mardous.booming.core.model.separation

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