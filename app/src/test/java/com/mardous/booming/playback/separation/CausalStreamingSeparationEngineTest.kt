package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.BlockProcessMetrics
import com.mardous.booming.core.model.separation.EngineFormatFailureReason
import com.mardous.booming.core.model.separation.PcmEncoding
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.SeparationAudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

class CausalStreamingSeparationEngineTest {

    private enum class FakeMode {
        HALF_VOCAL,
        FULL_VOCAL,
        LOW_BAND_VOCAL,
    }

    /**
     * Deterministic in-memory fake [SourceSeparationInferenceSession] exercising multi-slot
     * isolation, frequency-selective resampled residual separation, per-slot NaN injection, and mid-block
     * cancellation hooks without native LiteRT dependencies.
     */
    private class FakeInferenceSession(
        var mode: FakeMode = FakeMode.HALF_VOCAL,
    ) : SourceSeparationInferenceSession {
        override val backendId: RuntimeBackendId = RuntimeBackendId.PLAY_SERVICES_CPU
        override val actualCpuThreads: Int = 4

        var activePairCount: Int = 1
            private set
        val configurePairCountHistory = ArrayList<Int>()
        val resetPairCacheCalls = ArrayList<Int>()
        var resetCachesCount: Int = 0
            private set
        var totalRunPairCalls: Int = 0
            private set
        var closed: Boolean = false
            private set

        private val perPairCallCount = IntArray(24)
        var injectNonFinitePair: Int = -1
        var injectNonFiniteCallIndex: Int = -1
        var injectNonFiniteValue: Float = Float.NaN
        var onBeforeRunPair: ((pairIndex: Int, packedInput: FloatArray) -> Unit)? = null

        override fun configurePairCount(pairCount: Int) {
            activePairCount = pairCount
            configurePairCountHistory.add(pairCount)
        }

        override fun runPair(
            pairIndex: Int,
            packedInput: FloatArray,
            envInput: FloatArray,
            vocalOutput: FloatArray,
        ) {
            require(pairIndex in 0 until activePairCount) {
                "pairIndex $pairIndex out of configured activePairCount=$activePairCount"
            }
            onBeforeRunPair?.invoke(pairIndex, packedInput)
            val callIdx = perPairCallCount[pairIndex]++
            totalRunPairCalls++

            if (pairIndex == injectNonFinitePair && callIdx == injectNonFiniteCallIndex) {
                packedInput.copyInto(vocalOutput, 0, 0, vocalOutput.size)
                vocalOutput[1234] = injectNonFiniteValue
                return
            }

            when (mode) {
                FakeMode.HALF_VOCAL -> {
                    for (i in vocalOutput.indices) {
                        vocalOutput[i] = packedInput[i] * 0.5f
                    }
                }
                FakeMode.FULL_VOCAL -> {
                    System.arraycopy(packedInput, 0, vocalOutput, 0, vocalOutput.size)
                }
                FakeMode.LOW_BAND_VOCAL -> {
                    // Keep bins [0, 200) (< ~4.3 kHz at 44.1 kHz) as vocal; zero higher bins.
                    val frames = CausalStreamingSeparationEngine.FRAMES_PER_BLOCK
                    val bins = CausalBand5FrontEnd.BINS
                    val cutoffBin = 200
                    for (t in 0 until frames) {
                        val frameBase = t * bins * 4
                        val copyFloats = cutoffBin * 4
                        System.arraycopy(packedInput, frameBase, vocalOutput, frameBase, copyFloats)
                        vocalOutput.fill(0.0f, frameBase + copyFloats, frameBase + bins * 4)
                    }
                }
            }
        }

        override fun resetPairCache(pairIndex: Int) {
            resetPairCacheCalls.add(pairIndex)
        }

        override fun resetCaches() {
            resetCachesCount++
            perPairCallCount.fill(0)
        }

        override fun close() {
            closed = true
        }
    }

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
            for (c in chunks) {
                System.arraycopy(c, 0, out, pos, c.size)
                pos += c.size
            }
            return out
        }
    }

    @Test
    fun `all 1 to 24ch layouts and Vorbis Opus mappings preserve exact identity and LFE bypass`() {
        data class LayoutCase(
            val label: String,
            val channelCount: Int,
            val channelMask: Int,
            val mapping: IntArray?,
            val expectedBypassPhys: IntArray,
        )

        val cases = listOf(
            LayoutCase("1.0 Mono", 1, ChannelPairPlan.LAYOUT_MONO, null, intArrayOf()),
            LayoutCase("2.0 Stereo", 2, ChannelPairPlan.LAYOUT_STEREO, null, intArrayOf()),
            LayoutCase("2.1 (LFE)", 3, ChannelPairPlan.LAYOUT_2POINT1, null, intArrayOf(2)),
            LayoutCase("3.0 (FC)", 3, ChannelPairPlan.LAYOUT_3POINT0, null, intArrayOf()),
            LayoutCase("4.0 Quad", 4, ChannelPairPlan.LAYOUT_QUAD, null, intArrayOf()),
            LayoutCase("4.0 Surround", 4, ChannelPairPlan.LAYOUT_SURROUND, null, intArrayOf()),
            LayoutCase("3.1", 4, ChannelPairPlan.LAYOUT_3POINT1, null, intArrayOf(3)),
            LayoutCase("5.0", 5, ChannelPairPlan.LAYOUT_5POINT0, null, intArrayOf()),
            LayoutCase("5.1 SMPTE", 6, ChannelPairPlan.LAYOUT_5POINT1, null, intArrayOf(3)),
            // Vorbis/Opus 5.1 physical order: [FL, FC, FR, BL, BR, LFE] -> LFE lives at physical slot 5.
            LayoutCase("5.1 Vorbis/Opus", 6, SeparationAudioFormat.NO_CHANNEL_MASK, intArrayOf(0, 2, 1, 5, 3, 4), intArrayOf(5)),
            LayoutCase("6.1 back", 7, ChannelPairPlan.LAYOUT_6POINT1_BACK, null, intArrayOf(3)),
            // Vorbis/Opus 6.1(side) physical order -> LFE lives at physical slot 6.
            LayoutCase("6.1 side Vorbis/Opus", 7, SeparationAudioFormat.NO_CHANNEL_MASK, intArrayOf(0, 2, 1, 6, 5, 3, 4), intArrayOf(6)),
            LayoutCase("7.1 SMPTE", 8, ChannelPairPlan.LAYOUT_7POINT1, null, intArrayOf(3)),
            // Vorbis/Opus 7.1 physical order -> LFE lives at physical slot 7.
            LayoutCase("7.1 Vorbis/Opus", 8, SeparationAudioFormat.NO_CHANNEL_MASK, intArrayOf(0, 2, 1, 7, 5, 6, 3, 4), intArrayOf(7)),
            LayoutCase("5.1.2", 8, ChannelPairPlan.LAYOUT_5POINT1POINT2, null, intArrayOf(3)),
            LayoutCase("5.1.4", 10, ChannelPairPlan.LAYOUT_5POINT1POINT4, null, intArrayOf(3)),
            LayoutCase("7.1.4 Atmos", 12, ChannelPairPlan.LAYOUT_7POINT1POINT4, null, intArrayOf(3)),
            // 22.2 (24ch): LFE (bit 5 -> slot 3) and LFE2 (bit 25 -> slot 21).
            LayoutCase("22.2 (24ch)", 24, ChannelPairPlan.LAYOUT_22POINT2, null, intArrayOf(3, 23)),
        )

        val session = FakeInferenceSession(mode = FakeMode.HALF_VOCAL)
        val engine = CausalStreamingSeparationEngine(session)
        val totalFrames = 6_000

        for (tc in cases) {
            val format = SeparationAudioFormat(
                sampleRateHz = 44_100,
                channelCount = tc.channelCount,
                encoding = PcmEncoding.PCM_FLOAT,
                channelMask = tc.channelMask,
                outputChannelMapping = tc.mapping,
            )
            val result = engine.reconfigure(format)
            assertTrue("${tc.label}: expected Supported", result is AudioFormatValidationResult.Supported)
            val plan = (result as AudioFormatValidationResult.Supported).plan
            assertEquals(
                "${tc.label}: unexpected bypass physical slots",
                tc.expectedBypassPhys.toList(),
                plan.bypassChannels.toList(),
            )

            // Distinct sine frequency per physical channel so any misrouting immediately shows up.
            val input = FloatArray(totalFrames * tc.channelCount)
            for (f in 0 until totalFrames) {
                val base = f * tc.channelCount
                for (c in 0 until tc.channelCount) {
                    val freq = 80.0 + c * 95.0
                    input[base + c] = (0.35 * sin(2.0 * PI * freq * f / 44_100.0)).toFloat()
                }
            }

            val collector = StemCollector(tc.channelCount)
            // Feed in awkward non-block-aligned chunks (777 frames) + drainEos().
            var offset = 0
            while (offset < totalFrames) {
                val chunk = minOf(777, totalFrames - offset)
                assertTrue(engine.process(input, chunk, inputOffsetFrames = offset, onOutput = collector))
                offset += chunk
            }
            assertTrue(engine.drainEos(onOutput = collector))

            assertEquals("${tc.label}: totalOutputFrames mismatch", totalFrames.toLong(), engine.totalOutputFrames)
            assertEquals("${tc.label}: collector frames mismatch", totalFrames, collector.totalFrames)

            val vocal = collector.vocalArray()
            val accomp = collector.accompArray()
            val bypassSet = tc.expectedBypassPhys.toSet()

            var maxIdentityErr = 0.0f
            var maxBypassVocal = 0.0f
            var maxBypassAccompErr = 0.0f
            for (f in 0 until totalFrames) {
                val base = f * tc.channelCount
                for (c in 0 until tc.channelCount) {
                    val v = vocal[base + c]
                    val a = accomp[base + c]
                    val orig = input[base + c]
                    val err = abs((v + a) - orig)
                    if (err > maxIdentityErr) maxIdentityErr = err
                    if (c in bypassSet) {
                        if (abs(v) > maxBypassVocal) maxBypassVocal = abs(v)
                        val bErr = abs(a - orig)
                        if (bErr > maxBypassAccompErr) maxBypassAccompErr = bErr
                    }
                }
            }
            assertTrue("${tc.label}: identity err=$maxIdentityErr", maxIdentityErr < 1e-5f)
            assertEquals("${tc.label}: LFE/LFE2 vocal must stay strictly 0", 0.0f, maxBypassVocal, 0.0f)
            assertEquals("${tc.label}: LFE/LFE2 accomp must be bit-exact 0-offset aligned", 0.0f, maxBypassAccompErr, 0.0f)
        }
        engine.close()
    }

    @Test
    fun `resampled residual path preserves 96 kHz ultrasonics phase alignment and exact frame count`() {
        val session = FakeInferenceSession(mode = FakeMode.LOW_BAND_VOCAL)
        val engine = CausalStreamingSeparationEngine(session)

        // 1. 96 kHz 5.1 stream with 1 kHz vocal-band tone + 24 kHz ultrasonic tone on main channels,
        //    and 60 Hz bass on LFE (slot 3).
        val rate = 96_000
        val ch = 6
        val n = 24_000 // 250 ms at 96 kHz
        val format96k = SeparationAudioFormat(
            sampleRateHz = rate,
            channelCount = ch,
            encoding = PcmEncoding.PCM_24BIT,
            channelMask = ChannelPairPlan.LAYOUT_5POINT1,
        )
        assertTrue(engine.reconfigure(format96k) is AudioFormatValidationResult.Supported)

        val input = FloatArray(n * ch)
        val pure1k = FloatArray(n)
        val pure24k = FloatArray(n)
        for (f in 0 until n) {
            val s1k = (0.30 * sin(2.0 * PI * 1_000.0 * f / rate)).toFloat()
            val s24k = (0.25 * sin(2.0 * PI * 24_000.0 * f / rate)).toFloat()
            val lfe = (0.40 * sin(2.0 * PI * 60.0 * f / rate)).toFloat()
            pure1k[f] = s1k
            pure24k[f] = s24k
            val base = f * ch
            input[base + 0] = s1k + s24k // FL
            input[base + 1] = s1k + s24k // FR
            input[base + 2] = s1k + s24k // FC (mono slot)
            input[base + 3] = lfe        // LFE (bypass)
            input[base + 4] = s24k       // BL (ultrasonic only)
            input[base + 5] = s24k       // BR (ultrasonic only)
        }

        val collector = StemCollector(ch)
        var offset = 0
        while (offset < n) {
            val chunk = minOf(1_920, n - offset)
            assertTrue(engine.process(input, chunk, inputOffsetFrames = offset, onOutput = collector))
            offset += chunk
        }
        assertTrue(engine.drainEos(onOutput = collector))
        assertEquals(n.toLong(), engine.totalOutputFrames)

        val vocal = collector.vocalArray()
        val accomp = collector.accompArray()

        // Full-band algebraic identity vocal + accomp == dry across all 6 channels & all N frames.
        var maxIdentityErr = 0.0f
        var maxLfeVocal = 0.0f
        var maxLfeAccompErr = 0.0f
        for (f in 0 until n) {
            val base = f * ch
            for (c in 0 until ch) {
                val err = abs((vocal[base + c] + accomp[base + c]) - input[base + c])
                if (err > maxIdentityErr) maxIdentityErr = err
            }
            maxLfeVocal = maxOf(maxLfeVocal, abs(vocal[base + 3]))
            maxLfeAccompErr = maxOf(maxLfeAccompErr, abs(accomp[base + 3] - input[base + 3]))
        }
        assertTrue("Resampled residual identity err=$maxIdentityErr", maxIdentityErr < 1e-5f)
        assertEquals("LFE vocal must be 0 in resampled residual path", 0.0f, maxLfeVocal, 0.0f)
        assertEquals("LFE accomp must be bit-exact in resampled residual path", 0.0f, maxLfeAccompErr, 0.0f)

        // Check interior [4096 .. n - 4096) for phase-aligned 1 kHz extraction and 24 kHz ultrasonic retention.
        val start = 4_096
        val end = n - 4_096
        val flVocal = FloatArray(end - start) { i -> vocal[(start + i) * ch + 0] }
        val fcVocal = FloatArray(end - start) { i -> vocal[(start + i) * ch + 2] }
        val flAccomp = FloatArray(end - start) { i -> accomp[(start + i) * ch + 0] }
        val blAccomp = FloatArray(end - start) { i -> accomp[(start + i) * ch + 4] }
        val blVocal = FloatArray(end - start) { i -> vocal[(start + i) * ch + 4] }
        val ref1k = pure1k.copyOfRange(start, end)
        val ref24k = pure24k.copyOfRange(start, end)

        val snrFl1k = snrDb(flVocal, ref1k)
        val snrFc1k = snrDb(fcVocal, ref1k)
        val snrFl24k = snrDb(flAccomp, ref24k)
        val snrBl24k = snrDb(blAccomp, ref24k)
        val blVocalRms = rms(blVocal)

        assertTrue("FL 1 kHz phase-aligned SNR too low: $snrFl1k dB", snrFl1k > 40.0)
        assertTrue("FC mono 1 kHz phase-aligned SNR too low: $snrFc1k dB", snrFc1k > 40.0)
        assertTrue("FL 24 kHz ultrasonic retention SNR too low: $snrFl24k dB", snrFl24k > 38.0)
        assertTrue("BL pure 24 kHz ultrasonic retention SNR too low: $snrBl24k dB", snrBl24k > 55.0)
        assertTrue("BL ultrasonic leaked into vocal: rms=$blVocalRms", blVocalRms < 1e-3)

        // 2. Exact frame conservation across awkward lengths and all edge rates (16k, 44.1k, 48k, 96k, 192k).
        val rates = intArrayOf(16_000, 44_100, 48_000, 96_000, 192_000)
        val lengths = intArrayOf(0, 1, 10, 1_500, 2_560, 3_000, 4_096, 7_777)
        for (sr in rates) {
            assertTrue(
                engine.reconfigure(SeparationAudioFormat(sr, 2, PcmEncoding.PCM_FLOAT))
                    is AudioFormatValidationResult.Supported
            )
            for (len in lengths) {
                engine.reset()
                val buf = FloatArray(len * 2) { i -> (0.2 * sin(0.05 * i)).toFloat() }
                val col = StemCollector(2)
                assertTrue(engine.process(buf, len, onOutput = col))
                assertTrue(engine.drainEos(onOutput = col))
                // Second drainEos() must be an idempotent no-op.
                assertTrue(engine.drainEos(onOutput = col))
                assertEquals("rate=$sr len=$len frame conservation failed", len.toLong(), engine.totalOutputFrames)
                assertEquals("rate=$sr len=$len collector count failed", len, col.totalFrames)
            }
        }
        engine.close()
    }

    @Test
    fun `non-silent start and end have zero clipping across 44_1 kHz and 48 kHz`() {
        val session = FakeInferenceSession(mode = FakeMode.FULL_VOCAL)
        val engine = CausalStreamingSeparationEngine(session)
        val lengths = intArrayOf(500, 2_560, 3_000, 4_096, 7_000, 9_000)

        for (sr in intArrayOf(44_100, 48_000)) {
            assertTrue(
                engine.reconfigure(SeparationAudioFormat(sr, 2, PcmEncoding.PCM_16BIT))
                    is AudioFormatValidationResult.Supported
            )
            val maxAllowedPeak = if (sr == 44_100) 1.05f else 1.25f

            for (len in lengths) {
                engine.reset()
                // Hard-cut full-scale cosine (starts at +0.9f, ends abruptly without fade-out).
                val input = FloatArray(len * 2)
                for (f in 0 until len) {
                    val s = (0.9 * cos(2.0 * PI * 440.0 * f / sr)).toFloat()
                    input[f * 2] = s
                    input[f * 2 + 1] = -s
                }
                val col = StemCollector(2)
                assertTrue(engine.process(input, len, onOutput = col))
                assertTrue(engine.drainEos(onOutput = col))
                assertEquals(len, col.totalFrames)

                val vocal = col.vocalArray()
                val accomp = col.accompArray()
                var maxAbs = 0.0f
                for (i in vocal.indices) {
                    assertTrue("Non-finite vocal at sr=$sr len=$len i=$i", vocal[i].isFinite())
                    assertTrue("Non-finite accomp at sr=$sr len=$len i=$i", accomp[i].isFinite())
                    maxAbs = maxOf(maxAbs, abs(vocal[i]), abs(accomp[i]))
                }
                assertTrue(
                    "Clipping / tail pop at sr=$sr len=$len: maxAbs=$maxAbs > $maxAllowedPeak",
                    maxAbs <= maxAllowedPeak,
                )
            }
        }
        engine.close()
    }

    @Test
    fun `primeHistory warms AGC and STFT context while preserving exact 0-offset alignment`() {
        val session = FakeInferenceSession(mode = FakeMode.FULL_VOCAL)
        val engine = CausalStreamingSeparationEngine(session)

        // 1. 44.1 kHz verification: continuous -6 dBFS 440 Hz cosine split into 1536 history + 8192 stream.
        val histLen = CausalStreamingSeparationEngine.WOLA_DELAY_SAMPLES
        val streamLen = 8_192
        val fullSignal = FloatArray((histLen + streamLen) * 2)
        for (f in 0 until histLen + streamLen) {
            val s = (0.5 * cos(2.0 * PI * 440.0 * (f - histLen) / 44_100.0)).toFloat()
            fullSignal[f * 2] = s
            fullSignal[f * 2 + 1] = s
        }
        val streamSlice = fullSignal.copyOfRange(histLen * 2, (histLen + streamLen) * 2)

        assertTrue(
            engine.reconfigure(SeparationAudioFormat(44_100, 2, PcmEncoding.PCM_FLOAT))
                is AudioFormatValidationResult.Supported
        )

        // Cold run (no primeHistory): capture Block 0 Frame 0 spectrum.
        var coldFrame0Packed: FloatArray? = null
        session.onBeforeRunPair = { _, packed ->
            if (coldFrame0Packed == null) {
                coldFrame0Packed = packed.copyOf(CausalBand5FrontEnd.BINS * 4)
            }
        }
        val coldCol = StemCollector(2)
        assertTrue(engine.process(streamSlice, streamLen, onOutput = coldCol))
        assertTrue(engine.drainEos(onOutput = coldCol))

        // Primed run: call primeHistory with real past 1536 frames before feeding streamSlice.
        engine.reset()
        assertEquals(0.0, engine.pairSlotForTest(0).currentAgcGainDb(), 1e-6)
        engine.primeHistory(fullSignal, histLen)
        // Must not emit frames or shift counters, and AGC should have already attenuated from 0 dB toward -14 dB.
        assertEquals(0L, engine.totalInputFrames)
        assertEquals(0L, engine.totalOutputFrames)
        val primedAgcDb = engine.pairSlotForTest(0).currentAgcGainDb()
        assertTrue("Expected AGC to settle negative on history, got $primedAgcDb dB", primedAgcDb < -1.5)

        var primedFrame0Packed: FloatArray? = null
        session.onBeforeRunPair = { _, packed ->
            if (primedFrame0Packed == null) {
                primedFrame0Packed = packed.copyOf(CausalBand5FrontEnd.BINS * 4)
            }
        }
        val primedCol = StemCollector(2)
        assertTrue(engine.process(streamSlice, streamLen, onOutput = primedCol))
        assertTrue(engine.drainEos(onOutput = primedCol))

        assertEquals(streamLen, primedCol.totalFrames)
        // Output must stay strictly 0-offset aligned to streamSlice (NOT shifted by 1536).
        val primedVocal = primedCol.vocalArray()
        val openingSnr = snrDb(
            primedVocal.copyOfRange(0, histLen * 2),
            streamSlice.copyOfRange(0, histLen * 2),
        )
        assertTrue("Primed opening 1536 samples should align 1:1 with streamSlice: SNR=$openingSnr dB", openingSnr > 100.0)

        // Compare Frame 0 off-peak spectral leakage (bins >= 100, far above 440 Hz bin ~20):
        // cold start has a sharp 0 -> 0.5 step creating broadband leakage; primed start is clean.
        val coldLeak = highBinEnergy(coldFrame0Packed!!, startBin = 100)
        val primedLeak = highBinEnergy(primedFrame0Packed!!, startBin = 100)
        val leakReductionDb = 10.0 * ln((coldLeak + 1e-18) / (primedLeak + 1e-18)) / ln(10.0)
        assertTrue(
            "Expected primeHistory to suppress Frame 0 step leakage > 20 dB, got $leakReductionDb dB",
            leakReductionDb > 20.0,
        )

        // 2. Resampled residual path (48 kHz) primeHistory preserves exact 0-offset alignment and frame conservation.
        session.onBeforeRunPair = null
        assertTrue(
            engine.reconfigure(SeparationAudioFormat(48_000, 2, PcmEncoding.PCM_FLOAT))
                is AudioFormatValidationResult.Supported
        )
        val hist48k = 1_672
        val stream48kLen = 6_000
        val full48k = FloatArray((hist48k + stream48kLen) * 2) { i ->
            (0.45 * cos(2.0 * PI * 440.0 * (i / 2 - hist48k) / 48_000.0)).toFloat()
        }
        val stream48k = full48k.copyOfRange(hist48k * 2, (hist48k + stream48kLen) * 2)
        engine.primeHistory(full48k, hist48k)
        assertEquals(0L, engine.totalInputFrames)
        assertEquals(0L, engine.totalOutputFrames)
        val primedAgc48kDb = engine.pairSlotForTest(0).currentAgcGainDb()
        assertTrue("Expected 48 kHz AGC to settle negative, got $primedAgc48kDb dB", primedAgc48kDb < -1.2)

        val col48k = StemCollector(2)
        assertTrue(engine.process(stream48k, stream48kLen, onOutput = col48k))
        assertTrue(engine.drainEos(onOutput = col48k))
        assertEquals(stream48kLen, col48k.totalFrames)
        val snr48k = snrDb(
            col48k.vocalArray().copyOfRange(512 * 2, (stream48kLen - 512) * 2),
            stream48k.copyOfRange(512 * 2, (stream48kLen - 512) * 2),
        )
        assertTrue("48 kHz primed output must remain 0-offset aligned: SNR=$snr48k dB", snr48k > 50.0)
        engine.close()
    }

    @Test
    fun `input and output non-finite values self-heal per slot without poisoning next blocks`() {
        val session = FakeInferenceSession(mode = FakeMode.HALF_VOCAL)
        val engine = CausalStreamingSeparationEngine(session)

        // 5.1 SMPTE: 3 inference slots (0=(FL,FR), 1=(BL,BR), 2=FC) + LFE bypass (slot 3).
        assertTrue(
            engine.reconfigure(
                SeparationAudioFormat(44_100, 6, PcmEncoding.PCM_FLOAT, ChannelPairPlan.LAYOUT_5POINT1)
            ) is AudioFormatValidationResult.Supported
        )

        val totalFrames = 4_096 * 3
        val input = FloatArray(totalFrames * 6)
        for (f in 0 until totalFrames) {
            val base = f * 6
            for (c in 0 until 6) {
                input[base + c] = (0.3 * sin(2.0 * PI * (220.0 + c * 110.0) * f / 44_100.0)).toFloat()
            }
        }
        // Inject Samsung OEM FLAC-style NaN/Infinity into input PCM on Block 0.
        input[100 * 6 + 0] = Float.NaN
        input[200 * 6 + 3] = Float.POSITIVE_INFINITY
        input[300 * 6 + 4] = Float.NEGATIVE_INFINITY

        // Inject NaN in model output for slot 1 (BL, BR) on Block 1 (call index 1) ONLY.
        session.injectNonFinitePair = 1
        session.injectNonFiniteCallIndex = 1
        session.injectNonFiniteValue = Float.NaN

        val metricsList = ArrayList<BlockProcessMetrics>()
        val collector = StemCollector(6)
        assertTrue(
            engine.process(
                interleavedInput = input,
                frameCount = totalFrames,
                onMetrics = { metricsList.add(it) },
                onOutput = collector,
            )
        )
        assertTrue(engine.drainEos(onMetrics = { metricsList.add(it) }, onOutput = collector))
        assertEquals(totalFrames, collector.totalFrames)

        // Block 0 clean, Block 1 recovered, Block 2 & EOS clean.
        assertFalse(metricsList[0].nonFiniteRecovered)
        assertTrue(metricsList[1].nonFiniteRecovered)
        assertFalse(metricsList[2].nonFiniteRecovered)

        // Only slot 1's cache was reset (slots 0 and 2 undisturbed).
        assertEquals(listOf(1), session.resetPairCacheCalls)

        val vocal = collector.vocalArray()
        val accomp = collector.accompArray()
        for (i in vocal.indices) {
            assertTrue("Vocal contained non-finite at $i", vocal[i].isFinite())
            assertTrue("Accomp contained non-finite at $i", accomp[i].isFinite())
        }

        // During Block 1 (emitted frames [2560 .. 2560+4096)), slot 1 (BL=4, BR=5) fell back to dry (vocal==0),
        // while slot 0 (FL=0) continued separating normally.
        var block1Slot1VocalPeak = 0.0f
        var block1Slot0VocalPeak = 0.0f
        for (f in 2_560 until 2_560 + 4_096) {
            block1Slot1VocalPeak = maxOf(block1Slot1VocalPeak, abs(vocal[f * 6 + 4]), abs(vocal[f * 6 + 5]))
            block1Slot0VocalPeak = maxOf(block1Slot0VocalPeak, abs(vocal[f * 6 + 0]))
        }
        assertEquals("Faulted slot 1 must output 0 vocal on Block 1", 0.0f, block1Slot1VocalPeak, 0.0f)
        assertTrue("Healthy slot 0 must stay separated on Block 1", block1Slot0VocalPeak > 0.05f)

        // On Block 2 (emitted frames [6656 .. 6656+4096)), slot 1 must have cleanly recovered with non-zero vocal.
        var block2Slot1VocalPeak = 0.0f
        for (f in 6_656 until 6_656 + 4_096) {
            block2Slot1VocalPeak = maxOf(block2Slot1VocalPeak, abs(vocal[f * 6 + 4]))
        }
        assertTrue("Slot 1 failed to recover on Block 2: peak=$block2Slot1VocalPeak", block2Slot1VocalPeak > 0.05f)
        engine.close()
    }

    @Test
    fun `cross-slot cancellation aborts remaining pairs and reset restores bit-exact determinism`() {
        val session = FakeInferenceSession(mode = FakeMode.HALF_VOCAL)
        val engine = CausalStreamingSeparationEngine(session)

        // 7.1.4 Atmos: 6 inference slots (5 pairs + FC) + LFE.
        assertTrue(
            engine.reconfigure(
                SeparationAudioFormat(44_100, 12, PcmEncoding.PCM_FLOAT, ChannelPairPlan.LAYOUT_7POINT1POINT4)
            ) is AudioFormatValidationResult.Supported
        )

        val blockFrames = 4_096
        val input = FloatArray(blockFrames * 12) { i -> (0.25 * sin(0.013 * i)).toFloat() }
        val genBeforeCancel = engine.currentGeneration()

        // Preempt from inside pair 1 (so pairs 0 & 1 run, pairs 2..5 must NOT run).
        session.onBeforeRunPair = { pairIndex, _ ->
            if (pairIndex == 1) {
                engine.cancelPending()
            }
        }

        val cancelledCol = StemCollector(12)
        val completed = engine.process(
            interleavedInput = input,
            frameCount = blockFrames,
            expectedGeneration = genBeforeCancel,
            onOutput = cancelledCol,
        )
        assertFalse("Expected cancellation to return false", completed)
        assertEquals("Pairs 2..5 should have been skipped", 2, session.totalRunPairCalls)
        assertEquals("Cancelled block must not emit output", 0, cancelledCol.totalFrames)

        // Stale generation task arriving after cancel returns false without throwing.
        assertFalse(
            engine.process(
                interleavedInput = input,
                frameCount = blockFrames,
                expectedGeneration = genBeforeCancel,
                onOutput = cancelledCol,
            )
        )

        // After reset(), two independent runs must be bit-for-bit identical.
        session.onBeforeRunPair = null
        engine.reset()
        val run1 = StemCollector(12)
        assertTrue(engine.process(input, blockFrames, onOutput = run1))
        assertTrue(engine.drainEos(onOutput = run1))

        engine.reset()
        val run2 = StemCollector(12)
        assertTrue(engine.process(input, blockFrames, onOutput = run2))
        assertTrue(engine.drainEos(onOutput = run2))

        assertTrue(run1.vocalArray().contentEquals(run2.vocalArray()))
        assertTrue(run1.accompArray().contentEquals(run2.accompArray()))
        engine.close()
    }

    @Test
    fun `reconfigure validates format boundaries reuses session slots and closes idempotently`() {
        val session = FakeInferenceSession(mode = FakeMode.HALF_VOCAL)
        val engine = CausalStreamingSeparationEngine(session)

        // Unsupported formats return exact reasons and leave engine unconfigured.
        val lowRate = engine.reconfigure(SeparationAudioFormat(8_000, 2, PcmEncoding.PCM_16BIT))
        assertEquals(
            EngineFormatFailureReason.UNSUPPORTED_SAMPLE_RATE,
            (lowRate as AudioFormatValidationResult.Unsupported).reason,
        )
        assertFalse(engine.isConfigured)

        val tooManyCh = engine.reconfigure(SeparationAudioFormat(44_100, 25, PcmEncoding.PCM_16BIT))
        assertEquals(
            EngineFormatFailureReason.UNSUPPORTED_CHANNEL_COUNT,
            (tooManyCh as AudioFormatValidationResult.Unsupported).reason,
        )

        val badMap = engine.reconfigure(
            SeparationAudioFormat(44_100, 2, PcmEncoding.PCM_16BIT, outputChannelMapping = intArrayOf(0, 0))
        )
        assertEquals(
            EngineFormatFailureReason.INVALID_CHANNEL_MAPPING,
            (badMap as AudioFormatValidationResult.Unsupported).reason,
        )

        // Dynamic switches reuse single session while scaling pair count 1 -> 3 -> 6 -> 1 -> 1.
        assertTrue(engine.reconfigure(SeparationAudioFormat(44_100, 2, PcmEncoding.PCM_16BIT)) is AudioFormatValidationResult.Supported)
        assertTrue(engine.reconfigure(SeparationAudioFormat(48_000, 6, PcmEncoding.PCM_16BIT, ChannelPairPlan.LAYOUT_5POINT1)) is AudioFormatValidationResult.Supported)
        assertTrue(engine.reconfigure(SeparationAudioFormat(48_000, 12, PcmEncoding.PCM_FLOAT, ChannelPairPlan.LAYOUT_7POINT1POINT4)) is AudioFormatValidationResult.Supported)
        assertTrue(engine.reconfigure(SeparationAudioFormat(48_000, 2, PcmEncoding.PCM_FLOAT)) is AudioFormatValidationResult.Supported)
        assertTrue(engine.reconfigure(SeparationAudioFormat(44_100, 2, PcmEncoding.PCM_16BIT)) is AudioFormatValidationResult.Supported)

        assertEquals(listOf(1, 3, 6, 1, 1), session.configurePairCountHistory)
        assertEquals(5, session.resetCachesCount)

        engine.close()
        engine.close() // Idempotent
        assertTrue(session.closed)
        assertFalse(engine.isConfigured)
    }

    @Test
    fun `block metrics scale budget by playbackSpeed and report accurate RTF`() {
        var fakeClockNs = 1_000_000_000L
        val session = FakeInferenceSession(mode = FakeMode.HALF_VOCAL)
        session.onBeforeRunPair = { _, _ ->
            // Simulate 30 ms compute per block.
            fakeClockNs += 30_000_000L
        }
        val engine = CausalStreamingSeparationEngine(
            session = session,
            nanoTimeProvider = { fakeClockNs },
        )
        assertTrue(
            engine.reconfigure(SeparationAudioFormat(44_100, 2, PcmEncoding.PCM_FLOAT))
                is AudioFormatValidationResult.Supported
        )

        val block = FloatArray(4_096 * 2) { 0.1f }
        val metrics = ArrayList<BlockProcessMetrics>()
        val noop = StemOutputConsumer { _, _, _ -> }

        // At 1.0x speed: budget ≈ 92.88 ms, elapsed = 30 ms -> not over budget.
        assertTrue(engine.process(block, 4_096, playbackSpeed = 1.0f, onMetrics = { metrics.add(it) }, onOutput = noop))
        // At 4.0x speed: budget ≈ 23.22 ms, elapsed = 30 ms -> over budget (rtf > 1.0).
        assertTrue(engine.process(block, 4_096, playbackSpeed = 4.0f, onMetrics = { metrics.add(it) }, onOutput = noop))

        assertEquals(2, metrics.size)
        assertEquals(30.0, metrics[0].elapsedMs, 1e-6)
        assertEquals(CausalStreamingSeparationEngine.BASE_BLOCK_BUDGET_MS, metrics[0].budgetMs, 1e-6)
        assertFalse(metrics[0].isOverBudget)
        assertEquals(1, metrics[0].pairCount)

        assertEquals(30.0, metrics[1].elapsedMs, 1e-6)
        assertEquals(CausalStreamingSeparationEngine.BASE_BLOCK_BUDGET_MS / 4.0, metrics[1].budgetMs, 1e-6)
        assertTrue(metrics[1].isOverBudget)
        assertTrue(metrics[1].rtf > 1.2)
        engine.close()
    }

    private companion object {
        fun snrDb(est: FloatArray, ref: FloatArray): Double {
            var sig = 0.0
            var err = 0.0
            for (i in ref.indices) {
                val r = ref[i].toDouble()
                val d = est[i].toDouble() - r
                sig += r * r
                err += d * d
            }
            return 10.0 * ln((sig + 1e-18) / (err + 1e-18)) / ln(10.0)
        }

        fun rms(x: FloatArray): Double {
            var sum = 0.0
            for (v in x) sum += v.toDouble() * v.toDouble()
            return sqrt(sum / x.size)
        }

        fun highBinEnergy(framePacked: FloatArray, startBin: Int): Double {
            var e = 0.0
            for (b in startBin until CausalBand5FrontEnd.BINS) {
                val o = b * 4
                val lr = framePacked[o].toDouble()
                val li = framePacked[o + 1].toDouble()
                val rr = framePacked[o + 2].toDouble()
                val ri = framePacked[o + 3].toDouble()
                e += lr * lr + li * li + rr * rr + ri * ri
            }
            return e
        }
    }
}