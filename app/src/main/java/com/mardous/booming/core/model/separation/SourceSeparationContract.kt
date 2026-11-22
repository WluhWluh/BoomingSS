package com.mardous.booming.core.model.separation

/** Describes the separation runtime capabilities provided by this build variant. */
data class SourceSeparationCapability(
    val isVariantSupported: Boolean,
    val supportsDownloadableRuntime: Boolean,
    val requiredModelContractId: String = CausalBand5ModelContract.CONTRACT_ID,
)

data class PinnedReleaseModelSpec(
    val modelId: String,
    val contractId: String,
    val releaseTag: String,
    val assetFileName: String,
    val primaryUrl: String,
    val expectedByteSize: Long,
    val expectedSha256: String,
)

object CausalBand5ModelContract {
    /** Human-readable key used for runtime capability matching. */
    const val CONTRACT_KEY = "causal-bs-tfc-tdf-v7"
    /** Canonical identifier from the authoritative contract JSON. */
    const val CONTRACT_ID = "0354b8cf4284a71f3b61c69bb74bec8cb4c60331a9025c6bfd34301f12fd3d2c"
    const val MODEL_ID = "band5_repvgg_200k_ema_v7_fp16"

    const val SAMPLE_RATE_HZ = 44_100
    const val CHANNELS_PER_PAIR = 2
    const val FFT_SIZE = 2_048
    const val HOP_SIZE = 512
    const val FRAMES_PER_BLOCK = 8
    const val BLOCK_SAMPLES = HOP_SIZE * FRAMES_PER_BLOCK // 4,096 samples (~92.88 ms)
    const val WOLA_DELAY_SAMPLES = FFT_SIZE - HOP_SIZE   // 1,536 samples (~34.83 ms)
    const val CACHE_FLOAT_COUNT = 221_184

    const val INPUT_COUNT = 3
    const val OUTPUT_COUNT = 2
    val INPUT_PACKED_SHAPE = intArrayOf(1, 8, 1_024, 4)
    val INPUT_ENV_SHAPE = intArrayOf(1, 8, 128, 4)
    val INPUT_CACHE_SHAPE = intArrayOf(1, CACHE_FLOAT_COUNT)
    val OUTPUT_VOCAL_SHAPE = intArrayOf(1, 8, 1_024, 4)
    val OUTPUT_CACHE_SHAPE = intArrayOf(1, CACHE_FLOAT_COUNT)

    // Temporary testing prerelease on WluhWluh/bss-tflite; swap to the final tag before public release
    private const val RELEASE_TAG = "causal-band5-v1"
    private const val ASSET_FILE_NAME = "band5_repvgg_200k_ema_v7_fp16.tflite"

    val OFFICIAL_MODEL_SPEC = PinnedReleaseModelSpec(
        modelId = MODEL_ID,
        contractId = CONTRACT_ID,
        releaseTag = RELEASE_TAG,
        assetFileName = ASSET_FILE_NAME,
        primaryUrl = "https://github.com/WluhWluh/bss-tflite/releases/download/$RELEASE_TAG/$ASSET_FILE_NAME",
        expectedByteSize = 2_608_148L,
        expectedSha256 = "9e1e66b8e4b8d4113458a8c1af45ea57dabfb28779f6b0472cdd6266b9737c26",
    )
}