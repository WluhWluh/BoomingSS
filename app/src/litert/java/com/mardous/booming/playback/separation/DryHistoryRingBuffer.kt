package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.SeparationAudioFormat
import java.nio.ByteBuffer
import kotlin.math.ceil

/**
 * Single-threaded (audio-thread) circular buffer storing source-rate interleaved normalized float
 * dry frames covering both the unwritten lead window `[W, I)` and a guaranteed consumed-history
 * tail `[W - H, W)` for causal engine priming.
 */
internal class DryHistoryRingBuffer {

    private var activeFormat: SeparationAudioFormat? = null
    private var storage: FloatArray = EMPTY_FLOATS

    var leadCapacityFrames: Int = 0
        private set

    var historyFrames: Int = 0
        private set

    var capacityFrames: Int = 0
        private set

    /** Next absolute source frame index to be appended (`inputCursor I`). */
    var totalWrittenFrames: Long = 0L
        private set

    /** Next absolute source frame index to be emitted downstream (`writeCursor W`). */
    var writeCursorFrames: Long = 0L
        private set

    val channelCount: Int
        get() = activeFormat?.channelCount ?: 0

    val bufferedLeadFrames: Int
        get() = (totalWrittenFrames - writeCursorFrames).toInt().coerceAtLeast(0)

    val availableAppendFrames: Int
        get() = (leadCapacityFrames - bufferedLeadFrames).coerceAtLeast(0)

    /** Earliest absolute frame index still physically intact in the ring. */
    val oldestRetainedFrame: Long
        get() = (totalWrittenFrames - capacityFrames.toLong()).coerceAtLeast(0L)

    /**
     * Configures (or reconfigures) the ring for [format], reusing existing backing storage whenever
     * its float capacity is already sufficient.
     */
    fun configure(
        format: SeparationAudioFormat,
        leadCapacityFrames: Int = defaultLeadCapacityFrames(format.sampleRateHz),
        historyFrames: Int = defaultHistoryFrames(format.sampleRateHz),
    ) {
        require(leadCapacityFrames > 0) { "leadCapacityFrames must be > 0, got $leadCapacityFrames" }
        require(historyFrames >= 0) { "historyFrames must be >= 0, got $historyFrames" }

        val totalCapFrames = leadCapacityFrames + historyFrames
        val requiredFloats = Math.multiplyExact(totalCapFrames, format.channelCount)
        if (storage.size < requiredFloats) {
            storage = FloatArray(requiredFloats)
        }
        activeFormat = format
        this.leadCapacityFrames = leadCapacityFrames
        this.historyFrames = historyFrames
        this.capacityFrames = totalCapFrames
        reset()
    }

    /** Clears logical cursors without reallocating the backing buffer. */
    fun reset() {
        totalWrittenFrames = 0L
        writeCursorFrames = 0L
    }

    /**
     * Decodes up to `min(availableFrames, maxFrames, availableAppendFrames)` PCM frames from
     * [source] into normalized float storage, advancing [source]'s position and [totalWrittenFrames].
     */
    fun appendFromPcm(
        source: ByteBuffer,
        maxFrames: Int = Int.MAX_VALUE,
    ): Int {
        val format = checkNotNull(activeFormat) { "DryHistoryRingBuffer not configured" }
        if (maxFrames <= 0) return 0
        val sourceFrames = PcmFloatConverter.availableFrames(source, format)
        val toRead = minOf(sourceFrames, maxFrames, availableAppendFrames)
        if (toRead <= 0) return 0

        val ch = format.channelCount
        val writePos = frameToRingSlot(totalWrittenFrames)
        val firstFrames = minOf(toRead, capacityFrames - writePos)
        PcmFloatConverter.pcmToFloat(
            source = source,
            dest = storage,
            destOffset = writePos * ch,
            frameCount = firstFrames,
            channelCount = ch,
            encoding = format.encoding,
        )
        val secondFrames = toRead - firstFrames
        if (secondFrames > 0) {
            PcmFloatConverter.pcmToFloat(
                source = source,
                dest = storage,
                destOffset = 0,
                frameCount = secondFrames,
                channelCount = ch,
                encoding = format.encoding,
            )
        }
        totalWrittenFrames += toRead.toLong()
        return toRead
    }

    /**
     * Appends up to `min(frameCount, availableAppendFrames)` normalized interleaved float frames
     * (sanitizing non-finite values to `0f`).
     */
    fun appendFloat(
        source: FloatArray,
        sourceOffsetFrames: Int = 0,
        frameCount: Int,
    ): Int {
        val format = checkNotNull(activeFormat) { "DryHistoryRingBuffer not configured" }
        if (frameCount <= 0) return 0
        val ch = format.channelCount
        require(sourceOffsetFrames >= 0 && (sourceOffsetFrames + frameCount) * ch <= source.size) {
            "source bounds exceeded: offsetFrames=$sourceOffsetFrames, frameCount=$frameCount, floats=${source.size}"
        }
        val toWrite = minOf(frameCount, availableAppendFrames)
        if (toWrite <= 0) return 0

        val writePos = frameToRingSlot(totalWrittenFrames)
        val firstFrames = minOf(toWrite, capacityFrames - writePos)
        copySanitized(
            src = source,
            srcOffset = sourceOffsetFrames * ch,
            dst = storage,
            dstOffset = writePos * ch,
            count = firstFrames * ch,
        )
        val secondFrames = toWrite - firstFrames
        if (secondFrames > 0) {
            copySanitized(
                src = source,
                srcOffset = (sourceOffsetFrames + firstFrames) * ch,
                dst = storage,
                dstOffset = 0,
                count = secondFrames * ch,
            )
        }
        totalWrittenFrames += toWrite.toLong()
        return toWrite
    }

    /**
     * Copies `[startFrame, startFrame + frameCount)` into [dest] starting at [destOffsetFrames].
     * Returns `false` if any requested frame is no longer retained or has not yet been written.
     */
    fun copyRange(
        startFrame: Long,
        frameCount: Int,
        dest: FloatArray,
        destOffsetFrames: Int = 0,
    ): Boolean {
        val format = activeFormat ?: return false
        if (frameCount <= 0) return true
        val ch = format.channelCount
        require(destOffsetFrames >= 0 && (destOffsetFrames + frameCount) * ch <= dest.size) {
            "dest bounds exceeded: offsetFrames=$destOffsetFrames, frameCount=$frameCount, floats=${dest.size}"
        }
        if (startFrame < oldestRetainedFrame || startFrame + frameCount.toLong() > totalWrittenFrames) {
            return false
        }

        val readPos = frameToRingSlot(startFrame)
        val firstFrames = minOf(frameCount, capacityFrames - readPos)
        System.arraycopy(storage, readPos * ch, dest, destOffsetFrames * ch, firstFrames * ch)
        val secondFrames = frameCount - firstFrames
        if (secondFrames > 0) {
            System.arraycopy(storage, 0, dest, (destOffsetFrames + firstFrames) * ch, secondFrames * ch)
        }
        return true
    }

    /**
     * Copies up to [maxFrames] of retained dry history immediately preceding [anchorFrame] into
     * [dest] starting at index 0. Returns the actual frame count copied.
     */
    fun copyHistoryEndingAt(
        anchorFrame: Long,
        dest: FloatArray,
        maxFrames: Int = historyFrames,
    ): Int {
        val format = activeFormat ?: return 0
        if (maxFrames <= 0) return 0
        val ch = format.channelCount
        val earliest = oldestRetainedFrame
        if (anchorFrame <= earliest || anchorFrame > totalWrittenFrames) return 0

        val destCapacityFrames = dest.size / ch
        val availableHistory = (anchorFrame - earliest).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val count = minOf(maxFrames, availableHistory, destCapacityFrames)
        if (count <= 0) return 0

        val copied = copyRange(
            startFrame = anchorFrame - count.toLong(),
            frameCount = count,
            dest = dest,
            destOffsetFrames = 0,
        )
        return if (copied) count else 0
    }

    /**
     * Encodes `[startFrame, startFrame + frameCount)` directly from the ring into [dest] in the
     * stream's original [PcmEncoding], advancing [dest]'s position.
     */
    fun writeRangeToPcm(
        startFrame: Long,
        frameCount: Int,
        dest: ByteBuffer,
    ): Boolean {
        val format = activeFormat ?: return false
        if (frameCount <= 0) return true
        if (startFrame < oldestRetainedFrame || startFrame + frameCount.toLong() > totalWrittenFrames) {
            return false
        }

        val ch = format.channelCount
        val readPos = frameToRingSlot(startFrame)
        val firstFrames = minOf(frameCount, capacityFrames - readPos)
        PcmFloatConverter.floatToPcm(
            source = storage,
            sourceOffset = readPos * ch,
            dest = dest,
            frameCount = firstFrames,
            channelCount = ch,
            encoding = format.encoding,
        )
        val secondFrames = frameCount - firstFrames
        if (secondFrames > 0) {
            PcmFloatConverter.floatToPcm(
                source = storage,
                sourceOffset = 0,
                dest = dest,
                frameCount = secondFrames,
                channelCount = ch,
                encoding = format.encoding,
            )
        }
        return true
    }

    /** Advances [writeCursorFrames] monotonically after frames are emitted downstream. */
    fun advanceWriteCursorTo(newWriteCursor: Long) {
        require(newWriteCursor in writeCursorFrames..totalWrittenFrames) {
            "writeCursor $newWriteCursor outside [$writeCursorFrames, $totalWrittenFrames]"
        }
        writeCursorFrames = newWriteCursor
    }

    fun advanceWriteCursorBy(frames: Int) {
        require(frames >= 0) { "frames must be >= 0, got $frames" }
        advanceWriteCursorTo(writeCursorFrames + frames.toLong())
    }

    private fun frameToRingSlot(frameIndex: Long): Int {
        return (frameIndex % capacityFrames.toLong()).toInt()
    }

    companion object {
        private const val DEFAULT_LEAD_WINDOW_MS = 600L
        private const val MIN_LEAD_CAPACITY_FRAMES = 8_192
        private const val RESAMPLER_HISTORY_MARGIN_FRAMES = 128
        private val EMPTY_FLOATS = FloatArray(0)

        fun defaultLeadCapacityFrames(sampleRateHz: Int): Int {
            val scaled = ((sampleRateHz.toLong() * DEFAULT_LEAD_WINDOW_MS) / 1_000L).toInt()
            return maxOf(MIN_LEAD_CAPACITY_FRAMES, scaled)
        }

        fun defaultHistoryFrames(sampleRateHz: Int): Int {
            if (sampleRateHz == CausalBand5ModelContract.SAMPLE_RATE_HZ) {
                return CausalBand5ModelContract.WOLA_DELAY_SAMPLES
            }
            val scaled = ceil(
                CausalBand5ModelContract.WOLA_DELAY_SAMPLES.toDouble() *
                    sampleRateHz.toDouble() /
                    CausalBand5ModelContract.SAMPLE_RATE_HZ.toDouble(),
            ).toInt()
            return scaled + RESAMPLER_HISTORY_MARGIN_FRAMES
        }

        private fun copySanitized(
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
                val v = src[s++]
                dst[d++] = if (v.isFinite()) v else 0.0f
            }
        }
    }
}