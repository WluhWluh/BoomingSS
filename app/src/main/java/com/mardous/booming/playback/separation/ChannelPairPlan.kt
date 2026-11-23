package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.SeparationAudioFormat

/**
 * Physical channel indices fed into a single 2-channel model inference slot.
 *
 * When [isMono] is true, [leftChannel] equals [rightChannel]: the engine duplicates that
 * channel into both model inputs and averages `0.5f * (vL + vR)` during recombination.
 */
data class PairSpec(
    val leftChannel: Int,
    val rightChannel: Int,
    val isMono: Boolean,
) {
    init {
        require(leftChannel >= 0 && rightChannel >= 0) {
            "Channel indices must be non-negative: ($leftChannel, $rightChannel)"
        }
        if (isMono) {
            require(leftChannel == rightChannel) {
                "Mono PairSpec requires leftChannel == rightChannel, got ($leftChannel, $rightChannel)"
            }
        } else {
            require(leftChannel != rightChannel) {
                "Stereo PairSpec requires distinct channels, got ($leftChannel, $rightChannel)"
            }
        }
    }
}

/**
 * Channel routing plan covering `1..24` channels aligned with Media3 `1.11.1` and Android
 * `AudioFormat.CHANNEL_OUT_*` speaker positions (up to `22.2`).
 *
 * Every physical input channel in `0 until channelCount` appears exactly once across
 * [pairs] and [bypassChannels], guaranteeing lossless partition without cross-slot leaks.
 */
data class ChannelPairPlan(
    val channelCount: Int,
    val effectiveChannelMask: Int,
    val pairs: List<PairSpec>,
    val bypassChannels: IntArray,
) {
    val pairCount: Int
        get() = pairs.size

    init {
        require(channelCount in AudioFormatGate.MIN_CHANNEL_COUNT..AudioFormatGate.MAX_CHANNEL_COUNT) {
            "channelCount must be in 1..24, got $channelCount"
        }
        require(pairs.isNotEmpty()) { "ChannelPairPlan must contain at least one inference slot" }
        // Verify exact partition: every physical channel 0 until channelCount is assigned once.
        val seen = BooleanArray(channelCount)
        var assignedCount = 0
        for (pair in pairs) {
            require(pair.leftChannel < channelCount && pair.rightChannel < channelCount) {
                "PairSpec out of bounds for channelCount=$channelCount: $pair"
            }
            require(!seen[pair.leftChannel]) { "Duplicate channel assignment: ${pair.leftChannel}" }
            seen[pair.leftChannel] = true
            assignedCount++
            if (!pair.isMono) {
                require(!seen[pair.rightChannel]) { "Duplicate channel assignment: ${pair.rightChannel}" }
                seen[pair.rightChannel] = true
                assignedCount++
            }
        }
        for (bypass in bypassChannels) {
            require(bypass in 0 until channelCount) {
                "Bypass channel out of bounds for channelCount=$channelCount: $bypass"
            }
            require(!seen[bypass]) { "Duplicate channel assignment: $bypass" }
            seen[bypass] = true
            assignedCount++
        }
        require(assignedCount == channelCount) {
            "ChannelPairPlan assigned $assignedCount of $channelCount channels"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChannelPairPlan) return false
        return channelCount == other.channelCount &&
            effectiveChannelMask == other.effectiveChannelMask &&
            pairs == other.pairs &&
            bypassChannels.contentEquals(other.bypassChannels)
    }

    override fun hashCode(): Int {
        var result = channelCount
        result = 31 * result + effectiveChannelMask
        result = 31 * result + pairs.hashCode()
        result = 31 * result + bypassChannels.contentHashCode()
        return result
    }

    companion object {
        // Android AudioFormat.CHANNEL_OUT_* position bit constants (bits 2..27).
        // Bits 0..1 are reserved by Android for CHANNEL_INVALID / CHANNEL_OUT_DEFAULT.
        const val MASK_FRONT_LEFT = 0x0000_0004
        const val MASK_FRONT_RIGHT = 0x0000_0008
        const val MASK_FRONT_CENTER = 0x0000_0010
        const val MASK_LOW_FREQUENCY = 0x0000_0020
        const val MASK_BACK_LEFT = 0x0000_0040
        const val MASK_BACK_RIGHT = 0x0000_0080
        const val MASK_FRONT_LEFT_OF_CENTER = 0x0000_0100
        const val MASK_FRONT_RIGHT_OF_CENTER = 0x0000_0200
        const val MASK_BACK_CENTER = 0x0000_0400
        const val MASK_SIDE_LEFT = 0x0000_0800
        const val MASK_SIDE_RIGHT = 0x0000_1000
        const val MASK_TOP_CENTER = 0x0000_2000
        const val MASK_TOP_FRONT_LEFT = 0x0000_4000
        const val MASK_TOP_FRONT_CENTER = 0x0000_8000
        const val MASK_TOP_FRONT_RIGHT = 0x0001_0000
        const val MASK_TOP_BACK_LEFT = 0x0002_0000
        const val MASK_TOP_BACK_CENTER = 0x0004_0000
        const val MASK_TOP_BACK_RIGHT = 0x0008_0000
        const val MASK_TOP_SIDE_LEFT = 0x0010_0000
        const val MASK_TOP_SIDE_RIGHT = 0x0020_0000
        const val MASK_BOTTOM_FRONT_CENTER = 0x0040_0000
        const val MASK_BOTTOM_FRONT_LEFT = 0x0080_0000
        const val MASK_BOTTOM_FRONT_RIGHT = 0x0100_0000
        const val MASK_LOW_FREQUENCY_2 = 0x0200_0000
        const val MASK_FRONT_WIDE_LEFT = 0x0400_0000
        const val MASK_FRONT_WIDE_RIGHT = 0x0800_0000

        private const val ALL_SUPPORTED_MASK_BITS = 0x0FFF_FFFC
        private const val LFE_BITS = MASK_LOW_FREQUENCY or MASK_LOW_FREQUENCY_2

        // Common composite masks mirroring Media3 Util.getAudioTrackChannelConfig(int).
        const val LAYOUT_MONO = MASK_FRONT_LEFT
        const val LAYOUT_STEREO = MASK_FRONT_LEFT or MASK_FRONT_RIGHT
        const val LAYOUT_2POINT1 = LAYOUT_STEREO or MASK_LOW_FREQUENCY
        const val LAYOUT_3POINT0 = LAYOUT_STEREO or MASK_FRONT_CENTER
        const val LAYOUT_3POINT1 = LAYOUT_3POINT0 or MASK_LOW_FREQUENCY
        const val LAYOUT_QUAD = LAYOUT_STEREO or MASK_BACK_LEFT or MASK_BACK_RIGHT
        const val LAYOUT_SURROUND = LAYOUT_3POINT0 or MASK_BACK_CENTER
        const val LAYOUT_5POINT0 = LAYOUT_3POINT0 or MASK_BACK_LEFT or MASK_BACK_RIGHT
        const val LAYOUT_5POINT1 = LAYOUT_5POINT0 or MASK_LOW_FREQUENCY
        const val LAYOUT_6POINT1_BACK = LAYOUT_5POINT1 or MASK_BACK_CENTER
        const val LAYOUT_6POINT1_SIDE = LAYOUT_3POINT1 or MASK_BACK_CENTER or MASK_SIDE_LEFT or MASK_SIDE_RIGHT
        const val LAYOUT_7POINT1 = LAYOUT_5POINT1 or MASK_SIDE_LEFT or MASK_SIDE_RIGHT
        const val LAYOUT_5POINT1POINT2 = LAYOUT_5POINT1 or MASK_TOP_FRONT_LEFT or MASK_TOP_FRONT_RIGHT
        const val LAYOUT_5POINT1POINT4 =
            LAYOUT_5POINT1POINT2 or MASK_TOP_BACK_LEFT or MASK_TOP_BACK_RIGHT
        const val LAYOUT_7POINT1POINT2 = LAYOUT_7POINT1 or MASK_TOP_FRONT_LEFT or MASK_TOP_FRONT_RIGHT
        const val LAYOUT_7POINT1POINT4 =
            LAYOUT_7POINT1POINT2 or MASK_TOP_BACK_LEFT or MASK_TOP_BACK_RIGHT
        const val LAYOUT_13POINT0 = 0x01CB_D81C
        const val LAYOUT_9POINT1POINT4 =
            LAYOUT_7POINT1POINT4 or MASK_FRONT_WIDE_LEFT or MASK_FRONT_WIDE_RIGHT
        const val LAYOUT_9POINT1POINT6 =
            LAYOUT_9POINT1POINT4 or MASK_TOP_SIDE_LEFT or MASK_TOP_SIDE_RIGHT
        const val LAYOUT_22POINT2 = 0x03FF_FFFC

        // Media3 VorbisToAndroidChannelMapping for 7ch targets 6.1(side): [FL,FR,FC,LFE,BC,SL,SR].
        private val VORBIS_7CH_MAPPING = intArrayOf(0, 2, 1, 6, 5, 3, 4)

        // All 9 canonical symmetric L/R speaker bit pairs in Android AudioFormat.
        private val SYMMETRIC_PAIRS: Array<Pair<Int, Int>> = arrayOf(
            MASK_FRONT_LEFT to MASK_FRONT_RIGHT,
            MASK_BACK_LEFT to MASK_BACK_RIGHT,
            MASK_FRONT_LEFT_OF_CENTER to MASK_FRONT_RIGHT_OF_CENTER,
            MASK_SIDE_LEFT to MASK_SIDE_RIGHT,
            MASK_TOP_FRONT_LEFT to MASK_TOP_FRONT_RIGHT,
            MASK_TOP_BACK_LEFT to MASK_TOP_BACK_RIGHT,
            MASK_TOP_SIDE_LEFT to MASK_TOP_SIDE_RIGHT,
            MASK_BOTTOM_FRONT_LEFT to MASK_BOTTOM_FRONT_RIGHT,
            MASK_FRONT_WIDE_LEFT to MASK_FRONT_WIDE_RIGHT,
        )

        /**
         * Resolves a validated format into a physical-slot routing plan.
         * Callers should validate via [AudioFormatGate.validate] first.
         */
        fun resolve(
            channelCount: Int,
            channelMask: Int = SeparationAudioFormat.NO_CHANNEL_MASK,
            outputChannelMapping: IntArray? = null,
        ): ChannelPairPlan {
            require(channelCount in AudioFormatGate.MIN_CHANNEL_COUNT..AudioFormatGate.MAX_CHANNEL_COUNT) {
                "Unsupported channelCount: $channelCount"
            }
            require(outputChannelMapping == null || AudioFormatGate.isValidChannelMapping(channelCount, outputChannelMapping)) {
                "Invalid outputChannelMapping for channelCount=$channelCount"
            }

            fun toPhysical(logicalSlot: Int): Int =
                outputChannelMapping?.get(logicalSlot) ?: logicalSlot

            val effectiveMask = selectEffectiveMask(channelCount, channelMask, outputChannelMapping)
            if (effectiveMask == SeparationAudioFormat.NO_CHANNEL_MASK) {
                // Unrecognized discrete channel count without mask (e.g., unmasked 9/11/15ch):
                // treat every channel as an independent mono slot to avoid cross-track leakage.
                val monoPairs = List(channelCount) { logical ->
                    val phys = toPhysical(logical)
                    PairSpec(leftChannel = phys, rightChannel = phys, isMono = true)
                }
                return ChannelPairPlan(
                    channelCount = channelCount,
                    effectiveChannelMask = SeparationAudioFormat.NO_CHANNEL_MASK,
                    pairs = monoPairs,
                    bypassChannels = IntArray(0),
                )
            }

            // Map each set bit (LSB -> MSB) to its logical slot index 0 until channelCount.
            val bitToLogicalSlot = HashMap<Int, Int>(channelCount * 2)
            val orderedBits = IntArray(channelCount)
            var slot = 0
            var remaining = effectiveMask
            while (remaining != 0) {
                val lowestBit = remaining and -remaining
                bitToLogicalSlot[lowestBit] = slot
                orderedBits[slot] = lowestBit
                slot++
                remaining = remaining xor lowestBit
            }

            val consumed = BooleanArray(channelCount)
            val pairs = ArrayList<PairSpec>(channelCount)
            val bypass = ArrayList<Int>(2)

            // 1. Pair every symmetric L/R speaker pair that is present in full.
            for ((leftBit, rightBit) in SYMMETRIC_PAIRS) {
                val leftLogical = bitToLogicalSlot[leftBit]
                val rightLogical = bitToLogicalSlot[rightBit]
                if (leftLogical != null && rightLogical != null) {
                    consumed[leftLogical] = true
                    consumed[rightLogical] = true
                    pairs.add(
                        PairSpec(
                            leftChannel = toPhysical(leftLogical),
                            rightChannel = toPhysical(rightLogical),
                            isMono = false,
                        )
                    )
                }
            }

            // 2. Route LFE / LFE2 to delay-matched bypass; route remaining center/unpaired slots as mono.
            for (logical in 0 until channelCount) {
                if (consumed[logical]) continue
                val bit = orderedBits[logical]
                val phys = toPhysical(logical)
                if ((bit and LFE_BITS) != 0) {
                    bypass.add(phys)
                } else {
                    pairs.add(PairSpec(leftChannel = phys, rightChannel = phys, isMono = true))
                }
            }

            // Edge guard: if a contrived mask had only LFE bits (e.g., 1ch LFE-only WAV),
            // demote to mono inference so ChannelPairPlan always has >= 1 slot.
            if (pairs.isEmpty()) {
                val fallbackPairs = bypass.map { phys ->
                    PairSpec(leftChannel = phys, rightChannel = phys, isMono = true)
                }
                return ChannelPairPlan(
                    channelCount = channelCount,
                    effectiveChannelMask = effectiveMask,
                    pairs = fallbackPairs,
                    bypassChannels = IntArray(0),
                )
            }

            return ChannelPairPlan(
                channelCount = channelCount,
                effectiveChannelMask = effectiveMask,
                pairs = pairs,
                bypassChannels = bypass.toIntArray(),
            )
        }

        private fun selectEffectiveMask(
            channelCount: Int,
            channelMask: Int,
            outputChannelMapping: IntArray?,
        ): Int {
            if (isUsableChannelMask(channelCount, channelMask)) {
                return channelMask
            }
            // Empirically verified on S10/S25/Sony TV: Media3's 7ch Vorbis/Opus remap targets 6.1(side).
            if (channelCount == 7 && outputChannelMapping != null && outputChannelMapping.contentEquals(VORBIS_7CH_MAPPING)) {
                return LAYOUT_6POINT1_SIDE
            }
            return defaultMaskForChannelCount(channelCount)
        }

        internal fun isUsableChannelMask(channelCount: Int, channelMask: Int): Boolean {
            if (channelMask <= 0) return false
            if ((channelMask and ALL_SUPPORTED_MASK_BITS.inv()) != 0) return false
            return Integer.bitCount(channelMask) == channelCount
        }

        internal fun defaultMaskForChannelCount(channelCount: Int): Int = when (channelCount) {
            1 -> LAYOUT_MONO
            2 -> LAYOUT_STEREO
            3 -> LAYOUT_3POINT0
            4 -> LAYOUT_QUAD
            5 -> LAYOUT_5POINT0
            6 -> LAYOUT_5POINT1
            7 -> LAYOUT_6POINT1_BACK
            8 -> LAYOUT_7POINT1
            10 -> LAYOUT_5POINT1POINT4
            12 -> LAYOUT_7POINT1POINT4
            13 -> LAYOUT_13POINT0
            14 -> LAYOUT_9POINT1POINT4
            16 -> LAYOUT_9POINT1POINT6
            24 -> LAYOUT_22POINT2
            else -> SeparationAudioFormat.NO_CHANNEL_MASK
        }
    }
}