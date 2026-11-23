package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Precomputed Mixed Radix-4 + Radix-2 DIT FFT plan in double precision.
 *
 * Precomputing bit-reversal indices and flat per-stage twiddle tables eliminates per-butterfly
 * trigonometric recurrence drift, removes loop-carried phasor dependencies, and cuts memory passes
 * in half (11 -> 6 for 2048-pt, 8 -> 4 for 256-pt).
 */
internal class Radix4FftPlan(val n: Int) {
    init {
        require(n >= 4 && (n and (n - 1)) == 0) {
            "FFT length must be a power of two >= 4, got $n"
        }
    }

    val bitRev: IntArray = IntArray(n).also { table ->
        val bits = n.countTrailingZeroBits()
        for (i in 0 until n) {
            var v = i
            var r = 0
            for (b in 0 until bits) {
                r = (r shl 1) or (v and 1)
                v = v ushr 1
            }
            table[i] = r
        }
    }

    private val fwdTw: DoubleArray
    private val invTw: DoubleArray
    private val hasTrailingRadix2: Boolean

    init {
        var total = 0
        var q = 4
        while (4 * q <= n) {
            total += (q - 1) * 6
            q = q shl 2
        }
        hasTrailingRadix2 = (q * 2 == n)
        if (hasTrailingRadix2) {
            total += (q - 1) * 2
        }
        fwdTw = DoubleArray(total)
        invTw = DoubleArray(total)

        var off = 0
        q = 4
        while (4 * q <= n) {
            val baseAngle = 2.0 * Math.PI / (4 * q)
            for (k in 1 until q) {
                val a1 = baseAngle * k
                val a2 = a1 * 2.0
                val a3 = a1 * 3.0
                val c1 = cos(a1); val s1 = sin(a1)
                val c2 = cos(a2); val s2 = sin(a2)
                val c3 = cos(a3); val s3 = sin(a3)
                fwdTw[off] = c1;     fwdTw[off + 1] = -s1
                fwdTw[off + 2] = c2; fwdTw[off + 3] = -s2
                fwdTw[off + 4] = c3; fwdTw[off + 5] = -s3
                invTw[off] = c1;     invTw[off + 1] = s1
                invTw[off + 2] = c2; invTw[off + 3] = s2
                invTw[off + 4] = c3; invTw[off + 5] = s3
                off += 6
            }
            q = q shl 2
        }
        if (hasTrailingRadix2) {
            val half = n shr 1
            val baseAngle = 2.0 * Math.PI / n
            for (k in 1 until half) {
                val a = baseAngle * k
                val c = cos(a); val s = sin(a)
                fwdTw[off] = c; fwdTw[off + 1] = -s
                invTw[off] = c; invTw[off + 1] = s
                off += 2
            }
        }
    }

    /**
     * Runs forward FFT stages starting from `q = 4`.
     * Caller must have already loaded bit-reversed input and completed the multiplication-free Stage 1 (`len = 4`).
     */
    fun forwardAfterStage1(re: DoubleArray, im: DoubleArray) {
        val n = this.n
        val tw = this.fwdTw
        var stageOff = 0
        var q = 4
        while (4 * q <= n) {
            val step = q shl 2
            val q2 = q shl 1
            val q3 = q + q2
            var start = 0
            while (start < n) {
                // k = 0: all twiddles are 1 + 0i (zero multiplications).
                val z1 = start + q
                val z2 = start + q2
                val z3 = start + q3
                val a0r = re[start]; val a0i = im[start]
                val a1r = re[z1];    val a1i = im[z1]
                val u0r = a0r + a1r; val u0i = a0i + a1i
                val u1r = a0r - a1r; val u1i = a0i - a1i
                val a2r = re[z2];    val a2i = im[z2]
                val a3r = re[z3];    val a3i = im[z3]
                val u2r = a2r + a3r; val u2i = a2i + a3i
                val u3r = a2r - a3r; val u3i = a2i - a3i
                re[start] = u0r + u2r; im[start] = u0i + u2i
                re[z1]    = u1r + u3i; im[z1]    = u1i - u3r
                re[z2]    = u0r - u2r; im[z2]    = u0i - u2i
                re[z3]    = u1r - u3i; im[z3]    = u1i + u3r

                var twOff = stageOff
                var i0 = start + 1
                val limit = start + q
                while (i0 < limit) {
                    val i1 = i0 + q
                    val i2 = i0 + q2
                    val i3 = i0 + q3

                    val w1r = tw[twOff];     val w1i = tw[twOff + 1]
                    val w2r = tw[twOff + 2]; val w2i = tw[twOff + 3]
                    val w3r = tw[twOff + 4]; val w3i = tw[twOff + 5]
                    twOff += 6

                    val br = re[i1]; val bi = im[i1]
                    val bpr = br * w2r - bi * w2i; val bpi = br * w2i + bi * w2r
                    val ar = re[i0]; val ai = im[i0]
                    val t0r = ar + bpr;  val t0i = ai + bpi
                    val t1r = ar - bpr;  val t1i = ai - bpi

                    val cr = re[i2]; val ci = im[i2]
                    val cpr = cr * w1r - ci * w1i; val cpi = cr * w1i + ci * w1r
                    val dr = re[i3]; val di = im[i3]
                    val dpr = dr * w3r - di * w3i; val dpi = dr * w3i + di * w3r
                    val t2r = cpr + dpr; val t2i = cpi + dpi
                    val t3r = cpr - dpr; val t3i = cpi - dpi

                    re[i0] = t0r + t2r; im[i0] = t0i + t2i
                    re[i1] = t1r + t3i; im[i1] = t1i - t3r
                    re[i2] = t0r - t2r; im[i2] = t0i - t2i
                    re[i3] = t1r - t3i; im[i3] = t1i + t3r
                    i0++
                }
                start += step
            }
            stageOff += (q - 1) * 6
            q = step
        }
        if (hasTrailingRadix2) {
            val half = n shr 1
            val r0 = re[0]; val i0v = im[0]
            val rh = re[half]; val ih = im[half]
            re[0] = r0 + rh; im[0] = i0v + ih
            re[half] = r0 - rh; im[half] = i0v - ih

            var twOff = stageOff
            for (k in 1 until half) {
                val j = k + half
                val wr = tw[twOff]; val wi = tw[twOff + 1]
                twOff += 2
                val xr = re[j]; val xi = im[j]
                val vr = xr * wr - xi * wi
                val vi = xr * wi + xi * wr
                val ar = re[k]; val ai = im[k]
                re[k] = ar + vr; im[k] = ai + vi
                re[j] = ar - vr; im[j] = ai - vi
            }
        }
    }

    /**
     * Runs unscaled inverse FFT stages starting from `q = 4`.
     * The `1 / n` factor is absorbed into the synthesis window to avoid an extra full-array pass.
     */
    fun inverseUnscaledAfterStage1(re: DoubleArray, im: DoubleArray) {
        val n = this.n
        val tw = this.invTw
        var stageOff = 0
        var q = 4
        while (4 * q <= n) {
            val step = q shl 2
            val q2 = q shl 1
            val q3 = q + q2
            var start = 0
            while (start < n) {
                val z1 = start + q
                val z2 = start + q2
                val z3 = start + q3
                val a0r = re[start]; val a0i = im[start]
                val a1r = re[z1];    val a1i = im[z1]
                val u0r = a0r + a1r; val u0i = a0i + a1i
                val u1r = a0r - a1r; val u1i = a0i - a1i
                val a2r = re[z2];    val a2i = im[z2]
                val a3r = re[z3];    val a3i = im[z3]
                val u2r = a2r + a3r; val u2i = a2i + a3i
                val u3r = a2r - a3r; val u3i = a2i - a3i
                re[start] = u0r + u2r; im[start] = u0i + u2i
                re[z1]    = u1r - u3i; im[z1]    = u1i + u3r
                re[z2]    = u0r - u2r; im[z2]    = u0i - u2i
                re[z3]    = u1r + u3i; im[z3]    = u1i - u3r

                var twOff = stageOff
                var i0 = start + 1
                val limit = start + q
                while (i0 < limit) {
                    val i1 = i0 + q
                    val i2 = i0 + q2
                    val i3 = i0 + q3

                    val w1r = tw[twOff];     val w1i = tw[twOff + 1]
                    val w2r = tw[twOff + 2]; val w2i = tw[twOff + 3]
                    val w3r = tw[twOff + 4]; val w3i = tw[twOff + 5]
                    twOff += 6

                    val br = re[i1]; val bi = im[i1]
                    val bpr = br * w2r - bi * w2i; val bpi = br * w2i + bi * w2r
                    val ar = re[i0]; val ai = im[i0]
                    val t0r = ar + bpr;  val t0i = ai + bpi
                    val t1r = ar - bpr;  val t1i = ai - bpi

                    val cr = re[i2]; val ci = im[i2]
                    val cpr = cr * w1r - ci * w1i; val cpi = cr * w1i + ci * w1r
                    val dr = re[i3]; val di = im[i3]
                    val dpr = dr * w3r - di * w3i; val dpi = dr * w3i + di * w3r
                    val t2r = cpr + dpr; val t2i = cpi + dpi
                    val t3r = cpr - dpr; val t3i = cpi - dpi

                    re[i0] = t0r + t2r; im[i0] = t0i + t2i
                    re[i1] = t1r - t3i; im[i1] = t1i + t3r
                    re[i2] = t0r - t2r; im[i2] = t0i - t2i
                    re[i3] = t1r + t3i; im[i3] = t1i - t3r
                    i0++
                }
                start += step
            }
            stageOff += (q - 1) * 6
            q = step
        }
        if (hasTrailingRadix2) {
            val half = n shr 1
            val r0 = re[0]; val i0v = im[0]
            val rh = re[half]; val ih = im[half]
            re[0] = r0 + rh; im[0] = i0v + ih
            re[half] = r0 - rh; im[half] = i0v - ih

            var twOff = stageOff
            for (k in 1 until half) {
                val j = k + half
                val wr = tw[twOff]; val wi = tw[twOff + 1]
                twOff += 2
                val xr = re[j]; val xi = im[j]
                val vr = xr * wr - xi * wi
                val vi = xr * wi + xi * wr
                val ar = re[k]; val ai = im[k]
                re[k] = ar + vr; im[k] = ai + vi
                re[j] = ar - vr; im[j] = ai - vi
            }
        }
    }
}

/**
 * Shared immutable DSP lookup tables for contract `causal-bs-tfc-tdf-v7`.
 *
 * Keeping FFT plans, bit-reversed windows, and precomputed WOLA inverse-norm tables in one
 * read-only singleton prevents multiplying lookup-table memory across 1..24 multichannel slots.
 */
internal object CausalBand5DspTables {
    const val N_FFT = CausalBand5ModelContract.FFT_SIZE             // 2048
    const val HOP = CausalBand5ModelContract.HOP_SIZE               // 512
    const val WOLA_DELAY = CausalBand5ModelContract.WOLA_DELAY_SAMPLES // 1536
    const val BINS = 1_024
    const val SHORT_N_FFT = 256
    const val SHORT_BINS = 128

    // Authoritative `causal-bs-tfc-tdf-v7.json` model.bandSplit definition.
    val DEFAULT_BAND_BINS = intArrayOf(32, 224, 256, 256, 256)
    val DEFAULT_BAND_POSITIONS = intArrayOf(16, 56, 32, 16, 8)

    val longPlan = Radix4FftPlan(N_FFT)
    val shortPlan = Radix4FftPlan(SHORT_N_FFT)

    private val sqrtHannF32 = FloatArray(N_FFT) { i ->
        sqrt(0.5 - 0.5 * cos(2.0 * Math.PI * i / N_FFT)).toFloat()
    }
    private val shortHannF32 = FloatArray(SHORT_N_FFT) { i ->
        (0.5 - 0.5 * cos(2.0 * Math.PI * i / SHORT_N_FFT)).toFloat()
    }

    val longBitRevSrc2 = IntArray(N_FFT) { i -> longPlan.bitRev[i] shl 1 }
    val longBitRevWin = DoubleArray(N_FFT) { i -> sqrtHannF32[longPlan.bitRev[i]].toDouble() }
    val shortBitRevSrc2 = IntArray(SHORT_N_FFT) { i -> shortPlan.bitRev[i] shl 1 }
    val shortBitRevWin = DoubleArray(SHORT_N_FFT) { i -> shortHannF32[shortPlan.bitRev[i]].toDouble() }

    /** 9-bit reversal for branchless sequential Stage-1 inverse load: `bitRev9[m] = bitRev[4 * m]`. */
    val bitRev9 = IntArray(N_FFT / 4) { m -> longPlan.bitRev[m shl 2] }

    /** Synthesis window with `1 / N_FFT` pre-folded (eliminates separate IFFT scaling pass). */
    val synthWindowScaled = DoubleArray(N_FFT) { i ->
        sqrtHannF32[i].toDouble() / N_FFT
    }

    val invWarmupNorm = DoubleArray(WOLA_DELAY) { i ->
        var sumSq = 0.0
        var offset = i
        while (offset >= 0) {
            val w = sqrtHannF32[offset].toDouble()
            sumSq += w * w
            offset -= HOP
        }
        1.0 / maxOf(sumSq, 1e-8)
    }

    val invSteadyNorm = DoubleArray(HOP) { k ->
        val w0 = sqrtHannF32[k].toDouble()
        val w1 = sqrtHannF32[k + HOP].toDouble()
        val w2 = sqrtHannF32[k + HOP * 2].toDouble()
        val w3 = sqrtHannF32[k + HOP * 3].toDouble()
        1.0 / (w0 * w0 + w1 * w1 + w2 * w2 + w3 * w3)
    }

    /** Window-squared values retained only for whole-buffer regression checks in tests. */
    val windowSq = DoubleArray(N_FFT) { i ->
        val w = sqrtHannF32[i].toDouble()
        w * w
    }
}