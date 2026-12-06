package com.mardous.booming.playback.separation

/**
 * Thread-safe SPSC frame-indexed ring buffer holding unmixed `(vocal, accomp)` float stems
 * produced by `Booming-SepWorker` and consumed on `Booming-ExoPlayer`.
 */
internal class WetStemRingBuffer {

    enum class WriteStatus {
        WRITTEN,
        STALE_GENERATION,
        BUFFER_FULL,
    }

    private val lock = Any()

    private var vocalRing: FloatArray = EMPTY_FLOATS
    private var accompRing: FloatArray = EMPTY_FLOATS
    private var channelCount: Int = 0
    private var capacityFrames: Int = 0
    private var activeGeneration: Long = 0L

    // Logical valid range in absolute source frame coordinates is [readCursorFrame, writeCursorFrame).
    private var readCursorFrame: Long = 0L
    private var writeCursorFrame: Long = 0L

    /**
     * Configures (or reconfigures) backing arrays for [channelCount] and [capacityFrames], binding
     * the ring to [generation] starting at absolute frame [startFrame].
     */
    fun configure(
        channelCount: Int,
        capacityFrames: Int,
        generation: Long,
        startFrame: Long = 0L,
    ) {
        require(channelCount > 0) { "channelCount must be > 0, got $channelCount" }
        require(capacityFrames > 0) { "capacityFrames must be > 0, got $capacityFrames" }
        require(startFrame >= 0L) { "startFrame must be >= 0, got $startFrame" }

        val requiredFloats = Math.multiplyExact(capacityFrames, channelCount)
        synchronized(lock) {
            if (vocalRing.size < requiredFloats) {
                vocalRing = FloatArray(requiredFloats)
                accompRing = FloatArray(requiredFloats)
            }
            this.channelCount = channelCount
            this.capacityFrames = capacityFrames
            this.activeGeneration = generation
            this.readCursorFrame = startFrame
            this.writeCursorFrame = startFrame
        }
    }

    /**
     * Atomically switches to [newGeneration] and resets logical frame cursors to [startFrame]
     * without reallocating backing buffers. Any in-flight writes from older generations are dropped.
     */
    fun resetForGeneration(newGeneration: Long, startFrame: Long = 0L) {
        require(startFrame >= 0L) { "startFrame must be >= 0, got $startFrame" }
        synchronized(lock) {
            activeGeneration = newGeneration
            readCursorFrame = startFrame
            writeCursorFrame = startFrame
        }
    }

    /**
     * Appends [frameCount] aligned `(vocal, accomp)` frames emitted for [generation].
     * Preserves unread frames if the ring does not have enough free capacity.
     */
    fun writeStems(
        generation: Long,
        vocalInterleaved: FloatArray,
        accompInterleaved: FloatArray,
        frameCount: Int,
        srcOffsetFrames: Int = 0,
    ): WriteStatus {
        if (frameCount <= 0) return WriteStatus.WRITTEN
        synchronized(lock) {
            if (generation != activeGeneration) return WriteStatus.STALE_GENERATION
            val ch = channelCount
            if (ch <= 0 || capacityFrames <= 0) return WriteStatus.STALE_GENERATION

            val requiredSrcFloats = (srcOffsetFrames + frameCount) * ch
            require(srcOffsetFrames >= 0 && vocalInterleaved.size >= requiredSrcFloats && accompInterleaved.size >= requiredSrcFloats) {
                "Stem input bounds exceeded: offsetFrames=$srcOffsetFrames, frameCount=$frameCount, ch=$ch"
            }

            val buffered = (writeCursorFrame - readCursorFrame).toInt()
            val freeFrames = capacityFrames - buffered
            if (frameCount > freeFrames) {
                return WriteStatus.BUFFER_FULL
            }

            val writePos = frameToSlot(writeCursorFrame)
            val firstFrames = minOf(frameCount, capacityFrames - writePos)
            val srcStartFloat = srcOffsetFrames * ch
            System.arraycopy(vocalInterleaved, srcStartFloat, vocalRing, writePos * ch, firstFrames * ch)
            System.arraycopy(accompInterleaved, srcStartFloat, accompRing, writePos * ch, firstFrames * ch)

            val secondFrames = frameCount - firstFrames
            if (secondFrames > 0) {
                val secondSrcFloat = (srcOffsetFrames + firstFrames) * ch
                System.arraycopy(vocalInterleaved, secondSrcFloat, vocalRing, 0, secondFrames * ch)
                System.arraycopy(accompInterleaved, secondSrcFloat, accompRing, 0, secondFrames * ch)
            }

            writeCursorFrame += frameCount.toLong()
            return WriteStatus.WRITTEN
        }
    }

    /**
     * Returns the current wet ready frontier `R` for [generation], or `-1L` if [generation] is stale.
     */
    fun wetReadyCursor(generation: Long): Long = synchronized(lock) {
        if (generation != activeGeneration) -1L else writeCursorFrame
    }

    /**
     * Returns how many contiguous wet frames are ready starting at [startFrame] for [generation].
     * Returns `0` if [generation] is stale or [startFrame] lies outside `[readCursor, writeCursor)`.
     */
    fun availableFramesFrom(generation: Long, startFrame: Long): Int = synchronized(lock) {
        if (generation != activeGeneration) return 0
        if (startFrame < readCursorFrame || startFrame >= writeCursorFrame) return 0
        (writeCursorFrame - startFrame).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * Copies up to [maxFrames] aligned `(vocal, accomp)` frames starting at [startFrame] into
     * [outVocal] and [outAccomp] (from index 0). Optionally advances `readCursorFrame` past the
     * copied frames when [advanceReadCursor] is `true`. Returns the frame count copied.
     */
    fun readStems(
        generation: Long,
        startFrame: Long,
        maxFrames: Int,
        outVocal: FloatArray,
        outAccomp: FloatArray,
        advanceReadCursor: Boolean = true,
    ): Int {
        if (maxFrames <= 0) return 0
        synchronized(lock) {
            if (generation != activeGeneration) return 0
            val ch = channelCount
            if (ch <= 0 || capacityFrames <= 0) return 0
            if (startFrame < readCursorFrame || startFrame >= writeCursorFrame) return 0

            val available = (writeCursorFrame - startFrame).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val outCapFrames = minOf(outVocal.size, outAccomp.size) / ch
            val count = minOf(maxFrames, available, outCapFrames)
            if (count <= 0) return 0

            val readPos = frameToSlot(startFrame)
            val firstFrames = minOf(count, capacityFrames - readPos)
            System.arraycopy(vocalRing, readPos * ch, outVocal, 0, firstFrames * ch)
            System.arraycopy(accompRing, readPos * ch, outAccomp, 0, firstFrames * ch)

            val secondFrames = count - firstFrames
            if (secondFrames > 0) {
                System.arraycopy(vocalRing, 0, outVocal, firstFrames * ch, secondFrames * ch)
                System.arraycopy(accompRing, 0, outAccomp, firstFrames * ch, secondFrames * ch)
            }

            if (advanceReadCursor) {
                readCursorFrame = startFrame + count.toLong()
            }
            return count
        }
    }

    /**
     * Advances the read cursor to at least [newReadCursorFrame] (clamped to `writeCursorFrame`) so
     * frames already played as dry audio are freed for the producer.
     */
    fun advanceReadCursorTo(generation: Long, newReadCursorFrame: Long) {
        synchronized(lock) {
            if (generation != activeGeneration) return
            if (newReadCursorFrame > readCursorFrame) {
                readCursorFrame = minOf(newReadCursorFrame, writeCursorFrame)
            }
        }
    }

    private fun frameToSlot(frameIndex: Long): Int {
        return (frameIndex % capacityFrames.toLong()).toInt()
    }

    companion object {
        private const val DEFAULT_CAPACITY_WINDOW_MS = 800L
        private const val MIN_CAPACITY_FRAMES = 16_384
        private val EMPTY_FLOATS = FloatArray(0)

        fun defaultCapacityFrames(sampleRateHz: Int): Int {
            val scaled = ((sampleRateHz.toLong() * DEFAULT_CAPACITY_WINDOW_MS) / 1_000L).toInt()
            return maxOf(MIN_CAPACITY_FRAMES, scaled)
        }
    }
}