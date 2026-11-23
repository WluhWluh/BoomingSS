package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.EngineFormatFailureReason
import com.mardous.booming.core.model.separation.PcmEncoding
import com.mardous.booming.core.model.separation.SeparationAudioFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelPairPlanAndGateTest {

    @Test
    fun `gate accepts boundary sample rates and 1 to 24 channels`() {
        val low = SeparationAudioFormat(16_000, 1, PcmEncoding.PCM_16BIT)
        val high = SeparationAudioFormat(192_000, 24, PcmEncoding.PCM_64BIT_FLOAT)

        assertTrue(AudioFormatGate.validate(low) is AudioFormatValidationResult.Supported)
        assertTrue(AudioFormatGate.validate(high) is AudioFormatValidationResult.Supported)
    }

    @Test
    fun `gate rejects out-of-range sample rates and channel counts`() {
        val tooLowSr = AudioFormatGate.validate(SeparationAudioFormat(8_000, 2, PcmEncoding.PCM_16BIT))
        assertEquals(
            EngineFormatFailureReason.UNSUPPORTED_SAMPLE_RATE,
            (tooLowSr as AudioFormatValidationResult.Unsupported).reason,
        )

        val tooHighSr = AudioFormatGate.validate(SeparationAudioFormat(384_000, 2, PcmEncoding.PCM_FLOAT))
        assertEquals(
            EngineFormatFailureReason.UNSUPPORTED_SAMPLE_RATE,
            (tooHighSr as AudioFormatValidationResult.Unsupported).reason,
        )

        val zeroCh = AudioFormatGate.validate(SeparationAudioFormat(48_000, 0, PcmEncoding.PCM_16BIT))
        assertEquals(
            EngineFormatFailureReason.UNSUPPORTED_CHANNEL_COUNT,
            (zeroCh as AudioFormatValidationResult.Unsupported).reason,
        )

        val tooManyCh = AudioFormatGate.validate(SeparationAudioFormat(48_000, 25, PcmEncoding.PCM_16BIT))
        assertEquals(
            EngineFormatFailureReason.UNSUPPORTED_CHANNEL_COUNT,
            (tooManyCh as AudioFormatValidationResult.Unsupported).reason,
        )
    }

    @Test
    fun `gate rejects invalid outputChannelMapping permutations`() {
        val wrongLen = SeparationAudioFormat(48_000, 6, PcmEncoding.PCM_16BIT, outputChannelMapping = intArrayOf(0, 1, 2))
        val dup = SeparationAudioFormat(48_000, 3, PcmEncoding.PCM_16BIT, outputChannelMapping = intArrayOf(0, 1, 1))
        val oob = SeparationAudioFormat(48_000, 3, PcmEncoding.PCM_16BIT, outputChannelMapping = intArrayOf(0, 1, 3))

        for (fmt in listOf(wrongLen, dup, oob)) {
            val res = AudioFormatGate.validate(fmt) as AudioFormatValidationResult.Unsupported
            assertEquals(EngineFormatFailureReason.INVALID_CHANNEL_MAPPING, res.reason)
        }
    }

    @Test
    fun `channelMask distinguishes 2p1 vs 3p0 and 4p0 quad vs surround vs 3p1`() {
        // 2.1: [FL, FR, LFE] -> 1 stereo pair + ch2 LFE bypass
        val plan21 = ChannelPairPlan.resolve(3, ChannelPairPlan.LAYOUT_2POINT1)
        assertEquals(listOf(PairSpec(0, 1, isMono = false)), plan21.pairs)
        assertArrayEquals(intArrayOf(2), plan21.bypassChannels)

        // 3.0: [FL, FR, FC] -> 1 stereo pair + ch2 FC mono, no LFE bypass
        val plan30 = ChannelPairPlan.resolve(3, ChannelPairPlan.LAYOUT_3POINT0)
        assertEquals(listOf(PairSpec(0, 1, isMono = false), PairSpec(2, 2, isMono = true)), plan30.pairs)
        assertArrayEquals(intArrayOf(), plan30.bypassChannels)

        // 4.0 Quad: [FL, FR, BL, BR] -> 2 stereo pairs
        val planQuad = ChannelPairPlan.resolve(4, ChannelPairPlan.LAYOUT_QUAD)
        assertEquals(
            listOf(PairSpec(0, 1, isMono = false), PairSpec(2, 3, isMono = false)),
            planQuad.pairs,
        )
        assertArrayEquals(intArrayOf(), planQuad.bypassChannels)

        // 4.0 Surround: [FL, FR, FC, BC] -> (FL,FR) + FC mono + BC mono (never pair FC with BC!)
        val planSurround = ChannelPairPlan.resolve(4, ChannelPairPlan.LAYOUT_SURROUND)
        assertEquals(
            listOf(
                PairSpec(0, 1, isMono = false),
                PairSpec(2, 2, isMono = true),
                PairSpec(3, 3, isMono = true),
            ),
            planSurround.pairs,
        )
        assertArrayEquals(intArrayOf(), planSurround.bypassChannels)

        // 3.1: [FL, FR, FC, LFE] -> (FL,FR) + FC mono + ch3 LFE bypass
        val plan31 = ChannelPairPlan.resolve(4, ChannelPairPlan.LAYOUT_3POINT1)
        assertEquals(
            listOf(PairSpec(0, 1, isMono = false), PairSpec(2, 2, isMono = true)),
            plan31.pairs,
        )
        assertArrayEquals(intArrayOf(3), plan31.bypassChannels)
    }

    @Test
    fun `channelMask distinguishes 6p1 back vs 6p1 side and 5p1p2 vs 7p1`() {
        // 6.1(back): [FL(0), FR(1), FC(2), LFE(3), BL(4), BR(5), BC(6)]
        val plan61Back = ChannelPairPlan.resolve(7, ChannelPairPlan.LAYOUT_6POINT1_BACK)
        assertEquals(
            listOf(
                PairSpec(0, 1, isMono = false),
                PairSpec(4, 5, isMono = false),
                PairSpec(2, 2, isMono = true),
                PairSpec(6, 6, isMono = true),
            ),
            plan61Back.pairs,
        )
        assertArrayEquals(intArrayOf(3), plan61Back.bypassChannels)

        // 6.1(side): [FL(0), FR(1), FC(2), LFE(3), BC(4), SL(5), SR(6)]
        val plan61Side = ChannelPairPlan.resolve(7, ChannelPairPlan.LAYOUT_6POINT1_SIDE)
        assertEquals(
            listOf(
                PairSpec(0, 1, isMono = false),
                PairSpec(5, 6, isMono = false),
                PairSpec(2, 2, isMono = true),
                PairSpec(4, 4, isMono = true),
            ),
            plan61Side.pairs,
        )
        assertArrayEquals(intArrayOf(3), plan61Side.bypassChannels)

        // 5.1.2 (8ch with TFL/TFR) and 7.1 both yield 3 stereo pairs + FC + LFE(3)
        val plan512 = ChannelPairPlan.resolve(8, ChannelPairPlan.LAYOUT_5POINT1POINT2)
        val plan71 = ChannelPairPlan.resolve(8, ChannelPairPlan.LAYOUT_7POINT1)
        assertEquals(4, plan512.pairCount)
        assertEquals(plan71.pairs, plan512.pairs)
        assertArrayEquals(intArrayOf(3), plan512.bypassChannels)
    }

    @Test
    fun `high-channel immersive layouts 5p1p4, 7p1p4 Atmos, 13p0, 9p1p4, 9p1p6, 22p2 resolve cleanly`() {
        // 5.1.4 (10ch): 4 stereo pairs + FC = 5 slots + LFE
        val p10 = ChannelPairPlan.resolve(10)
        assertEquals(5, p10.pairCount)
        assertArrayEquals(intArrayOf(3), p10.bypassChannels)

        // 7.1.4 (12ch, including S25 Dolby Atmos E-AC-3 JOC): 5 stereo pairs + FC = 6 slots + LFE
        val p12 = ChannelPairPlan.resolve(12)
        assertEquals(6, p12.pairCount)
        assertEquals(5, p12.pairs.count { !it.isMono })
        assertEquals(1, p12.pairs.count { it.isMono })
        assertArrayEquals(intArrayOf(3), p12.bypassChannels)

        // 13.0 (13ch): 5 stereo pairs + 3 monos = 8 slots, 0 LFE
        val p13 = ChannelPairPlan.resolve(13)
        assertEquals(8, p13.pairCount)
        assertEquals(5, p13.pairs.count { !it.isMono })
        assertEquals(3, p13.pairs.count { it.isMono })
        assertArrayEquals(intArrayOf(), p13.bypassChannels)

        // 9.1.4 (14ch): 6 stereo pairs + FC = 7 slots + LFE
        val p14 = ChannelPairPlan.resolve(14)
        assertEquals(7, p14.pairCount)
        assertArrayEquals(intArrayOf(3), p14.bypassChannels)

        // 9.1.6 (16ch): 7 stereo pairs + FC = 8 slots + LFE
        val p16 = ChannelPairPlan.resolve(16)
        assertEquals(8, p16.pairCount)
        assertArrayEquals(intArrayOf(3), p16.bypassChannels)

        // 22.2 (24ch): 8 stereo pairs + 6 center monos = 14 slots + 2 LFE bypass (ch3 LFE, ch23 LFE2)
        val p24 = ChannelPairPlan.resolve(24)
        assertEquals(14, p24.pairCount)
        assertEquals(8, p24.pairs.count { !it.isMono })
        assertEquals(6, p24.pairs.count { it.isMono })
        assertArrayEquals(intArrayOf(3, 23), p24.bypassChannels)
    }

    @Test
    fun `unrecognized discrete counts without mask fall back to independent mono slots`() {
        for (ch in listOf(9, 11, 15, 19)) {
            val plan = ChannelPairPlan.resolve(ch)
            assertEquals(SeparationAudioFormat.NO_CHANNEL_MASK, plan.effectiveChannelMask)
            assertEquals(ch, plan.pairCount)
            assertTrue(plan.pairs.all { it.isMono })
            assertArrayEquals(intArrayOf(), plan.bypassChannels)
        }
    }

    @Test
    fun `vorbis and opus outputChannelMapping maps physical slots exactly for 3, 5p1, 6p1, and 7p1`() {
        // 3.0 Vorbis/Opus physical: [FL(0), FC(1), FR(2)], Media3 map=[0, 2, 1]
        val v3 = ChannelPairPlan.resolve(3, outputChannelMapping = intArrayOf(0, 2, 1))
        assertEquals(
            listOf(PairSpec(0, 2, isMono = false), PairSpec(1, 1, isMono = true)),
            v3.pairs,
        )

        // 5.1 Vorbis/Opus physical: [FL(0), FC(1), FR(2), BL(3), BR(4), LFE(5)], Media3 map=[0, 2, 1, 5, 3, 4]
        val v6 = ChannelPairPlan.resolve(6, outputChannelMapping = intArrayOf(0, 2, 1, 5, 3, 4))
        assertEquals(
            listOf(
                PairSpec(0, 2, isMono = false), // physical FL, FR
                PairSpec(3, 4, isMono = false), // physical BL, BR
                PairSpec(1, 1, isMono = true),  // physical FC
            ),
            v6.pairs,
        )
        assertArrayEquals(intArrayOf(5), v6.bypassChannels) // physical LFE

        // 6.1 Vorbis/Opus physical: [FL(0), FC(1), FR(2), SL(3), SR(4), BC(5), LFE(6)], Media3 map=[0, 2, 1, 6, 5, 3, 4]
        val v7 = ChannelPairPlan.resolve(7, outputChannelMapping = intArrayOf(0, 2, 1, 6, 5, 3, 4))
        assertEquals(
            listOf(
                PairSpec(0, 2, isMono = false), // physical FL, FR
                PairSpec(3, 4, isMono = false), // physical SL, SR
                PairSpec(1, 1, isMono = true),  // physical FC
                PairSpec(5, 5, isMono = true),  // physical BC
            ),
            v7.pairs,
        )
        assertArrayEquals(intArrayOf(6), v7.bypassChannels) // physical LFE

        // 7.1 Vorbis/Opus physical: [FL(0), FC(1), FR(2), SL(3), SR(4), BL(5), BR(6), LFE(7)], Media3 map=[0, 2, 1, 7, 5, 6, 3, 4]
        val v8 = ChannelPairPlan.resolve(8, outputChannelMapping = intArrayOf(0, 2, 1, 7, 5, 6, 3, 4))
        assertEquals(
            listOf(
                PairSpec(0, 2, isMono = false), // physical FL, FR
                PairSpec(5, 6, isMono = false), // physical BL, BR
                PairSpec(3, 4, isMono = false), // physical SL, SR
                PairSpec(1, 1, isMono = true),  // physical FC
            ),
            v8.pairs,
        )
        assertArrayEquals(intArrayOf(7), v8.bypassChannels) // physical LFE
    }

    @Test
    fun `invalid channelMask falls back cleanly to default layout`() {
        // Bit count mismatch (mask has 2 bits, channelCount=6) -> falls back to 5.1 default
        val badCount = ChannelPairPlan.resolve(6, channelMask = ChannelPairPlan.LAYOUT_STEREO)
        assertEquals(ChannelPairPlan.LAYOUT_5POINT1, badCount.effectiveChannelMask)

        // Reserved low bit 0x1 set -> ignored, falls back to stereo default
        assertFalse(ChannelPairPlan.isUsableChannelMask(2, 0x5))
        val reservedBit = ChannelPairPlan.resolve(2, channelMask = 0x5)
        assertEquals(ChannelPairPlan.LAYOUT_STEREO, reservedBit.effectiveChannelMask)
    }

    @Test
    fun `SeparationAudioFormat equals compares outputChannelMapping structurally`() {
        val a = SeparationAudioFormat(48_000, 6, PcmEncoding.PCM_16BIT, outputChannelMapping = intArrayOf(0, 2, 1, 5, 3, 4))
        val b = SeparationAudioFormat(48_000, 6, PcmEncoding.PCM_16BIT, outputChannelMapping = intArrayOf(0, 2, 1, 5, 3, 4))
        val c = SeparationAudioFormat(48_000, 6, PcmEncoding.PCM_16BIT, outputChannelMapping = intArrayOf(0, 1, 2, 3, 4, 5))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertFalse(a == c)
    }
}