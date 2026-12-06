package com.mardous.booming.core.model.separation

import java.io.File

enum class HashMatchStatus {
    MATCHES_PINNED,
    MISMATCH_WITH_PINNED,
}

sealed interface LocalModelState {
    data object Missing : LocalModelState {
        override val isAvailableForSession: Boolean = false
    }

    data class Present(
        val file: File,
        val byteSize: Long,
        val sha256: String,
        val hashMatchStatus: HashMatchStatus,
    ) : LocalModelState {
        /** Structural compatibility is checked when a session is created. */
        override val isAvailableForSession: Boolean = true
    }

    val isAvailableForSession: Boolean
}

enum class ModelTransferSource {
    OFFICIAL,
    CUSTOM_URL,
    LOCAL_URI,
}

enum class ModelTransferFailureReason {
    INVALID_URL,
    HTTPS_REQUIRED,
    HTTP_ERROR,
    FILE_TOO_LARGE,
    EMPTY_FILE,
    HTML_ERROR_PAGE,
    INCOMPLETE_DOWNLOAD,
    CHECKSUM_MISMATCH,
    UNABLE_TO_OPEN_FILE,
    TRANSFER_FAILED,
}

class ModelTransferException(
    val reason: ModelTransferFailureReason,
    val httpStatusCode: Int? = null,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

sealed interface ModelTransferState {
    data object Idle : ModelTransferState

    data class Transferring(
        val source: ModelTransferSource,
        val usingMirror: Boolean,
        val downloadedBytes: Long,
        /** SAF providers may not expose a total length. */
        val totalBytes: Long?,
    ) : ModelTransferState

    data class LastTransferFailed(
        val source: ModelTransferSource,
        val reason: ModelTransferFailureReason,
        val httpStatusCode: Int? = null,
        /** Technical detail for diagnostics and tests; never shown directly in UI. */
        val detail: String? = null,
    ) : ModelTransferState
}