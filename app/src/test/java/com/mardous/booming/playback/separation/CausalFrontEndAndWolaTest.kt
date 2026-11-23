package com.mardous.booming.playback.separation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sin

class CausalFrontEndAndWolaTest {

    @Test
    fun `streaming STFT to WOLA identity loopback achieves over 125 dB interior SNR and zero-clipping non-silent EOS`() {
        val blockFrames = CausalBand5FrontEnd.BLOCK_SAMPLES
        val delay = CausalBand5FrontEnd.WOLA_DELAY_SAMPLES
        val signalFrames = blockFrames * 4 + 777 // non-block-aligned non-silent ending
        val sr = CausalBand5FrontEnd.SAMPLE_RATE.toDouble()

        val signal = FloatArray(signalFrames * 2)
        for (i in 0 until signalFrames) {
            val t = 2.0 * Math.PI * i / sr
            signal[i * 2] = (0.45 * sin(220.0 * t) + 0.30 * sin(1760.0 * t) + 0.15 * sin(7040.0 * t)).toFloat()
            signal[i * 2 + 1] = (0.40 * sin(330.0 * t) + 0.35 * sin(2640.0 * t) + 0.15 * sin(9500.0 * t)).toFloat()
        }

        val frontEnd = CausalBand5FrontEnd()
        val wola = StreamingWolaSynthesiser()
        val inBuf = FloatArray((delay + blockFrames) * 2)
        val packed = FloatArray(CausalBand5FrontEnd.FRAMES_PER_BLOCK * CausalBand5FrontEnd.BINS * 4)
        val alignedEnv = FloatArray(CausalBand5FrontEnd.FRAMES_PER_BLOCK * CausalBand5FrontEnd.SHORT_BINS * 4)
        val blockOut = FloatArray(blockFrames * 2)

        // Pad input with >= 1536 trailing zeros to a multiple of blockFrames so EOS drains at norm == 2.0.
        val paddedFrames = ((signalFrames + delay + blockFrames - 1) / blockFrames) * blockFrames
        val paddedIn = FloatArray(paddedFrames * 2)
        System.arraycopy(signal, 0, paddedIn, 0, signal.size)

        val collected = FloatArray(paddedFrames * 2)
        val numBlocks = paddedFrames / blockFrames
        for (b in 0 until numBlocks) {
            System.arraycopy(paddedIn, b * blockFrames * 2, inBuf, delay * 2, blockFrames * 2)
            frontEnd.analyzeBlock(inBuf, packed, alignedEnv)
            System.arraycopy(inBuf, blockFrames * 2, inBuf, 0, delay * 2)
            wola.addBlockAndPop(packed, blockOut)
            System.arraycopy(blockOut, 0, collected, b * blockFrames * 2, blockFrames * 2)
        }

        // Discard initial 1536 warmup samples; the next `signalFrames` samples align 1:1 with `signal`.
        val alignedOut = collected.copyOfRange(delay * 2, (delay + signalFrames) * 2)
        var maxAbsOut = 0.0f
        for (v in alignedOut) {
            assertTrue("Non-finite sample detected", v.isFinite())
            val a = abs(v)
            if (a > maxAbsOut) maxAbsOut = a
        }

        // Interior span away from the hard 0-sample step edges has zero Nyquist energy -> > 125 dB.
        val edgeMargin = CausalBand5FrontEnd.N_FFT
        val interiorSnrDb = snrDb(
            signal.copyOfRange(edgeMargin * 2, (signalFrames - edgeMargin) * 2),
            alignedOut.copyOfRange(edgeMargin * 2, (signalFrames - edgeMargin) * 2),
        )
        val fullSpanSnrDb = snrDb(signal, alignedOut)

        assertTrue("Expected interior loopback SNR > 125 dB, got $interiorSnrDb dB", interiorSnrDb > 125.0)
        assertTrue("Expected full-span (with hard step) SNR > 80 dB, got $fullSpanSnrDb dB", fullSpanSnrDb > 80.0)
        assertTrue("Non-silent EOS clipped/exploded: maxAbs=$maxAbsOut", maxAbsOut <= 1.05f)
    }

    @Test
    fun `front end has strict zero lookahead for packed spectrum and transient envelope`() {
        val delay = CausalBand5FrontEnd.WOLA_DELAY_SAMPLES
        val blockFrames = CausalBand5FrontEnd.BLOCK_SAMPLES
        val inBufA = FloatArray((delay + blockFrames) * 2) { i -> sin(i * 0.017).toFloat() * 0.3f }
        val inBufB = inBufA.copyOf()

        // Mutate everything strictly after frame 3's window end: frame 3 spans [3*512, 3*512 + 2048) = [1536, 3584).
        val frame3EndSample = 3 * CausalBand5FrontEnd.HOP + CausalBand5FrontEnd.N_FFT
        for (i in (frame3EndSample * 2) until inBufB.size) {
            inBufB[i] = -inBufB[i] + 0.9f
        }

        val fe = CausalBand5FrontEnd()
        val packedA = FloatArray(8 * CausalBand5FrontEnd.BINS * 4)
        val packedB = FloatArray(8 * CausalBand5FrontEnd.BINS * 4)
        val envA = FloatArray(8 * CausalBand5FrontEnd.SHORT_BINS * 4)
        val envB = FloatArray(8 * CausalBand5FrontEnd.SHORT_BINS * 4)

        fe.analyzeBlock(inBufA, packedA, envA)
        fe.analyzeBlock(inBufB, packedB, envB)

        // Frames 0..3 must be bit-identical (0.0 diff).
        for (i in 0 until (4 * CausalBand5FrontEnd.BINS * 4)) {
            assertEquals("Future leak into packed frame 0..3 at $i", packedA[i], packedB[i], 0.0f)
        }
        for (i in 0 until (4 * CausalBand5FrontEnd.SHORT_BINS * 4)) {
            assertEquals("Future leak into alignedEnv frame 0..3 at $i", envA[i], envB[i], 0.0f)
        }
    }

    @Test
    fun `alignEnvFrame reproduces exact v7 five-band repeat copy and pool rules`() {
        val fe = CausalBand5FrontEnd()
        val src = FloatArray(CausalBand5FrontEnd.SHORT_BINS * 4)
        for (b in 0 until CausalBand5FrontEnd.SHORT_BINS) {
            for (c in 0 until 4) {
                src[b * 4 + c] = (b * 10 + c).toFloat()
            }
        }
        val dst = FloatArray(CausalBand5FrontEnd.SHORT_BINS * 4)
        fe.alignEnvFrame(src, dst, 0)

        // Band 0: bins 0..3 repeated 4x -> positions 0..15
        for (p in 0 until 16) {
            val expectedBin = p / 4
            assertEquals((expectedBin * 10 + 2).toFloat(), dst[p * 4 + 2], 0.0f)
        }
        // Band 1: bins 4..31 repeated 2x -> positions 16..71
        for (j in 0 until 56) {
            val expectedBin = 4 + j / 2
            assertEquals((expectedBin * 10 + 1).toFloat(), dst[(16 + j) * 4 + 1], 0.0f)
        }
        // Band 2: bins 32..63 copied 1:1 -> positions 72..103
        for (j in 0 until 32) {
            assertEquals(((32 + j) * 10 + 3).toFloat(), dst[(72 + j) * 4 + 3], 0.0f)
        }
        // Band 3: bins 64..95 average-pooled by 2 -> positions 104..119
        for (j in 0 until 16) {
            val b0 = 64 + j * 2
            val expected = ((b0 * 10) + ((b0 + 1) * 10)) * 0.5f
            assertEquals(expected, dst[(104 + j) * 4], 1e-5f)
        }
        // Band 4: bins 96..127 average-pooled by 4 -> positions 120..127
        for (j in 0 until 8) {
            val b0 = 96 + j * 4
            val expected = (0 until 4).sumOf { (b0 + it) * 10 + 1 }.toFloat() / 4.0f
            assertEquals(expected, dst[(120 + j) * 4 + 1], 1e-5f)
        }
    }

    @Test
    fun `WOLA discards nonzero DC imaginary component matching numpy irfft and resets cleanly`() {
        val frames = 8
        val vocalClean = FloatArray(frames * CausalBand5FrontEnd.BINS * 4)
        for (t in 0 until frames) {
            val base = t * CausalBand5FrontEnd.BINS * 4
            // Put pure real energy at bin 10
            vocalClean[base + 10 * 4] = 12.0f
            vocalClean[base + 10 * 4 + 2] = -8.0f
        }
        val vocalWithDcImag = vocalClean.copyOf()
        for (t in 0 until frames) {
            val base = t * CausalBand5FrontEnd.BINS * 4
            // Inject huge imaginary DC components that must be discarded
            vocalWithDcImag[base + 1] = 500.0f
            vocalWithDcImag[base + 3] = -750.0f
        }

        val wola = StreamingWolaSynthesiser(frames)
        val outClean = FloatArray(wola.blockSamples * 2)
        val outDirty = FloatArray(wola.blockSamples * 2)
        val outAfterReset = FloatArray(wola.blockSamples * 2)

        wola.addBlockAndPop(vocalClean, outClean)
        wola.reset()
        wola.addBlockAndPop(vocalWithDcImag, outDirty)
        wola.reset()
        wola.addBlockAndPop(vocalClean, outAfterReset)

        for (i in outClean.indices) {
            assertEquals("DC imag leaked at $i", outClean[i], outDirty[i], 0.0f)
            assertEquals("reset() non-deterministic at $i", outClean[i], outAfterReset[i], 0.0f)
        }
    }

    @Test
    fun `WOLA with sub-delay framesPerBlock handles cross-block warmup norm identically to whole buffer`() {
        // framesPerBlock = 2 -> blockSamples = 1024 (< 1536 delay), so warmup spans Block 0 and Block 1.
        val totalFrames = 10
        val vocal = FloatArray(totalFrames * CausalBand5FrontEnd.BINS * 4) { idx ->
            sin(idx * 0.013).toFloat() * 0.25f
        }
        val wola = StreamingWolaSynthesiser(framesPerBlock = 2)
        val whole = wola.synthesiseWholeForTest(vocal, totalFrames)

        wola.reset()
        val streamed = FloatArray(totalFrames * CausalBand5FrontEnd.HOP * 2)
        val pop = FloatArray(wola.blockSamples * 2)
        for (b in 0 until (totalFrames / 2)) {
            val chunk = vocal.copyOfRange(
                b * 2 * CausalBand5FrontEnd.BINS * 4,
                (b + 1) * 2 * CausalBand5FrontEnd.BINS * 4,
            )
            wola.addBlockAndPop(chunk, pop)
            System.arraycopy(pop, 0, streamed, b * pop.size, pop.size)
        }

        val snr = snrDb(whole.copyOf(streamed.size), streamed)
        assertTrue("Expected cross-block warmup SNR > 130 dB, got $snr dB", snr > 130.0)
    }

    @Test
    fun `golden frontend-fixtures match Python host_frontend_reference to float32 epsilon`() {
        val dir = locateLocalFixtureDir("frontend-fixtures")
        assumeTrue("Local frontend-fixtures directory not present; skipping golden cross-check", dir != null)
        val fixtureDir = dir!!

        val frames = 16
        val waves = readFloat32Le(File(fixtureDir, "waves.f32"))
        val packedExp = readFloat32Le(File(fixtureDir, "packed_expected.f32"))
        val envExp = readFloat32Le(File(fixtureDir, "env_expected.f32"))
        val alignedExp = readFloat32Le(File(fixtureDir, "aligned_expected.f32"))
        val vocalIn = readFloat32Le(File(fixtureDir, "vocal_in.f32"))
        val synthExp = readFloat32Le(File(fixtureDir, "synth_expected.f32"))

        val fe = CausalBand5FrontEnd()
        val packedAct = FloatArray(frames * CausalBand5FrontEnd.BINS * 4)
        val envAct = FloatArray(frames * CausalBand5FrontEnd.SHORT_BINS * 4)
        val alignedAct = FloatArray(frames * CausalBand5FrontEnd.SHORT_BINS * 4)

        fe.analyzeRawEnv(waves, 0, frames, envAct)
        fe.analyzeBlock(waves, packedAct, alignedAct, startFrame = 0, frameCount = frames)

        val wola = StreamingWolaSynthesiser(framesPerBlock = 8)
        val synthWhole = wola.synthesiseWholeForTest(vocalIn, frames)

        val synthStream = FloatArray(16 * CausalBand5FrontEnd.HOP * 2)
        val pop = FloatArray(wola.blockSamples * 2)
        wola.reset()
        wola.addBlockAndPop(vocalIn.copyOfRange(0, 8 * CausalBand5FrontEnd.BINS * 4), pop)
        System.arraycopy(pop, 0, synthStream, 0, pop.size)
        wola.addBlockAndPop(
            vocalIn.copyOfRange(8 * CausalBand5FrontEnd.BINS * 4, 16 * CausalBand5FrontEnd.BINS * 4),
            pop,
        )
        System.arraycopy(pop, 0, synthStream, pop.size, pop.size)

        val packedSnr = snrDb(packedExp, packedAct)
        val envSnr = snrDb(envExp, envAct)
        val alignedSnr = snrDb(alignedExp, alignedAct)
        val synthWholeSnr = snrDb(synthExp, synthWhole)
        val synthStreamSnr = snrDb(synthExp.copyOf(synthStream.size), synthStream)

        assertTrue("packed SQNR=$packedSnr dB", packedSnr > 150.0)
        assertTrue("packed maxAbs=${maxAbsDiff(packedExp, packedAct)}", maxAbsDiff(packedExp, packedAct) < 1e-6f)
        assertTrue("env SQNR=$envSnr dB", envSnr > 140.0)
        assertTrue("env maxAbs=${maxAbsDiff(envExp, envAct)}", maxAbsDiff(envExp, envAct) < 1e-6f)
        assertTrue("aligned SQNR=$alignedSnr dB", alignedSnr > 140.0)
        assertTrue("synthWhole SQNR=$synthWholeSnr dB", synthWholeSnr > 135.0)
        assertTrue("synthStream SQNR=$synthStreamSnr dB", synthStreamSnr > 138.0)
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

    private fun maxAbsDiff(a: FloatArray, b: FloatArray): Float {
        var worst = 0.0f
        for (i in 0 until minOf(a.size, b.size)) {
            val d = abs(a[i] - b[i])
            if (d > worst) worst = d
        }
        return worst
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