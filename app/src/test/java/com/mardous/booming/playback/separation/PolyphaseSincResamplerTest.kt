package com.mardous.booming.playback.separation

import org.junit.Assert.assertArrayEquals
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

class PolyphaseSincResamplerTest {

    @Test
    fun `44_1 kHz bypass is bit-exact with zero latency and zero drain`() {
        val resampler = PolyphaseSincResampler(44_100, 44_100, channelCount = 2)
        assertTrue(resampler.isBypass)
        assertEquals(0, resampler.halfTaps)

        val input = FloatArray(1024 * 2) { i -> sin(i * 0.037).toFloat() }
        val output = FloatArray(resampler.maxOutputFrames(1024) * 2)
        val written = resampler.process(input, 1024, output)
        val drained = resampler.drain(output)

        assertEquals(1024, written)
        assertEquals(0, drained)
        assertEquals(1024L, resampler.totalOutputFrames)
        assertArrayEquals(input, output.copyOf(written * 2), 0.0f)
    }

    @Test
    fun `passband flatness up to 18 kHz is within 0_1 dB and stopband attenuation exceeds 60 dB for 48 96 and 192 kHz`() {
        val passbandFreqs = doubleArrayOf(1_000.0, 8_000.0, 15_000.0, 18_000.0)
        for ((inRate, outRate) in listOf(
            48_000 to 44_100,
            96_000 to 44_100,
            192_000 to 44_100,
            44_100 to 48_000,
            44_100 to 96_000,
        )) {
            for (freq in passbandFreqs) {
                val gainDb = measureSineGainDb(inRate, outRate, freq)
                assertTrue(
                    "$inRate->$outRate at $freq Hz passband gain=${"%.4f".format(gainDb)} dB exceeds +/-0.1 dB",
                    abs(gainDb) < 0.1,
                )
            }
        }

        // Downsampling stopband attenuation (> 60 dB) for ultrasonic frequencies above 44.1 kHz Nyquist.
        for ((inRate, stopFreqs) in listOf(
            96_000 to doubleArrayOf(24_000.0, 28_000.0, 35_000.0),
            192_000 to doubleArrayOf(24_000.0, 40_000.0, 70_000.0),
        )) {
            for (freq in stopFreqs) {
                val gainDb = measureSineGainDb(inRate, 44_100, freq)
                assertTrue(
                    "$inRate->44100 at $freq Hz stopband gain=${"%.2f".format(gainDb)} dB (expected < -60 dB)",
                    gainDb < -60.0,
                )
            }
        }

        // Upsampling 44.1 -> 96 kHz imaging rejection at image frequency (44.1k - 10k = 34.1 kHz).
        val nIn = 8_820 // 200 ms
        val tone10k = FloatArray(nIn) { i -> sin(2.0 * PI * 10_000.0 * i / 44_100.0).toFloat() }
        val up96 = resampleWhole(44_100, 96_000, 1, tone10k)
        val trim = 200
        val slice = up96.copyOfRange(trim, up96.size - trim)
        val fundamentalAmp = goertzelAmplitude(slice, 96_000.0, 10_000.0)
        val imageAmp = goertzelAmplitude(slice, 96_000.0, 34_100.0)
        val imageRejDb = 20.0 * ln(maxOf(imageAmp, 1e-12) / maxOf(fundamentalAmp, 1e-12)) / ln(10.0)
        assertTrue("44.1->96 kHz imaging rejection=${"%.2f".format(imageRejDb)} dB (expected < -60 dB)", imageRejDb < -60.0)
    }

    @Test
    fun `round-trip phase error is below 0_01 sample with exact zero-offset alignment`() {
        for (srcRate in intArrayOf(48_000, 96_000)) {
            val nFrames = srcRate / 4 // 250 ms
            val original = FloatArray(nFrames) { i ->
                val t = 2.0 * PI * i / srcRate.toDouble()
                (0.4 * sin(440.0 * t) + 0.35 * sin(3_520.0 * t) + 0.25 * sin(12_000.0 * t)).toFloat()
            }

            val down44k = resampleChunked(srcRate, 44_100, 1, original, intArrayOf(37, 251, 1024))
            val backSrc = resampleChunked(44_100, srcRate, 1, down44k, intArrayOf(53, 317, 1024))
            assertTrue("Round-trip produced fewer frames than input", backSrc.size >= nFrames)

            val margin = 256
            val ref = original.copyOfRange(margin, nFrames - margin)
            val test = backSrc.copyOfRange(margin, nFrames - margin)

            val snr = snrDb(ref, test)
            val lagSamples = estimateSubsampleLag(ref, test)

            assertTrue("$srcRate Hz round-trip SNR=$snr dB (expected > 65 dB)", snr > 65.0)
            assertTrue(
                "$srcRate Hz round-trip phase error=$lagSamples samples (expected < 0.01)",
                abs(lagSamples) < 0.01,
            )
        }
    }

    @Test
    fun `chunk invariance exact drain frame count reset determinism and multichannel isolation`() {
        val srcRate = 48_000
        val dstRate = 44_100
        val chCount = 6 // 5.1 layout
        val nFrames = 10_000
        val input = FloatArray(nFrames * chCount)
        val freqs = doubleArrayOf(220.0, 550.0, 1_100.0, 80.0, 2_400.0, 5_600.0)
        for (i in 0 until nFrames) {
            val t = 2.0 * PI * i / srcRate.toDouble()
            for (c in 0 until chCount) {
                input[i * chCount + c] = (0.5 * sin(freqs[c] * t)).toFloat()
            }
        }

        val whole = resampleWhole(srcRate, dstRate, chCount, input)
        val chunked = resampleChunked(srcRate, dstRate, chCount, input, intArrayOf(13, 127, 509, 1024))

        val r = PolyphaseSincResampler(srcRate, dstRate, chCount)
        assertFalse(r.isBypass)
        val expectedFrames = r.expectedTotalOutputFrames(nFrames.toLong()).toInt()
        assertEquals(expectedFrames, whole.size / chCount)
        assertEquals(expectedFrames, chunked.size / chCount)

        var maxChunkDiff = 0.0f
        for (i in whole.indices) {
            val d = abs(whole[i] - chunked[i])
            if (d > maxChunkDiff) maxChunkDiff = d
        }
        assertTrue("Chunked vs whole diverged: maxDiff=$maxChunkDiff", maxChunkDiff < 1e-6f)

        // Reset determinism check
        val outA = FloatArray(r.maxOutputFrames(nFrames) * chCount)
        val outB = FloatArray(r.maxOutputFrames(nFrames) * chCount)
        val nA = r.process(input, nFrames, outA)
        r.reset()
        val nB = r.process(input, nFrames, outB)
        assertEquals(nA, nB)
        assertArrayEquals(outA.copyOf(nA * chCount), outB.copyOf(nB * chCount), 0.0f)

        // Channel isolation: extract channel 4 (2400 Hz) and verify it matches standalone mono resampler.
        val ch4In = FloatArray(nFrames) { i -> input[i * chCount + 4] }
        val ch4Mono = resampleWhole(srcRate, dstRate, 1, ch4In)
        for (i in ch4Mono.indices) {
            assertEquals("Cross-channel leakage at frame $i", ch4Mono[i], whole[i * chCount + 4], 1e-6f)
        }
    }

    @Test
    fun `plan B vocal-only upsampling at 96 kHz preserves 24 kHz ultrasonic harmonic and exact identity reconstruction`() {
        val srcRate = 96_000
        val nFrames = 24_000 // 250 ms
        val vocal1k = FloatArray(nFrames) { i -> (0.35 * sin(2.0 * PI * 1_000.0 * i / srcRate)).toFloat() }
        val accomp4k = FloatArray(nFrames) { i -> (0.30 * sin(2.0 * PI * 4_000.0 * i / srcRate)).toFloat() }
        val ultra24k = FloatArray(nFrames) { i -> (0.25 * sin(2.0 * PI * 24_000.0 * i / srcRate)).toFloat() }
        val dry96 = FloatArray(nFrames) { i -> vocal1k[i] + accomp4k[i] + ultra24k[i] }

        // Step 1: Downsample dry mix to 44.1 kHz
        val mix44 = resampleWhole(srcRate, 44_100, 1, dry96)

        // Step 2: Simulate ideal vocal stem at 44.1 kHz (matching exact continuous-time 1 kHz component)
        // Note: verify that `mix44` actually contains 1 kHz cleanly and rejected 24 kHz before extraction!
        val trim44 = 200
        val mix44Mid = mix44.copyOfRange(trim44, mix44.size - trim44)
        val mix44Amp1k = goertzelAmplitude(mix44Mid, 44_100.0, 1_000.0)
        // 24 kHz aliases to 44.1k - 24k = 20.1 kHz if anti-aliasing failed!
        val mix44Alias20p1k = goertzelAmplitude(mix44Mid, 44_100.0, 20_100.0)
        val aliasRejDb = 20.0 * ln(maxOf(mix44Alias20p1k, 1e-12) / maxOf(mix44Amp1k, 1e-12)) / ln(10.0)
        assertTrue("24 kHz aliased into 44.1 kHz domain: ${"%.2f".format(aliasRejDb)} dB", aliasRejDb < -60.0)

        // Extract the 44.1 kHz vocal stem (in real engine: CausalBand5 model output) by resampling true vocal1k
        val vocal44 = resampleWhole(srcRate, 44_100, 1, vocal1k)

        // Step 3: Plan B — upsample ONLY vocal_44k back to 96 kHz
        val vocal96Full = resampleWhole(44_100, srcRate, 1, vocal44)
        assertTrue(vocal96Full.size >= nFrames)
        val vocal96 = vocal96Full.copyOf(nFrames)

        // Step 4: Source-rate algebraic residual: accomp_96k = dry_96k - vocal_96k
        val accomp96 = FloatArray(nFrames) { i -> dry96[i] - vocal96[i] }

        // Verify exact identity reconstruction at 96 kHz
        var maxIdentityErr = 0.0f
        for (i in 0 until nFrames) {
            val err = abs((vocal96[i] + accomp96[i]) - dry96[i])
            if (err > maxIdentityErr) maxIdentityErr = err
        }
        assertTrue("Plan B identity error too high: $maxIdentityErr", maxIdentityErr < 1e-6f)

        // Measure interior frequency components of vocal96 and accomp96
        val trim96 = 512
        val vocalMid = vocal96.copyOfRange(trim96, nFrames - trim96)
        val accompMid = accomp96.copyOfRange(trim96, nFrames - trim96)

        val vocalAmp1k = goertzelAmplitude(vocalMid, srcRate.toDouble(), 1_000.0)
        val vocalAmp24k = goertzelAmplitude(vocalMid, srcRate.toDouble(), 24_000.0)
        val accompAmp1k = goertzelAmplitude(accompMid, srcRate.toDouble(), 1_000.0)
        val accompAmp4k = goertzelAmplitude(accompMid, srcRate.toDouble(), 4_000.0)
        val accompAmp24k = goertzelAmplitude(accompMid, srcRate.toDouble(), 24_000.0)

        val vocal1kGainDb = 20.0 * ln(vocalAmp1k / 0.35) / ln(10.0)
        val accomp4kGainDb = 20.0 * ln(accompAmp4k / 0.30) / ln(10.0)
        val accomp24kGainDb = 20.0 * ln(accompAmp24k / 0.25) / ln(10.0)
        val vocalCancelInAccompDb = 20.0 * ln(maxOf(accompAmp1k, 1e-12) / 0.35) / ln(10.0)
        val ultraLeakInVocalDb = 20.0 * ln(maxOf(vocalAmp24k, 1e-12) / 0.25) / ln(10.0)

        assertTrue("vocal 1 kHz gain=${"%.4f".format(vocal1kGainDb)} dB", abs(vocal1kGainDb) < 0.05)
        assertTrue("accomp 4 kHz gain=${"%.4f".format(accomp4kGainDb)} dB", abs(accomp4kGainDb) < 0.05)
        assertTrue("accomp 24 kHz ultrasonic gain=${"%.4f".format(accomp24kGainDb)} dB", abs(accomp24kGainDb) < 0.05)
        assertTrue(
            "1 kHz vocal cancellation in 96 kHz residual=${"%.2f".format(vocalCancelInAccompDb)} dB (expected < -60 dB)",
            vocalCancelInAccompDb < -60.0,
        )
        assertTrue(
            "24 kHz leak into vocal stem=${"%.2f".format(ultraLeakInVocalDb)} dB (expected < -60 dB)",
            ultraLeakInVocalDb < -60.0,
        )
    }

    private fun measureSineGainDb(inRate: Int, outRate: Int, freqHz: Double): Double {
        val nIn = inRate / 4 // 250 ms
        val input = FloatArray(nIn) { i -> sin(2.0 * PI * freqHz * i / inRate.toDouble()).toFloat() }
        val output = resampleWhole(inRate, outRate, 1, input)
        val margin = maxOf(200, outRate / 25) // skip 40 ms edge transients
        var sumSqIn = 0.0
        for (i in margin until (nIn - margin)) {
            val v = input[i].toDouble()
            sumSqIn += v * v
        }
        val rmsIn = sqrt(sumSqIn / (nIn - 2 * margin))

        var sumSqOut = 0.0
        val outEnd = output.size - margin
        for (i in margin until outEnd) {
            val v = output[i].toDouble()
            sumSqOut += v * v
        }
        val rmsOut = sqrt(sumSqOut / (outEnd - margin))
        return 20.0 * ln(maxOf(rmsOut, 1e-12) / maxOf(rmsIn, 1e-12)) / ln(10.0)
    }

    private fun resampleWhole(inRate: Int, outRate: Int, ch: Int, input: FloatArray): FloatArray {
        val r = PolyphaseSincResampler(inRate, outRate, ch)
        val nIn = input.size / ch
        val out = FloatArray((r.maxOutputFrames(nIn) + r.maxDrainOutputFrames()) * ch)
        val n1 = r.process(input, nIn, out)
        val n2 = r.drain(out, outputOffsetFrames = n1)
        return out.copyOf((n1 + n2) * ch)
    }

    private fun resampleChunked(
        inRate: Int,
        outRate: Int,
        ch: Int,
        input: FloatArray,
        chunkSizes: IntArray,
    ): FloatArray {
        val r = PolyphaseSincResampler(inRate, outRate, ch)
        val nIn = input.size / ch
        val out = FloatArray((r.maxOutputFrames(nIn) + r.maxDrainOutputFrames() + 64) * ch)
        var inPos = 0
        var outPos = 0
        var stepIdx = 0
        while (inPos < nIn) {
            val c = minOf(chunkSizes[stepIdx % chunkSizes.size], nIn - inPos)
            stepIdx++
            outPos += r.process(input, c, out, inputOffsetFrames = inPos, outputOffsetFrames = outPos)
            inPos += c
        }
        outPos += r.drain(out, outputOffsetFrames = outPos)
        return out.copyOf(outPos * ch)
    }

    /** Estimates sub-sample lag between [ref] and [test] via 3-point parabolic fit around zero-lag cross-correlation. */
    private fun estimateSubsampleLag(ref: FloatArray, test: FloatArray): Double {
        fun xcorr(shift: Int): Double {
            var acc = 0.0
            val start = maxOf(0, -shift)
            val end = minOf(ref.size, test.size - shift)
            for (i in start until end) {
                acc += ref[i].toDouble() * test[i + shift].toDouble()
            }
            return acc
        }
        val rMinus = xcorr(-1)
        val rZero = xcorr(0)
        val rPlus = xcorr(1)
        val denom = rMinus - 2.0 * rZero + rPlus
        if (abs(denom) < 1e-20) return 0.0
        return 0.5 * (rMinus - rPlus) / denom
    }

    /** Single-frequency DFT amplitude with Hann window (exact peak amplitude for a steady sine wave). */
    private fun goertzelAmplitude(samples: FloatArray, sampleRate: Double, freqHz: Double): Double {
        val n = samples.size
        var re = 0.0
        var im = 0.0
        var winSum = 0.0
        val wStep = 2.0 * PI * freqHz / sampleRate
        for (i in 0 until n) {
            val win = 0.5 - 0.5 * cos(2.0 * PI * i / n)
            val x = samples[i].toDouble() * win
            val angle = wStep * i
            re += x * cos(angle)
            im -= x * sin(angle)
            winSum += win
        }
        return 2.0 * sqrt(re * re + im * im) / winSum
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