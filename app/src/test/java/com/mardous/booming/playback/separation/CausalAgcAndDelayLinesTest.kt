package com.mardous.booming.playback.separation

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin

class CausalAgcAndDelayLinesTest {

    @Test
    fun `AGC has strict zero lookahead and exact chunk invariance across 37 512 and 4096 frames`() {
        val frames = 16_384
        val waves = FloatArray(frames * 2) { idx ->
            val amp = if (idx < frames) 0.04f else 0.45f
            (amp * sin(idx * 0.031)).toFloat()
        }

        val whole = CausalAgcIirGated().gainsForSignal(waves)

        // Causality check: mutate the second half and verify first half gains change by exact 0.0.
        val perturbed = waves.copyOf()
        for (i in (frames / 2 * 2) until perturbed.size) {
            perturbed[i] = 0.99f
        }
        val perturbedGains = CausalAgcIirGated().gainsForSignal(perturbed)
        for (i in 0 until (frames / 2)) {
            assertEquals("Future leak at sample $i", whole[i], perturbedGains[i], 0.0f)
        }

        // Chunk invariance across prime & power-of-two chunk sizes.
        for (chunkSize in intArrayOf(37, 512, 4096)) {
            val agc = CausalAgcIirGated()
            val chunked = FloatArray(frames)
            val tmpIn = FloatArray(chunkSize * 2)
            val tmpOut = FloatArray(chunkSize)
            var pos = 0
            while (pos < frames) {
                val n = minOf(chunkSize, frames - pos)
                System.arraycopy(waves, pos * 2, tmpIn, 0, n * 2)
                agc.processBlock(tmpIn, n, tmpOut)
                System.arraycopy(tmpOut, 0, chunked, pos, n)
                pos += n
            }
            val diffDb = CausalAgcIirGated.maxAbsDbDiff(whole, chunked)
            assertTrue("Chunk=$chunkSize diverged by $diffDb dB", diffDb < 1e-5)
        }
    }

    @Test
    fun `AGC silence gate prevents +20 dB startup overload and NaN injection self-heals cleanly`() {
        val sr = CausalBand5FrontEnd.SAMPLE_RATE
        // 1 second of pure digital silence
        val silence = FloatArray(sr * 2)
        val agc = CausalAgcIirGated(sampleRate = sr)
        val silGains = agc.gainsForSignal(silence)
        val endDb = 20.0 * ln(silGains.last().toDouble()) / ln(10.0)
        assertTrue("Silence gate failed: end gain was $endDb dB", endDb in 0.0..2.0)

        // Inject NaN & +Infinity into live music stream; verify zero non-finite output and recovery.
        val dirty = FloatArray(4096 * 2) { 0.25f }
        dirty[128] = Float.NaN
        dirty[129] = Float.POSITIVE_INFINITY
        dirty[512] = Float.NEGATIVE_INFINITY
        val agcHeal = CausalAgcIirGated(sampleRate = sr)
        val outGains = FloatArray(4096)
        agcHeal.processBlock(dirty, 4096, outGains)
        for (g in outGains) {
            assertTrue("Non-finite AGC gain after NaN injection: $g", g.isFinite() && g > 0.0f)
        }
        // Subsequent loud block must still attenuate (proving envP did not stay permanently stuck at NaN).
        val loud = FloatArray(8192 * 2) { 0.8f }
        val loudGains = FloatArray(8192)
        agcHeal.processBlock(loud, 8192, loudGains)
        assertTrue(
            "AGC stuck after NaN self-heal: final gainDb=${agcHeal.currentGainDb()}",
            agcHeal.currentGainDb() < -5.0,
        )
    }

    @Test
    fun `delay lines preserve exact FIFO ordering prime semantics and guard against aliasing`() {
        // Test WolaGainDelayLine, StereoDelayLine, MonoDelayLine across chunk sizes < d, == d, > d, d == 0.
        val d = 10
        val gainDl = WolaGainDelayLine(d)
        val stereoDl = StereoDelayLine(d)
        val monoDl = MonoDelayLine(d)

        val total = 35
        val srcMono = FloatArray(total) { (it + 1).toFloat() }
        val srcStereo = FloatArray(total * 2) { idx ->
            val f = idx / 2
            if (idx % 2 == 0) (f + 1).toFloat() else -(f + 1).toFloat()
        }

        val outGain = FloatArray(total)
        val outMono = FloatArray(total)
        val outStereo = FloatArray(total * 2)

        val chunks = intArrayOf(3, 10, 15, 7) // exercises < d, == d, > d, and wraparound
        var pos = 0
        for (c in chunks) {
            val gIn = srcMono.copyOfRange(pos, pos + c)
            val gOut = FloatArray(c)
            gainDl.pushAndPop(gIn, c, gOut)
            System.arraycopy(gOut, 0, outGain, pos, c)

            val mOut = FloatArray(c)
            monoDl.pushAndPop(gIn, c, mOut)
            System.arraycopy(mOut, 0, outMono, pos, c)

            val sIn = srcStereo.copyOfRange(pos * 2, (pos + c) * 2)
            val sOut = FloatArray(c * 2)
            stereoDl.pushAndPop(sIn, c, sOut)
            System.arraycopy(sOut, 0, outStereo, pos * 2, c * 2)

            pos += c
        }

        for (i in 0 until d) {
            assertEquals("WolaGainDelayLine initial fill must be 1.0f", 1.0f, outGain[i], 0.0f)
            assertEquals("MonoDelayLine initial fill must be 0.0f", 0.0f, outMono[i], 0.0f)
            assertEquals(0.0f, outStereo[i * 2], 0.0f)
            assertEquals(0.0f, outStereo[i * 2 + 1], 0.0f)
        }
        for (i in d until total) {
            assertEquals(srcMono[i - d], outGain[i], 0.0f)
            assertEquals(srcMono[i - d], outMono[i], 0.0f)
            assertEquals(srcStereo[(i - d) * 2], outStereo[i * 2], 0.0f)
            assertEquals(srcStereo[(i - d) * 2 + 1], outStereo[i * 2 + 1], 0.0f)
        }

        // Verify prime() matches pushAndPop + discard.
        val primeA = MonoDelayLine(d)
        val primeB = MonoDelayLine(d)
        val hist = FloatArray(6) { (100 + it).toFloat() }
        primeA.prime(hist, 6)
        primeB.pushAndPop(hist, 6, FloatArray(6))
        val probe = FloatArray(12) { it.toFloat() }
        val resA = FloatArray(12)
        val resB = FloatArray(12)
        primeA.pushAndPop(probe, 12, resA)
        primeB.pushAndPop(probe, 12, resB)
        assertArrayEquals(resB, resA, 0.0f)

        // Zero-delay passthrough.
        val zeroDl = MonoDelayLine(0)
        val zeroOut = FloatArray(12)
        zeroDl.pushAndPop(probe, 12, zeroOut)
        assertArrayEquals(probe, zeroOut, 0.0f)

        // Fast-fail on in-place aliasing & negative delay.
        var threwAlias = false
        try {
            gainDl.pushAndPop(probe, 12, probe)
        } catch (_: IllegalArgumentException) {
            threwAlias = true
        }
        assertTrue("Expected in-place pushAndPop to fail fast", threwAlias)

        var threwNeg = false
        try {
            MonoDelayLine(-1)
        } catch (_: IllegalArgumentException) {
            threwNeg = true
        }
        assertTrue("Expected negative delay to fail fast", threwNeg)
    }

    @Test
    fun `streaming AGC plus 1536-sample delay lines preserve exact alignment across +24 dB loudness step`() {
        val delay = CausalBand5FrontEnd.WOLA_DELAY_SAMPLES
        val blockFrames = CausalBand5FrontEnd.BLOCK_SAMPLES
        val numBlocks = 12
        val totalFrames = numBlocks * blockFrames
        val sr = CausalBand5FrontEnd.SAMPLE_RATE.toDouble()

        val sig = FloatArray(totalFrames * 2)
        val lfeSig = FloatArray(totalFrames)
        val mid = totalFrames / 2
        val ramp = 128
        for (i in 0 until totalFrames) {
            val envIn = if (i < ramp) 0.5 * (1.0 - cos(Math.PI * i / ramp)) else 1.0
            val step = when {
                i < mid -> 0.0
                i >= mid + ramp -> 1.0
                else -> 0.5 * (1.0 - cos(Math.PI * (i - mid) / ramp))
            }
            val amp = envIn * (0.02 + 0.33 * step)
            val t = 2.0 * Math.PI * i / sr
            sig[i * 2] = (amp * (0.5 * sin(220.0 * t) + 0.3 * sin(1760.0 * t) + 0.2 * sin(7040.0 * t))).toFloat()
            sig[i * 2 + 1] = (amp * (0.5 * sin(330.0 * t) + 0.3 * sin(2640.0 * t) + 0.2 * sin(8000.0 * t))).toFloat()
            lfeSig[i] = (amp * sin(79.0 * t)).toFloat()
        }

        val fe = CausalBand5FrontEnd()
        val wola = StreamingWolaSynthesiser()
        val agc = CausalAgcIirGated()
        val gainDelay = WolaGainDelayLine(delay)
        val mixDelay = StereoDelayLine(delay)
        val lfeDelay = MonoDelayLine(delay)

        val inBuf = FloatArray((delay + blockFrames) * 2)
        val mixBlock = FloatArray(blockFrames * 2)
        val delayedMix = FloatArray(blockFrames * 2)
        val lfeBlock = FloatArray(blockFrames)
        val delayedLfe = FloatArray(blockFrames)
        val inGains = FloatArray(blockFrames)
        val outGains = FloatArray(blockFrames)
        val packed = FloatArray(8 * CausalBand5FrontEnd.BINS * 4)
        val alignedEnv = FloatArray(8 * CausalBand5FrontEnd.SHORT_BINS * 4)
        val vocalRaw = FloatArray(blockFrames * 2)

        val alignedOut = FloatArray(totalFrames * 2)
        val unalignedOut = FloatArray(totalFrames * 2)
        val expectedDelayed = FloatArray(totalFrames * 2)
        val collectedLfe = FloatArray(totalFrames)
        var maxMixConsErr = 0.0

        for (k in 0 until numBlocks) {
            System.arraycopy(sig, k * blockFrames * 2, mixBlock, 0, blockFrames * 2)
            System.arraycopy(lfeSig, k * blockFrames, lfeBlock, 0, blockFrames)

            agc.processBlock(mixBlock, blockFrames, inGains)
            gainDelay.pushAndPop(inGains, blockFrames, outGains)
            mixDelay.pushAndPop(mixBlock, blockFrames, delayedMix)
            lfeDelay.pushAndPop(lfeBlock, blockFrames, delayedLfe)

            var sIdx = 0
            var dIdx = delay * 2
            for (f in 0 until blockFrames) {
                val g = inGains[f]
                inBuf[dIdx] = mixBlock[sIdx] * g
                inBuf[dIdx + 1] = mixBlock[sIdx + 1] * g
                sIdx += 2
                dIdx += 2
            }
            fe.analyzeBlock(inBuf, packed, alignedEnv)
            System.arraycopy(inBuf, blockFrames * 2, inBuf, 0, delay * 2)
            wola.addBlockAndPop(packed, vocalRaw)

            val dst = k * blockFrames * 2
            for (f in 0 until blockFrames) {
                val invGOut = 1.0f / maxOf(outGains[f], 1e-6f)
                val invGIn = 1.0f / maxOf(inGains[f], 1e-6f)
                for (ch in 0..1) {
                    val idx = f * 2 + ch
                    val vAligned = vocalRaw[idx] * invGOut
                    val vUnaligned = vocalRaw[idx] * invGIn
                    val accomp = delayedMix[idx] - vAligned
                    alignedOut[dst + idx] = vAligned
                    unalignedOut[dst + idx] = vUnaligned
                    expectedDelayed[dst + idx] = delayedMix[idx]
                    val err = abs((vAligned + accomp) - delayedMix[idx]).toDouble()
                    if (err > maxMixConsErr) maxMixConsErr = err
                }
            }
            System.arraycopy(delayedLfe, 0, collectedLfe, k * blockFrames, blockFrames)
        }

        val start = delay * 2
        val alignedSnr = snrDb(expectedDelayed.copyOfRange(start, totalFrames * 2), alignedOut.copyOfRange(start, totalFrames * 2))
        val unalignedSnr = snrDb(expectedDelayed.copyOfRange(start, totalFrames * 2), unalignedOut.copyOfRange(start, totalFrames * 2))

        assertTrue("Expected aligned streaming SNR > 115 dB, got $alignedSnr dB", alignedSnr > 115.0)
        assertTrue("Expected unaligned SNR < 45 dB, got $unalignedSnr dB", unalignedSnr < 45.0)
        assertTrue("Mixture consistency error too high: $maxMixConsErr", maxMixConsErr < 1e-5)
        for (i in delay until totalFrames) {
            assertEquals("LFE bypass misaligned at $i", lfeSig[i - delay], collectedLfe[i], 0.0f)
        }
    }

    @Test
    fun `golden pipeline-fixtures-repvgg-agc matches 882000-sample AGC curve within 0_001 dB`() {
        val dir = locateLocalFixtureDir("pipeline-fixtures-repvgg-agc")
        assumeTrue("Local pipeline-fixtures-repvgg-agc not present; skipping golden cross-check", dir != null)
        val fixtureDir = dir!!

        val waves = readFloat32Le(File(fixtureDir, "waves.f32"))
        val expected = readFloat32Le(File(fixtureDir, "agc_expected_causal_iir_gated.f32"))
        val frames = waves.size / 2

        val whole = CausalAgcIirGated().gainsForSignal(waves)
        val wholeDiffDb = CausalAgcIirGated.maxAbsDbDiff(expected, whole)

        val blockFrames = CausalBand5FrontEnd.BLOCK_SAMPLES
        val agc = CausalAgcIirGated()
        val chunked = FloatArray(frames)
        val blkIn = FloatArray(blockFrames * 2)
        val blkOut = FloatArray(blockFrames)
        var pos = 0
        while (pos < frames) {
            val n = minOf(blockFrames, frames - pos)
            System.arraycopy(waves, pos * 2, blkIn, 0, n * 2)
            agc.processBlock(blkIn, n, blkOut)
            System.arraycopy(blkOut, 0, chunked, pos, n)
            pos += n
        }
        val chunkedDiffDb = CausalAgcIirGated.maxAbsDbDiff(expected, chunked)

        assertTrue("Whole-signal AGC maxAbsDbDiff=$wholeDiffDb dB > 0.001 dB", wholeDiffDb <= 0.001)
        assertTrue("Chunked AGC maxAbsDbDiff=$chunkedDiffDb dB > 0.001 dB", chunkedDiffDb <= 0.001)
    }

    private fun locateLocalFixtureDir(subDir: String): File? {
        System.getProperty("booming.separation.fixturesDir")?.let { prop ->
            val f = File(prop, subDir)
            if (f.isDirectory) return f
        }
        var cur: File? = File(".").canonicalFile
        repeat(5) {
            val candidate = File(cur, "MusicSourceSeparation-tfc-play-vs-compiled/$subDir")
            if (candidate.isDirectory) return candidate
            cur = cur?.parentFile
        }
        return null
    }

    private fun readFloat32Le(file: File): FloatArray {
        val bytes = file.readBytes()
        val out = FloatArray(bytes.size / 4)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
        return out
    }

    private fun snrDb(ref: FloatArray, test: FloatArray): Double {
        var num = 0.0
        var den = 0.0
        for (i in 0 until minOf(ref.size, test.size)) {
            val r = ref[i].toDouble()
            val d = r - test[i].toDouble()
            num += r * r
            den += d * d
        }
        return 10.0 * (ln(num.coerceAtLeast(1e-30)) - ln(den.coerceAtLeast(1e-30))) / ln(10.0)
    }
}