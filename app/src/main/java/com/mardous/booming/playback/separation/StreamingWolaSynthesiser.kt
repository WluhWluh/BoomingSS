package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.CausalBand5ModelContract

/**
 * Bounded-memory, allocation-free streaming WOLA synthesiser (`O(block)` memory).
 *
 * Each [addBlockAndPop] call inverse-transforms [framesPerBlock] packed vocal frames
 * `(framesPerBlock, 1024, 4)` using dual-channel complex packing (`Z = X_L + i*X_R`), overlap-adds
 * into a `blockSamples + 1536` accumulator, emits the `blockSamples` newly finalized interleaved
 * stereo samples (lagging the newest input by `WOLA_DELAY_SAMPLES = 1536`), and shifts the
 * `1536`-sample incomplete overlap tail down for the next block.
 *
 * Intentionally does NOT expose a `flushTail()` that divides by decaying end-of-stream window
 * squares (`~2.35e-6` at the final sample), which amplifies residual model noise into audible pops
 * on tracks ending on non-silence. Callers must drain EOS by feeding `>= 1536` trailing zero
 * samples through the regular [addBlockAndPop] path so every output sample keeps full `norm == 2.0`.
 */
class StreamingWolaSynthesiser(
    val framesPerBlock: Int = CausalBand5ModelContract.FRAMES_PER_BLOCK,
) {
    init {
        require(framesPerBlock >= 1) { "framesPerBlock must be >= 1, got $framesPerBlock" }
    }

    val blockSamples: Int = framesPerBlock * CausalBand5DspTables.HOP
    val delaySamples: Int = CausalBand5DspTables.WOLA_DELAY
    private val spanSamples: Int = blockSamples + delaySamples

    private val acc = DoubleArray(spanSamples * 2)
    private val re = DoubleArray(CausalBand5DspTables.N_FFT)
    private val im = DoubleArray(CausalBand5DspTables.N_FFT)
    private var emittedSamples: Long = 0L

    fun reset() {
        acc.fill(0.0)
        emittedSamples = 0L
    }

    /**
     * Overlap-adds [framesPerBlock] packed vocal frames `(framesPerBlock, 1024, 4)` and writes
     * [blockSamples] finalized interleaved stereo samples into [outInterleaved].
     */
    fun addBlockAndPop(vocal: FloatArray, outInterleaved: FloatArray) {
        val requiredVocalFloats = framesPerBlock * CausalBand5DspTables.BINS * 4
        require(vocal.size >= requiredVocalFloats) {
            "vocal spectrum too short: need $requiredVocalFloats, got ${vocal.size}"
        }
        require(outInterleaved.size >= blockSamples * 2) {
            "outInterleaved too short: need ${blockSamples * 2}, got ${outInterleaved.size}"
        }

        val re = this.re
        val im = this.im
        val win = CausalBand5DspTables.synthWindowScaled
        val plan = CausalBand5DspTables.longPlan
        val acc = this.acc

        for (local in 0 until framesPerBlock) {
            loadInverseStage1(vocal, local * (CausalBand5DspTables.BINS * 4))
            plan.inverseUnscaledAfterStage1(re, im)
            var accIdx = (local * CausalBand5DspTables.HOP) shl 1
            for (i in 0 until CausalBand5DspTables.N_FFT) {
                val w = win[i]
                acc[accIdx] += re[i] * w
                acc[accIdx + 1] += im[i] * w
                accIdx += 2
            }
        }

        val invS = CausalBand5DspTables.invSteadyNorm
        if (emittedSamples >= delaySamples) {
            var idx = 0
            for (i in 0 until blockSamples) {
                val invD = invS[i and 511]
                outInterleaved[idx] = (acc[idx] * invD).toFloat()
                outInterleaved[idx + 1] = (acc[idx + 1] * invD).toFloat()
                idx += 2
            }
        } else {
            val invW = CausalBand5DspTables.invWarmupNorm
            val warmRemain = (delaySamples - emittedSamples).toInt()
            val warmCount = minOf(blockSamples, warmRemain)
            val warmStart = emittedSamples.toInt()
            var idx = 0
            for (i in 0 until warmCount) {
                val invD = invW[warmStart + i]
                outInterleaved[idx] = (acc[idx] * invD).toFloat()
                outInterleaved[idx + 1] = (acc[idx + 1] * invD).toFloat()
                idx += 2
            }
            for (i in warmCount until blockSamples) {
                val invD = invS[i and 511]
                outInterleaved[idx] = (acc[idx] * invD).toFloat()
                outInterleaved[idx + 1] = (acc[idx + 1] * invD).toFloat()
                idx += 2
            }
        }

        System.arraycopy(acc, blockSamples * 2, acc, 0, delaySamples * 2)
        acc.fill(0.0, delaySamples * 2, spanSamples * 2)
        emittedSamples += blockSamples
    }

    private fun loadInverseStage1(vocal: FloatArray, frameBase: Int) {
        val re = this.re
        val im = this.im
        val br9 = CausalBand5DspTables.bitRev9

        // m = 0 (g = 0..3): k = 0 (DC, imag forced 0), 1024 (Nyquist = 0), 512 (lower), 1536 (upper of 512).
        val a0r = vocal[frameBase].toDouble()
        val a0i = vocal[frameBase + 2].toDouble()
        val o512 = frameBase + (512 shl 2)
        val lr5 = vocal[o512].toDouble();     val li5 = vocal[o512 + 1].toDouble()
        val rr5 = vocal[o512 + 2].toDouble(); val ri5 = vocal[o512 + 3].toDouble()
        val t2r0 = lr5 * 2.0;  val t2i0 = rr5 * 2.0
        val t3r0 = -ri5 * 2.0; val t3i0 = li5 * 2.0
        re[0] = a0r + t2r0; im[0] = a0i + t2i0
        re[1] = a0r - t3i0; im[1] = a0i + t3r0
        re[2] = a0r - t2r0; im[2] = a0i - t2i0
        re[3] = a0r + t3i0; im[3] = a0i - t3r0

        var g = 4
        for (m in 1 until 512) {
            val k0 = br9[m]
            val o0 = frameBase + (k0 shl 2)
            val o1 = frameBase + ((1024 - k0) shl 2)
            val a0rM = vocal[o0].toDouble() - vocal[o0 + 3].toDouble()
            val a0iM = vocal[o0 + 1].toDouble() + vocal[o0 + 2].toDouble()
            val a1rM = vocal[o1].toDouble() + vocal[o1 + 3].toDouble()
            val a1iM = vocal[o1 + 2].toDouble() - vocal[o1 + 1].toDouble()
            val t0r = a0rM + a1rM; val t0i = a0iM + a1iM
            val t1r = a0rM - a1rM; val t1i = a0iM - a1iM

            val o2 = frameBase + ((512 + k0) shl 2)
            val o3 = frameBase + ((512 - k0) shl 2)
            val a2rM = vocal[o2].toDouble() - vocal[o2 + 3].toDouble()
            val a2iM = vocal[o2 + 1].toDouble() + vocal[o2 + 2].toDouble()
            val a3rM = vocal[o3].toDouble() + vocal[o3 + 3].toDouble()
            val a3iM = vocal[o3 + 2].toDouble() - vocal[o3 + 1].toDouble()
            val t2r = a2rM + a3rM; val t2i = a2iM + a3iM
            val t3r = a2rM - a3rM; val t3i = a2iM - a3iM

            re[g]     = t0r + t2r; im[g]     = t0i + t2i
            re[g + 1] = t1r - t3i; im[g + 1] = t1i + t3r
            re[g + 2] = t0r - t2r; im[g + 2] = t0i - t2i
            re[g + 3] = t1r + t3i; im[g + 3] = t1i - t3r
            g += 4
        }
    }

    /** Whole-buffer synthesis helper kept internal for JVM golden-fixture verification only. */
    internal fun synthesiseWholeForTest(vocal: FloatArray, frameCount: Int): FloatArray {
        require(frameCount >= 1) { "frameCount must be >= 1" }
        val span = (frameCount - 1) * CausalBand5DspTables.HOP + CausalBand5DspTables.N_FFT
        val wholeAcc = DoubleArray(span * 2)
        val wholeNorm = DoubleArray(span)
        val re = this.re
        val im = this.im
        val win = CausalBand5DspTables.synthWindowScaled
        val wSq = CausalBand5DspTables.windowSq
        val plan = CausalBand5DspTables.longPlan

        for (t in 0 until frameCount) {
            loadInverseStage1(vocal, t * (CausalBand5DspTables.BINS * 4))
            plan.inverseUnscaledAfterStage1(re, im)
            val start = t * CausalBand5DspTables.HOP
            var accIdx = start shl 1
            for (i in 0 until CausalBand5DspTables.N_FFT) {
                val w = win[i]
                wholeAcc[accIdx] += re[i] * w
                wholeAcc[accIdx + 1] += im[i] * w
                accIdx += 2
                wholeNorm[start + i] += wSq[i]
            }
        }
        val out = FloatArray(span * 2)
        for (i in 0 until span) {
            val d = wholeNorm[i]
            val invD = if (d > 1e-8) 1.0 / d else 1e8
            out[i * 2] = (wholeAcc[i * 2] * invD).toFloat()
            out[i * 2 + 1] = (wholeAcc[i * 2 + 1] * invD).toFloat()
        }
        return out
    }
}