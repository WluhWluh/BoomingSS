package com.mardous.booming.playback.separation

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(UnstableApi::class)
class SeparationTrackSelectorAndFallbackTest {

    // -------------------------------------------------------------------------
    // SnoopedAudioFormatCache & FormatSnoopingTrackSelectionFactory
    // -------------------------------------------------------------------------

    @Test
    fun snoopedCacheEnforcesLruBoundOf64Entries() {
        val cache = SnoopedAudioFormatCache(maxEntries = 64)
        for (i in 0 until 64) {
            cache.put("period-$i", SnoopedAudioFormat("audio/flac", null, false))
        }
        assertEquals(64, cache.size())

        // Touch period-0 so it becomes most-recently-used; period-1 becomes the eldest entry.
        assertNotNull(cache.get("period-0"))

        // Insert 16 more periods (64..79): eldest entries 1..16 must be evicted while period-0 survives.
        for (i in 64 until 80) {
            cache.put("period-$i", SnoopedAudioFormat("audio/opus", 1, false))
        }
        assertEquals(64, cache.size())
        assertNotNull("recently accessed period-0 must survive LRU eviction", cache.get("period-0"))
        assertNull("eldest untouched period-1 must be evicted", cache.get("period-1"))
        assertNull("untouched period-16 must be evicted", cache.get("period-16"))
        assertNotNull("period-17 must still be retained", cache.get("period-17"))
        assertNotNull("newest period-79 must be retained", cache.get("period-79"))

        cache.clear()
        assertEquals(0, cache.size())
        assertNull(cache.get("period-79"))
        assertNull(cache.get(null))
    }

    @Test
    fun formatSnoopingFactoryCapturesOpusHeadIgnoresVideoAndDelegatesSelection() {
        val cache = SnoopedAudioFormatCache()
        val delegateCalls = AtomicInteger(0)
        val expectedReturn = arrayOf<ExoTrackSelection?>()
        val fakeDelegate = ExoTrackSelection.Factory { _, _, _, _ ->
            delegateCalls.incrementAndGet()
            expectedReturn
        }
        val factory = FormatSnoopingTrackSelectionFactory(cache = cache, delegate = fakeDelegate)

        val videoFormat = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).build()
        val opusFoaFormat = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_OPUS)
            .setChannelCount(4)
            .setInitializationData(listOf(makeOpusHead(channels = 4, mappingFamily = 2)))
            .build()

        // Video track must be ignored while Opus FOA Ambisonics (mapping_family = 2) is captured.
        assertFalse(factory.snoopAudioCandidate("uid-opus-foa", C.TRACK_TYPE_VIDEO, videoFormat))
        assertNull(cache.get("uid-opus-foa"))
        assertTrue(factory.snoopAudioCandidate("uid-opus-foa", C.TRACK_TYPE_AUDIO, opusFoaFormat))

        val snoopedFoa = cache.get("uid-opus-foa")
        assertNotNull(snoopedFoa)
        assertEquals(MimeTypes.AUDIO_OPUS, snoopedFoa!!.sampleMimeType)
        assertEquals(2, snoopedFoa.opusMappingFamily)
        assertTrue(snoopedFoa.isOpusAmbisonics)

        // Regular Opus 5.1 (mapping_family = 1) is snooped as non-Ambisonics.
        val opus51Format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_OPUS)
            .setChannelCount(6)
            .setInitializationData(listOf(makeOpusHead(channels = 6, mappingFamily = 1)))
            .build()
        assertTrue(factory.snoopAudioCandidate("uid-opus-51", C.TRACK_TYPE_AUDIO, opus51Format))
        val snooped51 = cache.get("uid-opus-51")
        assertNotNull(snooped51)
        assertEquals(1, snooped51!!.opusMappingFamily)
        assertFalse(snooped51.isOpusAmbisonics)

        // createTrackSelections forwards untouched to the delegate factory.
        val result = factory.createTrackSelections(
            emptyArray(),
            BandwidthMeter.NO_OP,
            MediaSource.MediaPeriodId("uid-delegate"),
            Timeline.EMPTY,
        )
        assertSame(expectedReturn, result)
        assertEquals(1, delegateCalls.get())
    }

    // -------------------------------------------------------------------------
    // PausedCapabilitiesRefillGate
    // -------------------------------------------------------------------------

    @Test
    fun pausedCapabilitiesRefillGateIsUnarmedByDefaultSingleShotAndExceptionSafe() {
        val gate = PausedCapabilitiesRefillGate()

        // Unarmed real BT/HDMI capability event must NEVER invalidate selections (flushes = 0).
        assertFalse(gate.isArmed)
        assertFalse(gate.consumeIfAudioRenderer(isAudioRenderer = true))

        var nonAudioConsumed = true
        var firstAudioConsumed = false
        var secondAudioConsumed = true

        gate.trigger {
            assertTrue(gate.isArmed)
            // Non-audio renderer must not steal the armed token.
            nonAudioConsumed = gate.consumeIfAudioRenderer(isAudioRenderer = false)
            assertTrue(gate.isArmed)
            // Audio renderer consumes exactly once.
            firstAudioConsumed = gate.consumeIfAudioRenderer(isAudioRenderer = true)
            secondAudioConsumed = gate.consumeIfAudioRenderer(isAudioRenderer = true)
        }

        assertFalse(nonAudioConsumed)
        assertTrue(firstAudioConsumed)
        assertFalse(secondAudioConsumed)
        assertFalse(gate.isArmed)

        // Even if the listener callback throws, `finally` must always disarm the gate.
        val caught = runCatching {
            gate.trigger {
                assertTrue(gate.isArmed)
                throw IllegalStateException("Simulated listener error")
            }
        }
        assertTrue(caught.isFailure)
        assertFalse(gate.isArmed)
        assertFalse(gate.consumeIfAudioRenderer(isAudioRenderer = true))
    }

    // -------------------------------------------------------------------------
    // DefaultPassthroughFallbackProbe
    // -------------------------------------------------------------------------

    @Test
    fun passthroughFallbackProbeMatchesMobileAndAndroidTvDecoderMatrix() {
        val ffmpegMimes = setOf(
            MimeTypes.AUDIO_AC3,
            MimeTypes.AUDIO_E_AC3,
            MimeTypes.AUDIO_DTS,
            MimeTypes.AUDIO_DTS_HD,
            MimeTypes.AUDIO_TRUEHD,
        )
        val mobileMediaCodecMimes = setOf(MimeTypes.AUDIO_AC4)

        val mobileProbe = DefaultPassthroughFallbackProbe(
            ffmpegSupports = { it in ffmpegMimes },
            mediaCodecHasPcmDecoder = { it in mobileMediaCodecMimes },
        )

        // PCM raw is always locally playable; null/blank must never block passthrough.
        assertTrue(mobileProbe.hasLocalPcmDecoder(MimeTypes.AUDIO_RAW))
        assertFalse(mobileProbe.hasLocalPcmDecoder(null))
        assertFalse(mobileProbe.hasLocalPcmDecoder("   "))

        // FFmpeg-backed compressed formats -> intercept passthrough and decode to PCM for separation.
        assertTrue(mobileProbe.hasLocalPcmDecoder(MimeTypes.AUDIO_AC3))
        assertTrue(mobileProbe.hasLocalPcmDecoder(MimeTypes.AUDIO_E_AC3))
        assertTrue(mobileProbe.hasLocalPcmDecoder(MimeTypes.AUDIO_E_AC3_JOC)) // falls back to base E-AC-3
        assertTrue(mobileProbe.hasLocalPcmDecoder(MimeTypes.AUDIO_DTS))
        assertTrue(mobileProbe.hasLocalPcmDecoder(MimeTypes.AUDIO_DTS_HD))
        assertTrue(mobileProbe.hasLocalPcmDecoder(MimeTypes.AUDIO_TRUEHD))

        // Mobile AC-4 has c2.dolby.ac4 PCM decoder -> intercept and separate.
        assertTrue(mobileProbe.hasLocalPcmDecoder(MimeTypes.AUDIO_AC4))

        // Sony Android TV without AC-4 / DTS-UHD / DTS Express PCM decoders -> preserve passthrough!
        val tvProbe = DefaultPassthroughFallbackProbe(
            ffmpegSupports = { it in ffmpegMimes },
            mediaCodecHasPcmDecoder = { false },
        )
        assertFalse(tvProbe.hasLocalPcmDecoder(MimeTypes.AUDIO_AC4))
        assertFalse(tvProbe.hasLocalPcmDecoder(MimeTypes.AUDIO_DTS_UHD_P2))
        assertFalse(tvProbe.hasLocalPcmDecoder(MimeTypes.AUDIO_DTS_EXPRESS))
        assertFalse(tvProbe.hasLocalPcmDecoder("audio/vnd.dts.hd;profile=lbr"))
    }

    @Test
    fun passthroughFallbackProbeCachesNormalizedMimeAndSurvivesNativeErrors() {
        val ffmpegCalls = AtomicInteger(0)
        val mediaCodecCalls = AtomicInteger(0)

        val cachedProbe = DefaultPassthroughFallbackProbe(
            ffmpegSupports = { mime ->
                ffmpegCalls.incrementAndGet()
                mime == MimeTypes.AUDIO_AC3
            },
            mediaCodecHasPcmDecoder = {
                mediaCodecCalls.incrementAndGet()
                false
            },
        )

        assertTrue(cachedProbe.hasLocalPcmDecoder("audio/ac3"))
        assertTrue(cachedProbe.hasLocalPcmDecoder("AUDIO/AC3"))
        assertEquals(1, ffmpegCalls.get())
        assertEquals(0, mediaCodecCalls.get())

        // UnsatisfiedLinkError (Throwable) or DecoderQueryException must safely yield false.
        val brokenProbe = DefaultPassthroughFallbackProbe(
            ffmpegSupports = { throw UnsatisfiedLinkError("libffmpegJNI missing on JVM") },
            mediaCodecHasPcmDecoder = { throw RuntimeException("MediaCodecList unavailable") },
        )
        assertFalse(brokenProbe.hasLocalPcmDecoder(MimeTypes.AUDIO_AC4))
    }

    private fun makeOpusHead(channels: Int, mappingFamily: Int): ByteArray {
        val header = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(header)
        header[8] = 1
        header[9] = channels.toByte()
        header[18] = mappingFamily.toByte()
        return header
    }
}