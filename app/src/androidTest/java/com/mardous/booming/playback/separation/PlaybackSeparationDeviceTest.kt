package com.mardous.booming.playback.separation

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.HandlerThread
import android.os.Process
import android.os.StrictMode
import android.os.SystemClock
import android.os.strictmode.Violation
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.HashMatchStatus
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.SeparationPlaybackEvent
import com.mardous.booming.core.model.separation.SeparationSessionPhase
import com.mardous.booming.core.model.separation.SeparationUnsupportedReason
import com.mardous.booming.core.model.separation.UnsupportedNoticeTrigger
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import com.mardous.booming.playback.processor.BalanceAudioProcessor
import com.mardous.booming.playback.processor.ReplayGainAudioProcessor
import com.mardous.booming.playback.renderer.AlacWorkaroundCodecSelector
import com.mardous.booming.playback.renderer.BoomingMusicRenderersFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * End-to-end on-device playback separation verification running real Media3 [ExoPlayer],
 * [SeparationTrackSelector], [BoomingMusicRenderersFactory], [PlaybackSeparationCoordinator],
 * [SourceSeparationAudioSink], and the real pinned FP16 TFLite model.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class PlaybackSeparationDeviceTest {
    private class ObservingInnerSink(
        delegate: AudioSink,
    ) : ForwardingAudioSink(delegate) {
        val hardwareUnderrunCount = AtomicInteger(0)
        val steadyStateUnderrunCount = AtomicInteger(0)
        val flushCount = AtomicInteger(0)
        val writtenBytes = AtomicLong(0L)
        val firstFlushSinceMarkMs = AtomicLong(-1L)
        val configuredEncodings = CopyOnWriteArrayList<Int>()
        val configuredChannels = CopyOnWriteArrayList<Int>()

        @Volatile
        var lastAudioSessionId: Int = C.AUDIO_SESSION_ID_UNSET

        @Volatile
        private var lastAudioTrackInitMs: Long = 0L

        @Volatile
        private var upstreamListener: AudioSink.Listener? = null

        fun markFlushWindow() {
            firstFlushSinceMarkMs.set(-1L)
        }

        fun fireUnarmedCapabilitiesChanged() {
            upstreamListener?.onAudioCapabilitiesChanged()
        }

        override fun setListener(listener: AudioSink.Listener) {
            upstreamListener = listener
            super.setListener(object : AudioSink.Listener {
                override fun onPositionDiscontinuity() {
                    listener.onPositionDiscontinuity()
                }

                override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) {
                    listener.onPositionAdvancing(playoutStartSystemTimeMs)
                }

                override fun onUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                    val count = hardwareUnderrunCount.incrementAndGet()
                    val sinceTrackInitMs = SystemClock.elapsedRealtime() - lastAudioTrackInitMs
                    if (lastAudioTrackInitMs == 0L || sinceTrackInitMs > 150L) {
                        steadyStateUnderrunCount.incrementAndGet()
                    }
                    Log.w(
                        TAG,
                        "HARDWARE onUnderrun #$count: bufferSize=$bufferSize bufferSizeMs=$bufferSizeMs " +
                            "elapsed=$elapsedSinceLastFeedMs sinceTrackInitMs=$sinceTrackInitMs",
                    )
                    listener.onUnderrun(bufferSize, bufferSizeMs, elapsedSinceLastFeedMs)
                }

                override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) {
                    listener.onSkipSilenceEnabledChanged(skipSilenceEnabled)
                }

                override fun onOffloadBufferEmptying() {
                    listener.onOffloadBufferEmptying()
                }

                override fun onOffloadBufferFull() {
                    listener.onOffloadBufferFull()
                }

                override fun onAudioSinkError(audioSinkError: Exception) {
                    Log.e(TAG, "AudioSink error", audioSinkError)
                    listener.onAudioSinkError(audioSinkError)
                }

                override fun onAudioCapabilitiesChanged() {
                    listener.onAudioCapabilitiesChanged()
                }

                override fun onAudioTrackInitialized(audioTrackConfig: AudioSink.AudioTrackConfig) {
                    lastAudioTrackInitMs = SystemClock.elapsedRealtime()
                    listener.onAudioTrackInitialized(audioTrackConfig)
                }

                override fun onAudioTrackReleased(audioTrackConfig: AudioSink.AudioTrackConfig) {
                    listener.onAudioTrackReleased(audioTrackConfig)
                }

                override fun onSilenceSkipped() {
                    listener.onSilenceSkipped()
                }

                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    lastAudioSessionId = audioSessionId
                    listener.onAudioSessionIdChanged(audioSessionId)
                }
            })
        }

        override fun setAudioSessionId(audioSessionId: Int) {
            lastAudioSessionId = audioSessionId
            super.setAudioSessionId(audioSessionId)
        }

        override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
            configuredEncodings.add(audioSinkConfig.format.pcmEncoding)
            configuredChannels.add(audioSinkConfig.format.channelCount)
            super.configure(audioSinkConfig)
        }

        override fun flush() {
            flushCount.incrementAndGet()
            firstFlushSinceMarkMs.compareAndSet(-1L, SystemClock.elapsedRealtime())
            super.flush()
        }

        override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int,
        ): Boolean {
            val before = buffer.remaining()
            val accepted = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            val consumed = before - buffer.remaining()
            if (consumed > 0) {
                writtenBytes.addAndGet(consumed.toLong())
            }
            return accepted
        }
    }

    private class ObservingHooksWrapper(
        private val delegate: PlaybackSeparationCoordinator,
    ) : SourceSeparationPlaybackHooks by delegate {
        val observingInnerRef = AtomicReference<ObservingInnerSink?>(null)

        override fun wrapAudioSink(delegate: AudioSink): AudioSink {
            val spy = ObservingInnerSink(delegate)
            observingInnerRef.set(spy)
            return this.delegate.wrapAudioSink(spy)
        }
    }

    private class DevicePlaybackHarness(
        val context: Context,
        val abi: String,
        val routeSummary: String,
        val coordinator: PlaybackSeparationCoordinator,
        val observingInner: ObservingInnerSink,
        val player: ExoPlayer,
        private val playerThread: HandlerThread,
        private val scope: CoroutineScope,
        val events: CopyOnWriteArrayList<SeparationPlaybackEvent>,
        val phaseHistory: CopyOnWriteArrayList<SeparationSessionPhase>,
        val mediaItemTransitions: CopyOnWriteArrayList<String>,
        val flushesAtTransition: ConcurrentHashMap<String, Int>,
    ) {
        suspend fun release() {
            scope.cancel()
            withContext(Dispatchers.Main) {
                player.release()
                coordinator.release()
            }
            playerThread.quitSafely()
            playerThread.join(2_000L)
        }
    }

    // -------------------------------------------------------------------------
    // Test 1: Cold/Hot start, rapid seeks, mid-playback ABSORB_LEAD, 1.5x speed
    // -------------------------------------------------------------------------

    @Test
    fun coldAndHotStartSeekAndMidPlaybackEnableZeroUnderrun() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val clipFile = withContext(Dispatchers.IO) {
            ensureSynthesizedPcm16Wav(
                context = context,
                fileName = "stereo_16b_44k_26s.wav",
                sampleRateHz = 44_100,
                channelCount = 2,
                durationSec = 26,
            )
        }
        val h = createHarness(context, enableFloatOutput = false)
        try {
            val mediaItem = MediaItem.fromUri(Uri.fromFile(clipFile))

            // 1. Cold start: enable separation before starting playback (LOADING/PREFILLING -> RUNNING_WET).
            withContext(Dispatchers.Main) {
                h.coordinator.restoreSavedBlend(0.0f)
                h.coordinator.setEnabled(true)
                h.player.setMediaItem(mediaItem)
                h.player.prepare()
                h.player.play()
            }
            val coldStartMs = measureUntilMs("cold start RUNNING_WET", timeoutMs = 8_000L) {
                h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.RUNNING_WET
            }
            delay(1_200L)

            // 2. Hot rapid continuous seeks (5x) with separation already warm.
            val seekTargetsMs = listOf(5_000L, 12_000L, 2_000L, 16_000L, 8_000L)
            for (targetMs in seekTargetsMs) {
                withContext(Dispatchers.Main) { h.player.seekTo(targetMs) }
                delay(220L)
            }
            awaitCondition("hot post-seek RUNNING_WET", timeoutMs = 4_000L) {
                h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.RUNNING_WET
            }
            val posAfterSeeks = withContext(Dispatchers.Main) { h.player.currentPosition }
            assertTrue(
                "Position must advance cleanly from last seek 8000 ms, got $posAfterSeeks ms",
                posAfterSeeks in 7_800L..12_500L,
            )

            // 3. 1.5x speed calibrated throttling + live slider sweep (0.0 -> 0.5 -> 1.0).
            withContext(Dispatchers.Main) {
                h.player.playbackParameters = PlaybackParameters(1.5f)
            }
            delay(1_000L)
            withContext(Dispatchers.Main) { h.coordinator.previewBlend(0.5f) }
            delay(600L)
            withContext(Dispatchers.Main) { h.coordinator.commitBlend(1.0f) }
            delay(1_200L)
            withContext(Dispatchers.Main) {
                h.player.playbackParameters = PlaybackParameters(1.0f)
            }

            // 4. Mid-playback enable from BYPASS (ABSORB_LEAD): must NOT flush inner AudioTrack!
            withContext(Dispatchers.Main) {
                h.coordinator.forceDisableNow()
            }
            awaitCondition("force disable reaches IDLE", timeoutMs = 3_000L) {
                h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.IDLE
            }
            delay(1_000L)
            val flushesBeforeMidEnable = h.observingInner.flushCount.get()
            withContext(Dispatchers.Main) {
                h.coordinator.setEnabled(true)
            }
            val midEnableMs = measureUntilMs(
                description = "mid-playback ABSORB_LEAD -> RUNNING_WET",
                timeoutMs = 6_000L,
                onTimeoutDetail = {
                    val playerInfo = withContext(Dispatchers.Main) {
                        "pState=${h.player.playbackState} pwr=${h.player.playWhenReady} pos=${h.player.currentPosition} err=${h.player.playerError}"
                    }
                    "snap=${h.coordinator.snapshot.value} tel=${h.coordinator.diagnosticTelemetry()} " +
                        "events=${h.events} flushes=${h.observingInner.flushCount.get()} " +
                        "phases=${h.phaseHistory.takeLast(8)} $playerInfo"
                },
            ) {
                h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.RUNNING_WET
            }
            delay(1_000L)
            val flushesAfterMidEnable = h.observingInner.flushCount.get()
            assertEquals(
                "Mid-playback enable must absorb lead without flushing inner AudioTrack",
                flushesBeforeMidEnable,
                flushesAfterMidEnable,
            )

            val underruns = h.observingInner.hardwareUnderrunCount.get()
            Log.i(
                TAG,
                "[${h.abi} | ${h.routeSummary}] Test1 PASS: coldMs=$coldStartMs midEnableMs=$midEnableMs " +
                    "posAfterSeeks=${posAfterSeeks}ms underruns=$underruns events=${h.events}",
            )
            assertEquals("Expected zero hardware underruns across 1.0x/1.5x/seeks/mid-enable", 0, underruns)
            assertTrue("Expected zero fault events, got ${h.events}", h.events.isEmpty())
        } finally {
            h.release()
        }
    }

    // -------------------------------------------------------------------------
    // Test 2: Paused zero-offset refill (3 flushes, 0 ms drift, no 1000 ms trap)
    // -------------------------------------------------------------------------

    @Test
    fun pausedZeroOffsetRefillAndUnarmedCapabilitiesNoOp() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val clipFile = withContext(Dispatchers.IO) {
            ensureSynthesizedPcm16Wav(
                context = context,
                fileName = "stereo_16b_44k_26s.wav",
                sampleRateHz = 44_100,
                channelCount = 2,
                durationSec = 26,
            )
        }
        val h = createHarness(context, enableFloatOutput = false)
        try {
            withContext(Dispatchers.Main) {
                h.player.setMediaItem(MediaItem.fromUri(Uri.fromFile(clipFile)))
                h.player.prepare()
                h.player.play()
            }
            delay(1_500L)

            // Pause while playing dry audio in BYPASS.
            withContext(Dispatchers.Main) { h.player.pause() }
            delay(350L)
            awaitCondition("paused refill eligibility must be true", timeoutMs = 2_000L) {
                h.coordinator.isPausedRefillEligibleSnapshot()
            }

            // 1. Unarmed real onAudioCapabilitiesChanged must produce ZERO flushes.
            val flushesBeforeUnarmed = h.observingInner.flushCount.get()
            h.observingInner.fireUnarmedCapabilitiesChanged()
            delay(350L)
            assertEquals(
                "Unarmed capabilities event must not flush AudioSink",
                flushesBeforeUnarmed,
                h.observingInner.flushCount.get(),
            )

            // 2. Armed paused enable -> 3 consecutive flushes, drift == 0 ms, continuous audioSessionId, fast refill.
            val posBefore = withContext(Dispatchers.Main) { h.player.currentPosition }
            val sessionBefore = h.observingInner.lastAudioSessionId
            val flushesBeforeRefill = h.observingInner.flushCount.get()
            h.observingInner.markFlushWindow()
            val underrunsBeforeRefill = h.observingInner.hardwareUnderrunCount.get()

            withContext(Dispatchers.Main) {
                h.coordinator.restoreSavedBlend(0.0f)
                h.coordinator.setEnabled(true)
            }
            awaitCondition("paused zero-offset refill reaches RUNNING_WET", timeoutMs = 8_000L) {
                h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.RUNNING_WET
            }
            val refillDoneMs = SystemClock.elapsedRealtime()
            val firstFlushMs = h.observingInner.firstFlushSinceMarkMs.get()
            val refillElapsedMs = if (firstFlushMs > 0L) (refillDoneMs - firstFlushMs) else -1L

            // Confirm Media3 also returns cleanly to STATE_READY after hasPendingData() releases.
            awaitCondition("player returns to STATE_READY after paused wet refill", timeoutMs = 2_000L) {
                withContext(Dispatchers.Main) { h.player.playbackState == Player.STATE_READY }
            }
            val posAfter = withContext(Dispatchers.Main) { h.player.currentPosition }
            val sessionAfter = h.observingInner.lastAudioSessionId
            val flushesDelta = h.observingInner.flushCount.get() - flushesBeforeRefill
            val driftMs = abs(posAfter - posBefore)

            // 3. Resume playback immediately from refilled wet buffer -> zero underruns.
            withContext(Dispatchers.Main) { h.player.play() }
            delay(1_500L)
            val underruns = h.observingInner.hardwareUnderrunCount.get() - underrunsBeforeRefill

            Log.i(
                TAG,
                "[${h.abi} | ${h.routeSummary}] Test2 PASS: flushesDelta=$flushesDelta pos=${posBefore}->${posAfter}ms " +
                    "drift=${driftMs}ms session=${sessionBefore}->${sessionAfter} refillMs=$refillElapsedMs underruns=$underruns",
            )
            assertEquals("Single paused zero-offset refill fires 3 consecutive flushes", 3, flushesDelta)
            assertEquals("Paused zero-offset refill must have 0 ms position drift", 0L, driftMs)
            assertEquals("audioSessionId must stay continuous across paused refill", sessionBefore, sessionAfter)
            assertTrue(
                "Paused wet refill took ${refillElapsedMs}ms (must stay well below 1000 ms sleep trap)",
                refillElapsedMs in 0L..750L,
            )
            assertEquals("Zero hardware underruns on paused refill + resume", 0, underruns)
        } finally {
            h.release()
        }
    }

    // -------------------------------------------------------------------------
    // Test 3: Manual disable 15 s GRACE_UNITY rapid toggle + real 15 s release
    // -------------------------------------------------------------------------

    @Test
    fun graceUnityRapidToggleAndReal15sExpiryReleasesOffload() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val clipFile = withContext(Dispatchers.IO) {
            ensureSynthesizedPcm16Wav(
                context = context,
                fileName = "stereo_16b_44k_26s.wav",
                sampleRateHz = 44_100,
                channelCount = 2,
                durationSec = 26,
            )
        }
        val h = createHarness(context, enableFloatOutput = false)
        try {
            withContext(Dispatchers.Main) {
                h.player.repeatMode = Player.REPEAT_MODE_ONE
                h.coordinator.restoreSavedBlend(0.0f)
                h.coordinator.setEnabled(true)
                h.player.setMediaItem(MediaItem.fromUri(Uri.fromFile(clipFile)))
                h.player.prepare()
                h.player.play()
            }
            awaitCondition("initial RUNNING_WET", timeoutMs = 8_000L) {
                h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.RUNNING_WET
            }
            delay(800L)

            // 1. Rapid A/B toggling within the 15 s grace window stays hot and responsive.
            repeat(3) {
                withContext(Dispatchers.Main) { h.coordinator.setEnabled(false) }
                awaitCondition("enter GRACE_UNITY", timeoutMs = 2_000L) {
                    h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.GRACE_UNITY
                }
                assertFalse(h.coordinator.snapshot.value.userEnabled)
                assertTrue("Offload stays blocked during GRACE_UNITY", h.coordinator.isAudioOffloadBlocked.value)
                delay(350L)

                withContext(Dispatchers.Main) { h.coordinator.setEnabled(true) }
                awaitCondition("instant reopen from GRACE_UNITY", timeoutMs = 1_000L) {
                    h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.RUNNING_WET
                }
                assertTrue(h.coordinator.snapshot.value.userEnabled)
                delay(350L)
            }

            // 2. Disable and wait for the real 15 s grace timer to expire naturally.
            val disableElapsedMs = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main) { h.coordinator.setEnabled(false) }
            awaitCondition("enter GRACE_UNITY before 15 s expiry", timeoutMs = 2_000L) {
                h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.GRACE_UNITY
            }
            // Confirm still in GRACE_UNITY around t = 12 s (did not release early).
            delay(12_000L)
            assertEquals(SeparationSessionPhase.GRACE_UNITY, h.coordinator.snapshot.value.sessionPhase)
            assertTrue(h.coordinator.isAudioOffloadBlocked.value)

            // Wait for 15 s expiry -> transitions seamlessly to IDLE and unblocks AudioOffload.
            awaitCondition("15 s grace expiry releases offload into IDLE", timeoutMs = 6_000L) {
                h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.IDLE &&
                    !h.coordinator.isAudioOffloadBlocked.value
            }
            val actualGraceMs = SystemClock.elapsedRealtime() - disableElapsedMs
            delay(600L)

            val underruns = h.observingInner.hardwareUnderrunCount.get()
            Log.i(
                TAG,
                "[${h.abi} | ${h.routeSummary}] Test3 PASS: actualGraceMs=${actualGraceMs}ms underruns=$underruns",
            )
            assertTrue("Expected real grace window ~15 s, got ${actualGraceMs}ms", actualGraceMs in 14_500L..18_000L)
            assertEquals("Zero hardware underruns across rapid toggle and 15 s grace expiry", 0, underruns)
        } finally {
            h.release()
        }
    }

    // -------------------------------------------------------------------------
    // Test 4: Gapless FLAC/MP3/5.1/Opus-FOA auto-recovery + audioFloatOutput
    // -------------------------------------------------------------------------

    @Test
    fun gaplessSameFormatCrossFormatOpusAmbisonicsAndFloatOutput() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val crossRateWav = withContext(Dispatchers.IO) {
            ensureSynthesizedPcm16Wav(
                context = context,
                fileName = "stereo_16b_48k_4s.wav",
                sampleRateHz = 48_000,
                channelCount = 2,
                durationSec = 4,
            )
        }
        val floatWav = withContext(Dispatchers.IO) {
            ensureSynthesizedFloat32Wav(
                context = context,
                fileName = "stereo_f32_48k_8s.wav",
                sampleRateHz = 48_000,
                channelCount = 2,
                durationSec = 8,
            )
        }

        // Part A: Full gapless playlist covering FLAC->FLAC->MP3->MP3->48k cross-rate->Opus FOA->FLAC recovery.
        val probeDir = File(context.cacheDir, "stage4_probe")
        val mediaItems = listOf(
            "0_flac_a" to File(probeDir, "gap_a_44k_2ch.flac"),
            "1_flac_b" to File(probeDir, "gap_b_44k_2ch.flac"),
            "2_mp3_a" to File(probeDir, "gap_a_44k_2ch.mp3"),
            "3_mp3_b" to File(probeDir, "gap_b_44k_2ch.mp3"),
            "4_wav_48k" to crossRateWav,
            "5_opus_foa" to File(probeDir, "opus_foa_4ch.ogg"),
            "6_flac_recover" to File(probeDir, "gap_a_44k_2ch.flac"),
        ).map { (id, file) ->
            assertTrue(
                "Missing staged encoded audio clip: ${file.absolutePath} (stage via ffmpeg + adb push)",
                file.isFile && file.length() > 0L,
            )
            MediaItem.Builder().setMediaId(id).setUri(Uri.fromFile(file)).build()
        }

        val h = createHarness(context, enableFloatOutput = false)
        try {
            withContext(Dispatchers.Main) {
                h.coordinator.restoreSavedBlend(0.25f)
                h.coordinator.setEnabled(true)
                h.player.setMediaItems(mediaItems)
                h.player.prepare()
                h.player.play()
            }
            awaitCondition(
                description = "gapless track 0 RUNNING_WET",
                timeoutMs = 8_000L,
                onTimeoutDetail = {
                    "phase=${h.coordinator.snapshot.value.sessionPhase} " +
                        "events=${h.events} telemetry=${h.coordinator.diagnosticTelemetry()}"
                },
            ) {
                h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.RUNNING_WET
            }
            val flushesAfterTrack0 = h.observingInner.flushCount.get()
            val hasPlatformFlacDecoder = MediaCodecUtil.getDecoderInfos(
                MimeTypes.AUDIO_FLAC,
                /* secure = */ false,
                /* tunneling = */ false,
            ).isNotEmpty()

            // Wait for same-format segment (0_flac_a -> 1_flac_b -> 2_mp3_a -> 3_mp3_b) to reach 3_mp3_b.
            awaitCondition("gapless reaches 3_mp3_b", timeoutMs = 20_000L) {
                h.mediaItemTransitions.contains("3_mp3_b")
            }
            val flushesAtFlacB = checkNotNull(h.flushesAtTransition["1_flac_b"]) {
                "Missing transition flush snapshot for 1_flac_b"
            }
            val flushesAtMp3A = checkNotNull(h.flushesAtTransition["2_mp3_a"]) {
                "Missing transition flush snapshot for 2_mp3_a"
            }
            val flushesAtMp3B = checkNotNull(h.flushesAtTransition["3_mp3_b"]) {
                "Missing transition flush snapshot for 3_mp3_b"
            }
            assertEquals(
                "Same-renderer FLAC->FLAC gapless must keep zero inner flushes",
                flushesAfterTrack0,
                flushesAtFlacB,
            )
            if (hasPlatformFlacDecoder) {
                assertEquals(
                    "Same-renderer FLAC->MP3 gapless must keep zero inner flushes",
                    flushesAfterTrack0,
                    flushesAtMp3A,
                )
            } else {
                // Without a platform MediaCodec FLAC decoder (API 26), ExoPlayer hands off from
                // FfmpegAudioRenderer (FLAC) to MediaCodecAudioRenderer (MP3), allowing one reset flush.
                assertTrue(
                    "Cross-renderer FLAC->MP3 handoff may perform at most one inner flush " +
                        "(before=$flushesAfterTrack0, atMp3A=$flushesAtMp3A)",
                    flushesAtMp3A <= flushesAfterTrack0 + 1,
                )
            }
            assertEquals(
                "Same-renderer MP3->MP3 gapless must keep zero inner flushes",
                flushesAtMp3A,
                flushesAtMp3B,
            )

            // Wait for Opus FOA Ambisonics (5_opus_foa) to enter BYPASS_UNSUPPORTED, then auto-recover on 6_flac_recover.
            var sawOpusBypass = false
            awaitCondition("gapless playlist completes through 6_flac_recover", timeoutMs = 30_000L) {
                val snap = h.coordinator.snapshot.value
                if (snap.sessionPhase == SeparationSessionPhase.BYPASS_UNSUPPORTED &&
                    snap.unsupportedReason == SeparationUnsupportedReason.OPUS_AMBISONICS
                ) {
                    sawOpusBypass = true
                }
                h.mediaItemTransitions.contains("6_flac_recover") &&
                    snap.sessionPhase == SeparationSessionPhase.RUNNING_WET
            }
            delay(800L)

            val opusBypassEvents = h.events
                .filterIsInstance<SeparationPlaybackEvent.UnsupportedTrackBypassed>()
                .filter {
                    it.reason == SeparationUnsupportedReason.OPUS_AMBISONICS &&
                        it.trigger == UnsupportedNoticeTrigger.TRACK_CHANGED_TO_UNSUPPORTED
                }
            val gaplessUnderruns = h.observingInner.hardwareUnderrunCount.get()
            Log.i(
                TAG,
                "[${h.abi} | ${h.routeSummary}] Test4A PASS: transitions=${h.mediaItemTransitions} " +
                    "sawOpusBypass=$sawOpusBypass opusEvents=${opusBypassEvents.size} underruns=$gaplessUnderruns",
            )
            assertTrue("Must detect Opus FOA Ambisonics as BYPASS_UNSUPPORTED", sawOpusBypass || opusBypassEvents.isNotEmpty())
            assertTrue("Must emit TRACK_CHANGED_TO_UNSUPPORTED for Opus FOA", opusBypassEvents.isNotEmpty())
            assertTrue("Switch must stay ON after auto-recovery", h.coordinator.snapshot.value.userEnabled)
            val isLegacyEmulator = Build.VERSION.SDK_INT < Build.VERSION_CODES.P &&
                (Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish") || Build.FINGERPRINT.startsWith("generic"))
            if (isLegacyEmulator) {
                assertEquals(
                    "Zero steady-state hardware underruns across full gapless playlist on API 26 emulator",
                    0,
                    h.observingInner.steadyStateUnderrunCount.get(),
                )
            } else {
                assertEquals("Zero hardware underruns across full gapless playlist", 0, gaplessUnderruns)
            }
        } finally {
            h.release()
        }

        // Part B: audioFloatOutput = true Hi-Res 32-bit float PCM pass through SourceSeparationAudioSink.
        val hFloat = createHarness(context, enableFloatOutput = true)
        try {
            withContext(Dispatchers.Main) {
                hFloat.coordinator.restoreSavedBlend(0.0f)
                hFloat.coordinator.setEnabled(true)
                hFloat.player.setMediaItem(MediaItem.fromUri(Uri.fromFile(floatWav)))
                hFloat.player.prepare()
                hFloat.player.play()
            }
            awaitCondition("audioFloatOutput RUNNING_WET", timeoutMs = 8_000L) {
                hFloat.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.RUNNING_WET
            }
            delay(2_500L)
            val floatUnderruns = hFloat.observingInner.hardwareUnderrunCount.get()
            Log.i(
                TAG,
                "[${hFloat.abi} | ${hFloat.routeSummary}] Test4B PASS: encodings=${hFloat.observingInner.configuredEncodings} " +
                    "underruns=$floatUnderruns writtenBytes=${hFloat.observingInner.writtenBytes.get()}",
            )
            assertTrue(
                "Expected C.ENCODING_PCM_FLOAT (${C.ENCODING_PCM_FLOAT}) configured on sink, got ${hFloat.observingInner.configuredEncodings}",
                C.ENCODING_PCM_FLOAT in hFloat.observingInner.configuredEncodings,
            )
            assertEquals("Zero hardware underruns with audioFloatOutput=true", 0, floatUnderruns)
        } finally {
            hFloat.release()
        }
    }

    // -------------------------------------------------------------------------
    // Test 5: 7.1 (8ch) live separation or K=5 overload protection + StrictMode guard
    // -------------------------------------------------------------------------

    @Test
    fun surround71OverloadProtectionAndStrictModeZeroViolations() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wav71 = withContext(Dispatchers.IO) {
            ensureSynthesizedPcm16Wav(
                context = context,
                fileName = "surround71_16b_48k_10s.wav",
                sampleRateHz = 48_000,
                channelCount = 8,
                durationSec = 10,
            )
        }

        // Ensure model is already present on IO thread BEFORE arming StrictMode on main thread.
        ensureModelReady()

        val strictExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "StrictMode-Listener").apply { isDaemon = true }
        }
        val separationThreadViolations = CopyOnWriteArrayList<String>()
        val separationVmViolations = CopyOnWriteArrayList<String>()

        var prevThreadPolicy: StrictMode.ThreadPolicy? = null
        var prevVmPolicy: StrictMode.VmPolicy? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            withContext(Dispatchers.Main) {
                prevThreadPolicy = StrictMode.getThreadPolicy()
                prevVmPolicy = StrictMode.getVmPolicy()
                StrictMode.setThreadPolicy(
                    StrictMode.ThreadPolicy.Builder()
                        .detectDiskReads()
                        .detectDiskWrites()
                        .detectNetwork()
                        .penaltyLog()
                        .penaltyListener(strictExecutor) { violation ->
                            recordViolationIfSeparationOwned("THREAD", violation, separationThreadViolations)
                        }
                        .build(),
                )
                StrictMode.setVmPolicy(
                    StrictMode.VmPolicy.Builder()
                        .detectLeakedClosableObjects()
                        .penaltyLog()
                        .penaltyListener(strictExecutor) { violation ->
                            recordViolationIfSeparationOwned("VM", violation, separationVmViolations)
                        }
                        .build(),
                )
            }
        }

        val h = createHarness(context, enableFloatOutput = false, skipSetupIo = true)
        try {
            withContext(Dispatchers.Main) {
                h.coordinator.restoreSavedBlend(0.0f)
                h.coordinator.setEnabled(true)
                h.player.setMediaItem(MediaItem.fromUri(Uri.fromFile(wav71)))
                h.player.prepare()
                h.player.play()
            }

            awaitCondition("7.1 enters RUNNING_WET or triggers OverloadAutoDisabled", timeoutMs = 12_000L) {
                h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.RUNNING_WET ||
                    h.events.any { it is SeparationPlaybackEvent.OverloadAutoDisabled }
            }

            if (h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.RUNNING_WET &&
                h.events.none { it is SeparationPlaybackEvent.OverloadAutoDisabled }
            ) {
                // Observe 3 s of live 7.1 playback: fast devices sustain RUNNING_WET with zero underruns,
                // while slower devices cleanly trigger K=5 overload auto-disable.
                val observeUntil = SystemClock.elapsedRealtime() + 3_000L
                while (SystemClock.elapsedRealtime() < observeUntil &&
                    h.events.none { it is SeparationPlaybackEvent.OverloadAutoDisabled }
                ) {
                    delay(100L)
                }
            }

            val overloadEvent = h.events.filterIsInstance<SeparationPlaybackEvent.OverloadAutoDisabled>().firstOrNull()
            if (overloadEvent != null) {
                awaitCondition("post-overload cleanly drains to IDLE", timeoutMs = 4_000L) {
                    h.coordinator.snapshot.value.sessionPhase == SeparationSessionPhase.IDLE &&
                        !h.coordinator.snapshot.value.userEnabled &&
                        !h.coordinator.isAudioOffloadBlocked.value
                }
                delay(800L)
                val posStillAdvancing = withContext(Dispatchers.Main) { h.player.currentPosition }
                Log.i(
                    TAG,
                    "[${h.abi} | ${h.routeSummary}] Test5 (7.1 overload auto-disable) PASS: " +
                        "blocks=${overloadEvent.consecutiveOverloadBlocks} " +
                        "lastMs=${"%.2f".format(Locale.US, overloadEvent.lastElapsedMs)} " +
                        "budgetMs=${"%.2f".format(Locale.US, overloadEvent.effectiveBudgetMs)} " +
                        "dryPlaybackPos=${posStillAdvancing}ms",
                )
                assertTrue("Expected consecutiveOverloadBlocks >= 5", overloadEvent.consecutiveOverloadBlocks >= 5)
                assertTrue("Playback must continue seamlessly in dry BYPASS after overload", posStillAdvancing > 500L)
            } else {
                val underruns = h.observingInner.hardwareUnderrunCount.get()
                Log.i(
                    TAG,
                    "[${h.abi} | ${h.routeSummary}] Test5 (7.1 live sustained) PASS: " +
                        "channels=${h.observingInner.configuredChannels} underruns=$underruns events=${h.events}",
                )
                assertEquals("Zero hardware underruns on sustained 7.1 playback", 0, underruns)
                assertTrue("Unexpected fault events on sustained 7.1 playback: ${h.events}", h.events.isEmpty())
            }
        } finally {
            h.release()
            System.gc()
            delay(250L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                withContext(Dispatchers.Main) {
                    prevThreadPolicy?.let(StrictMode::setThreadPolicy)
                    prevVmPolicy?.let(StrictMode::setVmPolicy)
                }
            }
            strictExecutor.shutdownNow()
        }

        assertTrue(
            "Separation code caused main-thread StrictMode violations: $separationThreadViolations",
            separationThreadViolations.isEmpty(),
        )
        assertTrue(
            "Separation code leaked closeable objects under StrictMode: $separationVmViolations",
            separationVmViolations.isEmpty(),
        )
    }

    // -------------------------------------------------------------------------
    // Harness, Runtime/Model Setup, and Self-Contained WAV Synthesizers
    // -------------------------------------------------------------------------

    private suspend fun ensureModelReady(): Pair<SourceSeparationRuntimeProvider, SourceSeparationModelRepository> {
        val koin = GlobalContext.get()
        val provider = koin.get<SourceSeparationRuntimeProvider>()
        val repository = koin.get<SourceSeparationModelRepository>()

        val initialState = withContext(Dispatchers.IO) { repository.inspectLocalModel() }
        ensureOfficialFp16Model(repository, initialState)
        return provider to repository
    }

    private suspend fun ensureOfficialFp16Model(
        repository: SourceSeparationModelRepository,
        initialState: LocalModelState,
    ): File {
        if (initialState is LocalModelState.Present &&
            initialState.hashMatchStatus == HashMatchStatus.MATCHES_PINNED &&
            initialState.file.isFile
        ) {
            return initialState.file
        }
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val stagedFp16 = File(targetContext.cacheDir, CausalBand5ModelContract.OFFICIAL_MODEL_SPEC.assetFileName)
        if (stagedFp16.isFile && stagedFp16.length() == CausalBand5ModelContract.OFFICIAL_MODEL_SPEC.expectedByteSize) {
            val imported = withContext(Dispatchers.IO) { repository.importLocalModel(Uri.fromFile(stagedFp16)) }
            assertTrue("Import staged FP16 failed: ${imported.exceptionOrNull()}", imported.isSuccess)
            return imported.getOrThrow().file
        }
        val downloaded = withContext(Dispatchers.IO) { repository.downloadOfficialModel() }
        assertTrue("Official FP16 download failed: ${downloaded.exceptionOrNull()}", downloaded.isSuccess)
        return downloaded.getOrThrow().file
    }

    private suspend fun createHarness(
        context: Context,
        enableFloatOutput: Boolean,
        skipSetupIo: Boolean = false,
    ): DevicePlaybackHarness {
        val abi = currentProcessAbi()
        val routeSummary = describeOutputRoute(context)

        val (provider, repository) = if (skipSetupIo) {
            val koin = GlobalContext.get()
            koin.get<SourceSeparationRuntimeProvider>() to
                koin.get<SourceSeparationModelRepository>()
        } else {
            ensureModelReady()
        }

        val coordinator = PlaybackSeparationCoordinator(
            runtimeProvider = provider,
            modelRepository = repository,
        )
        val hooksWrapper = ObservingHooksWrapper(coordinator)
        val playerThread = HandlerThread("Booming-DeviceTestPlayer", Process.THREAD_PRIORITY_AUDIO).apply {
            start()
        }
        val events = CopyOnWriteArrayList<SeparationPlaybackEvent>()
        val phaseHistory = CopyOnWriteArrayList<SeparationSessionPhase>()
        val mediaItemTransitions = CopyOnWriteArrayList<String>()
        val flushesAtTransition = ConcurrentHashMap<String, Int>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        val player = withContext(Dispatchers.Main) {
            val trackSelector = coordinator.createTrackSelector(context)
            val renderersFactory = BoomingMusicRenderersFactory(
                context = context,
                balanceProcessor = BalanceAudioProcessor(),
                replayGainProcessor = ReplayGainAudioProcessor(),
                separationPlaybackHooks = hooksWrapper,
            )
                .setEnableAudioFloatOutput(enableFloatOutput)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                .setMediaCodecSelector(AlacWorkaroundCodecSelector())
                .setEnableDecoderFallback(true)

            val built = ExoPlayer.Builder(context)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .setUsage(C.USAGE_MEDIA)
                        .build(),
                    /* handleAudioFocus = */ false,
                )
                .setTrackSelector(trackSelector)
                .setRenderersFactory(renderersFactory)
                .setPlaybackLooper(playerThread.looper)
                .build()

            hooksWrapper.attachPlayer(built)
            built.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    mediaItem?.mediaId?.takeIf { it.isNotEmpty() }?.let { id ->
                        hooksWrapper.observingInnerRef.get()?.flushCount?.get()?.let { flushes ->
                            flushesAtTransition[id] = flushes
                        }
                        mediaItemTransitions.add(id)
                        Log.i(TAG, "TRANSITION -> $id | ${coordinator.diagnosticTelemetry()}")
                    }
                }
            })

            // Mirror PlaybackService's deduplicated audioOffload collector directly on the test ExoPlayer.
            scope.launch {
                effectiveAudioOffloadFlow(
                    userAudioOffload = kotlinx.coroutines.flow.flowOf(true),
                    separationOffloadBlocked = coordinator.isAudioOffloadBlocked,
                ).collect { offloadOn ->
                    built.trackSelectionParameters = built.trackSelectionParameters
                        .buildUpon()
                        .setAudioOffloadPreferences(
                            AudioOffloadPreferences.Builder()
                                .setAudioOffloadMode(
                                    if (offloadOn) {
                                        AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
                                    } else {
                                        AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
                                    },
                                )
                                .setIsGaplessSupportRequired(true)
                                .setIsSpeedChangeSupportRequired(true)
                                .build(),
                        )
                        .build()
                }
            }
            scope.launch {
                coordinator.playbackEvents.collect { events.add(it) }
            }
            scope.launch {
                coordinator.snapshot.collect { snap -> phaseHistory.add(snap.sessionPhase) }
            }
            built
        }

        val observingInner = checkNotNull(hooksWrapper.observingInnerRef.get()) {
            "BoomingMusicRenderersFactory must invoke wrapAudioSink()"
        }
        Log.i(TAG, "Harness ready: abi=$abi route=[$routeSummary] floatOutput=$enableFloatOutput")
        return DevicePlaybackHarness(
            context = context,
            abi = abi,
            routeSummary = routeSummary,
            coordinator = coordinator,
            observingInner = observingInner,
            player = player,
            playerThread = playerThread,
            scope = scope,
            events = events,
            phaseHistory = phaseHistory,
            mediaItemTransitions = mediaItemTransitions,
            flushesAtTransition = flushesAtTransition,
        )
    }

    private fun describeOutputRoute(context: Context): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val bt = outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        if (bt != null) {
            return "BT_A2DP(${bt.productName})"
        }
        val usb = outs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        if (usb != null) {
            return "USB(${usb.productName})"
        }
        return "SPEAKER"
    }

    private fun currentProcessAbi(): String {
        val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        return abis.firstOrNull() ?: Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
    }

    private fun recordViolationIfSeparationOwned(
        kind: String,
        violation: Violation,
        sink: CopyOnWriteArrayList<String>,
    ) {
        val stack = violation.stackTraceToString()
        val isOwned = stack.contains("com.mardous.booming.playback.separation") ||
            stack.contains("com.mardous.booming.data.repository.RealSourceSeparationModelRepository")
        if (isOwned) {
            Log.e(TAG, "SEPARATION STRICTMODE $kind VIOLATION:\n$stack")
            sink.add("$kind: ${violation.message ?: violation.javaClass.simpleName}")
        } else {
            Log.d(TAG, "Ignored non-separation StrictMode $kind notice: ${violation.javaClass.simpleName}")
        }
    }

    private suspend fun awaitCondition(
        description: String,
        timeoutMs: Long,
        onTimeoutDetail: suspend () -> String = { "" },
        predicate: suspend () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            delay(25L)
        }
        val detail = runCatching { onTimeoutDetail() }.getOrDefault("")
        val suffix = if (detail.isNotEmpty()) " [$detail]" else ""
        throw AssertionError("Timed out after ${timeoutMs}ms waiting for: $description$suffix")
    }

    private suspend fun measureUntilMs(
        description: String,
        timeoutMs: Long,
        onTimeoutDetail: suspend () -> String = { "" },
        predicate: suspend () -> Boolean,
    ): Long {
        val start = SystemClock.elapsedRealtime()
        awaitCondition(description, timeoutMs, onTimeoutDetail, predicate)
        return SystemClock.elapsedRealtime() - start
    }

    private fun ensureSynthesizedPcm16Wav(
        context: Context,
        fileName: String,
        sampleRateHz: Int,
        channelCount: Int,
        durationSec: Int,
    ): File {
        val dir = File(context.cacheDir, "separation_device_clips").apply { mkdirs() }
        val outFile = File(dir, fileName)
        val totalFrames = sampleRateHz * durationSec
        val dataBytes = totalFrames * channelCount * 2
        val expectedSize = 44L + dataBytes.toLong()
        if (outFile.isFile && outFile.length() == expectedSize) {
            return outFile
        }
        BufferedOutputStream(FileOutputStream(outFile), 65_536).use { os ->
            os.write(buildWavHeader(formatTag = 1, sampleRateHz = sampleRateHz, channelCount = channelCount, bitsPerSample = 16, dataBytes = dataBytes))
            val chunkFrames = 4_096
            val buf = ByteBuffer.allocate(chunkFrames * channelCount * 2).order(ByteOrder.LITTLE_ENDIAN)
            var frame = 0
            while (frame < totalFrames) {
                val n = minOf(chunkFrames, totalFrames - frame)
                buf.clear()
                for (i in 0 until n) {
                    val t = (frame + i).toDouble() / sampleRateHz.toDouble()
                    val vocal = 0.25 * sin(2.0 * PI * 440.0 * t) + 0.15 * sin(2.0 * PI * 880.0 * t)
                    val accomp = 0.18 * sin(2.0 * PI * 110.0 * t) + 0.10 * sin(2.0 * PI * 2_600.0 * t)
                    for (c in 0 until channelCount) {
                        val s = ((vocal + accomp * (0.85 + 0.03 * c)) * 32_767.0).roundToInt().coerceIn(-32_768, 32_767)
                        buf.putShort(s.toShort())
                    }
                }
                os.write(buf.array(), 0, n * channelCount * 2)
                frame += n
            }
        }
        return outFile
    }

    private fun ensureSynthesizedFloat32Wav(
        context: Context,
        fileName: String,
        sampleRateHz: Int,
        channelCount: Int,
        durationSec: Int,
    ): File {
        val dir = File(context.cacheDir, "separation_device_clips").apply { mkdirs() }
        val outFile = File(dir, fileName)
        val totalFrames = sampleRateHz * durationSec
        val dataBytes = totalFrames * channelCount * 4
        val expectedSize = 44L + dataBytes.toLong()
        if (outFile.isFile && outFile.length() == expectedSize) {
            return outFile
        }
        BufferedOutputStream(FileOutputStream(outFile), 65_536).use { os ->
            os.write(buildWavHeader(formatTag = 3, sampleRateHz = sampleRateHz, channelCount = channelCount, bitsPerSample = 32, dataBytes = dataBytes))
            val chunkFrames = 4_096
            val buf = ByteBuffer.allocate(chunkFrames * channelCount * 4).order(ByteOrder.LITTLE_ENDIAN)
            var frame = 0
            while (frame < totalFrames) {
                val n = minOf(chunkFrames, totalFrames - frame)
                buf.clear()
                for (i in 0 until n) {
                    val t = (frame + i).toDouble() / sampleRateHz.toDouble()
                    val sample = (0.28 * sin(2.0 * PI * 440.0 * t) + 0.16 * sin(2.0 * PI * 130.0 * t)).toFloat()
                    for (c in 0 until channelCount) {
                        buf.putFloat(sample * (1.0f - 0.05f * c))
                    }
                }
                os.write(buf.array(), 0, n * channelCount * 4)
                frame += n
            }
        }
        return outFile
    }

    private fun buildWavHeader(
        formatTag: Int,
        sampleRateHz: Int,
        channelCount: Int,
        bitsPerSample: Int,
        dataBytes: Int,
    ): ByteArray {
        val blockAlign = channelCount * (bitsPerSample / 8)
        val byteRate = sampleRateHz * blockAlign
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(formatTag.toShort())
            putShort(channelCount.toShort())
            putInt(sampleRateHz)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()
    }

    companion object {
        private const val TAG = "PlaybackSepDeviceTest"
    }
}