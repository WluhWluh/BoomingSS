package com.mardous.booming.playback.separation

import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mardous.booming.core.model.separation.BlockProcessMetrics
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.HashMatchStatus
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.PcmEncoding
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.SeparationAudioFormat
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * End-to-end on-device streaming separation integration test running the real `model-fp16.tflite` through a
 * single [LiteRtCpuInferenceSession] and [CausalStreamingSeparationEngine] across consecutive
 * multi-format switches (`2ch 44.1k -> 6ch 48k -> 8ch Vorbis 48k -> 12ch 7.1.4 48k -> 1ch 44.1k -> 2ch 44.1k`).
 */
@RunWith(AndroidJUnit4::class)
class CausalSeparationEngineDeviceTest {

    private class StemCollector(private val channelCount: Int) : StemOutputConsumer {
        private val vocalChunks = ArrayList<FloatArray>()
        private val accompChunks = ArrayList<FloatArray>()
        var totalFrames: Int = 0
            private set

        override fun onStems(vocalInterleaved: FloatArray, accompInterleaved: FloatArray, frameCount: Int) {
            val n = frameCount * channelCount
            vocalChunks.add(vocalInterleaved.copyOf(n))
            accompChunks.add(accompInterleaved.copyOf(n))
            totalFrames += frameCount
        }

        fun vocalArray(): FloatArray = concat(vocalChunks)
        fun accompArray(): FloatArray = concat(accompChunks)

        private fun concat(chunks: List<FloatArray>): FloatArray {
            val out = FloatArray(totalFrames * channelCount)
            var pos = 0
            for (chunk in chunks) {
                System.arraycopy(chunk, 0, out, pos, chunk.size)
                pos += chunk.size
            }
            return out
        }
    }

    private data class StageResult(
        val vocal: FloatArray,
        val accomp: FloatArray,
        val metrics: List<BlockProcessMetrics>,
    )

    @Test
    fun singleDelegateMultiFormatSwitchEndToEndOnRealFp16Model() = runBlocking {
        val koin = GlobalContext.get()
        val provider = koin.getOrNull<SourceSeparationRuntimeProvider>()
        val repository = koin.getOrNull<SourceSeparationModelRepository>()
        assertNotNull("Playstore flavor must register SourceSeparationRuntimeProvider", provider)
        assertNotNull("Playstore flavor must register SourceSeparationModelRepository", repository)
        provider!!
        repository!!

        val abiResult = SourceSeparationAbiGate.checkCurrentProcess()
        assertTrue("Expected supported device ABI, got $abiResult", abiResult.allowed)

        val probedState = withContext(Dispatchers.Main) { provider.probe() }
        assertTrue(
            "Unexpected probe state: $probedState",
            probedState is SourceSeparationRuntimeState.Ready ||
                probedState is SourceSeparationRuntimeState.Unavailable,
        )
        val initialModelState = withContext(Dispatchers.Main) { repository.inspectLocalModel() }

        val readyResult = provider.ensureReady(allowDownload = true)
        assertTrue("ensureReady failed: ${readyResult.exceptionOrNull()}", readyResult.isSuccess)
        assertEquals(RuntimeBackendId.PLAY_SERVICES_CPU, readyResult.getOrThrow())

        val modelFile = ensureOfficialFp16Model(repository, initialModelState)

        val workerDispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Booming-SepDeviceTestWorker")
        }.asCoroutineDispatcher()

        try {
            withContext(workerDispatcher) {
                val session = provider.createSession(modelFile, numThreads = null).getOrThrow()
                val liteRtSession = session as? LiteRtCpuInferenceSession
                assertNotNull("Expected LiteRtCpuInferenceSession implementation", liteRtSession)
                liteRtSession!!

                assertEquals(RuntimeBackendId.PLAY_SERVICES_CPU, session.backendId)
                if (abiResult.processAbi == "armeabi-v7a") {
                    assertEquals("armeabi-v7a must lock CPU threads to 1", 1, session.actualCpuThreads)
                } else {
                    assertTrue(
                        "Expected 1..4 CPU threads on ${abiResult.processAbi}, got ${session.actualCpuThreads}",
                        session.actualCpuThreads in 1..4,
                    )
                }
                Log.i(
                    TAG,
                    "Opened single CompiledModel session: abi=${abiResult.processAbi} threads=${session.actualCpuThreads} model=${modelFile.name}",
                )

                val engine = CausalStreamingSeparationEngine(session)
                try {
                    // Pass 1: 2ch 44.1 kHz direct baseline (1P)
                    val stage1 = runFormatStage(
                        label = "2ch-44.1k",
                        engine = engine,
                        liteRtSession = liteRtSession,
                        format = SeparationAudioFormat(
                            sampleRateHz = 44_100,
                            channelCount = 2,
                            encoding = PcmEncoding.PCM_FLOAT,
                            channelMask = ChannelPairPlan.LAYOUT_STEREO,
                        ),
                        expectedPairCount = 1,
                        expectedBypassPhys = intArrayOf(),
                        totalFrames = 12_288,
                        chunkFrames = 1_024,
                        abi = abiResult.processAbi,
                    )
                    val vocalRms = rms(stage1.vocal)
                    assertTrue("Expected real FP16 model to emit non-trivial vocal energy, rms=$vocalRms", vocalRms > 1e-4)

                    // Pass 2: 6ch (5.1 SMPTE) 48 kHz resampled residual (3P + LFE@3)
                    runFormatStage(
                        label = "6ch-5.1-48k",
                        engine = engine,
                        liteRtSession = liteRtSession,
                        format = SeparationAudioFormat(
                            sampleRateHz = 48_000,
                            channelCount = 6,
                            encoding = PcmEncoding.PCM_24BIT,
                            channelMask = ChannelPairPlan.LAYOUT_5POINT1,
                        ),
                        expectedPairCount = 3,
                        expectedBypassPhys = intArrayOf(3),
                        totalFrames = 14_400,
                        chunkFrames = 1_200,
                        abi = abiResult.processAbi,
                    )

                    // Pass 3: 8ch (7.1 Vorbis/Opus physical layout) 48 kHz resampled residual (4P + LFE@7)
                    runFormatStage(
                        label = "8ch-7.1-vorbis-48k",
                        engine = engine,
                        liteRtSession = liteRtSession,
                        format = SeparationAudioFormat(
                            sampleRateHz = 48_000,
                            channelCount = 8,
                            encoding = PcmEncoding.PCM_FLOAT,
                            channelMask = SeparationAudioFormat.NO_CHANNEL_MASK,
                            outputChannelMapping = intArrayOf(0, 2, 1, 7, 5, 6, 3, 4),
                        ),
                        expectedPairCount = 4,
                        expectedBypassPhys = intArrayOf(7),
                        totalFrames = 14_400,
                        chunkFrames = 1_200,
                        abi = abiResult.processAbi,
                    )

                    // Pass 4: 12ch (7.1.4 Atmos) 48 kHz resampled residual (6P + LFE@3)
                    runFormatStage(
                        label = "12ch-7.1.4-48k",
                        engine = engine,
                        liteRtSession = liteRtSession,
                        format = SeparationAudioFormat(
                            sampleRateHz = 48_000,
                            channelCount = 12,
                            encoding = PcmEncoding.PCM_FLOAT,
                            channelMask = ChannelPairPlan.LAYOUT_7POINT1POINT4,
                        ),
                        expectedPairCount = 6,
                        expectedBypassPhys = intArrayOf(3),
                        totalFrames = 9_600,
                        chunkFrames = 960,
                        abi = abiResult.processAbi,
                    )

                    // Pass 5: 1ch (Mono) 44.1 kHz direct (elastic shrink 6P -> 1P)
                    runFormatStage(
                        label = "1ch-mono-44.1k",
                        engine = engine,
                        liteRtSession = liteRtSession,
                        format = SeparationAudioFormat(
                            sampleRateHz = 44_100,
                            channelCount = 1,
                            encoding = PcmEncoding.PCM_16BIT,
                            channelMask = ChannelPairPlan.LAYOUT_MONO,
                        ),
                        expectedPairCount = 1,
                        expectedBypassPhys = intArrayOf(),
                        totalFrames = 8_192,
                        chunkFrames = 777,
                        abi = abiResult.processAbi,
                    )

                    // Pass 6: Return to 2ch 44.1 kHz + primeHistory(1536) + reset() bit-exact determinism
                    val stereoFormat = SeparationAudioFormat(
                        sampleRateHz = 44_100,
                        channelCount = 2,
                        encoding = PcmEncoding.PCM_FLOAT,
                        channelMask = ChannelPairPlan.LAYOUT_STEREO,
                    )
                    val validation = engine.reconfigure(stereoFormat)
                    assertTrue(validation is AudioFormatValidationResult.Supported)
                    assertEquals(1, liteRtSession.activePairCount)

                    val histFrames = CausalStreamingSeparationEngine.WOLA_DELAY_SAMPLES
                    val streamFrames = 8_192
                    val fullInput = synthesizeRichTestSignal(histFrames + streamFrames, 2, 44_100)
                    val streamSlice = fullInput.copyOfRange(histFrames * 2, (histFrames + streamFrames) * 2)

                    val detRun1 = runPrimedStereo(engine, fullInput, histFrames, streamSlice, streamFrames)
                    engine.reset()
                    val detRun2 = runPrimedStereo(engine, fullInput, histFrames, streamSlice, streamFrames)

                    assertTrue("Real LiteRT CPU run must be deterministic after reset()", detRun1.vocal.contentEquals(detRun2.vocal))
                    assertTrue("Real LiteRT CPU accomp must be deterministic after reset()", detRun1.accomp.contentEquals(detRun2.accomp))
                    assertEquals(0, detRun1.metrics.count { it.nonFiniteRecovered })
                    assertEquals(0, detRun2.metrics.count { it.nonFiniteRecovered })
                    Log.i(
                        TAG,
                        "[${abiResult.processAbi}] 2ch-44.1k-primed-determinism PASS: frames=$streamFrames vocalRms=${"%.5f".format(Locale.US, rms(detRun1.vocal))}",
                    )
                } finally {
                    engine.close()
                }
            }
        } finally {
            workerDispatcher.close()
            provider.release()
        }

        assertEquals(SourceSeparationRuntimeState.Idle, provider.state.value)
    }

    private suspend fun ensureOfficialFp16Model(
        repository: SourceSeparationModelRepository,
        initialState: LocalModelState,
    ): File {
        if (initialState is LocalModelState.Present &&
            initialState.hashMatchStatus == HashMatchStatus.MATCHES_PINNED &&
            initialState.file.isFile
        ) {
            return initialState.file
        }

        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val stagedFp16 = File(targetContext.cacheDir, CausalBand5ModelContract.OFFICIAL_MODEL_SPEC.assetFileName)
        if (stagedFp16.isFile && stagedFp16.length() == CausalBand5ModelContract.OFFICIAL_MODEL_SPEC.expectedByteSize) {
            val imported = repository.importLocalModel(Uri.fromFile(stagedFp16))
            assertTrue("Import staged FP16 failed: ${imported.exceptionOrNull()}", imported.isSuccess)
            val state = imported.getOrThrow()
            assertEquals(HashMatchStatus.MATCHES_PINNED, state.hashMatchStatus)
            return state.file
        }

        val downloaded = repository.downloadOfficialModel()
        assertTrue("Official FP16 download failed: ${downloaded.exceptionOrNull()}", downloaded.isSuccess)
        val state = downloaded.getOrThrow()
        assertEquals(HashMatchStatus.MATCHES_PINNED, state.hashMatchStatus)
        return state.file
    }

    private fun runFormatStage(
        label: String,
        engine: CausalStreamingSeparationEngine,
        liteRtSession: LiteRtCpuInferenceSession,
        format: SeparationAudioFormat,
        expectedPairCount: Int,
        expectedBypassPhys: IntArray,
        totalFrames: Int,
        chunkFrames: Int,
        abi: String?,
    ): StageResult {
        val validation = engine.reconfigure(format)
        assertTrue("$label: expected Supported, got $validation", validation is AudioFormatValidationResult.Supported)
        val plan = (validation as AudioFormatValidationResult.Supported).plan
        assertEquals("$label: pairCount mismatch", expectedPairCount, plan.pairCount)
        assertEquals("$label: LiteRtCpuInferenceSession activePairCount mismatch", expectedPairCount, liteRtSession.activePairCount)
        assertEquals("$label: bypass physical slots mismatch", expectedBypassPhys.toList(), plan.bypassChannels.toList())

        val input = synthesizeRichTestSignal(totalFrames, format.channelCount, format.sampleRateHz)
        val collector = StemCollector(format.channelCount)
        val metrics = ArrayList<BlockProcessMetrics>()

        var offset = 0
        while (offset < totalFrames) {
            val take = minOf(chunkFrames, totalFrames - offset)
            val ok = engine.process(
                interleavedInput = input,
                frameCount = take,
                inputOffsetFrames = offset,
                onMetrics = { metrics.add(it) },
                onOutput = collector,
            )
            assertTrue("$label: process unexpectedly cancelled", ok)
            offset += take
        }
        assertTrue("$label: drainEos unexpectedly cancelled", engine.drainEos(onMetrics = { metrics.add(it) }, onOutput = collector))

        assertEquals("$label: totalOutputFrames != totalInputFrames", totalFrames.toLong(), engine.totalOutputFrames)
        assertEquals("$label: collector frames mismatch", totalFrames, collector.totalFrames)
        assertTrue("$label: expected >= 1 processed block", metrics.isNotEmpty())
        assertEquals("$label: nonFiniteRecovered must be 0", 0, metrics.count { it.nonFiniteRecovered })

        val vocal = collector.vocalArray()
        val accomp = collector.accompArray()
        val bypassSet = expectedBypassPhys.toSet()

        var maxIdentityErr = 0.0f
        var maxBypassVocal = 0.0f
        var maxBypassAccompErr = 0.0f
        var maxAbs = 0.0f
        val ch = format.channelCount
        for (f in 0 until totalFrames) {
            val base = f * ch
            for (c in 0 until ch) {
                val v = vocal[base + c]
                val a = accomp[base + c]
                val orig = input[base + c]
                assertTrue("$label: non-finite vocal at f=$f c=$c", v.isFinite())
                assertTrue("$label: non-finite accomp at f=$f c=$c", a.isFinite())
                maxAbs = maxOf(maxAbs, abs(v), abs(a))
                val err = abs((v + a) - orig)
                if (err > maxIdentityErr) maxIdentityErr = err
                if (c in bypassSet) {
                    if (abs(v) > maxBypassVocal) maxBypassVocal = abs(v)
                    val bErr = abs(a - orig)
                    if (bErr > maxBypassAccompErr) maxBypassAccompErr = bErr
                }
            }
        }
        assertTrue("$label: identity err=$maxIdentityErr", maxIdentityErr < 1e-5f)
        assertEquals("$label: LFE vocal must stay 0", 0.0f, maxBypassVocal, 0.0f)
        assertEquals("$label: LFE accomp must be bit-exact 0-offset aligned", 0.0f, maxBypassAccompErr, 0.0f)

        val sortedMs = metrics.map { it.elapsedMs }.sorted()
        val medianMs = sortedMs[sortedMs.size / 2]
        val maxMs = sortedMs.last()
        val medianRtf = medianMs / CausalStreamingSeparationEngine.BASE_BLOCK_BUDGET_MS
        Log.i(
            TAG,
            "[$abi] $label PASS: pairs=$expectedPairCount blocks=${metrics.size} median=${"%.2f".format(Locale.US, medianMs)}ms max=${"%.2f".format(Locale.US, maxMs)}ms rtf=${"%.3f".format(Locale.US, medianRtf)} maxAbs=${"%.3f".format(Locale.US, maxAbs)}",
        )
        return StageResult(vocal = vocal, accomp = accomp, metrics = metrics)
    }

    private fun runPrimedStereo(
        engine: CausalStreamingSeparationEngine,
        fullInput: FloatArray,
        histFrames: Int,
        streamSlice: FloatArray,
        streamFrames: Int,
    ): StageResult {
        engine.primeHistory(fullInput, histFrames)
        assertEquals(0L, engine.totalInputFrames)
        assertEquals(0L, engine.totalOutputFrames)

        val collector = StemCollector(2)
        val metrics = ArrayList<BlockProcessMetrics>()
        assertTrue(engine.process(streamSlice, streamFrames, onMetrics = { metrics.add(it) }, onOutput = collector))
        assertTrue(engine.drainEos(onMetrics = { metrics.add(it) }, onOutput = collector))
        assertEquals(streamFrames.toLong(), engine.totalOutputFrames)

        val vocal = collector.vocalArray()
        val accomp = collector.accompArray()
        var maxIdentityErr = 0.0f
        for (i in vocal.indices) {
            assertTrue("Non-finite primed vocal at $i", vocal[i].isFinite())
            assertTrue("Non-finite primed accomp at $i", accomp[i].isFinite())
            maxIdentityErr = maxOf(maxIdentityErr, abs((vocal[i] + accomp[i]) - streamSlice[i]))
        }
        assertTrue("Primed identity err=$maxIdentityErr", maxIdentityErr < 1e-5f)
        return StageResult(vocal = vocal, accomp = accomp, metrics = metrics)
    }

    private fun synthesizeRichTestSignal(
        totalFrames: Int,
        channelCount: Int,
        sampleRateHz: Int,
    ): FloatArray {
        val out = FloatArray(totalFrames * channelCount)
        val sr = sampleRateHz.toDouble()
        for (f in 0 until totalFrames) {
            val t = f / sr
            val env = 0.65 + 0.35 * sin(2.0 * PI * 3.5 * t)
            // Harmonic vocal-like core (220/440/880/1320/2200 Hz) + accompaniment bed (110/3300 Hz).
            val vocalCore = (
                0.22 * sin(2.0 * PI * 220.0 * t) +
                    0.18 * sin(2.0 * PI * 440.0 * t) +
                    0.12 * sin(2.0 * PI * 880.0 * t) +
                    0.08 * sin(2.0 * PI * 1_320.0 * t) +
                    0.05 * sin(2.0 * PI * 2_200.0 * t)
                ) * env
            val base = f * channelCount
            for (c in 0 until channelCount) {
                val chTone = 0.12 * sin(2.0 * PI * (60.0 + c * 75.0) * t)
                out[base + c] = (vocalCore * (0.85 - 0.03 * (c % 5)) + chTone).toFloat()
            }
        }
        return out
    }

    private fun rms(x: FloatArray): Double {
        var sum = 0.0
        for (v in x) sum += v.toDouble() * v.toDouble()
        return sqrt(sum / maxOf(1, x.size))
    }

    companion object {
        private const val TAG = "CausalSepDeviceTest"
    }
}