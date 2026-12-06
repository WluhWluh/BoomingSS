package com.mardous.booming.core.model.separation

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceSeparationModelContractTest {

    @Test
    fun `official spec uses canonical contract id and bounded dynamic cache limit`() {
        val spec = CausalBand5ModelContract.OFFICIAL_MODEL_SPEC
        assertEquals(
            "causal-bs-tfc-tdf-v7",
            CausalBand5ModelContract.CONTRACT_KEY,
        )
        assertEquals(
            "0354b8cf4284a71f3b61c69bb74bec8cb4c60331a9025c6bfd34301f12fd3d2c",
            CausalBand5ModelContract.CONTRACT_ID,
        )
        assertEquals(CausalBand5ModelContract.CONTRACT_ID, spec.contractId)
        assertEquals("pool539-200k-fp16", spec.modelId)
        assertEquals("v1.0.0", spec.releaseTag)
        assertEquals("pool539-200k-fp16.tflite", spec.assetFileName)
        assertEquals(
            "https://github.com/WluhWluh/causal-bs-tfc-tdf/releases/download/v1.0.0/pool539-200k-fp16.tflite",
            spec.primaryUrl,
        )
        assertEquals(2_608_148L, spec.expectedByteSize)
        assertEquals(
            "8ee06e8d67d803c30f4068b4267abfc7517fee0b1ece410e10da95f8b247ecd2",
            spec.expectedSha256,
        )
        assertEquals(
            16 * 1024 * 1024,
            CausalBand5ModelContract.MAX_CACHE_FLOAT_COUNT,
        )
    }

    @Test
    fun `missing model is unavailable for a session`() {
        assertFalse(LocalModelState.Missing.isAvailableForSession)
    }

    @Test
    fun `hash mismatch remains available for a session`() {
        val state = LocalModelState.Present(
            file = File("model.tflite"),
            byteSize = 12L,
            sha256 = "deadbeef",
            hashMatchStatus = HashMatchStatus.MISMATCH_WITH_PINNED,
        )

        assertTrue(state.isAvailableForSession)
    }

    @Test
    fun `transfer state preserves source progress and structured failure reason`() {
        val transferring = ModelTransferState.Transferring(
            source = ModelTransferSource.OFFICIAL,
            usingMirror = true,
            downloadedBytes = 128L,
            totalBytes = 256L,
        )

        assertEquals(ModelTransferSource.OFFICIAL, transferring.source)
        assertTrue(transferring.usingMirror)
        assertEquals(128L, transferring.downloadedBytes)
        assertEquals(256L, transferring.totalBytes)

        val failed = ModelTransferState.LastTransferFailed(
            source = ModelTransferSource.CUSTOM_URL,
            reason = ModelTransferFailureReason.HTTP_ERROR,
            httpStatusCode = 404,
            detail = "HTTP 404",
        )

        assertEquals(ModelTransferSource.CUSTOM_URL, failed.source)
        assertEquals(ModelTransferFailureReason.HTTP_ERROR, failed.reason)
        assertEquals(404, failed.httpStatusCode)
        assertEquals("HTTP 404", failed.detail)
    }
}