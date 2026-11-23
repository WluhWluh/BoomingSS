package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Allocation-free causal STFT and transient-envelope front end for `causal-bs-tfc-tdf-v7`.
 *
 * Computes both host-side model inputs from interleaved stereo 44.1 kHz audio:
 *  - `packed`: 2048-pt `sqrt(periodic Hann)` STFT, hop 512, Nyquist bin excluded, `(T, 1024, 4)`
 *    ordered `(L re, L im, R re, R im)`.
 *  - `alignedEnv`: 256-pt `periodic Hann` dual sub-frame `log1p(|X|)` envelope from the newest
 *    512 samples of each analysis window (strictly zero lookahead), aligned onto the 128 trunk
 *    positions as `(T, 128, 4)` ordered `(L sub0, L sub1, R sub0, R sub1)`.
 *
 * Not thread-safe across concurrent callers; one instance serves all serial channel pairs inside
 * the separation engine.
 */
class CausalBand5FrontEnd(
    bandBins: IntArray = CausalBand5DspTables.DEFAULT_BAND_BINS,
    bandPositions: IntArray = CausalBand5DspTables.DEFAULT_BAND_POSITIONS,
) {
    private val bandBins = bandBins.copyOf()
    private val bandPositions = bandPositions.copyOf()
    private val totalAlignedPositions: Int

    // Reusable per-instance scratch buffers (zero heap allocation on hot path).
    private val longRe = DoubleArray(N_FFT)
    private val longIm = DoubleArray(N_FFT)
    private val shortRe = DoubleArray(SHORT_N_FFT)
    private val shortIm = DoubleArray(SHORT_N_FFT)
    private val rawEnvFrame = FloatArray(SHORT_BINS * 4)

    init {
        require(this.bandBins.isNotEmpty() && this.bandBins.size == this.bandPositions.size) {
            "bandBins and bandPositions must be non-empty and equal length"
        }
        require(this.bandBins.sum() == BINS) {
            "bandBins must sum to $BINS, got ${this.bandBins.sum()}"
        }
        val ratio = BINS / SHORT_BINS
        var totalPos = 0
        for (i in this.bandBins.indices) {
            val bins = this.bandBins[i]
            val pos = this.bandPositions[i]
            require(bins > 0 && bins % ratio == 0) { "Invalid bandBins[$i]=$bins (must be positive multiple of $ratio)" }
            require(pos > 0) { "Invalid bandPositions[$i]=$pos" }
            val eBins = bins / ratio
            if (pos > eBins) {
                require(pos % eBins == 0) { "bandPositions[$i]=$pos must be a multiple of eBins=$eBins" }
            } else {
                require(eBins % pos == 0) { "eBins=$eBins must be a multiple of bandPositions[$i]=$pos" }
            }
            totalPos += pos
        }
        totalAlignedPositions = totalPos
    }

    /**
     * Computes `frameCount` frames of both `packed` and trunk-aligned `env` into caller-owned
     * buffers with zero heap allocations.
     *
     * For standard real-time streaming, pass a `5632`-frame (`11,264`-float) interleaved stereo
     * buffer with `startFrame = 0`, `frameCount = 8`.
     */
    fun analyzeBlock(
        inBuf: FloatArray,
        packedOut: FloatArray,
        alignedEnvOut: FloatArray,
        startFrame: Int = 0,
        frameCount: Int = FRAMES_PER_BLOCK,
    ) {
        analyzePacked(inBuf, startFrame, frameCount, packedOut)
        analyzeAlignedEnv(inBuf, startFrame, frameCount, alignedEnvOut)
    }

    /** Computes `frameCount` frames of `(frameCount, 1024, 4)` packed complex spectrum into [packedOut]. */
    fun analyzePacked(
        waves: FloatArray,
        startFrame: Int,
        frameCount: Int,
        packedOut: FloatArray,
    ) {
        require(startFrame >= 0 && frameCount >= 0) { "Invalid frame range: start=$startFrame count=$frameCount" }
        if (frameCount == 0) return
        val requiredSamples = (startFrame + frameCount - 1) * HOP + N_FFT
        require(waves.size >= requiredSamples * 2) {
            "Input stereo buffer too short: need ${requiredSamples * 2} floats, got ${waves.size}"
        }
        require(packedOut.size >= frameCount * BINS * 4) {
            "packedOut too short: need ${frameCount * BINS * 4}, got ${packedOut.size}"
        }

        val re = longRe
        val im = longIm
        val src2 = CausalBand5DspTables.longBitRevSrc2
        val win = CausalBand5DspTables.longBitRevWin
        val plan = CausalBand5DspTables.longPlan

        for (local in 0 until frameCount) {
            val baseSample2 = ((startFrame + local) * HOP) shl 1
            var g = 0
            while (g < N_FFT) {
                val s0 = baseSample2 + src2[g];     val w0 = win[g]
                val a0r = waves[s0] * w0;           val a0i = waves[s0 + 1] * w0
                val s1 = baseSample2 + src2[g + 1]; val w1 = win[g + 1]
                val a1r = waves[s1] * w1;           val a1i = waves[s1 + 1] * w1
                val t0r = a0r + a1r; val t0i = a0i + a1i
                val t1r = a0r - a1r; val t1i = a0i - a1i

                val s2 = baseSample2 + src2[g + 2]; val w2 = win[g + 2]
                val a2r = waves[s2] * w2;           val a2i = waves[s2 + 1] * w2
                val s3 = baseSample2 + src2[g + 3]; val w3 = win[g + 3]
                val a3r = waves[s3] * w3;           val a3i = waves[s3 + 1] * w3
                val t2r = a2r + a3r; val t2i = a2i + a3i
                val t3r = a2r - a3r; val t3i = a2i - a3i

                re[g]     = t0r + t2r; im[g]     = t0i + t2i
                re[g + 1] = t1r + t3i; im[g + 1] = t1i - t3r
                re[g + 2] = t0r - t2r; im[g + 2] = t0i - t2i
                re[g + 3] = t1r - t3i; im[g + 3] = t1i + t3r
                g += 4
            }
            plan.forwardAfterStage1(re, im)

            var outIdx = local * (BINS * 4)
            packedOut[outIdx]     = re[0].toFloat()
            packedOut[outIdx + 1] = 0.0f
            packedOut[outIdx + 2] = im[0].toFloat()
            packedOut[outIdx + 3] = 0.0f
            outIdx += 4
            for (b in 1 until BINS) {
                val m = N_FFT - b
                val rb = re[b]; val ib = im[b]
                val rm = re[m]; val imv = im[m]
                packedOut[outIdx]     = ((rb + rm) * 0.5).toFloat()
                packedOut[outIdx + 1] = ((ib - imv) * 0.5).toFloat()
                packedOut[outIdx + 2] = ((ib + imv) * 0.5).toFloat()
                packedOut[outIdx + 3] = ((rm - rb) * 0.5).toFloat()
                outIdx += 4
            }
        }
    }

    /** Computes unaligned `(frameCount, 128, 4)` transient envelopes into [rawEnvOut] (useful for tests). */
    fun analyzeRawEnv(
        waves: FloatArray,
        startFrame: Int,
        frameCount: Int,
        rawEnvOut: FloatArray,
    ) {
        require(startFrame >= 0 && frameCount >= 0) { "Invalid frame range: start=$startFrame count=$frameCount" }
        if (frameCount == 0) return
        val requiredSamples = (startFrame + frameCount - 1) * HOP + N_FFT
        require(waves.size >= requiredSamples * 2) {
            "Input stereo buffer too short: need ${requiredSamples * 2} floats, got ${waves.size}"
        }
        require(rawEnvOut.size >= frameCount * SHORT_BINS * 4) {
            "rawEnvOut too short: need ${frameCount * SHORT_BINS * 4}, got ${rawEnvOut.size}"
        }
        for (local in 0 until frameCount) {
            computeEnvFrame(waves, startFrame + local, rawEnvOut, local * (SHORT_BINS * 4))
        }
    }

    /** Computes trunk-aligned `(frameCount, totalAlignedPositions, 4)` transient envelopes into [alignedEnvOut]. */
    fun analyzeAlignedEnv(
        waves: FloatArray,
        startFrame: Int,
        frameCount: Int,
        alignedEnvOut: FloatArray,
    ) {
        require(startFrame >= 0 && frameCount >= 0) { "Invalid frame range: start=$startFrame count=$frameCount" }
        if (frameCount == 0) return
        val requiredSamples = (startFrame + frameCount - 1) * HOP + N_FFT
        require(waves.size >= requiredSamples * 2) {
            "Input stereo buffer too short: need ${requiredSamples * 2} floats, got ${waves.size}"
        }
        require(alignedEnvOut.size >= frameCount * totalAlignedPositions * 4) {
            "alignedEnvOut too short: need ${frameCount * totalAlignedPositions * 4}, got ${alignedEnvOut.size}"
        }
        for (local in 0 until frameCount) {
            computeEnvFrame(waves, startFrame + local, rawEnvFrame, 0)
            alignEnvFrame(rawEnvFrame, alignedEnvOut, local * (totalAlignedPositions * 4))
        }
    }

    private fun computeEnvFrame(
        waves: FloatArray,
        frameIndex: Int,
        out: FloatArray,
        frameOutOffset: Int,
    ) {
        val re = shortRe
        val im = shortIm
        val src2 = CausalBand5DspTables.shortBitRevSrc2
        val win = CausalBand5DspTables.shortBitRevWin
        val plan = CausalBand5DspTables.shortPlan
        val tailStart = frameIndex * HOP + WOLA_DELAY_SAMPLES

        for (sub in 0 until 2) {
            val baseSample2 = (tailStart + sub * SHORT_N_FFT) shl 1
            var g = 0
            while (g < SHORT_N_FFT) {
                val s0 = baseSample2 + src2[g];     val w0 = win[g]
                val a0r = waves[s0] * w0;           val a0i = waves[s0 + 1] * w0
                val s1 = baseSample2 + src2[g + 1]; val w1 = win[g + 1]
                val a1r = waves[s1] * w1;           val a1i = waves[s1 + 1] * w1
                val t0r = a0r + a1r; val t0i = a0i + a1i
                val t1r = a0r - a1r; val t1i = a0i - a1i

                val s2 = baseSample2 + src2[g + 2]; val w2 = win[g + 2]
                val a2r = waves[s2] * w2;           val a2i = waves[s2 + 1] * w2
                val s3 = baseSample2 + src2[g + 3]; val w3 = win[g + 3]
                val a3r = waves[s3] * w3;           val a3i = waves[s3 + 1] * w3
                val t2r = a2r + a3r; val t2i = a2i + a3i
                val t3r = a2r - a3r; val t3i = a2i - a3i

                re[g]     = t0r + t2r; im[g]     = t0i + t2i
                re[g + 1] = t1r + t3i; im[g + 1] = t1i - t3r
                re[g + 2] = t0r - t2r; im[g + 2] = t0i - t2i
                re[g + 3] = t1r - t3i; im[g + 3] = t1i + t3r
                g += 4
            }
            plan.forwardAfterStage1(re, im)

            // b = 0: X_L[0] = re[0], X_R[0] = im[0] (purely real).
            out[frameOutOffset + sub]     = ln(1.0 + abs(re[0])).toFloat()
            out[frameOutOffset + 2 + sub] = ln(1.0 + abs(im[0])).toFloat()
            var dst = frameOutOffset + 4 + sub
            for (b in 1 until SHORT_BINS) {
                val m = SHORT_N_FFT - b
                val rb = re[b]; val ib = im[b]
                val rm = re[m]; val imv = im[m]
                val xlr = rb + rm; val xli = ib - imv
                val xrr = ib + imv; val xri = rm - rb
                val magL = 0.5 * sqrt(xlr * xlr + xli * xli)
                val magR = 0.5 * sqrt(xrr * xrr + xri * xri)
                out[dst]     = ln(1.0 + magL).toFloat()
                out[dst + 2] = ln(1.0 + magR).toFloat()
                dst += 4
            }
        }
    }

    /**
     * Maps one `128`-bin envelope frame `(128 * 4)` onto the `totalAlignedPositions` trunk axis
     * (repeat low bands, 1:1 copy mid band, average-pool high bands), mirroring `CausalBsTfcTdf._align_env`.
     */
    fun alignEnvFrame(srcFrame: FloatArray, dst: FloatArray, dstOffset: Int) {
        require(srcFrame.size >= SHORT_BINS * 4) { "srcFrame too short" }
        require(dstOffset >= 0 && dst.size >= dstOffset + totalAlignedPositions * 4) {
            "dst buffer out of bounds for offset=$dstOffset"
        }
        val ratio = BINS / SHORT_BINS
        var eOffset = 0
        var outOffset = 0
        for (band in bandBins.indices) {
            val eBins = bandBins[band] / ratio
            val pos = bandPositions[band]
            if (pos == eBins) {
                System.arraycopy(srcFrame, eOffset * 4, dst, dstOffset + outOffset * 4, eBins * 4)
            } else if (pos > eBins) {
                val rep = pos / eBins
                var d = dstOffset + outOffset * 4
                for (j in 0 until eBins) {
                    val s = (eOffset + j) * 4
                    val v0 = srcFrame[s]; val v1 = srcFrame[s + 1]
                    val v2 = srcFrame[s + 2]; val v3 = srcFrame[s + 3]
                    repeat(rep) {
                        dst[d] = v0; dst[d + 1] = v1; dst[d + 2] = v2; dst[d + 3] = v3
                        d += 4
                    }
                }
            } else {
                val pool = eBins / pos
                val inv = 1.0f / pool
                var d = dstOffset + outOffset * 4
                var s = eOffset * 4
                for (j in 0 until pos) {
                    var a0 = 0.0f; var a1 = 0.0f; var a2 = 0.0f; var a3 = 0.0f
                    repeat(pool) {
                        a0 += srcFrame[s]; a1 += srcFrame[s + 1]
                        a2 += srcFrame[s + 2]; a3 += srcFrame[s + 3]
                        s += 4
                    }
                    dst[d] = a0 * inv; dst[d + 1] = a1 * inv
                    dst[d + 2] = a2 * inv; dst[d + 3] = a3 * inv
                    d += 4
                }
            }
            eOffset += eBins
            outOffset += pos
        }
    }

    companion object {
        const val SAMPLE_RATE = CausalBand5ModelContract.SAMPLE_RATE_HZ
        const val N_FFT = CausalBand5DspTables.N_FFT
        const val HOP = CausalBand5DspTables.HOP
        const val FRAMES_PER_BLOCK = CausalBand5ModelContract.FRAMES_PER_BLOCK
        const val BLOCK_SAMPLES = CausalBand5ModelContract.BLOCK_SAMPLES
        const val WOLA_DELAY_SAMPLES = CausalBand5DspTables.WOLA_DELAY
        const val BINS = CausalBand5DspTables.BINS
        const val SHORT_N_FFT = CausalBand5DspTables.SHORT_N_FFT
        const val SHORT_BINS = CausalBand5DspTables.SHORT_BINS

        fun numFrames(samples: Int): Int = if (samples < N_FFT) 0 else 1 + (samples - N_FFT) / HOP
    }
}