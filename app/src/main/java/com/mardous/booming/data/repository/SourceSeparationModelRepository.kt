package com.mardous.booming.data.repository

import android.net.Uri
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.ModelTransferState
import com.mardous.booming.core.model.separation.PinnedReleaseModelSpec
import kotlinx.coroutines.flow.StateFlow

interface SourceSeparationModelRepository {
    val pinnedSpec: PinnedReleaseModelSpec
    val transferState: StateFlow<ModelTransferState>

    /** Reads the current model slot from disk. */
    suspend fun inspectLocalModel(): LocalModelState

    suspend fun downloadOfficialModel(): Result<LocalModelState.Present>
    suspend fun downloadModelFromUrl(url: String): Result<LocalModelState.Present>
    suspend fun importLocalModel(uri: Uri): Result<LocalModelState.Present>

    fun cancelTransfer()

    suspend fun deleteLocalModel()
}