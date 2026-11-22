package com.mardous.booming.core.model.separation

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceSeparationModelContractTest {

    @Test
    fun `official spec uses canonical contract id`() {
        assertEquals(
            "causal-bs-tfc-tdf-v7",
            CausalBand5ModelContract.CONTRACT_KEY,
        )
        assertEquals(
            "0354b8cf4284a71f3b61c69bb74bec8cb4c60331a9025c6bfd34301f12fd3d2c",
            CausalBand5ModelContract.CONTRACT_ID,
        )
        assertEquals(
            CausalBand5ModelContract.CONTRACT_ID,
            CausalBand5ModelContract.OFFICIAL_MODEL_SPEC.contractId,
        )
        assertEquals(
            CausalBand5ModelContract.CONTRACT_ID,
            SourceSeparationCapability(
                isVariantSupported = true,
                supportsDownloadableRuntime = false,
            ).requiredModelContractId,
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
    fun `transfer state preserves source and progress`() {
        val state = ModelTransferState.Transferring(
            source = ModelTransferSource.OFFICIAL,
            usingMirror = true,
            downloadedBytes = 128L,
            totalBytes = 256L,
        )

        assertEquals(ModelTransferSource.OFFICIAL, state.source)
        assertTrue(state.usingMirror)
        assertEquals(128L, state.downloadedBytes)
        assertEquals(256L, state.totalBytes)
    }
}