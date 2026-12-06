package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.BlockProcessMetrics
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.SeparationAudioFormat
import java.util.concurrent.atomic.AtomicLong

/**
 * Callback receiving `0`-offset aligned dual-stem interleaved PCM chunks in the stream's original
 * physical channel layout.
 *
 * Buffers passed to [onStems] are owned and reused by [CausalStreamingSeparationEngine]; callers
 * must consume or copy them before returning.
 */
fun interface StemOutputConsumer {
    fun onStems(
        vocalInterleaved: FloatArray,
        accompInterleaved: FloatArray,
        frameCount: Int,
    )
}

/** Optional per-block real-time budget telemetry observer for playback overload detection. */
fun interface BlockMetricsListener {
    fun onBlockProcessed(metrics: BlockProcessMetrics)
}

/**
 * Per-slot causal DSP state (`~96 KiB`) servicing one stereo pair or mono-duplicated slot at
 * `44.1 kHz`.
 */
internal class PairDspSlot {
    private val agc = CausalAgcIirGated()
    private val gainDelay = WolaGainDelayLine(WOLA_DELAY_SAMPLES)
    private val mixDelay = StereoDelayLine(WOLA_DELAY_SAMPLES)
    private val synth = StreamingWolaSynthesiser(FRAMES_PER_BLOCK)

    private val inBuf = FloatArray((WOLA_DELAY_SAMPLES + BLOCK_SAMPLES) * 2)
    private val inGains = FloatArray(BLOCK_SAMPLES)
    private val outGains = FloatArray(BLOCK_SAMPLES)

    fun reset() {
        agc.reset()
        gainDelay.reset()
        mixDelay.reset()
        synth.reset()
        inBuf.fill(0.0f)
    }

    /** Current smoothed AGC gain in dB (internal diagnostic/test hook). */
    internal fun currentAgcGainDb(): Double = agc.currentGainDb()

    /**
     * Primes AGC, delay lines, and `inBuf[0..1535]` with real past dry audio (`count <= BLOCK_SAMPLES`)
     * without emitting output or advancing WOLA.
     */
    fun primeChunk(sanitizedStereoChunk: FloatArray, count: Int) {
        if (count <= 0) return
        require(count <= BLOCK_SAMPLES) { "primeChunk expects count <= $BLOCK_SAMPLES, got $count" }

        agc.processBlock(sanitizedStereoChunk, count, inGains)
        gainDelay.prime(inGains, count)
        mixDelay.prime(sanitizedStereoChunk, count)

        val delayFloats = WOLA_DELAY_SAMPLES shl 1
        if (count >= WOLA_DELAY_SAMPLES) {
            val srcStartFrame = count - WOLA_DELAY_SAMPLES
            var dst = 0
            var src = srcStartFrame shl 1
            for (i in 0 until WOLA_DELAY_SAMPLES) {
                val g = inGains[srcStartFrame + i]
                inBuf[dst] = sanitizedStereoChunk[src] * g
                inBuf[dst + 1] = sanitizedStereoChunk[src + 1] * g
                dst += 2
                src += 2
            }
        } else {
            val shiftFloats = count shl 1
            val keepFloats = delayFloats - shiftFloats
            System.arraycopy(inBuf, shiftFloats, inBuf, 0, keepFloats)
            var dst = keepFloats
            var src = 0
            for (i in 0 until count) {
                val g = inGains[i]
                inBuf[dst] = sanitizedStereoChunk[src] * g
                inBuf[dst + 1] = sanitizedStereoChunk[src + 1] * g
                dst += 2
                src += 2
            }
        }
    }

    /**
     * Runs one full `4096`-frame causal block for slot [pairIndex].
     *
     * Writes `4096` finite stereo frames into [vocalOutStereo] and [delayedMixOutStereo].
     * Returns `true` if a non-finite model output was intercepted and safely recovered.
     *
     */
    fun processBlock(
        pairIndex: Int,
        sanitizedMixStereo: FloatArray,
        frontEnd: CausalBand5FrontEnd,
        session: SourceSeparationInferenceSession,
        packedScratch: FloatArray,
        alignedEnvScratch: FloatArray,
        vocalSpecScratch: FloatArray,
        vocalRawScratch: FloatArray,
        vocalOutStereo: FloatArray,
        delayedMixOutStereo: FloatArray,
    ): Boolean {
        agc.processBlock(sanitizedMixStereo, BLOCK_SAMPLES, inGains)
        gainDelay.pushAndPop(inGains, BLOCK_SAMPLES, outGains)
        mixDelay.pushAndPop(sanitizedMixStereo, BLOCK_SAMPLES, delayedMixOutStereo)

        var dst = WOLA_DELAY_SAMPLES shl 1
        var src = 0
        for (i in 0 until BLOCK_SAMPLES) {
            val g = inGains[i]
            inBuf[dst] = sanitizedMixStereo[src] * g
            inBuf[dst + 1] = sanitizedMixStereo[src + 1] * g
            dst += 2
            src += 2
        }

        frontEnd.analyzeBlock(inBuf, packedScratch, alignedEnvScratch)
        System.arraycopy(inBuf, BLOCK_SAMPLES shl 1, inBuf, 0, WOLA_DELAY_SAMPLES shl 1)

        session.runPair(pairIndex, packedScratch, alignedEnvScratch, vocalSpecScratch)

        // Gate 1: validate model spectrum BEFORE WOLA overlap-add so NaN can never poison `acc`.
        var specFinite = true
        for (i in 0 until VOCAL_SPEC_FLOATS) {
            if (!vocalSpecScratch[i].isFinite()) {
                specFinite = false
                break
            }
        }
        if (!specFinite) {
            synth.addBlockAndPop(ZERO_VOCAL_SPEC, vocalRawScratch)
            session.resetPairCache(pairIndex)
            vocalOutStereo.fill(0.0f, 0, BLOCK_SAMPLES shl 1)
            return true
        }

        synth.addBlockAndPop(vocalSpecScratch, vocalRawScratch)

        // Gate 2: undo delayed AGC gain and guard against overflow to Infinity / NaN.
        var rawFinite = true
        var outFinite = true
        var idx = 0
        for (i in 0 until BLOCK_SAMPLES) {
            val rawL = vocalRawScratch[idx]
            val rawR = vocalRawScratch[idx + 1]
            if (!rawL.isFinite() || !rawR.isFinite()) {
                rawFinite = false
                outFinite = false
                break
            }
            val g = outGains[i]
            val invG = 1.0f / if (g > MIN_AGC_GAIN_FLOOR) g else MIN_AGC_GAIN_FLOOR
            val vL = rawL * invG
            val vR = rawR * invG
            if (!vL.isFinite() || !vR.isFinite()) {
                outFinite = false
                break
            }
            vocalOutStereo[idx] = vL
            vocalOutStereo[idx + 1] = vR
            idx += 2
        }

        if (!outFinite) {
            if (!rawFinite) {
                // Only reset WOLA accumulator if non-finite actually entered `vocalRaw`.
                synth.reset()
            }
            session.resetPairCache(pairIndex)
            vocalOutStereo.fill(0.0f, 0, BLOCK_SAMPLES shl 1)
            return true
        }
        return false
    }

    private companion object {
        const val FRAMES_PER_BLOCK = CausalBand5ModelContract.FRAMES_PER_BLOCK
        const val BLOCK_SAMPLES = CausalBand5ModelContract.BLOCK_SAMPLES
        const val WOLA_DELAY_SAMPLES = CausalBand5ModelContract.WOLA_DELAY_SAMPLES
        const val VOCAL_SPEC_FLOATS = FRAMES_PER_BLOCK * CausalBand5FrontEnd.BINS * 4
        const val MIN_AGC_GAIN_FLOOR = 1e-6f

        val ZERO_VOCAL_SPEC = FloatArray(VOCAL_SPEC_FLOATS)
    }
}

/**
 * Primitive circular FIFO queue of interleaved multi-channel float frames (zero boxing, zero
 * steady-state allocation), used by the vocal-only resampled residual path to retain exact source-rate dry frames (`dry_src[k]`)
 * until aligned `vocal_src[k]` emerges from the upsampler.
 */
internal class InterleavedFrameQueue(
    val channelCount: Int,
    initialCapacityFrames: Int,
) {
    init {
        require(channelCount > 0) { "channelCount must be positive, got $channelCount" }
        require(initialCapacityFrames >= 1) { "initialCapacityFrames must be >= 1" }
    }

    private var capacityFrames = initialCapacityFrames
    private var data = FloatArray(capacityFrames * channelCount)
    private var headFrame = 0
    var sizeFrames: Int = 0
        private set

    fun clear() {
        headFrame = 0
        sizeFrames = 0
    }

    fun pushSanitized(src: FloatArray, srcOffsetFrames: Int, frameCount: Int) {
        if (frameCount <= 0) return
        ensureCapacity(sizeFrames + frameCount)
        val ch = channelCount
        val tailFrame = (headFrame + sizeFrames) % capacityFrames
        val firstFrames = minOf(frameCount, capacityFrames - tailFrame)
        copySanitized(
            src = src,
            srcFloatOffset = srcOffsetFrames * ch,
            dst = data,
            dstFloatOffset = tailFrame * ch,
            floatCount = firstFrames * ch,
        )
        val secondFrames = frameCount - firstFrames
        if (secondFrames > 0) {
            copySanitized(
                src = src,
                srcFloatOffset = (srcOffsetFrames + firstFrames) * ch,
                dst = data,
                dstFloatOffset = 0,
                floatCount = secondFrames * ch,
            )
        }
        sizeFrames += frameCount
    }

    /**
     * Pops [frameCount] source-rate dry frames and recombines them in a single pass with
     * [vocalSrcCompact] (`sepPhysChannels.size` compact channels) into full-width physical-order
     * [outVocal] and [outAccomp].
     */
    fun popAndRecombineResidual(
        frameCount: Int,
        vocalSrcCompact: FloatArray,
        sepPhysChannels: IntArray,
        bypassChannels: IntArray,
        outVocal: FloatArray,
        outAccomp: FloatArray,
    ) {
        if (frameCount <= 0) return
        require(frameCount <= sizeFrames) {
            "Queue underflow: requested $frameCount frames, available $sizeFrames"
        }
        val ch = channelCount
        val sepCh = sepPhysChannels.size
        val firstFrames = minOf(frameCount, capacityFrames - headFrame)
        recombineSegment(
            dryBaseFrame = headFrame,
            vocalFrameOffset = 0,
            outFrameOffset = 0,
            count = firstFrames,
            ch = ch,
            sepCh = sepCh,
            vocalSrcCompact = vocalSrcCompact,
            sepPhysChannels = sepPhysChannels,
            bypassChannels = bypassChannels,
            outVocal = outVocal,
            outAccomp = outAccomp,
        )
        val secondFrames = frameCount - firstFrames
        if (secondFrames > 0) {
            recombineSegment(
                dryBaseFrame = 0,
                vocalFrameOffset = firstFrames,
                outFrameOffset = firstFrames,
                count = secondFrames,
                ch = ch,
                sepCh = sepCh,
                vocalSrcCompact = vocalSrcCompact,
                sepPhysChannels = sepPhysChannels,
                bypassChannels = bypassChannels,
                outVocal = outVocal,
                outAccomp = outAccomp,
            )
        }
        headFrame = (headFrame + frameCount) % capacityFrames
        sizeFrames -= frameCount
    }

    /** Fallback dry drain used only as a defensive guard if EOS upsampler emits fewer frames than queued. */
    fun popDryFallback(frameCount: Int, outVocal: FloatArray, outAccomp: FloatArray) {
        if (frameCount <= 0) return
        require(frameCount <= sizeFrames) {
            "Queue underflow: requested $frameCount frames, available $sizeFrames"
        }
        val ch = channelCount
        outVocal.fill(0.0f, 0, frameCount * ch)
        val firstFrames = minOf(frameCount, capacityFrames - headFrame)
        System.arraycopy(data, headFrame * ch, outAccomp, 0, firstFrames * ch)
        val secondFrames = frameCount - firstFrames
        if (secondFrames > 0) {
            System.arraycopy(data, 0, outAccomp, firstFrames * ch, secondFrames * ch)
        }
        headFrame = (headFrame + frameCount) % capacityFrames
        sizeFrames -= frameCount
    }

    private fun recombineSegment(
        dryBaseFrame: Int,
        vocalFrameOffset: Int,
        outFrameOffset: Int,
        count: Int,
        ch: Int,
        sepCh: Int,
        vocalSrcCompact: FloatArray,
        sepPhysChannels: IntArray,
        bypassChannels: IntArray,
        outVocal: FloatArray,
        outAccomp: FloatArray,
    ) {
        val dry = data
        var dryIdx = dryBaseFrame * ch
        var vocIdx = vocalFrameOffset * sepCh
        var outIdx = outFrameOffset * ch
        for (f in 0 until count) {
            for (k in 0 until sepCh) {
                val phys = sepPhysChannels[k]
                val rawV = vocalSrcCompact[vocIdx + k]
                val v = if (rawV.isFinite()) rawV else 0.0f
                val d = dry[dryIdx + phys]
                outVocal[outIdx + phys] = v
                outAccomp[outIdx + phys] = d - v
            }
            for (b in bypassChannels.indices) {
                val phys = bypassChannels[b]
                outVocal[outIdx + phys] = 0.0f
                outAccomp[outIdx + phys] = dry[dryIdx + phys]
            }
            dryIdx += ch
            vocIdx += sepCh
            outIdx += ch
        }
    }

    private fun ensureCapacity(requiredFrames: Int) {
        if (requiredFrames <= capacityFrames) return
        var newCap = capacityFrames
        while (newCap < requiredFrames) {
            newCap = newCap shl 1
        }
        val ch = channelCount
        val grown = FloatArray(newCap * ch)
        if (sizeFrames > 0) {
            val firstFrames = minOf(sizeFrames, capacityFrames - headFrame)
            System.arraycopy(data, headFrame * ch, grown, 0, firstFrames * ch)
            val secondFrames = sizeFrames - firstFrames
            if (secondFrames > 0) {
                System.arraycopy(data, 0, grown, firstFrames * ch, secondFrames * ch)
            }
        }
        data = grown
        capacityFrames = newCap
        headFrame = 0
    }

    private companion object {
        fun copySanitized(
            src: FloatArray,
            srcFloatOffset: Int,
            dst: FloatArray,
            dstFloatOffset: Int,
            floatCount: Int,
        ) {
            var s = srcFloatOffset
            var d = dstFloatOffset
            val end = srcFloatOffset + floatCount
            while (s < end) {
                val v = src[s]
                dst[d] = if (v.isFinite()) v else 0.0f
                s++
                d++
            }
        }
    }
}

/**
 * Pure-Kotlin end-to-end causal streaming source-separation engine supporting `1..24` channels and
 * `16..192 kHz` linear PCM with zero Android, Media3, or native runtime dependencies.
 *
 * Threading contract:
 *  - All mutating methods ([reconfigure], [reset], [primeHistory], [process], [drainEos], [close])
 *    must be confined to a single dedicated worker thread.
 *  - [cancelPending] and [currentGeneration] are lock-free and safe to call from any thread
 *    (typically the playback audio thread on seek / track switch / disable) to abort remaining slots
 *    of a multi-pair block in flight.
 */
class CausalStreamingSeparationEngine(
    private val session: SourceSeparationInferenceSession,
    private val closeSessionOnClose: Boolean = true,
    private val nanoTimeProvider: () -> Long = System::nanoTime,
) : AutoCloseable {

    private val frontEnd = CausalBand5FrontEnd()
    private val slotPool = ArrayList<PairDspSlot>(1)
    private val generation = AtomicLong(0L)

    // Reusable per-block model I/O scratch buffers (shared across serial pairs, zero hot-path alloc).
    private val packedScratch = FloatArray(PACKED_FLOATS)
    private val alignedEnvScratch = FloatArray(ALIGNED_ENV_FLOATS)
    private val vocalSpecScratch = FloatArray(VOCAL_SPEC_FLOATS)
    private val vocalRawScratch = FloatArray(BLOCK_SAMPLES * 2)
    private val pairMixScratch = FloatArray(BLOCK_SAMPLES * 2)
    private val pairVocalScratch = FloatArray(BLOCK_SAMPLES * 2)
    private val pairDelayedMixScratch = FloatArray(BLOCK_SAMPLES * 2)
    private val bypassInScratch = FloatArray(BLOCK_SAMPLES)
    private val bypassOutScratch = FloatArray(BLOCK_SAMPLES)

    // Active stream configuration & derived physical-slot routing.
    private var activeFormat: SeparationAudioFormat? = null
    private var activePlan: ChannelPairPlan? = null
    private var isDirect44k: Boolean = true
    private var sepPhysChannels: IntArray = EMPTY_INT_ARRAY
    private var pairCompactOffset: IntArray = EMPTY_INT_ARRAY

    // 44.1 kHz direct-path LFE/LFE2 delay lines (0 / 1 / 2 entries).
    private var bypassDelayLines: Array<MonoDelayLine> = emptyArray()

    // Non-44.1 kHz vocal-only resamplers & source-rate dry FIFO.
    private var downResampler: PolyphaseSincResampler? = null
    private var upResampler: PolyphaseSincResampler? = null
    private var drySrcQueue: InterleavedFrameQueue? = null

    // Stream-width scratch buffers allocated/resized only on format change.
    private var accum44k: FloatArray = EMPTY_FLOAT_ARRAY
    private var downInScratch: FloatArray = EMPTY_FLOAT_ARRAY
    private var downOutScratch: FloatArray = EMPTY_FLOAT_ARRAY
    private var vocal44kScratch: FloatArray = EMPTY_FLOAT_ARRAY
    private var vocalSrcScratch: FloatArray = EMPTY_FLOAT_ARRAY
    private var outVocalScratch: FloatArray = EMPTY_FLOAT_ARRAY
    private var outAccompScratch: FloatArray = EMPTY_FLOAT_ARRAY

    // Streaming cursors & lifecycle flags.
    private var accum44kFrames: Int = 0
    private var warmup44kRemaining: Int = WOLA_DELAY_SAMPLES
    private var totalReal44kFrames: Long = 0L
    private var totalEmitted44kFrames: Long = 0L
    private var dirtyAfterCancel: Boolean = false
    private var eosDrained: Boolean = false
    private var closed: Boolean = false

    var totalInputFrames: Long = 0L
        private set
    var totalOutputFrames: Long = 0L
        private set

    val isConfigured: Boolean
        get() = activePlan != null && !closed

    val currentFormat: SeparationAudioFormat?
        get() = activeFormat

    val currentPlan: ChannelPairPlan?
        get() = activePlan

    /** Lock-free read of the current cancellation generation token. */
    fun currentGeneration(): Long = generation.get()

    /**
     * Lock-free preemption trigger safe to call from any thread (e.g., audio thread on seek/stop).
     * Aborts in-flight multi-pair processing at the next slot boundary; the worker thread must
     * call [reset] or [reconfigure] before resuming.
     *
     */
    fun cancelPending(): Long = generation.incrementAndGet()

    /**
     * Validates [format] via [AudioFormatGate], resolves the `1..24ch` [ChannelPairPlan], resizes
      * the DSP slot pool and session cache pool (without recreating the native session), and resets
     * all streaming states.
     *
     */
    fun reconfigure(format: SeparationAudioFormat): AudioFormatValidationResult {
        check(!closed) { "CausalStreamingSeparationEngine is already closed" }
        val validation = AudioFormatGate.validate(format)
        if (validation is AudioFormatValidationResult.Unsupported) {
            activeFormat = null
            activePlan = null
            dirtyAfterCancel = false
            eosDrained = false
            return validation
        }

        val supported = validation as AudioFormatValidationResult.Supported
        val plan = supported.plan
        val ch = plan.channelCount
        val pairCount = plan.pairCount
        val bypassCount = plan.bypassChannels.size
        val sepCh = ch - bypassCount
        val direct44k = (format.sampleRateHz == MODEL_SAMPLE_RATE_HZ)

        // Resize underlying multi-slot ping-pong caches without recreating the native session, then clear.
        session.configurePairCount(pairCount)
        session.resetCaches()

        // Reuse existing PairDspSlot instances; shrink excess slots when dropping from high channel counts.
        while (slotPool.size < pairCount) {
            slotPool.add(PairDspSlot())
        }
        while (slotPool.size > pairCount) {
            slotPool.removeAt(slotPool.lastIndex)
        }
        for (p in 0 until pairCount) {
            slotPool[p].reset()
        }

        // Build compact index mapping for separated (non-bypass) physical channels in pair order.
        val newSepPhys = IntArray(sepCh)
        val newPairCompact = IntArray(pairCount)
        var compactIdx = 0
        for (p in 0 until pairCount) {
            newPairCompact[p] = compactIdx
            val spec = plan.pairs[p]
            newSepPhys[compactIdx++] = spec.leftChannel
            if (!spec.isMono) {
                newSepPhys[compactIdx++] = spec.rightChannel
            }
        }
        sepPhysChannels = newSepPhys
        pairCompactOffset = newPairCompact

        if (direct44k) {
            // Release resampling resources when running on the native 44.1 kHz fast path.
            downResampler = null
            upResampler = null
            drySrcQueue = null
            downInScratch = EMPTY_FLOAT_ARRAY
            downOutScratch = EMPTY_FLOAT_ARRAY
            vocal44kScratch = EMPTY_FLOAT_ARRAY
            vocalSrcScratch = EMPTY_FLOAT_ARRAY

            bypassDelayLines = if (bypassCount == bypassDelayLines.size) {
                bypassDelayLines.also { lines -> for (line in lines) line.reset() }
            } else {
                Array(bypassCount) { MonoDelayLine(WOLA_DELAY_SAMPLES) }
            }

            accum44k = ensureArraySize(accum44k, BLOCK_SAMPLES * ch)
            outVocalScratch = ensureArraySize(outVocalScratch, BLOCK_SAMPLES * ch)
            outAccompScratch = ensureArraySize(outAccompScratch, BLOCK_SAMPLES * ch)
        } else {
            bypassDelayLines = emptyArray()

            // Reuse precomputed 257-phase Kaiser sinc tables if rate and separated channel count match.
            val prevDown = downResampler
            val prevUp = upResampler
            val down: PolyphaseSincResampler
            val up: PolyphaseSincResampler
            if (prevDown != null && prevUp != null &&
                prevDown.inSampleRateHz == format.sampleRateHz &&
                prevDown.channelCount == sepCh &&
                prevUp.outSampleRateHz == format.sampleRateHz &&
                prevUp.channelCount == sepCh
            ) {
                prevDown.reset()
                prevUp.reset()
                down = prevDown
                up = prevUp
            } else {
                down = PolyphaseSincResampler(
                    inSampleRateHz = format.sampleRateHz,
                    outSampleRateHz = MODEL_SAMPLE_RATE_HZ,
                    channelCount = sepCh,
                )
                up = PolyphaseSincResampler(
                    inSampleRateHz = MODEL_SAMPLE_RATE_HZ,
                    outSampleRateHz = format.sampleRateHz,
                    channelCount = sepCh,
                )
            }
            downResampler = down
            upResampler = up

            val initialDryFrames = maxOf(
                BLOCK_SAMPLES,
                ((BLOCK_SAMPLES.toLong() * format.sampleRateHz) / MODEL_SAMPLE_RATE_HZ).toInt() +
                    down.halfTaps + RESAMPLED_CHUNK_FRAMES + 512,
            )
            val prevQueue = drySrcQueue
            drySrcQueue = if (prevQueue != null && prevQueue.channelCount == ch) {
                prevQueue.also { it.clear() }
            } else {
                InterleavedFrameQueue(channelCount = ch, initialCapacityFrames = initialDryFrames)
            }

            val maxDownOutFrames = maxOf(
                down.maxOutputFrames(RESAMPLED_CHUNK_FRAMES),
                down.maxDrainOutputFrames(),
            )
            val maxUpOutFrames = maxOf(
                up.maxOutputFrames(BLOCK_SAMPLES),
                up.maxDrainOutputFrames(),
            )

            accum44k = ensureArraySize(accum44k, BLOCK_SAMPLES * sepCh)
            downInScratch = ensureArraySize(downInScratch, RESAMPLED_CHUNK_FRAMES * sepCh)
            downOutScratch = ensureArraySize(downOutScratch, maxDownOutFrames * sepCh)
            vocal44kScratch = ensureArraySize(vocal44kScratch, BLOCK_SAMPLES * sepCh)
            vocalSrcScratch = ensureArraySize(vocalSrcScratch, maxUpOutFrames * sepCh)

            val maxOutFrames = maxOf(BLOCK_SAMPLES, maxUpOutFrames)
            outVocalScratch = ensureArraySize(outVocalScratch, maxOutFrames * ch)
            outAccompScratch = ensureArraySize(outAccompScratch, maxOutFrames * ch)
        }

        activeFormat = format
        activePlan = plan
        isDirect44k = direct44k
        resetInternalCursors()
        return supported
    }

    /**
     * Resets all streaming DSP states, resamplers, queues, and model caches for the current format
     * (used on same-track seek, replay, or recovery after [cancelPending]).
     */
    fun reset() {
        check(!closed) { "CausalStreamingSeparationEngine is already closed" }
        val plan = activePlan ?: return
        session.resetCaches()
        for (p in 0 until plan.pairCount) {
            slotPool[p].reset()
        }
        for (line in bypassDelayLines) {
            line.reset()
        }
        downResampler?.reset()
        upResampler?.reset()
        drySrcQueue?.clear()
        resetInternalCursors()
    }

    /**
     * Primes the causal history (`inBuf[0..1535]`, AGC, and delay lines) with up to `~35 ms` of
     * real past dry audio right after [reconfigure] or [reset], before feeding stream frames via
     * [process].
     *
     * Does NOT emit output frames, does NOT advance [totalInputFrames]/[totalOutputFrames], and
     * preserves exact `0`-offset alignment for the first frame fed to [process].
     *
     */
    fun primeHistory(
        historyInterleaved: FloatArray,
        frameCount: Int,
        inputOffsetFrames: Int = 0,
    ) {
        check(!closed) { "CausalStreamingSeparationEngine is already closed" }
        val plan = checkNotNull(activePlan) { "Engine must be configured before primeHistory()" }
        check(!dirtyAfterCancel) { "Engine was cancelled mid-block; call reset() before primeHistory()" }
        check(!eosDrained) { "Engine has drained EOS; call reset() before primeHistory()" }
        check(totalInputFrames == 0L) {
            "primeHistory() must be called right after reconfigure() or reset() before process()"
        }
        require(frameCount >= 0 && inputOffsetFrames >= 0) {
            "Invalid range: offset=$inputOffsetFrames frameCount=$frameCount"
        }
        val ch = plan.channelCount
        require(historyInterleaved.size >= (inputOffsetFrames + frameCount) * ch) {
            "historyInterleaved too short: need ${(inputOffsetFrames + frameCount) * ch}, got ${historyInterleaved.size}"
        }
        if (frameCount == 0) return

        if (isDirect44k) {
            var consumed = 0
            while (consumed < frameCount) {
                val chunk = minOf(BLOCK_SAMPLES, frameCount - consumed)
                val baseFrame = inputOffsetFrames + consumed
                for (p in 0 until plan.pairCount) {
                    extractSanitizedPairFromInterleaved(
                        src = historyInterleaved,
                        srcOffsetFrames = baseFrame,
                        frameCount = chunk,
                        channelCount = ch,
                        spec = plan.pairs[p],
                        dstStereo = pairMixScratch,
                    )
                    slotPool[p].primeChunk(pairMixScratch, chunk)
                }
                for (b in bypassDelayLines.indices) {
                    val phys = plan.bypassChannels[b]
                    for (i in 0 until chunk) {
                        val v = historyInterleaved[(baseFrame + i) * ch + phys]
                        bypassInScratch[i] = if (v.isFinite()) v else 0.0f
                    }
                    bypassDelayLines[b].prime(bypassInScratch, chunk)
                }
                consumed += chunk
            }
        } else {
            val down = downResampler!!
            val sepCh = sepPhysChannels.size
            var consumed = 0
            while (consumed < frameCount) {
                val chunk = minOf(RESAMPLED_CHUNK_FRAMES, frameCount - consumed)
                packSanitizedSeparatedChannels(
                    src = historyInterleaved,
                    srcOffsetFrames = inputOffsetFrames + consumed,
                    frameCount = chunk,
                    channelCount = ch,
                    dstCompact = downInScratch,
                )
                val produced = down.process(downInScratch, chunk, downOutScratch)
                if (produced > 0) {
                    primeSlotsFromCompact44k(plan, downOutScratch, produced, sepCh)
                }
                consumed += chunk
            }
            val tail = down.drain(downOutScratch)
            if (tail > 0) {
                primeSlotsFromCompact44k(plan, downOutScratch, tail, sepCh)
            }
            // Restore resampler to exact t = 0 cursor so real audio remains strictly 0-offset aligned.
            down.reset()
        }
    }

    /**
     * Feeds [frameCount] interleaved frames of linear float PCM (in original physical channel
     * order) and emits `0`-offset aligned `(vocal, accomp)` blocks through [onOutput].
     *
     * @return `true` if completed normally, or `false` if preempted via [cancelPending].
     */
    fun process(
        interleavedInput: FloatArray,
        frameCount: Int,
        inputOffsetFrames: Int = 0,
        expectedGeneration: Long = generation.get(),
        playbackSpeed: Float = 1.0f,
        onMetrics: BlockMetricsListener? = null,
        onOutput: StemOutputConsumer,
    ): Boolean {
        check(!closed) { "CausalStreamingSeparationEngine is already closed" }
        val plan = checkNotNull(activePlan) { "Engine must be configured before process()" }
        if (generation.get() != expectedGeneration) return false
        check(!dirtyAfterCancel) { "Engine was cancelled mid-block; call reset() or reconfigure() first" }
        check(!eosDrained) { "Engine already drained EOS; call reset() or reconfigure() before process()" }
        require(frameCount >= 0 && inputOffsetFrames >= 0) {
            "Invalid input range: offset=$inputOffsetFrames frameCount=$frameCount"
        }
        val ch = plan.channelCount
        require(interleavedInput.size >= (inputOffsetFrames + frameCount) * ch) {
            "interleavedInput too short: need ${(inputOffsetFrames + frameCount) * ch}, got ${interleavedInput.size}"
        }
        if (frameCount == 0) return true

        return if (isDirect44k) {
            processDirect44k(
                plan = plan,
                interleavedInput = interleavedInput,
                frameCount = frameCount,
                inputOffsetFrames = inputOffsetFrames,
                expectedGeneration = expectedGeneration,
                playbackSpeed = playbackSpeed,
                onMetrics = onMetrics,
                onOutput = onOutput,
            )
        } else {
            processResampled(
                plan = plan,
                interleavedInput = interleavedInput,
                frameCount = frameCount,
                inputOffsetFrames = inputOffsetFrames,
                expectedGeneration = expectedGeneration,
                playbackSpeed = playbackSpeed,
                onMetrics = onMetrics,
                onOutput = onOutput,
            )
        }
    }

    /**
     * Drains all remaining samples at end-of-stream by appending `>= 1536` trailing zeros through
     * the normal full-overlap WOLA path (never dividing by decaying window-square norms), ensuring
     * zero end-of-track pop and exact frame conservation `totalOutputFrames == totalInputFrames`.
     *
     * Idempotent once completed; call [reset] or [reconfigure] to start a new stream.
     *
     * @return `true` if completed normally, or `false` if preempted via [cancelPending].
     */
    fun drainEos(
        expectedGeneration: Long = generation.get(),
        playbackSpeed: Float = 1.0f,
        onMetrics: BlockMetricsListener? = null,
        onOutput: StemOutputConsumer,
    ): Boolean {
        check(!closed) { "CausalStreamingSeparationEngine is already closed" }
        val plan = checkNotNull(activePlan) { "Engine must be configured before drainEos()" }
        if (generation.get() != expectedGeneration) return false
        check(!dirtyAfterCancel) { "Engine was cancelled mid-block; call reset() or reconfigure() first" }
        if (eosDrained || totalInputFrames == 0L) {
            eosDrained = true
            return true
        }

        if (isDirect44k) {
            val ch = plan.channelCount
            while (totalEmitted44kFrames < totalReal44kFrames) {
                if (generation.get() != expectedGeneration) {
                    dirtyAfterCancel = true
                    return false
                }
                accum44k.fill(0.0f, accum44kFrames * ch, BLOCK_SAMPLES * ch)
                val maxEmit = (totalReal44kFrames - totalEmitted44kFrames).toInt()
                val ok = runFullBlockDirect44k(
                    plan = plan,
                    expectedGeneration = expectedGeneration,
                    playbackSpeed = playbackSpeed,
                    maxEmitFrames = maxEmit,
                    onMetrics = onMetrics,
                    onOutput = onOutput,
                )
                if (!ok) return false
                accum44kFrames = 0
            }
        } else {
            val down = downResampler!!
            val up = upResampler!!
            val queue = drySrcQueue!!
            val sepCh = sepPhysChannels.size

            // Step 1: Flush remaining causal window of downResampler -> exact M = ceil(N * 44100 / srcRate).
            val drained44k = down.drain(downOutScratch)
            if (drained44k > 0) {
                val ok = feedResampledCompact44k(
                    plan = plan,
                    compact44k = downOutScratch,
                    frameCount = drained44k,
                    expectedGeneration = expectedGeneration,
                    playbackSpeed = playbackSpeed,
                    onMetrics = onMetrics,
                    onOutput = onOutput,
                )
                if (!ok) return false
            }

            // Step 2: Zero-pad 44.1 kHz model blocks until all M real vocal_44k frames are emitted at norm == 2.0.
            while (totalEmitted44kFrames < totalReal44kFrames) {
                if (generation.get() != expectedGeneration) {
                    dirtyAfterCancel = true
                    return false
                }
                accum44k.fill(0.0f, accum44kFrames * sepCh, BLOCK_SAMPLES * sepCh)
                val maxEmit44k = (totalReal44kFrames - totalEmitted44kFrames).toInt()
                val ok = runResampledFullBlock(
                    plan = plan,
                    expectedGeneration = expectedGeneration,
                    playbackSpeed = playbackSpeed,
                    maxEmit44kFrames = maxEmit44k,
                    onMetrics = onMetrics,
                    onOutput = onOutput,
                )
                if (!ok) return false
                accum44kFrames = 0
            }

            if (generation.get() != expectedGeneration) {
                dirtyAfterCancel = true
                return false
            }

            // Step 3: Drain vocal-only upsampler and crop to exact remaining source frames (N - totalOutputFrames).
            val drainedSrc = up.drain(vocalSrcScratch)
            val remainingSrc = (totalInputFrames - totalOutputFrames).toInt()
            val emitSrc = minOf(drainedSrc, remainingSrc)
            if (emitSrc > 0) {
                queue.popAndRecombineResidual(
                    frameCount = emitSrc,
                    vocalSrcCompact = vocalSrcScratch,
                    sepPhysChannels = sepPhysChannels,
                    bypassChannels = plan.bypassChannels,
                    outVocal = outVocalScratch,
                    outAccomp = outAccompScratch,
                )
                totalOutputFrames += emitSrc
                onOutput.onStems(outVocalScratch, outAccompScratch, emitSrc)
            }

            // Defensive guard: guarantee totalOutputFrames == totalInputFrames even under exotic edge rates.
            val leftover = queue.sizeFrames
            if (leftover > 0) {
                var rem = leftover
                val maxChunk = outVocalScratch.size / plan.channelCount
                while (rem > 0) {
                    val take = minOf(rem, maxChunk)
                    queue.popDryFallback(take, outVocalScratch, outAccompScratch)
                    totalOutputFrames += take
                    onOutput.onStems(outVocalScratch, outAccompScratch, take)
                    rem -= take
                }
            }
        }

        eosDrained = true
        return true
    }

    /**
     * Cancels pending work and releases owned resources (and the underlying [session] when
     * [closeSessionOnClose] is true). Safe to invoke multiple times.
     */
    override fun close() {
        if (closed) return
        closed = true
        cancelPending()
        activeFormat = null
        activePlan = null
        slotPool.clear()
        bypassDelayLines = emptyArray()
        downResampler = null
        upResampler = null
        drySrcQueue = null
        if (closeSessionOnClose) {
            session.close()
        }
    }

    // ---- Internal processing helpers ----

    internal fun pairSlotForTest(pairIndex: Int): PairDspSlot = slotPool[pairIndex]

    private fun resetInternalCursors() {
        accum44kFrames = 0
        warmup44kRemaining = WOLA_DELAY_SAMPLES
        totalInputFrames = 0L
        totalOutputFrames = 0L
        totalReal44kFrames = 0L
        totalEmitted44kFrames = 0L
        dirtyAfterCancel = false
        eosDrained = false
    }

    private fun processDirect44k(
        plan: ChannelPairPlan,
        interleavedInput: FloatArray,
        frameCount: Int,
        inputOffsetFrames: Int,
        expectedGeneration: Long,
        playbackSpeed: Float,
        onMetrics: BlockMetricsListener?,
        onOutput: StemOutputConsumer,
    ): Boolean {
        val ch = plan.channelCount
        var consumed = 0
        while (consumed < frameCount) {
            if (generation.get() != expectedGeneration) {
                dirtyAfterCancel = true
                return false
            }
            val take = minOf(frameCount - consumed, BLOCK_SAMPLES - accum44kFrames)
            copySanitizedFloats(
                src = interleavedInput,
                srcOffset = (inputOffsetFrames + consumed) * ch,
                dst = accum44k,
                dstOffset = accum44kFrames * ch,
                count = take * ch,
            )
            accum44kFrames += take
            consumed += take
            totalInputFrames += take
            totalReal44kFrames += take

            if (accum44kFrames == BLOCK_SAMPLES) {
                val ok = runFullBlockDirect44k(
                    plan = plan,
                    expectedGeneration = expectedGeneration,
                    playbackSpeed = playbackSpeed,
                    maxEmitFrames = BLOCK_SAMPLES,
                    onMetrics = onMetrics,
                    onOutput = onOutput,
                )
                if (!ok) return false
                accum44kFrames = 0
            }
        }
        return true
    }

    private fun runFullBlockDirect44k(
        plan: ChannelPairPlan,
        expectedGeneration: Long,
        playbackSpeed: Float,
        maxEmitFrames: Int,
        onMetrics: BlockMetricsListener?,
        onOutput: StemOutputConsumer,
    ): Boolean {
        if (generation.get() != expectedGeneration) {
            dirtyAfterCancel = true
            return false
        }
        val ch = plan.channelCount
        val pairCount = plan.pairCount
        val discard = minOf(warmup44kRemaining, BLOCK_SAMPLES)
        val emitFrames = minOf(BLOCK_SAMPLES - discard, maxEmitFrames)

        val startNs = nanoTimeProvider()
        var nonFiniteRecovered = false

        for (p in 0 until pairCount) {
            if (generation.get() != expectedGeneration) {
                dirtyAfterCancel = true
                return false
            }
            val spec = plan.pairs[p]
            extractPairAlreadySanitized(
                src = accum44k,
                channelCount = ch,
                spec = spec,
                dstStereo = pairMixScratch,
            )
            val recovered = slotPool[p].processBlock(
                pairIndex = p,
                sanitizedMixStereo = pairMixScratch,
                frontEnd = frontEnd,
                session = session,
                packedScratch = packedScratch,
                alignedEnvScratch = alignedEnvScratch,
                vocalSpecScratch = vocalSpecScratch,
                vocalRawScratch = vocalRawScratch,
                vocalOutStereo = pairVocalScratch,
                delayedMixOutStereo = pairDelayedMixScratch,
            )
            if (recovered) nonFiniteRecovered = true

            if (emitFrames > 0) {
                scatterDirectPairOutput(
                    spec = spec,
                    channelCount = ch,
                    discard = discard,
                    emitFrames = emitFrames,
                )
            }
        }

        if (generation.get() != expectedGeneration) {
            dirtyAfterCancel = true
            return false
        }

        for (b in bypassDelayLines.indices) {
            val phys = plan.bypassChannels[b]
            for (i in 0 until BLOCK_SAMPLES) {
                bypassInScratch[i] = accum44k[i * ch + phys]
            }
            bypassDelayLines[b].pushAndPop(bypassInScratch, BLOCK_SAMPLES, bypassOutScratch)
            for (f in 0 until emitFrames) {
                val outBase = f * ch
                outVocalScratch[outBase + phys] = 0.0f
                outAccompScratch[outBase + phys] = bypassOutScratch[discard + f]
            }
        }

        warmup44kRemaining -= discard
        reportBlockMetrics(startNs, playbackSpeed, pairCount, nonFiniteRecovered, onMetrics)

        if (emitFrames > 0) {
            totalEmitted44kFrames += emitFrames
            totalOutputFrames += emitFrames
            onOutput.onStems(outVocalScratch, outAccompScratch, emitFrames)
        }
        return true
    }

    private fun scatterDirectPairOutput(
        spec: PairSpec,
        channelCount: Int,
        discard: Int,
        emitFrames: Int,
    ) {
        if (!spec.isMono) {
            val lCh = spec.leftChannel
            val rCh = spec.rightChannel
            var s2 = discard shl 1
            var outBase = 0
            for (f in 0 until emitFrames) {
                val vL = pairVocalScratch[s2]
                val vR = pairVocalScratch[s2 + 1]
                val dL = pairDelayedMixScratch[s2]
                val dR = pairDelayedMixScratch[s2 + 1]
                outVocalScratch[outBase + lCh] = vL
                outVocalScratch[outBase + rCh] = vR
                outAccompScratch[outBase + lCh] = dL - vL
                outAccompScratch[outBase + rCh] = dR - vR
                s2 += 2
                outBase += channelCount
            }
        } else {
            val mCh = spec.leftChannel
            var s2 = discard shl 1
            var outBase = 0
            for (f in 0 until emitFrames) {
                // Fold duplicated (M, M) prediction via 0.5*(vL + vR) and keep exact residual a = d - v.
                val v = 0.5f * (pairVocalScratch[s2] + pairVocalScratch[s2 + 1])
                val d = pairDelayedMixScratch[s2]
                outVocalScratch[outBase + mCh] = v
                outAccompScratch[outBase + mCh] = d - v
                s2 += 2
                outBase += channelCount
            }
        }
    }

    private fun processResampled(
        plan: ChannelPairPlan,
        interleavedInput: FloatArray,
        frameCount: Int,
        inputOffsetFrames: Int,
        expectedGeneration: Long,
        playbackSpeed: Float,
        onMetrics: BlockMetricsListener?,
        onOutput: StemOutputConsumer,
    ): Boolean {
        val ch = plan.channelCount
        val down = downResampler!!
        val queue = drySrcQueue!!
        var consumed = 0
        while (consumed < frameCount) {
            if (generation.get() != expectedGeneration) {
                dirtyAfterCancel = true
                return false
            }
            val chunk = minOf(RESAMPLED_CHUNK_FRAMES, frameCount - consumed)
            val chunkOffset = inputOffsetFrames + consumed

            // Retain full sanitized source-rate frames (including LFE/LFE2) for source-rate residual subtraction.
            queue.pushSanitized(interleavedInput, chunkOffset, chunk)
            totalInputFrames += chunk

            // Downsample ONLY non-bypass channels to 44.1 kHz.
            packSanitizedSeparatedChannels(
                src = interleavedInput,
                srcOffsetFrames = chunkOffset,
                frameCount = chunk,
                channelCount = ch,
                dstCompact = downInScratch,
            )
            val downFrames = down.process(downInScratch, chunk, downOutScratch)
            if (downFrames > 0) {
                val ok = feedResampledCompact44k(
                    plan = plan,
                    compact44k = downOutScratch,
                    frameCount = downFrames,
                    expectedGeneration = expectedGeneration,
                    playbackSpeed = playbackSpeed,
                    onMetrics = onMetrics,
                    onOutput = onOutput,
                )
                if (!ok) return false
            }
            consumed += chunk
        }
        return true
    }

    private fun feedResampledCompact44k(
        plan: ChannelPairPlan,
        compact44k: FloatArray,
        frameCount: Int,
        expectedGeneration: Long,
        playbackSpeed: Float,
        onMetrics: BlockMetricsListener?,
        onOutput: StemOutputConsumer,
    ): Boolean {
        val sepCh = sepPhysChannels.size
        var consumed = 0
        while (consumed < frameCount) {
            if (generation.get() != expectedGeneration) {
                dirtyAfterCancel = true
                return false
            }
            val take = minOf(frameCount - consumed, BLOCK_SAMPLES - accum44kFrames)
            System.arraycopy(
                compact44k,
                consumed * sepCh,
                accum44k,
                accum44kFrames * sepCh,
                take * sepCh,
            )
            accum44kFrames += take
            consumed += take
            totalReal44kFrames += take

            if (accum44kFrames == BLOCK_SAMPLES) {
                val ok = runResampledFullBlock(
                    plan = plan,
                    expectedGeneration = expectedGeneration,
                    playbackSpeed = playbackSpeed,
                    maxEmit44kFrames = BLOCK_SAMPLES,
                    onMetrics = onMetrics,
                    onOutput = onOutput,
                )
                if (!ok) return false
                accum44kFrames = 0
            }
        }
        return true
    }

    private fun runResampledFullBlock(
        plan: ChannelPairPlan,
        expectedGeneration: Long,
        playbackSpeed: Float,
        maxEmit44kFrames: Int,
        onMetrics: BlockMetricsListener?,
        onOutput: StemOutputConsumer,
    ): Boolean {
        if (generation.get() != expectedGeneration) {
            dirtyAfterCancel = true
            return false
        }
        val pairCount = plan.pairCount
        val sepCh = sepPhysChannels.size
        val discard = minOf(warmup44kRemaining, BLOCK_SAMPLES)
        val emit44k = minOf(BLOCK_SAMPLES - discard, maxEmit44kFrames)

        val startNs = nanoTimeProvider()
        var nonFiniteRecovered = false

        for (p in 0 until pairCount) {
            if (generation.get() != expectedGeneration) {
                dirtyAfterCancel = true
                return false
            }
            val spec = plan.pairs[p]
            val compactOff = pairCompactOffset[p]
            extractCompactPair44k(
                srcCompact = accum44k,
                sepCh = sepCh,
                compactOffset = compactOff,
                isMono = spec.isMono,
                dstStereo = pairMixScratch,
            )
            val recovered = slotPool[p].processBlock(
                pairIndex = p,
                sanitizedMixStereo = pairMixScratch,
                frontEnd = frontEnd,
                session = session,
                packedScratch = packedScratch,
                alignedEnvScratch = alignedEnvScratch,
                vocalSpecScratch = vocalSpecScratch,
                vocalRawScratch = vocalRawScratch,
                vocalOutStereo = pairVocalScratch,
                delayedMixOutStereo = pairDelayedMixScratch,
            )
            if (recovered) nonFiniteRecovered = true

            if (emit44k > 0) {
                if (!spec.isMono) {
                    var s2 = discard shl 1
                    var dst = compactOff
                    for (f in 0 until emit44k) {
                        vocal44kScratch[dst] = pairVocalScratch[s2]
                        vocal44kScratch[dst + 1] = pairVocalScratch[s2 + 1]
                        s2 += 2
                        dst += sepCh
                    }
                } else {
                    var s2 = discard shl 1
                    var dst = compactOff
                    for (f in 0 until emit44k) {
                        vocal44kScratch[dst] = 0.5f * (pairVocalScratch[s2] + pairVocalScratch[s2 + 1])
                        s2 += 2
                        dst += sepCh
                    }
                }
            }
        }

        if (generation.get() != expectedGeneration) {
            dirtyAfterCancel = true
            return false
        }

        warmup44kRemaining -= discard
        var emittedSrc = 0
        if (emit44k > 0) {
            totalEmitted44kFrames += emit44k
            val up = upResampler!!
            val upProduced = up.process(vocal44kScratch, emit44k, vocalSrcScratch)
            val remainingSrc = (totalInputFrames - totalOutputFrames).toInt()
            emittedSrc = minOf(upProduced, remainingSrc)
            if (emittedSrc > 0) {
                drySrcQueue!!.popAndRecombineResidual(
                    frameCount = emittedSrc,
                    vocalSrcCompact = vocalSrcScratch,
                    sepPhysChannels = sepPhysChannels,
                    bypassChannels = plan.bypassChannels,
                    outVocal = outVocalScratch,
                    outAccomp = outAccompScratch,
                )
            }
        }

        reportBlockMetrics(startNs, playbackSpeed, pairCount, nonFiniteRecovered, onMetrics)

        if (emittedSrc > 0) {
            totalOutputFrames += emittedSrc
            onOutput.onStems(outVocalScratch, outAccompScratch, emittedSrc)
        }
        return true
    }

    private fun primeSlotsFromCompact44k(
        plan: ChannelPairPlan,
        compact44k: FloatArray,
        frameCount: Int,
        sepCh: Int,
    ) {
        var offset = 0
        while (offset < frameCount) {
            val chunk = minOf(BLOCK_SAMPLES, frameCount - offset)
            for (p in 0 until plan.pairCount) {
                val spec = plan.pairs[p]
                val compactOff = pairCompactOffset[p]
                var sBase = offset * sepCh + compactOff
                var dst = 0
                if (!spec.isMono) {
                    for (i in 0 until chunk) {
                        pairMixScratch[dst] = compact44k[sBase]
                        pairMixScratch[dst + 1] = compact44k[sBase + 1]
                        sBase += sepCh
                        dst += 2
                    }
                } else {
                    for (i in 0 until chunk) {
                        val m = compact44k[sBase]
                        pairMixScratch[dst] = m
                        pairMixScratch[dst + 1] = m
                        sBase += sepCh
                        dst += 2
                    }
                }
                slotPool[p].primeChunk(pairMixScratch, chunk)
            }
            offset += chunk
        }
    }

    private fun packSanitizedSeparatedChannels(
        src: FloatArray,
        srcOffsetFrames: Int,
        frameCount: Int,
        channelCount: Int,
        dstCompact: FloatArray,
    ) {
        val sepPhys = sepPhysChannels
        val sepCh = sepPhys.size
        var srcBase = srcOffsetFrames * channelCount
        var dstIdx = 0
        for (f in 0 until frameCount) {
            for (k in 0 until sepCh) {
                val v = src[srcBase + sepPhys[k]]
                dstCompact[dstIdx++] = if (v.isFinite()) v else 0.0f
            }
            srcBase += channelCount
        }
    }

    private fun reportBlockMetrics(
        startNs: Long,
        playbackSpeed: Float,
        pairCount: Int,
        nonFiniteRecovered: Boolean,
        onMetrics: BlockMetricsListener?,
    ) {
        if (onMetrics == null) return
        val elapsedMs = maxOf(0.0, (nanoTimeProvider() - startNs) / 1_000_000.0)
        val budgetMs = BASE_BLOCK_BUDGET_MS / maxOf(1.0f, playbackSpeed).toDouble()
        onMetrics.onBlockProcessed(
            BlockProcessMetrics(
                elapsedMs = elapsedMs,
                budgetMs = budgetMs,
                rtf = elapsedMs / budgetMs,
                pairCount = pairCount,
                nonFiniteRecovered = nonFiniteRecovered,
            )
        )
    }

    companion object {
        const val MODEL_SAMPLE_RATE_HZ = CausalBand5ModelContract.SAMPLE_RATE_HZ
        const val FRAMES_PER_BLOCK = CausalBand5ModelContract.FRAMES_PER_BLOCK
        const val BLOCK_SAMPLES = CausalBand5ModelContract.BLOCK_SAMPLES
        const val WOLA_DELAY_SAMPLES = CausalBand5ModelContract.WOLA_DELAY_SAMPLES
        const val BASE_BLOCK_BUDGET_MS = BLOCK_SAMPLES * 1000.0 / MODEL_SAMPLE_RATE_HZ

        private const val PACKED_FLOATS = FRAMES_PER_BLOCK * CausalBand5FrontEnd.BINS * 4
        private const val ALIGNED_ENV_FLOATS = FRAMES_PER_BLOCK * CausalBand5FrontEnd.SHORT_BINS * 4
        private const val VOCAL_SPEC_FLOATS = FRAMES_PER_BLOCK * CausalBand5FrontEnd.BINS * 4
        private const val RESAMPLED_CHUNK_FRAMES = BLOCK_SAMPLES

        private val EMPTY_INT_ARRAY = IntArray(0)
        private val EMPTY_FLOAT_ARRAY = FloatArray(0)

        private fun ensureArraySize(current: FloatArray, required: Int): FloatArray =
            if (current.size >= required) current else FloatArray(required)

        private fun copySanitizedFloats(
            src: FloatArray,
            srcOffset: Int,
            dst: FloatArray,
            dstOffset: Int,
            count: Int,
        ) {
            var s = srcOffset
            var d = dstOffset
            val end = srcOffset + count
            while (s < end) {
                val v = src[s]
                dst[d] = if (v.isFinite()) v else 0.0f
                s++
                d++
            }
        }

        private fun extractSanitizedPairFromInterleaved(
            src: FloatArray,
            srcOffsetFrames: Int,
            frameCount: Int,
            channelCount: Int,
            spec: PairSpec,
            dstStereo: FloatArray,
        ) {
            var base = srcOffsetFrames * channelCount
            var dst = 0
            if (!spec.isMono) {
                val lCh = spec.leftChannel
                val rCh = spec.rightChannel
                for (i in 0 until frameCount) {
                    val l = src[base + lCh]
                    val r = src[base + rCh]
                    dstStereo[dst] = if (l.isFinite()) l else 0.0f
                    dstStereo[dst + 1] = if (r.isFinite()) r else 0.0f
                    base += channelCount
                    dst += 2
                }
            } else {
                val mCh = spec.leftChannel
                for (i in 0 until frameCount) {
                    val raw = src[base + mCh]
                    val m = if (raw.isFinite()) raw else 0.0f
                    dstStereo[dst] = m
                    dstStereo[dst + 1] = m
                    base += channelCount
                    dst += 2
                }
            }
        }

        private fun extractPairAlreadySanitized(
            src: FloatArray,
            channelCount: Int,
            spec: PairSpec,
            dstStereo: FloatArray,
        ) {
            var base = 0
            var dst = 0
            if (!spec.isMono) {
                val lCh = spec.leftChannel
                val rCh = spec.rightChannel
                for (i in 0 until BLOCK_SAMPLES) {
                    dstStereo[dst] = src[base + lCh]
                    dstStereo[dst + 1] = src[base + rCh]
                    base += channelCount
                    dst += 2
                }
            } else {
                val mCh = spec.leftChannel
                for (i in 0 until BLOCK_SAMPLES) {
                    val m = src[base + mCh]
                    dstStereo[dst] = m
                    dstStereo[dst + 1] = m
                    base += channelCount
                    dst += 2
                }
            }
        }

        private fun extractCompactPair44k(
            srcCompact: FloatArray,
            sepCh: Int,
            compactOffset: Int,
            isMono: Boolean,
            dstStereo: FloatArray,
        ) {
            var s = compactOffset
            var dst = 0
            if (!isMono) {
                for (i in 0 until BLOCK_SAMPLES) {
                    dstStereo[dst] = srcCompact[s]
                    dstStereo[dst + 1] = srcCompact[s + 1]
                    s += sepCh
                    dst += 2
                }
            } else {
                for (i in 0 until BLOCK_SAMPLES) {
                    val m = srcCompact[s]
                    dstStereo[dst] = m
                    dstStereo[dst + 1] = m
                    s += sepCh
                    dst += 2
                }
            }
        }
    }
}