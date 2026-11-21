package com.mardous.booming.playback.separation

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File

@RunWith(AndroidJUnit4::class)
class LiteRtRuntimeDeviceSmokeTest {

    @Test
    fun probeEnsureReadyAndSingleBlockInference() = runBlocking {
        val provider = GlobalContext.get().getOrNull<SourceSeparationRuntimeProvider>()
        assertNotNull("Playstore flavor must register SourceSeparationRuntimeProvider", provider)
        provider!!

        val probedState = withContext(Dispatchers.Main) { provider.probe() }
        assertTrue(
            "Unexpected probe state: $probedState",
            probedState is SourceSeparationRuntimeState.Ready ||
                probedState is SourceSeparationRuntimeState.Unavailable,
        )

        val readyResult = provider.ensureReady(allowDownload = true)
        assertTrue("ensureReady failed: ${readyResult.exceptionOrNull()}", readyResult.isSuccess)
        assertEquals(RuntimeBackendId.PLAY_SERVICES_CPU, readyResult.getOrThrow())
        assertEquals(SourceSeparationRuntimeState.Ready(RuntimeBackendId.PLAY_SERVICES_CPU), provider.state.value)

        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val modelFile = File(targetContext.cacheDir, CausalBand5ModelContract.OFFICIAL_MODEL_SPEC.assetFileName)
        assertTrue(
            "Stage ${modelFile.name} into ${targetContext.cacheDir.absolutePath} before running smoke test",
            modelFile.isFile && modelFile.length() == CausalBand5ModelContract.OFFICIAL_MODEL_SPEC.expectedByteSize,
        )

        val abiResult = SourceSeparationAbiGate.checkCurrentProcess()
        assertTrue("Expected supported device ABI, got $abiResult", abiResult.allowed)

        // Verify real model compile + 1-block inference + ABI-specific thread locking
        val session = provider.createSession(modelFile, numThreads = null).getOrThrow()
        try {
            assertEquals(RuntimeBackendId.PLAY_SERVICES_CPU, session.backendId)
            if (abiResult.processAbi == "armeabi-v7a") {
                assertEquals(1, session.actualCpuThreads)
            } else {
                assertTrue("Expected 1..4 threads, got ${session.actualCpuThreads}", session.actualCpuThreads in 1..4)
            }

            val packedInput = FloatArray(1 * 8 * 1_024 * 4)
            val envInput = FloatArray(1 * 8 * 128 * 4)
            val vocalOutput = FloatArray(1 * 8 * 1_024 * 4)
            session.runPair(0, packedInput, envInput, vocalOutput)
            assertTrue("Non-finite sample in vocalOutput", vocalOutput.all { it.isFinite() })
            session.resetCaches()
        } finally {
            session.close()
            provider.release()
        }

        assertEquals(SourceSeparationRuntimeState.Idle, provider.state.value)
    }
}