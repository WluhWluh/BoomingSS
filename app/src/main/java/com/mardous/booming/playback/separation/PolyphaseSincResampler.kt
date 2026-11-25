package com.mardous.booming.playback.separation

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Immutable polyphase Kaiser-windowed sinc filter table shared across resampler instances with
 * identical rate/filter parameters.
 */
internal class PolyphaseKernelTable private constructor(
    val halfTaps: Int,
    val numTaps: Int,
    val numPhases: Int,
    val weights: FloatArray,
) {
    companion object {
        fun build(
            inSampleRateHz: Int,
            outSampleRateHz: Int,
            baseHalfTaps: Int,
            numPhases: Int,
            kaiserBeta: Double,
            cutoffScale: Double,
        ): PolyphaseKernelTable {
            val ratio = minOf(1.0, outSampleRateHz.toDouble() / inSampleRateHz.toDouble())
            val halfTaps = ceil(baseHalfTaps.toDouble() / ratio).toInt().coerceAtLeast(1)
            val numTaps = halfTaps * 2 + 1
            val fc = ratio * cutoffScale
            val halfWindow = halfTaps + 0.5
            val invI0Beta = 1.0 / besselI0(kaiserBeta)

            val weights = FloatArray((numPhases + 1) * numTaps)
            val row = DoubleArray(numTaps)

            for (p in 0..numPhases) {
                val mu = -0.5 + p.toDouble() / numPhases.toDouble()
                var sum = 0.0
                for (k in 0 until numTaps) {
                    val j = k - halfTaps
                    val d = mu - j
                    val x = d / halfWindow
                    val rad = maxOf(0.0, 1.0 - x * x)
                    val window = besselI0(kaiserBeta * sqrt(rad)) * invI0Beta
                    val sinc = normalizedSinc(fc * d)
                    val h = fc * sinc * window
                    row[k] = h
                    sum += h
                }
                // Normalize each phase row to exact unity DC gain (zero DC ripple across phases).
                val invSum = if (abs(sum) > 1e-12) 1.0 / sum else 1.0
                val base = p * numTaps
                for (k in 0 until numTaps) {
                    weights[base + k] = (row[k] * invSum).toFloat()
                }
            }
            return PolyphaseKernelTable(
                halfTaps = halfTaps,
                numTaps = numTaps,
                numPhases = numPhases,
                weights = weights,
            )
        }

        /** Normalized sinc `sin(pi * x) / (pi * x)` with `sinc(0) = 1`. */
        private fun normalizedSinc(x: Double): Double {
            if (abs(x) < 1e-12) return 1.0
            val px = PI * x
            return sin(px) / px
        }

        /** Zeroth-order modified Bessel function of the first kind `I0(x)` to double precision. */
        private fun besselI0(x: Double): Double {
            val halfX = 0.5 * x
            var sum = 1.0
            var term = 1.0
            for (k in 1..64) {
                val t = halfX / k
                term *= t * t
                sum += term
                if (term <= 1e-16 * sum) break
            }
            return sum
        }
    }
}

/**
 * Streaming, zero-phase-bias polyphase Kaiser-windowed sinc resampler for arbitrary channel counts.
 *
 * Key properties:
 *  - **Bypass**: when `inSampleRateHz == outSampleRateHz`, [process] copies frames directly with
 *    zero latency and zero filtering.
 *  - **Exact continuous-time `t = 0` alignment**: odd symmetric taps (`2 * halfTaps + 1`) centered
 *    at `center = floor(srcPos + 0.5)` with `mu in [-0.5, +0.5)` and `halfTaps` leading zeros mean
 *    output frame `m` samples exact continuous time `t = m / outSampleRateHz` (`< 0.001` sample
 *    phase error). In the vocal-only residual path (`src -> 44.1k -> vocal-only -> src`), `vocal_src[k]` aligns 1:1 with
 *    `dry_src[k]` at index `k` with zero fractional delay bias.
 *  - **Zero long-term phase drift**: advances `srcPos` using `gcd`-reduced exact rational integer
 *    arithmetic (`inStep / outStep`) instead of accumulating floating-point steps.
 *  - **Allocation-free steady state**: internal sliding history grows once to fit caller chunks and
 *    reuses all scratch buffers thereafter.
 */
class PolyphaseSincResampler internal constructor(
    val inSampleRateHz: Int,
    val outSampleRateHz: Int,
    val channelCount: Int,
    private val kernel: PolyphaseKernelTable?,
) {
    constructor(
        inSampleRateHz: Int,
        outSampleRateHz: Int,
        channelCount: Int,
        baseHalfTaps: Int = DEFAULT_BASE_HALF_TAPS,
        numPhases: Int = DEFAULT_NUM_PHASES,
        kaiserBeta: Double = DEFAULT_KAISER_BETA,
        cutoffScale: Double = DEFAULT_CUTOFF_SCALE,
    ) : this(
        inSampleRateHz = inSampleRateHz,
        outSampleRateHz = outSampleRateHz,
        channelCount = channelCount,
        kernel = if (inSampleRateHz == outSampleRateHz) {
            null
        } else {
            require(inSampleRateHz > 0 && outSampleRateHz > 0) {
                "Sample rates must be positive: in=$inSampleRateHz out=$outSampleRateHz"
            }
            require(baseHalfTaps >= 1) { "baseHalfTaps must be >= 1, got $baseHalfTaps" }
            require(numPhases >= 16) { "numPhases must be >= 16, got $numPhases" }
            require(kaiserBeta >= 0.0) { "kaiserBeta must be >= 0, got $kaiserBeta" }
            require(cutoffScale in 0.1..1.0) { "cutoffScale must be in [0.1, 1.0], got $cutoffScale" }
            PolyphaseKernelTable.build(
                inSampleRateHz = inSampleRateHz,
                outSampleRateHz = outSampleRateHz,
                baseHalfTaps = baseHalfTaps,
                numPhases = numPhases,
                kaiserBeta = kaiserBeta,
                cutoffScale = cutoffScale,
            )
        },
    )

    init {
        require(inSampleRateHz > 0 && outSampleRateHz > 0) {
            "Sample rates must be positive: in=$inSampleRateHz out=$outSampleRateHz"
        }
        require(channelCount > 0) { "channelCount must be positive, got $channelCount" }
    }

    val isBypass: Boolean = (inSampleRateHz == outSampleRateHz)
    val halfTaps: Int = kernel?.halfTaps ?: 0
    val numTaps: Int = kernel?.numTaps ?: 1
    val numPhases: Int = kernel?.numPhases ?: 0

    // Exact rational step: srcPos += inStep / outStep = stepNum / denom,
    // with signedRem maintained strictly in [-halfDenom, +halfDenom).
    private val inStep: Long
    private val outStep: Long
    private val stepNum: Long
    private val denom: Long
    private val halfDenom: Long
    private val invDenom: Double

    // Sliding interleaved history buffer; frame 0 of `history` is global input index `historyStartIndex`.
    private var history: FloatArray
    private var bufferedFrames: Int = 0
    private var historyStartIndex: Long = 0L

    // Exact continuous-time cursor `srcPos = center + signedRem / denom`.
    private var center: Long = 0L
    private var signedRem: Long = 0L

    var totalInputFrames: Long = 0L
        private set
    var totalOutputFrames: Long = 0L
        private set

    // Reusable per-frame accumulator for channelCount >= 3 (zero allocation on hot path).
    private val channelAcc: FloatArray = if (channelCount >= 3) FloatArray(channelCount) else EMPTY_FLOAT_ARRAY

    init {
        val g = gcd(inSampleRateHz.toLong(), outSampleRateHz.toLong())
        inStep = inSampleRateHz.toLong() / g
        outStep = outSampleRateHz.toLong() / g
        stepNum = inStep * 2L
        denom = outStep * 2L
        halfDenom = outStep
        invDenom = 1.0 / denom.toDouble()

        val initialFrames = if (isBypass) 0 else (numTaps + 256)
        history = FloatArray(initialFrames * channelCount)
        reset()
    }

    /** Clears all streaming state and restores initial `halfTaps` zero history at `t = 0`. */
    fun reset() {
        center = 0L
        signedRem = 0L
        totalInputFrames = 0L
        totalOutputFrames = 0L
        if (isBypass) {
            bufferedFrames = 0
            historyStartIndex = 0L
        } else {
            history.fill(0.0f, 0, halfTaps * channelCount)
            bufferedFrames = halfTaps
            historyStartIndex = -halfTaps.toLong()
        }
    }

    /** Safe upper bound on output frames that [process] can emit for [inputFrames] new input frames. */
    fun maxOutputFrames(inputFrames: Int): Int {
        require(inputFrames >= 0) { "inputFrames must be >= 0, got $inputFrames" }
        if (inputFrames == 0) return 0
        if (isBypass) return inputFrames
        return ceil((inputFrames + 2).toDouble() * outSampleRateHz.toDouble() / inSampleRateHz.toDouble()).toInt() + 2
    }

    /** Safe upper bound on output frames that [drain] can emit at end-of-stream. */
    fun maxDrainOutputFrames(): Int {
        if (isBypass) return 0
        return ceil((halfTaps + 2).toDouble() * outSampleRateHz.toDouble() / inSampleRateHz.toDouble()).toInt() + 2
    }

    /** Exact total output frames emitted across `process(...)` + `drain()` for [totalInFrames] input frames. */
    fun expectedTotalOutputFrames(totalInFrames: Long): Long {
        require(totalInFrames >= 0L) { "totalInFrames must be >= 0" }
        if (totalInFrames == 0L) return 0L
        if (isBypass) return totalInFrames
        return (totalInFrames * outSampleRateHz.toLong() + inSampleRateHz.toLong() - 1L) / inSampleRateHz.toLong()
    }

    /**
     * Feeds [inputFrames] interleaved frames from [input] (starting at [inputOffsetFrames]) and
     * writes all ready resampled frames into [output] (starting at [outputOffsetFrames]).
     *
     * @return number of output frames written.
     */
    fun process(
        input: FloatArray,
        inputFrames: Int,
        output: FloatArray,
        inputOffsetFrames: Int = 0,
        outputOffsetFrames: Int = 0,
    ): Int {
        require(inputFrames >= 0) { "inputFrames must be >= 0, got $inputFrames" }
        require(inputOffsetFrames >= 0 && outputOffsetFrames >= 0) { "Offsets must be >= 0" }
        val ch = channelCount
        require(input.size >= (inputOffsetFrames + inputFrames) * ch) { "input buffer too short" }
        if (inputFrames == 0) return 0

        if (isBypass) {
            require(output.size >= (outputOffsetFrames + inputFrames) * ch) { "output buffer too short" }
            System.arraycopy(
                input,
                inputOffsetFrames * ch,
                output,
                outputOffsetFrames * ch,
                inputFrames * ch,
            )
            totalInputFrames += inputFrames
            totalOutputFrames += inputFrames
            return inputFrames
        }

        ensureHistoryCapacity(bufferedFrames + inputFrames)
        System.arraycopy(
            input,
            inputOffsetFrames * ch,
            history,
            bufferedFrames * ch,
            inputFrames * ch,
        )
        bufferedFrames += inputFrames
        totalInputFrames += inputFrames

        return emitReadyFrames(
            output = output,
            outputOffsetFrames = outputOffsetFrames,
            stopAtEndOfStream = false,
        )
    }

    /**
     * Flushes all remaining frames buffered by the causal filter window at end-of-stream by
     * appending zero tail samples, stopping strictly at `t < totalInputFrames / inSampleRateHz`.
     *
     * @return number of remaining output frames written.
     */
    fun drain(
        output: FloatArray,
        outputOffsetFrames: Int = 0,
    ): Int {
        require(outputOffsetFrames >= 0) { "outputOffsetFrames must be >= 0" }
        if (isBypass || totalInputFrames == 0L) return 0

        val ch = channelCount
        val padFrames = halfTaps + 1
        ensureHistoryCapacity(bufferedFrames + padFrames)
        history.fill(0.0f, bufferedFrames * ch, (bufferedFrames + padFrames) * ch)
        bufferedFrames += padFrames

        return emitReadyFrames(
            output = output,
            outputOffsetFrames = outputOffsetFrames,
            stopAtEndOfStream = true,
        )
    }

    private fun emitReadyFrames(
        output: FloatArray,
        outputOffsetFrames: Int,
        stopAtEndOfStream: Boolean,
    ): Int {
        val kTable = kernel!!
        val weights = kTable.weights
        val nTaps = kTable.numTaps
        val hTaps = kTable.halfTaps
        val nPhases = kTable.numPhases
        val ch = channelCount
        val hist = history
        val availableEnd = historyStartIndex + bufferedFrames
        val maxOutFrames = (output.size / ch) - outputOffsetFrames

        var emitted = 0
        var outFloatIdx = outputOffsetFrames * ch

        while (true) {
            if (stopAtEndOfStream) {
                // Stop once continuous time srcPos >= totalInputFrames (center > N, or center == N && rem >= 0).
                if (center > totalInputFrames || (center == totalInputFrames && signedRem >= 0L)) {
                    break
                }
            }
            if (center + hTaps >= availableEnd) {
                break
            }
            require(emitted < maxOutFrames) {
                "output buffer too short: capacity $maxOutFrames frames exhausted (use maxOutputFrames/maxDrainOutputFrames)"
            }

            val baseFrame = (center - hTaps - historyStartIndex).toInt()
            val phasePos = (signedRem.toDouble() * invDenom + 0.5) * nPhases
            val p0 = phasePos.toInt().coerceIn(0, nPhases - 1)
            val alpha = (phasePos - p0).toFloat()
            val row0 = p0 * nTaps
            val row1 = row0 + nTaps

            when (ch) {
                1 -> {
                    var acc = 0.0f
                    var hIdx = baseFrame
                    for (k in 0 until nTaps) {
                        val w0 = weights[row0 + k]
                        val w = w0 + alpha * (weights[row1 + k] - w0)
                        acc += hist[hIdx] * w
                        hIdx++
                    }
                    output[outFloatIdx] = acc
                    outFloatIdx++
                }
                2 -> {
                    var accL = 0.0f
                    var accR = 0.0f
                    var hIdx = baseFrame shl 1
                    for (k in 0 until nTaps) {
                        val w0 = weights[row0 + k]
                        val w = w0 + alpha * (weights[row1 + k] - w0)
                        accL += hist[hIdx] * w
                        accR += hist[hIdx + 1] * w
                        hIdx += 2
                    }
                    output[outFloatIdx] = accL
                    output[outFloatIdx + 1] = accR
                    outFloatIdx += 2
                }
                else -> {
                    val acc = channelAcc
                    acc.fill(0.0f)
                    var hIdx = baseFrame * ch
                    for (k in 0 until nTaps) {
                        val w0 = weights[row0 + k]
                        val w = w0 + alpha * (weights[row1 + k] - w0)
                        for (c in 0 until ch) {
                            acc[c] += hist[hIdx + c] * w
                        }
                        hIdx += ch
                    }
                    System.arraycopy(acc, 0, output, outFloatIdx, ch)
                    outFloatIdx += ch
                }
            }

            // Advance rational cursor by inStep / outStep, re-normalizing signedRem into [-halfDenom, +halfDenom).
            signedRem += stepNum
            if (signedRem >= halfDenom) {
                val carry = (signedRem + halfDenom) / denom
                center += carry
                signedRem -= carry * denom
            }
            emitted++
        }

        totalOutputFrames += emitted

        // Discard history frames strictly older than the leftmost tap needed by the next output frame.
        val drop = (center - hTaps - historyStartIndex).toInt().coerceIn(0, bufferedFrames)
        if (drop > 0) {
            val keep = bufferedFrames - drop
            if (keep > 0) {
                System.arraycopy(hist, drop * ch, hist, 0, keep * ch)
            }
            bufferedFrames = keep
            historyStartIndex += drop
        }
        return emitted
    }

    private fun ensureHistoryCapacity(requiredFrames: Int) {
        val requiredFloats = requiredFrames * channelCount
        if (history.size >= requiredFloats) return
        var newFrames = maxOf(requiredFrames, history.size / channelCount * 2)
        if (newFrames < requiredFrames) newFrames = requiredFrames
        val grown = FloatArray(newFrames * channelCount)
        if (bufferedFrames > 0) {
            System.arraycopy(history, 0, grown, 0, bufferedFrames * channelCount)
        }
        history = grown
    }

    companion object {
        const val DEFAULT_BASE_HALF_TAPS = 16
        const val DEFAULT_NUM_PHASES = 256
        const val DEFAULT_KAISER_BETA = 6.8
        const val DEFAULT_CUTOFF_SCALE = 0.95

        private val EMPTY_FLOAT_ARRAY = FloatArray(0)

        /**
         * Creates a pair/group of resamplers sharing the same precomputed [PolyphaseKernelTable]
         * (useful for multi-slot engines so 24ch layouts compute the Kaiser table only once).
         */
        fun createShared(
            inSampleRateHz: Int,
            outSampleRateHz: Int,
            channelCount: Int,
            count: Int,
            baseHalfTaps: Int = DEFAULT_BASE_HALF_TAPS,
            numPhases: Int = DEFAULT_NUM_PHASES,
            kaiserBeta: Double = DEFAULT_KAISER_BETA,
            cutoffScale: Double = DEFAULT_CUTOFF_SCALE,
        ): Array<PolyphaseSincResampler> {
            require(count >= 1) { "count must be >= 1, got $count" }
            val sharedKernel = if (inSampleRateHz == outSampleRateHz) {
                null
            } else {
                PolyphaseKernelTable.build(
                    inSampleRateHz = inSampleRateHz,
                    outSampleRateHz = outSampleRateHz,
                    baseHalfTaps = baseHalfTaps,
                    numPhases = numPhases,
                    kaiserBeta = kaiserBeta,
                    cutoffScale = cutoffScale,
                )
            }
            return Array(count) {
                PolyphaseSincResampler(
                    inSampleRateHz = inSampleRateHz,
                    outSampleRateHz = outSampleRateHz,
                    channelCount = channelCount,
                    kernel = sharedKernel,
                )
            }
        }

        private fun gcd(a: Long, b: Long): Long {
            var x = abs(a)
            var y = abs(b)
            while (y != 0L) {
                val t = x % y
                x = y
                y = t
            }
            return if (x == 0L) 1L else x
        }
    }
}