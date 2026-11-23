package com.mardous.booming.playback.separation

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.HashMatchStatus
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.ModelTransferState
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.SessionCreationException
import com.mardous.booming.core.model.separation.SessionCreationFailureReason
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File

@RunWith(AndroidJUnit4::class)
class LiteRtRuntimeDeviceSmokeTest {

    @Test
    fun probeDownloadImportSelfHealAndDualModelInference() = runBlocking {
        val koin = GlobalContext.get()
        val provider = koin.getOrNull<SourceSeparationRuntimeProvider>()
        val repository = koin.getOrNull<SourceSeparationModelRepository>()
        assertNotNull("Playstore flavor must register SourceSeparationRuntimeProvider", provider)
        assertNotNull("Playstore flavor must register SourceSeparationModelRepository", repository)
        provider!!
        repository!!

        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val stagedFp16 = File(targetContext.cacheDir, CausalBand5ModelContract.OFFICIAL_MODEL_SPEC.assetFileName)
        val stagedFp32 = File(targetContext.cacheDir, FP32_FILE_NAME)
        assertTrue(
            "Stage ${stagedFp16.name} into ${targetContext.cacheDir.absolutePath} first",
            stagedFp16.isFile && stagedFp16.length() == CausalBand5ModelContract.OFFICIAL_MODEL_SPEC.expectedByteSize,
        )
        assertTrue(
            "Stage ${stagedFp32.name} into ${targetContext.cacheDir.absolutePath} first",
            stagedFp32.isFile && stagedFp32.length() == FP32_BYTE_SIZE,
        )

        repository.deleteLocalModel()
        val initialModelState = withContext(Dispatchers.Main) { repository.inspectLocalModel() }
        assertEquals(LocalModelState.Missing, initialModelState)

        val probedState = withContext(Dispatchers.Main) { provider.probe() }
        assertTrue(
            "Unexpected probe state: $probedState",
            probedState is SourceSeparationRuntimeState.Ready ||
                probedState is SourceSeparationRuntimeState.Unavailable,
        )

        val readyResult = provider.ensureReady(allowDownload = true)
        assertTrue("ensureReady failed: ${readyResult.exceptionOrNull()}", readyResult.isSuccess)
        assertEquals(RuntimeBackendId.PLAY_SERVICES_CPU, readyResult.getOrThrow())

        val officialDownload = repository.downloadOfficialModel()
        assertTrue("Official download failed: ${officialDownload.exceptionOrNull()}", officialDownload.isSuccess)
        val downloadedState = officialDownload.getOrThrow()
        assertEquals(HashMatchStatus.MATCHES_PINNED, downloadedState.hashMatchStatus)
        assertEquals(CausalBand5ModelContract.OFFICIAL_MODEL_SPEC.expectedByteSize, downloadedState.byteSize)
        assertEquals(targetContext.noBackupFilesDir, downloadedState.file.parentFile?.parentFile)
        assertEquals(ModelTransferState.Idle, repository.transferState.value)

        val fp32Import = repository.importLocalModel(Uri.fromFile(stagedFp32))
        assertTrue("FP32 SAF import failed: ${fp32Import.exceptionOrNull()}", fp32Import.isSuccess)
        val fp32State = fp32Import.getOrThrow()
        assertEquals(HashMatchStatus.MISMATCH_WITH_PINNED, fp32State.hashMatchStatus)
        assertEquals(FP32_BYTE_SIZE, fp32State.byteSize)
        assertEquals(FP32_SHA256, fp32State.sha256)
        assertTrue(fp32State.isAvailableForSession)
        exerciseMultiSlotSession(provider, fp32State.file)

        val truncatedFile = File(targetContext.cacheDir, "truncated_bad_model.tflite")
        try {
            truncatedFile.writeBytes(stagedFp16.readBytes().copyOf(128))
            val corruptedImport = repository.importLocalModel(Uri.fromFile(truncatedFile))
            assertTrue("Corrupted import should pass size guard", corruptedImport.isSuccess)

            val failedSession = provider.createSession(corruptedImport.getOrThrow().file)
            assertTrue("Expected preflight failure on truncated model", failedSession.isFailure)
            val failure = failedSession.exceptionOrNull() as? SessionCreationException
            assertEquals(SessionCreationFailureReason.INVALID_TFLITE_FORMAT, failure?.reason)

            val recoveredImport = repository.importLocalModel(Uri.fromFile(stagedFp16))
            assertTrue("Recovery FP16 import failed", recoveredImport.isSuccess)
            val recoveredState = recoveredImport.getOrThrow()
            assertEquals(HashMatchStatus.MATCHES_PINNED, recoveredState.hashMatchStatus)
            exerciseMultiSlotSession(provider, recoveredState.file)
        } finally {
            truncatedFile.delete()
            provider.release()
        }

        assertEquals(SourceSeparationRuntimeState.Idle, provider.state.value)

        repository.deleteLocalModel()
        assertEquals(LocalModelState.Missing, repository.inspectLocalModel())
        assertFalse(downloadedState.file.exists())
    }

    private suspend fun exerciseMultiSlotSession(
        provider: SourceSeparationRuntimeProvider,
        modelFile: File,
    ) {
        val abiResult = SourceSeparationAbiGate.checkCurrentProcess()
        assertTrue("Expected supported device ABI, got $abiResult", abiResult.allowed)

        val session = provider.createSession(modelFile, numThreads = null).getOrThrow()
        try {
            assertEquals(RuntimeBackendId.PLAY_SERVICES_CPU, session.backendId)
            if (abiResult.processAbi == "armeabi-v7a") {
                assertEquals(1, session.actualCpuThreads)
            } else {
                assertTrue("Expected 1..4 threads, got ${session.actualCpuThreads}", session.actualCpuThreads in 1..4)
            }

            val packedInput = FloatArray(LiteRtCpuInferenceSession.PACKED_FLOAT_COUNT)
            val envInput = FloatArray(LiteRtCpuInferenceSession.ENV_FLOAT_COUNT)
            val vocalOutput = FloatArray(LiteRtCpuInferenceSession.VOCAL_FLOAT_COUNT)

            // 1P stereo baseline
            session.runPair(0, packedInput, envInput, vocalOutput)
            assertTrue("Non-finite sample in 1P vocalOutput", vocalOutput.all { it.isFinite() })

            // Expand 1P -> 3P (5.1) -> resetPairCache(1) -> 6P (7.1.4) -> shrink back to 1P without model rebuild
            session.configurePairCount(3)
            for (p in 0 until 3) {
                packedInput[0] = (p + 1) * 0.05f
                session.runPair(p, packedInput, envInput, vocalOutput)
                assertTrue("Non-finite sample in 3P slot $p", vocalOutput.all { it.isFinite() })
            }
            session.resetPairCache(1)
            session.runPair(1, packedInput, envInput, vocalOutput)
            assertTrue("Non-finite sample after resetPairCache(1)", vocalOutput.all { it.isFinite() })

            session.configurePairCount(6)
            for (p in 0 until 6) {
                packedInput[0] = (p + 1) * 0.02f
                session.runPair(p, packedInput, envInput, vocalOutput)
                assertTrue("Non-finite sample in 6P slot $p", vocalOutput.all { it.isFinite() })
            }

            session.configurePairCount(1)
            session.resetCaches()
            session.runPair(0, packedInput, envInput, vocalOutput)
            assertTrue("Non-finite sample after shrink to 1P", vocalOutput.all { it.isFinite() })
        } finally {
            session.close()
        }
    }

    companion object {
        private const val FP32_FILE_NAME = "band5_repvgg_200k_ema_v7_fp32.tflite"
        private const val FP32_BYTE_SIZE = 5_095_040L
        private const val FP32_SHA256 = "d2c72bb0643b7b05407b39f7cc806a0d7842d1ad823ded2717faed754a95a39d"
    }
}