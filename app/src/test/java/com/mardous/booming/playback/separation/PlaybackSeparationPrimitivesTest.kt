package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.BlockProcessMetrics
import com.mardous.booming.core.model.separation.PcmEncoding
import com.mardous.booming.core.model.separation.SeparationAudioFormat
import com.mardous.booming.core.model.separation.SourceSeparationMixCurve
import com.mardous.booming.core.model.separation.StemMixGains
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PlaybackSeparationPrimitivesTest {

    // -------------------------------------------------------------------------
    // DryHistoryRingBuffer
    // -------------------------------------------------------------------------

    @Test
    fun dryHistoryRingPreservesHistoryTailAcrossWrapAround() {
        val format = SeparationAudioFormat(
            sampleRateHz = 44_100,
            channelCount = 2,
            encoding = PcmEncoding.PCM_16BIT,
        )
        val ring = DryHistoryRingBuffer()
        ring.configure(format = format, leadCapacityFrames = 16, historyFrames = 8)

        // Feed 3 full wrap-around cycles (40 frames) while advancing writeCursor to keep lead full.
        val totalFrames = 40
        val allFloats = FloatArray(totalFrames * 2) { idx ->
            val frame = idx / 2
            val ch = idx % 2
            ((frame + 1) * (if (ch == 0) 1 else -1)) / 64.0f
        }

        var cursor = 0
        while (cursor < totalFrames) {
            val chunk = minOf(6, totalFrames - cursor)
            val appended = ring.appendFloat(allFloats, sourceOffsetFrames = cursor, frameCount = chunk)
            assertEquals(chunk, appended)
            cursor += appended

            // Keep lead near capacity so history tail is stressed at the exact wrap boundary.
            if (ring.bufferedLeadFrames > 10) {
                ring.advanceWriteCursorBy(ring.bufferedLeadFrames - 10)
            }
        }

        // Fill lead right up to leadCapacityFrames (16): history [W - 8, W) must STILL be intact!
        val w = ring.writeCursorFrames
        val historyOut = FloatArray(8 * 2)
        val copiedHistory = ring.copyHistoryEndingAt(anchorFrame = w, dest = historyOut, maxFrames = 8)
        assertEquals(8, copiedHistory)

        val expectedStart = (w - 8L).toInt()
        for (i in 0 until 8 * 2) {
            assertEquals(allFloats[expectedStart * 2 + i], historyOut[i], 1e-6f)
        }

        // Verify unwritten lead [W, I) is also intact and round-trips to PCM_16BIT.
        val leadCount = ring.bufferedLeadFrames
        val pcmOut = ByteBuffer.allocate(leadCount * format.frameSizeBytes).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(ring.writeRangeToPcm(startFrame = w, frameCount = leadCount, dest = pcmOut))
        pcmOut.flip()

        val decoded = FloatArray(leadCount * 2)
        PcmFloatConverter.pcmToFloat(pcmOut, decoded, 0, leadCount, 2, PcmEncoding.PCM_16BIT)
        for (i in 0 until leadCount * 2) {
            assertEquals(allFloats[w.toInt() * 2 + i], decoded[i], 1.0f / 32_768.0f + 1e-6f)
        }
    }

    @Test
    fun dryHistoryRingAppendsPcm24AndSanitizesNonFiniteFloatInputs() {
        val pcm24Format = SeparationAudioFormat(48_000, 2, PcmEncoding.PCM_24BIT)
        val ring = DryHistoryRingBuffer()
        ring.configure(pcm24Format, leadCapacityFrames = 12, historyFrames = 4)

        val srcFloats = FloatArray(10 * 2) { i -> (i - 10) / 20.0f }
        val pcmBuf = ByteBuffer.allocate(10 * pcm24Format.frameSizeBytes)
        PcmFloatConverter.floatToPcm(srcFloats, 0, pcmBuf, 10, 2, PcmEncoding.PCM_24BIT)
        pcmBuf.flip()

        assertEquals(10, ring.appendFromPcm(pcmBuf))
        assertEquals(0, pcmBuf.remaining())

        val readBack = FloatArray(10 * 2)
        assertTrue(ring.copyRange(0L, 10, readBack))
        for (i in srcFloats.indices) {
            assertEquals(srcFloats[i], readBack[i], 1e-5f)
        }

        val floatFormat = SeparationAudioFormat(48_000, 2, PcmEncoding.PCM_FLOAT)
        ring.configure(floatFormat, leadCapacityFrames = 8, historyFrames = 4)
        val dirty = floatArrayOf(0.25f, Float.NaN, Float.POSITIVE_INFINITY, -0.5f)
        assertEquals(2, ring.appendFloat(dirty, frameCount = 2))
        val clean = FloatArray(4)
        assertTrue(ring.copyRange(0L, 2, clean))
        assertArrayEquals(floatArrayOf(0.25f, 0.0f, 0.0f, -0.5f), clean, 0.0f)
    }

    // -------------------------------------------------------------------------
    // WetStemRingBuffer
    // -------------------------------------------------------------------------

    @Test
    fun wetStemRingHandlesGenerationIsolationSkipAheadAndFullBackpressure() {
        val ring = WetStemRingBuffer()
        ring.configure(channelCount = 2, capacityFrames = 10, generation = 1L, startFrame = 100L)

        val vocalA = FloatArray(6 * 2) { i -> 0.1f * (i + 1) }
        val accompA = FloatArray(6 * 2) { i -> -0.05f * (i + 1) }
        assertEquals(WetStemRingBuffer.WriteStatus.WRITTEN, ring.writeStems(1L, vocalA, accompA, 6))
        assertEquals(106L, ring.wetReadyCursor(1L))
        assertEquals(-1L, ring.wetReadyCursor(2L))

        // Writing 5 more frames into 4 free slots must fail cleanly without overwriting unread data.
        assertEquals(
            WetStemRingBuffer.WriteStatus.BUFFER_FULL,
            ring.writeStems(1L, FloatArray(5 * 2), FloatArray(5 * 2), 5),
        )

        // Simulate PRIME_DRY -> RUN_WET skip-ahead: read starting at frame 102 (skipping 100..101).
        val outV = FloatArray(4 * 2)
        val outA = FloatArray(4 * 2)
        assertEquals(4, ring.readStems(generation = 1L, startFrame = 102L, maxFrames = 4, outVocal = outV, outAccomp = outA))
        for (i in 0 until 4 * 2) {
            assertEquals(vocalA[2 * 2 + i], outV[i], 0.0f)
            assertEquals(accompA[2 * 2 + i], outA[i], 0.0f)
        }

        // Now ring is empty at cursor 106; writing 8 frames wraps cleanly around capacity 10.
        val vocalB = FloatArray(8 * 2) { i -> 0.2f + i * 0.01f }
        val accompB = FloatArray(8 * 2) { i -> -0.2f - i * 0.01f }
        assertEquals(WetStemRingBuffer.WriteStatus.WRITTEN, ring.writeStems(1L, vocalB, accompB, 8))
        assertEquals(8, ring.availableFramesFrom(1L, 106L))

        val outV2 = FloatArray(8 * 2)
        val outA2 = FloatArray(8 * 2)
        assertEquals(8, ring.readStems(1L, 106L, 8, outV2, outA2))
        assertArrayEquals(vocalB, outV2, 0.0f)
        assertArrayEquals(accompB, outA2, 0.0f)

        // Switching generation rejects stale writes immediately.
        ring.resetForGeneration(newGeneration = 2L, startFrame = 0L)
        assertEquals(
            WetStemRingBuffer.WriteStatus.STALE_GENERATION,
            ring.writeStems(1L, vocalA, accompA, 6),
        )
        assertEquals(0L, ring.wetReadyCursor(2L))
    }

    // -------------------------------------------------------------------------
    // StemGainRampMixer
    // -------------------------------------------------------------------------

    @Test
    fun stemGainRampMixerPreservesUnityAndSmoothlyRampsWithoutDrift() {
        val format = SeparationAudioFormat(44_100, 2, PcmEncoding.PCM_FLOAT)
        val mixer = StemGainRampMixer(rampDurationMs = 5.0) // ~221 frames at 44.1 kHz
        mixer.configure(format, SourceSeparationMixCurve.UNITY_GAINS)

        val vocal = FloatArray(300 * 2) { 0.4f }
        val accomp = FloatArray(300 * 2) { 0.2f }
        val mixed = FloatArray(300 * 2)

        // Steady-state unity (1, 1) must match exact vocal + accomp.
        mixer.mixToFloat(vocal, accomp, frameCount = 10, destMixed = mixed)
        for (i in 0 until 20) {
            assertEquals(0.6f, mixed[i], 0.0f)
        }

        // Ramp from (1, 1) to pure vocal (1, 0): monotonic transition landing cleanly at 0.4f.
        mixer.setTargetGains(StemMixGains(vocalGain = 1.0f, accompGain = 0.0f))
        assertTrue(mixer.isRamping)

        // Repeated call with identical target must NOT restart an active ramp.
        mixer.mixToFloat(vocal, accomp, frameCount = 100, destMixed = mixed)
        assertTrue(mixer.isRamping)
        val midSample = mixed[99 * 2]
        assertTrue("mid-ramp sample $midSample should lie strictly inside (0.4, 0.6)", midSample > 0.41f && midSample < 0.59f)
        mixer.setTargetGains(StemMixGains(vocalGain = 1.0f, accompGain = 0.0f))

        mixer.mixToFloat(vocal, accomp, frameCount = 200, destMixed = mixed)
        assertFalse(mixer.isRamping)
        assertEquals(StemMixGains(1.0f, 0.0f), mixer.currentGains)
        assertEquals(0.4f, mixed[199 * 2], 1e-6f)

        // Snap applies immediately on frame 0 and encodes cleanly to PCM_16BIT.
        val pcm16Format = SeparationAudioFormat(44_100, 2, PcmEncoding.PCM_16BIT)
        mixer.configure(pcm16Format, StemMixGains(0.0f, 1.0f))
        val pcmOut = ByteBuffer.allocate(4 * pcm16Format.frameSizeBytes).order(ByteOrder.LITTLE_ENDIAN)
        mixer.mixToPcm(vocal, accomp, frameCount = 4, destPcm = pcmOut)
        pcmOut.flip()
        val decoded = FloatArray(4 * 2)
        PcmFloatConverter.pcmToFloat(pcmOut, decoded, 0, 4, 2, PcmEncoding.PCM_16BIT)
        for (sample in decoded) {
            assertEquals(0.2f, sample, 1.0f / 32_768.0f + 1e-6f)
        }
    }

    // -------------------------------------------------------------------------
    // DownstreamLatencyCalibrator
    // -------------------------------------------------------------------------

    @Test
    fun calibratorLocksMultiPointUpperEnvelopeAndHandlesSpeedAndRouteChanges() {
        val cal = DownstreamLatencyCalibrator()
        val innerBufUs = 500_000L
        val firstPtsUs = 1_000_000L

        // Before advancing: never throttle and never cap AudioTrack buffer size.
        assertFalse(cal.shouldThrottle(1_800_000L, firstPtsUs, firstPtsUs, 1.0f, isPlaying = true))
        assertEquals(innerBufUs, cal.effectiveAudioTrackBufferSizeUs(innerBufUs, isSteadyThrottledPhase = true, isTransitionPhase = false))
        assertEquals(20_000L, cal.effectiveAudioTrackBufferSizeUs(innerBufUs, isSteadyThrottledPhase = false, isTransitionPhase = true))

        // Early sample (< firstPtsUs + 100 ms) must be ignored.
        assertFalse(
            cal.onInnerBufferFull(
                lastWrittenEndPtsUs = firstPtsUs + 750_000L,
                firstWrittenPtsUs = firstPtsUs,
                innerPosUs = firstPtsUs + 200_000L,
                innerBufferSizeUs = innerBufUs,
                playbackSpeed = 1.0f,
                isPlaying = true,
                nowWallUs = 100_000L,
            ),
        )
        assertTrue(cal.hasStartedAdvancing)
        assertEquals(40_000L, cal.effectiveAudioTrackBufferSizeUs(innerBufUs, isSteadyThrottledPhase = true, isTransitionPhase = false))

        // Simulate S25 BT LDAC sawtooth: 212, 265, 293, 240 ms across 300 ms span.
        val samplesUs = longArrayOf(212_000L, 265_000L, 293_000L, 240_000L)
        val wallTimesUs = longArrayOf(1_000_000L, 1_200_000L, 1_400_000L, 1_650_000L)
        for (i in samplesUs.indices) {
            val posUs = firstPtsUs + 500_000L + i * 200_000L
            val locked = cal.onInnerBufferFull(
                lastWrittenEndPtsUs = posUs + innerBufUs + samplesUs[i],
                firstWrittenPtsUs = firstPtsUs,
                innerPosUs = posUs,
                innerBufferSizeUs = innerBufUs,
                playbackSpeed = 1.0f,
                isPlaying = true,
                nowWallUs = wallTimesUs[i],
            )
            assertEquals(i == samplesUs.lastIndex, locked)
        }

        assertTrue(cal.isCalibrated)
        assertEquals(293_000L, cal.calibratedDownstreamWallUs)

        // At 1.0x: threshold = 293 + 150 = 443 ms.
        assertFalse(cal.shouldThrottle(2_000_000L + 440_000L, firstPtsUs, 2_000_000L, 1.0f, isPlaying = true))
        assertTrue(cal.shouldThrottle(2_000_000L + 445_000L, firstPtsUs, 2_000_000L, 1.0f, isPlaying = true))

        // At 1.5x: media diff 666 ms -> wall diff 444 ms >= 443 ms (throttle); 660 ms -> 440 ms (allow).
        assertFalse(cal.shouldThrottle(2_000_000L + 660_000L, firstPtsUs, 2_000_000L, 1.5f, isPlaying = true))
        assertTrue(cal.shouldThrottle(2_000_000L + 666_000L, firstPtsUs, 2_000_000L, 1.5f, isPlaying = true))

        // Route switch (e.g., BT -> wired headphone 30 ms) ignores stale BT samples during the
        // 350 ms settle window and then locks cleanly at 30 ms without carrying the old floor.
        cal.onAudioRouteChanged()
        assertFalse(cal.isCalibrated)
        assertTrue(cal.isCalibrationArmed)
        assertFalse(
            cal.onInnerBufferFull(
                lastWrittenEndPtsUs = firstPtsUs + 1_000_000L + innerBufUs + 293_000L,
                firstWrittenPtsUs = firstPtsUs,
                innerPosUs = firstPtsUs + 1_000_000L,
                innerBufferSizeUs = innerBufUs,
                playbackSpeed = 1.0f,
                isPlaying = true,
                nowWallUs = 2_000_000L,
            ),
        )
        assertFalse(
            cal.onInnerBufferFull(
                lastWrittenEndPtsUs = firstPtsUs + 1_200_000L + innerBufUs + 293_000L,
                firstWrittenPtsUs = firstPtsUs,
                innerPosUs = firstPtsUs + 1_200_000L,
                innerBufferSizeUs = innerBufUs,
                playbackSpeed = 1.0f,
                isPlaying = true,
                nowWallUs = 2_200_000L,
            ),
        )
        for (i in 0 until 4) {
            val posUs = firstPtsUs + 1_400_000L + i * 200_000L
            cal.onInnerBufferFull(
                lastWrittenEndPtsUs = posUs + innerBufUs + 30_000L,
                firstWrittenPtsUs = firstPtsUs,
                innerPosUs = posUs,
                innerBufferSizeUs = innerBufUs,
                playbackSpeed = 1.0f,
                isPlaying = true,
                nowWallUs = 2_400_000L + i * 200_000L,
            )
        }
        assertTrue(cal.isCalibrated)
        assertEquals(30_000L, cal.calibratedDownstreamWallUs)
        assertEquals(DownstreamLatencyCalibrator.ThrottleTier.NORMAL_150MS, cal.throttleTier)
    }

    @Test
    fun calibratorClampsAt600MsSelfHealsOnUnderrunAndStepRelaxes() {
        val cal = DownstreamLatencyCalibrator()
        val innerBufUs = 500_000L
        val firstPtsUs = 0L

        // Extreme latency 900 ms must clamp at 600 ms.
        for (i in 0 until 4) {
            cal.onInnerBufferFull(
                lastWrittenEndPtsUs = 500_000L + innerBufUs + 900_000L,
                firstWrittenPtsUs = firstPtsUs,
                innerPosUs = 500_000L,
                innerBufferSizeUs = innerBufUs,
                playbackSpeed = 1.0f,
                isPlaying = true,
                nowWallUs = i * 200_000L,
            )
        }
        assertEquals(600_000L, cal.calibratedDownstreamWallUs)

        // Reset session to simulate S10 speaker ramp: locks early at 110 ms, then hits underrun.
        cal.resetSession()
        for (i in 0 until 4) {
            cal.onInnerBufferFull(
                lastWrittenEndPtsUs = 500_000L + innerBufUs + 110_000L,
                firstWrittenPtsUs = firstPtsUs,
                innerPosUs = 500_000L,
                innerBufferSizeUs = innerBufUs,
                playbackSpeed = 1.0f,
                isPlaying = true,
                nowWallUs = i * 200_000L,
            )
        }
        assertEquals(110_000L, cal.calibratedDownstreamWallUs)

        // Underrun #1: bumps +80 ms -> 190 ms floor, stays NORMAL_150MS, re-arms calibration.
        cal.onUnderrun()
        assertEquals(190_000L, cal.calibratedDownstreamWallUs)
        assertEquals(DownstreamLatencyCalibrator.ThrottleTier.NORMAL_150MS, cal.throttleTier)
        assertTrue(cal.isCalibrationArmed)

        // Even if next samples read 150 ms, floor keeps calibrated value >= 190 ms.
        for (i in 0 until 4) {
            cal.onInnerBufferFull(
                lastWrittenEndPtsUs = 800_000L + innerBufUs + 150_000L,
                firstWrittenPtsUs = firstPtsUs,
                innerPosUs = 800_000L,
                innerBufferSizeUs = innerBufUs,
                playbackSpeed = 1.0f,
                isPlaying = true,
                nowWallUs = 2_000_000L + i * 200_000L,
            )
        }
        assertEquals(190_000L, cal.calibratedDownstreamWallUs)

        // Underrun #2: bumps to 270 ms and relaxes tier to RELAXED_250MS.
        cal.onUnderrun()
        assertEquals(270_000L, cal.calibratedDownstreamWallUs)
        assertEquals(DownstreamLatencyCalibrator.ThrottleTier.RELAXED_250MS, cal.throttleTier)

        // Underrun #3: disables throttling completely (UNTHROTTLED) and stops capping buffer size.
        cal.onUnderrun()
        assertEquals(DownstreamLatencyCalibrator.ThrottleTier.UNTHROTTLED, cal.throttleTier)
        assertNull(cal.currentTargetInnerQueueWallUs())
        assertEquals(innerBufUs, cal.effectiveAudioTrackBufferSizeUs(innerBufUs, isSteadyThrottledPhase = true, isTransitionPhase = false))
    }

    @Test
    fun calibratorRelaxesWhenEstimatedHeadroomDropsBelow30Ms() {
        val cal = DownstreamLatencyCalibrator()
        val innerBufUs = 500_000L
        val firstPtsUs = 0L

        for (i in 0 until 4) {
            cal.onInnerBufferFull(
                lastWrittenEndPtsUs = 500_000L + innerBufUs + 100_000L,
                firstWrittenPtsUs = firstPtsUs,
                innerPosUs = 500_000L,
                innerBufferSizeUs = innerBufUs,
                playbackSpeed = 1.0f,
                isPlaying = true,
                nowWallUs = i * 200_000L,
            )
        }
        assertEquals(DownstreamLatencyCalibrator.ThrottleTier.NORMAL_150MS, cal.throttleTier)

        // diffWallUs = 120 ms vs calibratedDownstream = 100 ms -> estimated inner queue = 20 ms (< 30 ms).
        assertFalse(cal.shouldThrottle(1_000_000L + 120_000L, firstPtsUs, 1_000_000L, 1.0f, isPlaying = true))
        assertEquals(DownstreamLatencyCalibrator.ThrottleTier.RELAXED_250MS, cal.throttleTier)
    }

    // -------------------------------------------------------------------------
    // SeparationOverloadTracker
    // -------------------------------------------------------------------------

    @Test
    fun overloadTrackerAdjustsBudgetForSpeedUpAvoidsDoubleCountingAndHonorsWarmup() {
        val tracker = SeparationOverloadTracker(warmupBlocks = 0)
        assertEquals(92.88, SeparationOverloadTracker.effectiveBlockBudgetMs(1.0f), 0.01)
        assertEquals(92.88, SeparationOverloadTracker.effectiveBlockBudgetMs(0.5f), 0.01)
        assertEquals(61.92, SeparationOverloadTracker.effectiveBlockBudgetMs(1.5f), 0.01)
        assertEquals(46.44, SeparationOverloadTracker.effectiveBlockBudgetMs(2.0f), 0.01)

        // 70 ms is healthy at 1.0x, but over budget at 1.5x (61.92 ms).
        val slowMetrics = BlockProcessMetrics(elapsedMs = 70.0, budgetMs = 92.88, rtf = 0.75, pairCount = 1, nonFiniteRecovered = false)
        repeat(4) {
            assertFalse(tracker.recordBlock(slowMetrics, playbackSpeed = 1.5f))
        }
        assertEquals(4, tracker.consecutiveOverloadCount)

        // A single healthy block resets the slow-block streak.
        val healthyMetrics = BlockProcessMetrics(elapsedMs = 30.0, budgetMs = 92.88, rtf = 0.32, pairCount = 1, nonFiniteRecovered = false)
        assertFalse(tracker.recordBlock(healthyMetrics, playbackSpeed = 1.5f))
        assertEquals(0, tracker.consecutiveOverloadCount)

        // Slow blocks and wet underruns are tracked independently (max, not sum) so one slow block is never double-counted.
        repeat(3) { assertFalse(tracker.recordBlock(slowMetrics, playbackSpeed = 1.5f)) }
        repeat(3) { assertFalse(tracker.recordWetUnderrun(playbackSpeed = 1.5f)) }
        assertEquals(3, tracker.consecutiveOverloadCount)
        assertFalse(tracker.recordWetUnderrun(playbackSpeed = 1.5f))
        assertTrue(tracker.recordWetUnderrun(playbackSpeed = 1.5f))
        assertEquals(5, tracker.consecutiveOverloadCount)
        assertFalse(tracker.recordBlock(healthyMetrics, playbackSpeed = 1.5f))

        // Default warmup ignores initial cold-start blocks before counting the 5-block streak.
        val warmedTracker = SeparationOverloadTracker()
        assertFalse(warmedTracker.isWarmupComplete)
        repeat(SeparationOverloadTracker.DEFAULT_WARMUP_BLOCKS) {
            assertFalse(warmedTracker.recordBlock(slowMetrics, playbackSpeed = 1.5f))
            assertEquals(0, warmedTracker.consecutiveOverloadCount)
        }
        assertTrue(warmedTracker.isWarmupComplete)
        repeat(4) { assertFalse(warmedTracker.recordBlock(slowMetrics, playbackSpeed = 1.5f)) }
        assertTrue(warmedTracker.recordBlock(slowMetrics, playbackSpeed = 1.5f))
    }

    @Test
    fun overloadTrackerComputesSmoothedPerformanceLoadAndResetsCleanly() {
        val tracker = SeparationOverloadTracker()
        assertNull(tracker.smoothedLoadPercent)

        val budget1x = SeparationOverloadTracker.effectiveBlockBudgetMs(1.0f)

        // First block initializes EMA directly without cold-start ramp lag (25%).
        tracker.recordBlock(
            BlockProcessMetrics(elapsedMs = budget1x * 0.25, budgetMs = budget1x, rtf = 0.25, pairCount = 1, nonFiniteRecovered = false),
            playbackSpeed = 1.0f,
        )
        assertEquals(25, tracker.smoothedLoadPercent)

        // Second block at 60% blends with alpha=0.25 -> 0.25*60 + 0.75*25 = 33.75 -> 34%.
        tracker.recordBlock(
            BlockProcessMetrics(elapsedMs = budget1x * 0.60, budgetMs = budget1x, rtf = 0.60, pairCount = 1, nonFiniteRecovered = false),
            playbackSpeed = 1.0f,
        )
        assertEquals(34, tracker.smoothedLoadPercent)

        // Speeding up to 1.5x shrinks budget to 61.92 ms; 0.50*budget1x becomes 75% instant load -> 44%.
        tracker.recordBlock(
            BlockProcessMetrics(elapsedMs = budget1x * 0.50, budgetMs = budget1x, rtf = 0.50, pairCount = 1, nonFiniteRecovered = false),
            playbackSpeed = 1.5f,
        )
        assertEquals(44, tracker.smoothedLoadPercent)

        // Non-finite elapsed time must be ignored without poisoning the EMA.
        tracker.recordBlock(
            BlockProcessMetrics(elapsedMs = Double.NaN, budgetMs = budget1x, rtf = 0.0, pairCount = 1, nonFiniteRecovered = false),
            playbackSpeed = 1.0f,
        )
        assertEquals(44, tracker.smoothedLoadPercent)

        // Reset clears EMA so the next measurement starts cleanly with no prior bias.
        tracker.reset()
        assertNull(tracker.smoothedLoadPercent)

        // Over-budget blocks can exceed 100% honestly.
        tracker.recordBlock(
            BlockProcessMetrics(elapsedMs = budget1x * 1.25, budgetMs = budget1x, rtf = 1.25, pairCount = 1, nonFiniteRecovered = false),
            playbackSpeed = 1.0f,
        )
        assertEquals(125, tracker.smoothedLoadPercent)
    }

    // -------------------------------------------------------------------------
    // OpusHeadParser
    // -------------------------------------------------------------------------

    @Test
    fun opusHeadParserDetectsAmbisonicsFamiliesAndRejectsMalformedHeaders() {
        fun makeOpusHead(mappingFamily: Int): ByteArray {
            val header = ByteArray(19)
            "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(header)
            header[8] = 1 // version
            header[9] = 4 // channels
            header[18] = mappingFamily.toByte()
            return header
        }

        assertEquals(0, OpusHeadParser.parseChannelMappingFamily(makeOpusHead(0)))
        assertFalse(OpusHeadParser.isOpusAmbisonics("audio/opus", listOf(makeOpusHead(0))))
        assertFalse(OpusHeadParser.isOpusAmbisonics("audio/opus", listOf(makeOpusHead(1))))
        assertTrue(OpusHeadParser.isOpusAmbisonics("audio/opus", listOf(makeOpusHead(2))))
        assertTrue(OpusHeadParser.isOpusAmbisonics("audio/opus", listOf(makeOpusHead(3))))
        assertFalse(OpusHeadParser.isOpusAmbisonics("audio/opus", listOf(makeOpusHead(255))))

        // Non-Opus MIME, truncated payload, wrong magic, or empty initData must not trigger bypass.
        assertFalse(OpusHeadParser.isOpusAmbisonics("audio/vorbis", listOf(makeOpusHead(2))))
        assertNull(OpusHeadParser.parseChannelMappingFamily(ByteArray(18)))
        assertNull(OpusHeadParser.parseChannelMappingFamily("NotOpusHead123456789".toByteArray(Charsets.US_ASCII)))
        assertFalse(OpusHeadParser.isOpusAmbisonics("audio/opus", emptyList()))
        assertFalse(OpusHeadParser.isOpusAmbisonics("audio/opus", null))
    }
}