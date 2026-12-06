package com.mardous.booming.core.model.separation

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
    /** Human-readable key identifying the streaming model contract family. */
    const val CONTRACT_KEY = "causal-bs-tfc-tdf-v7"
    /** Canonical identifier from the authoritative contract JSON. */
    const val CONTRACT_ID = "0354b8cf4284a71f3b61c69bb74bec8cb4c60331a9025c6bfd34301f12fd3d2c"
    const val MODEL_ID = "pool539-200k-fp16"

    const val SAMPLE_RATE_HZ = 44_100
    const val CHANNELS_PER_PAIR = 2
    const val FFT_SIZE = 2_048
    const val HOP_SIZE = 512
    const val FRAMES_PER_BLOCK = 8
    const val BLOCK_SAMPLES = HOP_SIZE * FRAMES_PER_BLOCK // 4,096 samples (~92.88 ms)
    const val WOLA_DELAY_SAMPLES = FFT_SIZE - HOP_SIZE   // 1,536 samples (~34.83 ms)
    const val CACHE_FLOAT_COUNT = 221_184
    const val MAX_CACHE_FLOAT_COUNT = 16 * 1024 * 1024   // 64 MiB per slot

    const val INPUT_COUNT = 3
    const val OUTPUT_COUNT = 2
    val INPUT_PACKED_SHAPE = intArrayOf(1, 8, 1_024, 4)
    val INPUT_ENV_SHAPE = intArrayOf(1, 8, 128, 4)
    val INPUT_CACHE_SHAPE = intArrayOf(1, CACHE_FLOAT_COUNT)
    val OUTPUT_VOCAL_SHAPE = intArrayOf(1, 8, 1_024, 4)
    val OUTPUT_CACHE_SHAPE = intArrayOf(1, CACHE_FLOAT_COUNT)

    private const val RELEASE_TAG = "v1.0.0"
    private const val ASSET_FILE_NAME = "pool539-200k-fp16.tflite"

    val OFFICIAL_MODEL_SPEC = PinnedReleaseModelSpec(
        modelId = MODEL_ID,
        contractId = CONTRACT_ID,
        releaseTag = RELEASE_TAG,
        assetFileName = ASSET_FILE_NAME,
        primaryUrl = "https://github.com/WluhWluh/causal-bs-tfc-tdf/releases/download/$RELEASE_TAG/$ASSET_FILE_NAME",
        expectedByteSize = 2_608_148L,
        expectedSha256 = "8ee06e8d67d803c30f4068b4267abfc7517fee0b1ece410e10da95f8b247ecd2",
    )
}