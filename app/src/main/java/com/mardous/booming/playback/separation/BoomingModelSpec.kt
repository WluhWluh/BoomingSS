package com.mardous.booming.playback.separation

import io.github.wluhwluh.separation.core.model.CausalBand5ModelContract
import io.github.wluhwluh.separation.core.model.PinnedReleaseModelSpec

/**
 * Official separation model descriptor pinned by Booming Music.
 *
 * `:separation-core` defines only the model I/O contract, so Booming Music explicitly pins the
 * official release URL, expected byte size, and SHA-256 digest here.
 */
object BoomingModelSpec {
    private const val MODEL_ID = "pool539-200k-fp16"
    private const val RELEASE_TAG = "v1.0.0"
    private const val ASSET_FILE_NAME = "pool539-200k-fp16.tflite"

    val OFFICIAL_MODEL_SPEC = PinnedReleaseModelSpec(
        modelId = MODEL_ID,
        contractId = CausalBand5ModelContract.CONTRACT_ID,
        releaseTag = RELEASE_TAG,
        assetFileName = ASSET_FILE_NAME,
        primaryUrl = "https://github.com/WluhWluh/causal-bs-tfc-tdf/releases/download/$RELEASE_TAG/$ASSET_FILE_NAME",
        expectedByteSize = 2_608_148L,
        expectedSha256 = "8ee06e8d67d803c30f4068b4267abfc7517fee0b1ece410e10da95f8b247ecd2",
    )
}
