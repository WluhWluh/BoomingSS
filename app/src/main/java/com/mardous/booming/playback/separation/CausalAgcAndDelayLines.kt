package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * Deployment automatic gain control (`causal_iir_gated`), matching
 * `tools/level_normalisation.py::CausalAgcIirGated` and contract `causal-bs-tfc-tdf-v7.json`.
 *
 * Properties:
 *  - Strict zero-sample lookahead (`max_causality_leak = 0`) and chunk-size invariance across
 *    arbitrary frame chunking (`37 / 512 / 4096` vs whole track `< 1e-5 dB`).
 *  - `-60 dBFS` silence gate freezes gain during digital silence so tracks opening silently do not
 *    ramp to `+20 dB` and clip the first transient.
 *  - Allocation-free [processBlock] with `float64` internal state (`36 B`) and per-subblock
 *    `NaN`/`Infinity` self-healing so a corrupted upstream sample can never permanently lock AGC.
 */
class CausalAgcIirGated(
    private val sampleRate: Int = CausalBand5ModelContract.SAMPLE_RATE_HZ,
    private val targetDb: Double = -20.0,
    private val tauRmsSeconds: Double = 0.050,
    private val attackSeconds: Double = 0.075,
    private val releaseSeconds: Double = 4.0,
    private val gateDb: Double = -60.0,
    private val minGainDb: Double = -20.0,
    private val maxGainDb: Double = 20.0,
    private val sub: Int = 64,
) {
    init {
        require(sampleRate > 0) { "sampleRate must be positive, got $sampleRate" }
        require(sub > 0) { "sub-block size must be positive, got $sub" }
        require(minGainDb <= maxGainDb) { "minGainDb ($minGainDb) must be <= maxGainDb ($maxGainDb)" }
    }

    private val pTarget = 10.0.pow(targetDb / 10.0)
    private val gatePower = maxOf(10.0.pow(gateDb / 10.0), 1e-20)
    private val aP = 1.0 - exp(-1.0 / (tauRmsSeconds * sampleRate))
    private val dt = sub.toDouble() / sampleRate
    private val alphaAttack = 1.0 - exp(-dt / attackSeconds)
    private val alphaRelease = 1.0 - exp(-dt / releaseSeconds)
    private val invSub = 1.0 / sub
    private val tenOverLn10 = 10.0 / ln(10.0)
    private val ln10Over20 = ln(10.0) / 20.0

    private var envP = pTarget
    private var currentDb = 0.0
    private var prevScale = 1.0
    private var curScale = 1.0
    private var subPos = 0

    fun reset() {
        envP = pTarget
        currentDb = 0.0
        prevScale = 1.0
        curScale = 1.0
        subPos = 0
    }

    /** Current smoothed gain in dB (diagnostic / testing). */
    fun currentGainDb(): Double = currentDb

    /**
     * Consumes [numFrames] interleaved stereo frames and writes per-frame linear gains into
     * [outGains]. Allocation-free.
     */
    fun processBlock(interleavedStereo: FloatArray, numFrames: Int, outGains: FloatArray) {
        require(numFrames >= 0) { "numFrames must be >= 0, got $numFrames" }
        require(interleavedStereo.size >= numFrames * 2) { "input too short" }
        require(outGains.size >= numFrames) { "output too short" }
        if (numFrames == 0) return

        var envP = this.envP
        var currentDb = this.currentDb
        var prevScale = this.prevScale
        var curScale = this.curScale
        var subPos = this.subPos
        val aP = this.aP
        val invSub = this.invSub
        val sub = this.sub
        val gatePower = this.gatePower
        val targetDb = this.targetDb
        val minGainDb = this.minGainDb
        val maxGainDb = this.maxGainDb
        val alphaAttack = this.alphaAttack
        val alphaRelease = this.alphaRelease
        val tenOverLn10 = this.tenOverLn10
        val ln10Over20 = this.ln10Over20

        var i = 0
        while (i < numFrames) {
            if (subPos == 0) {
                val idx0 = i shl 1
                val l0 = interleavedStereo[idx0].toDouble()
                val r0 = interleavedStereo[idx0 + 1].toDouble()
                val p0 = 0.5 * (l0 * l0 + r0 * r0)
                if (p0.isFinite()) {
                    envP += aP * (p0 - envP)
                }
                if (!envP.isFinite()) envP = pTarget

                prevScale = curScale
                if (envP >= gatePower) {
                    val envDb = ln(envP) * tenOverLn10
                    var want = targetDb - envDb
                    if (want < minGainDb) want = minGainDb else if (want > maxGainDb) want = maxGainDb
                    val alpha = if (want < currentDb) alphaAttack else alphaRelease
                    currentDb += alpha * (want - currentDb)
                    curScale = exp(currentDb * ln10Over20)
                }
                outGains[i] = (prevScale + (curScale - prevScale) * invSub).toFloat()
                i++
                subPos = 1
                if (subPos == sub) {
                    subPos = 0
                    continue
                }
            }
            val remaining = minOf(numFrames - i, sub - subPos)
            val deltaScale = curScale - prevScale
            val rampStep = deltaScale * invSub
            var rampVal = prevScale + deltaScale * (subPos * invSub)
            val end = i + remaining
            var sIdx = i shl 1
            while (i < end) {
                val l = interleavedStereo[sIdx].toDouble()
                val r = interleavedStereo[sIdx + 1].toDouble()
                sIdx += 2
                val p = 0.5 * (l * l + r * r)
                envP += aP * (p - envP)
                rampVal += rampStep
                outGains[i] = rampVal.toFloat()
                i++
            }
            subPos += remaining
            if (subPos == sub) subPos = 0
            if (!envP.isFinite()) envP = pTarget
        }

        this.envP = envP
        this.currentDb = currentDb
        this.prevScale = prevScale
        this.curScale = curScale
        this.subPos = subPos
    }

    /** Convenience helper for whole-signal verification in tests. */
    fun gainsForSignal(waves: FloatArray): FloatArray {
        val frames = waves.size / 2
        val out = FloatArray(frames)
        processBlock(waves, frames, out)
        return out
    }

    companion object {
        /** Maximum absolute difference between two linear gain curves, in dB. */
        fun maxAbsDbDiff(a: FloatArray, b: FloatArray): Double {
            var worst = 0.0
            val n = minOf(a.size, b.size)
            val factor = 20.0 / ln(10.0)
            for (i in 0 until n) {
                val da = factor * ln(if (a[i] > 1e-12f) a[i].toDouble() else 1e-12)
                val db = factor * ln(if (b[i] > 1e-12f) b[i].toDouble() else 1e-12)
                val d = abs(da - db)
                if (d > worst) worst = d
            }
            return worst
        }
    }
}

/**
 * Sample-accurate FIFO ring buffer delaying per-sample AGC gains by [delaySamples] (`1536` by
 * default for `N_FFT - HOP`), initialized to `1.0f` so warmup division never divides by zero.
 */
class WolaGainDelayLine(
    val delaySamples: Int = CausalBand5ModelContract.WOLA_DELAY_SAMPLES,
) {
    init {
        require(delaySamples >= 0) { "delaySamples must be >= 0, got $delaySamples" }
    }

    private val buf = FloatArray(if (delaySamples > 0) delaySamples else 1) { 1.0f }
    private var pos = 0

    fun reset() {
        buf.fill(1.0f)
        pos = 0
    }

    /** Pushes [count] gains into the ring without emitting output (used during `primeHistory`). */
    fun prime(inputGains: FloatArray, count: Int) {
        require(count >= 0 && inputGains.size >= count) { "input buffer too short" }
        val d = delaySamples
        if (d == 0 || count == 0) return
        if (count >= d) {
            System.arraycopy(inputGains, count - d, buf, 0, d)
            pos = 0
        } else {
            val first = minOf(count, d - pos)
            System.arraycopy(inputGains, 0, buf, pos, first)
            val remaining = count - first
            if (remaining > 0) {
                System.arraycopy(inputGains, first, buf, 0, remaining)
                pos = remaining
            } else {
                pos = (pos + first) % d
            }
        }
    }

    /** Pushes [count] current gains and writes the [count] gains delayed by [delaySamples] into [out]. */
    fun pushAndPop(inputGains: FloatArray, count: Int, out: FloatArray) {
        require(inputGains !== out) { "In-place pushAndPop is not supported" }
        require(count >= 0 && inputGains.size >= count && out.size >= count) { "buffer too short" }
        if (count == 0) return
        val d = delaySamples
        if (d == 0) {
            System.arraycopy(inputGains, 0, out, 0, count)
            return
        }
        if (count >= d) {
            val tail = d - pos
            System.arraycopy(buf, pos, out, 0, tail)
            if (pos > 0) System.arraycopy(buf, 0, out, tail, pos)
            System.arraycopy(inputGains, 0, out, d, count - d)
            System.arraycopy(inputGains, count - d, buf, 0, d)
            pos = 0
        } else {
            val first = minOf(count, d - pos)
            System.arraycopy(buf, pos, out, 0, first)
            System.arraycopy(inputGains, 0, buf, pos, first)
            val remaining = count - first
            if (remaining > 0) {
                System.arraycopy(buf, 0, out, first, remaining)
                System.arraycopy(inputGains, first, buf, 0, remaining)
                pos = remaining
            } else {
                pos = (pos + first) % d
            }
        }
    }
}

/**
 * Sample-accurate FIFO ring buffer delaying interleaved stereo audio by [delaySamples] frames
 * (`1536` frames = `12 KiB`) for exact algebraic accompaniment residual `accomp = delayedMix - vocal`.
 */
class StereoDelayLine(
    val delaySamples: Int = CausalBand5ModelContract.WOLA_DELAY_SAMPLES,
) {
    init {
        require(delaySamples >= 0) { "delaySamples must be >= 0, got $delaySamples" }
    }

    private val dFloats = delaySamples * 2
    private val buf = FloatArray(if (dFloats > 0) dFloats else 1)
    private var pos = 0

    fun reset() {
        buf.fill(0.0f)
        pos = 0
    }

    /** Pushes [numFrames] stereo frames into the ring without emitting output (`primeHistory`). */
    fun prime(inputStereo: FloatArray, numFrames: Int) {
        require(numFrames >= 0) { "numFrames must be >= 0" }
        val countFloats = numFrames * 2
        require(inputStereo.size >= countFloats) { "input buffer too short" }
        if (dFloats == 0 || countFloats == 0) return
        if (countFloats >= dFloats) {
            System.arraycopy(inputStereo, countFloats - dFloats, buf, 0, dFloats)
            pos = 0
        } else {
            val first = minOf(countFloats, dFloats - pos)
            System.arraycopy(inputStereo, 0, buf, pos, first)
            val remaining = countFloats - first
            if (remaining > 0) {
                System.arraycopy(inputStereo, first, buf, 0, remaining)
                pos = remaining
            } else {
                pos = (pos + first) % dFloats
            }
        }
    }

    /** Pushes [numFrames] interleaved stereo frames and writes the [numFrames] delayed frames into [out]. */
    fun pushAndPop(inputStereo: FloatArray, numFrames: Int, out: FloatArray) {
        require(inputStereo !== out) { "In-place pushAndPop is not supported" }
        require(numFrames >= 0) { "numFrames must be >= 0" }
        val countFloats = numFrames * 2
        require(inputStereo.size >= countFloats && out.size >= countFloats) { "buffer too short" }
        if (countFloats == 0) return
        if (dFloats == 0) {
            System.arraycopy(inputStereo, 0, out, 0, countFloats)
            return
        }
        if (countFloats >= dFloats) {
            val tail = dFloats - pos
            System.arraycopy(buf, pos, out, 0, tail)
            if (pos > 0) System.arraycopy(buf, 0, out, tail, pos)
            System.arraycopy(inputStereo, 0, out, dFloats, countFloats - dFloats)
            System.arraycopy(inputStereo, countFloats - dFloats, buf, 0, dFloats)
            pos = 0
        } else {
            val first = minOf(countFloats, dFloats - pos)
            System.arraycopy(buf, pos, out, 0, first)
            System.arraycopy(inputStereo, 0, buf, pos, first)
            val remaining = countFloats - first
            if (remaining > 0) {
                System.arraycopy(buf, 0, out, first, remaining)
                System.arraycopy(inputStereo, first, buf, 0, remaining)
                pos = remaining
            } else {
                pos = (pos + first) % dFloats
            }
        }
    }
}

/**
 * Sample-accurate FIFO ring buffer delaying a single mono channel by [delaySamples] samples.
 *
 * Used for `0 / 1 / 2` low-frequency bypass channels (`LFE`, `LFE2`) in `1..24ch` layouts so bass
 * stays phase-locked with separated main channels, and for source-rate dry alignment in [CausalStreamingSeparationEngine].
 */
class MonoDelayLine(
    val delaySamples: Int = CausalBand5ModelContract.WOLA_DELAY_SAMPLES,
) {
    init {
        require(delaySamples >= 0) { "delaySamples must be >= 0, got $delaySamples" }
    }

    private val buf = FloatArray(if (delaySamples > 0) delaySamples else 1)
    private var pos = 0

    fun reset() {
        buf.fill(0.0f)
        pos = 0
    }

    /** Pushes [count] samples into the ring without emitting output (`primeHistory`). */
    fun prime(input: FloatArray, count: Int) {
        require(count >= 0 && input.size >= count) { "input buffer too short" }
        val d = delaySamples
        if (d == 0 || count == 0) return
        if (count >= d) {
            System.arraycopy(input, count - d, buf, 0, d)
            pos = 0
        } else {
            val first = minOf(count, d - pos)
            System.arraycopy(input, 0, buf, pos, first)
            val remaining = count - first
            if (remaining > 0) {
                System.arraycopy(input, first, buf, 0, remaining)
                pos = remaining
            } else {
                pos = (pos + first) % d
            }
        }
    }

    /** Pushes [count] mono samples and writes the [count] samples delayed by [delaySamples] into [out]. */
    fun pushAndPop(input: FloatArray, count: Int, out: FloatArray) {
        require(input !== out) { "In-place pushAndPop is not supported" }
        require(count >= 0 && input.size >= count && out.size >= count) { "buffer too short" }
        if (count == 0) return
        val d = delaySamples
        if (d == 0) {
            System.arraycopy(input, 0, out, 0, count)
            return
        }
        if (count >= d) {
            val tail = d - pos
            System.arraycopy(buf, pos, out, 0, tail)
            if (pos > 0) System.arraycopy(buf, 0, out, tail, pos)
            System.arraycopy(input, 0, out, d, count - d)
            System.arraycopy(input, count - d, buf, 0, d)
            pos = 0
        } else {
            val first = minOf(count, d - pos)
            System.arraycopy(buf, pos, out, 0, first)
            System.arraycopy(input, 0, buf, pos, first)
            val remaining = count - first
            if (remaining > 0) {
                System.arraycopy(buf, 0, out, first, remaining)
                System.arraycopy(input, first, buf, 0, remaining)
                pos = remaining
            } else {
                pos = (pos + first) % d
            }
        }
    }
}