package com.mardous.booming.playback.separation

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mardous.booming.data.model.replaygain.ReplayGain
import com.mardous.booming.data.model.replaygain.ReplayGainMode
import com.mardous.booming.playback.processor.BalanceAudioProcessor
import com.mardous.booming.playback.processor.ReplayGainAudioProcessor
import com.mardous.booming.playback.renderer.AlacWorkaroundCodecSelector
import com.mardous.booming.playback.renderer.BoomingMusicRenderersFactory
import io.github.wluhwluh.separation.core.model.SessionCreationFailureReason
import io.github.wluhwluh.separation.media3.Media3SourceSeparation
import io.github.wluhwluh.separation.media3.Media3SourceSeparationConfig
import io.github.wluhwluh.separation.media3.model.SeparationPlaybackEvent
import io.github.wluhwluh.separation.media3.model.SeparationSessionPhase
import io.github.wluhwluh.separation.media3.model.SeparationUnsupportedReason
import io.github.wluhwluh.separation.media3.model.UnsupportedNoticeTrigger
import io.github.wluhwluh.separation.media3.playback.effectiveAudioOffloadFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end device verification ensuring Booming Music's playback stack
 * ([BoomingMusicRenderersFactory], [BalanceAudioProcessor], [ReplayGainAudioProcessor],
 * [AlacWorkaroundCodecSelector], `audioFloatOutput`, `SkipSilence`, `PlaybackParameters`,
 * `audioSessionId` continuity for EQ/AudioEffect, `effectiveAudioOffloadFlow`,
 * [BoomingModelSpec], and [SeparationPlaybackEventFormatter]) works cleanly with
 * `media3-causal-separation` on real hardware.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class BoomingPlaybackIntegrationDeviceTest {
    private lateinit var context: Context
    private lateinit var separationDir: File
    private lateinit var testMediaDir: File
    private var activeSeparation: Media3SourceSeparation? = null
    private var activePlayer: ExoPlayer? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        separationDir = File(context.filesDir, "booming_separation_integration_test")
        separationDir.deleteRecursively()
        separationDir.mkdirs()

        testMediaDir = File(context.cacheDir, "booming_separation_integration_media")
        testMediaDir.deleteRecursively()
        testMediaDir.mkdirs()
    }

    @After
    fun tearDown() {
        runOnMainSync {
            activePlayer?.release()
            activePlayer = null
        }
        activeSeparation?.close()
        activeSeparation = null
        separationDir.deleteRecursively()
        testMediaDir.deleteRecursively()
    }

    @Test
    fun boomingRenderersFactoryEffectsMultichannelAndSessionContinuityRunRealSeparation() = runBlocking {
        val separation = createHarnessWithOfficialModel()
        waitForCondition(5_000L) { separation.controller.state.value.isModelReady }

        val stereoWav = File(testMediaDir, "booming_stereo_44k.wav")
        val surroundWav = File(testMediaDir, "booming_51_48k.wav")
        writeSineWav(stereoWav, sampleRateHz = 44_100, channels = 2, durationSec = 10)
        writeSineWav(surroundWav, sampleRateHz = 48_000, channels = 6, durationSec = 8)

        val balanceProcessor = BalanceAudioProcessor()
        val replayGainProcessor = ReplayGainAudioProcessor(mode = ReplayGainMode.Track)

        val player = buildBoomingPlayer(
            separation = separation,
            balanceProcessor = balanceProcessor,
            replayGainProcessor = replayGainProcessor,
            enableAudioFloatOutput = false,
            skipSilence = true,
        )

        val offloadPreferred = MutableStateFlow(true)
        val effectiveOffload = effectiveAudioOffloadFlow(
            userAudioOffload = offloadPreferred,
            separationOffloadBlocked = separation.playbackHooks.isAudioOffloadBlocked,
        )
        assertTrue(effectiveOffload.first())

        separation.controller.commitBlend(0.25f)
        separation.controller.setEnabled(true)
        waitForCondition(3_000L) { !effectiveOffload.first() }

        val stereoUri = Uri.fromFile(stereoWav)
        runOnMainSync {
            player.setMediaItems(
                listOf(
                    MediaItem.fromUri(stereoUri),
                    MediaItem.fromUri(Uri.fromFile(surroundWav)),
                )
            )
            player.prepare()
            player.play()
        }

        waitForCondition(10_000L, {
            "phase=${separation.controller.state.value.sessionPhase} state=${runOnMainSync { player.playbackState }} err=${runOnMainSync { player.playerError }}"
        }) {
            separation.controller.state.value.sessionPhase == SeparationSessionPhase.RUNNING_WET &&
                runOnMainSync { player.currentPosition >= 400L }
        }

        val initialSessionId = runOnMainSync { player.audioSessionId }
        assertTrue("Expected valid audioSessionId for AudioEffect attachment", initialSessionId != C.AUDIO_SESSION_ID_UNSET && initialSessionId > 0)

        // Mutate Booming downstream processors, tempo/pitch, volume (SleepTimer fade path), and blend live.
        balanceProcessor.setBalance(0.35f, 1.0f)
        replayGainProcessor.submitGain(
            stereoUri,
            ReplayGain(albumGain = -2.5f, trackGain = -3.0f, albumPeak = 0.9f, trackPeak = 0.9f),
        )
        runOnMainSync {
            player.playbackParameters = PlaybackParameters(1.25f, 1.05f)
            player.volume = 0.5f
        }
        separation.controller.previewBlend(0.0f)
        delay(250)
        separation.controller.commitBlend(0.85f)
        delay(500)

        assertNull(runOnMainSync { player.playerError })
        assertEquals(SeparationSessionPhase.RUNNING_WET, separation.controller.state.value.sessionPhase)
        assertEquals(
            "audioSessionId must remain stable so EQ/BassBoost/DynamicsProcessing stay attached",
            initialSessionId,
            runOnMainSync { player.audioSessionId },
        )

        // Switch to 48 kHz 5.1ch track while Balance/ReplayGain/Tempo/Separation remain active.
        runOnMainSync {
            player.seekTo(1, 0L)
        }
        waitForCondition(10_000L, {
            "5.1 track phase=${separation.controller.state.value.sessionPhase} idx=${runOnMainSync { player.currentMediaItemIndex }} pos=${runOnMainSync { player.currentPosition }} err=${runOnMainSync { player.playerError }}"
        }) {
            separation.controller.state.value.sessionPhase == SeparationSessionPhase.RUNNING_WET &&
                runOnMainSync {
                    player.currentMediaItemIndex == 1 &&
                        (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_ENDED) &&
                        player.currentPosition >= 400L
                }
        }
        assertNull(runOnMainSync { player.playerError })
        assertEquals(initialSessionId, runOnMainSync { player.audioSessionId })
    }

    @Test
    fun boomingRenderersFactoryFloatOutputAndEventFormattingWorkCleanly() = runBlocking {
        val separation = createHarnessWithOfficialModel()
        waitForCondition(5_000L) { separation.controller.state.value.isModelReady }

        val wavFile = File(testMediaDir, "booming_float_48k.wav")
        writeSineWav(wavFile, sampleRateHz = 48_000, channels = 2, durationSec = 8)

        val player = buildBoomingPlayer(
            separation = separation,
            balanceProcessor = BalanceAudioProcessor(),
            replayGainProcessor = ReplayGainAudioProcessor(),
            enableAudioFloatOutput = true,
            skipSilence = false,
        )

        separation.controller.commitBlend(0.0f)
        separation.controller.setEnabled(true)

        runOnMainSync {
            player.setMediaItem(MediaItem.fromUri(Uri.fromFile(wavFile)))
            player.prepare()
            player.play()
        }

        waitForCondition(10_000L, {
            "floatOutput phase=${separation.controller.state.value.sessionPhase} state=${runOnMainSync { player.playbackState }} err=${runOnMainSync { player.playerError }}"
        }) {
            separation.controller.state.value.sessionPhase == SeparationSessionPhase.RUNNING_WET &&
                runOnMainSync { player.currentPosition >= 400L }
        }
        assertNull(runOnMainSync { player.playerError })

        // Verify all structured playback events resolve non-blank localized strings.
        val sampleEvents = listOf(
            SeparationPlaybackEvent.UnsupportedTrackBypassed(
                SeparationUnsupportedReason.FORMAT_OR_CHANNEL_UNSUPPORTED,
                UnsupportedNoticeTrigger.ENABLED_ON_UNSUPPORTED_TRACK,
            ),
            SeparationPlaybackEvent.UnsupportedTrackBypassed(
                SeparationUnsupportedReason.PASSTHROUGH_NO_PCM_FALLBACK,
                UnsupportedNoticeTrigger.TRACK_CHANGED_TO_UNSUPPORTED,
            ),
            SeparationPlaybackEvent.UnsupportedTrackBypassed(
                SeparationUnsupportedReason.OPUS_AMBISONICS,
                UnsupportedNoticeTrigger.BLEND_COMMITTED_WHILE_UNSUPPORTED,
            ),
            SeparationPlaybackEvent.OverloadAutoDisabled(
                consecutiveOverloadBlocks = 5,
                lastElapsedMs = 35.0,
                effectiveBudgetMs = 20.0,
            ),
            SeparationPlaybackEvent.SessionInitFailed(SessionCreationFailureReason.MODEL_FILE_MISSING),
            SeparationPlaybackEvent.SessionInitFailed(SessionCreationFailureReason.INVALID_TFLITE_FORMAT),
            SeparationPlaybackEvent.SessionInitFailed(SessionCreationFailureReason.RUNTIME_UNAVAILABLE),
            SeparationPlaybackEvent.SessionInitFailed(SessionCreationFailureReason.SESSION_INIT_FAILED),
            SeparationPlaybackEvent.RuntimeFaultDisabled("test"),
            SeparationPlaybackEvent.BitPerfectConflictDisabled,
        )
        sampleEvents.forEach { event ->
            val message = SeparationPlaybackEventFormatter.format(context, event)
            assertTrue("Expected non-blank formatted event message for $event", message.isNotBlank())
        }
    }

    private fun createHarnessWithOfficialModel(): Media3SourceSeparation {
        val separation = Media3SourceSeparation.create(
            context = context,
            config = Media3SourceSeparationConfig(
                pinnedModelSpec = BoomingModelSpec.OFFICIAL_MODEL_SPEC,
                modelStorageDir = separationDir,
            ),
        )
        assertEquals(BoomingModelSpec.OFFICIAL_MODEL_SPEC, separation.modelRepository.pinnedSpec)
        runBlocking {
            val spec = BoomingModelSpec.OFFICIAL_MODEL_SPEC
            val cached = File(context.cacheDir, spec.assetFileName)
            if (cached.isFile && cached.length() == spec.expectedByteSize) {
                val imported = separation.modelRepository.importLocalModel(Uri.fromFile(cached))
                assertTrue("Import cached model failed: ${imported.exceptionOrNull()}", imported.isSuccess)
            } else {
                val downloaded = separation.modelRepository.downloadOfficialModel()
                assertTrue("Download official model failed: ${downloaded.exceptionOrNull()}", downloaded.isSuccess)
                downloaded.getOrThrow().file.copyTo(cached, overwrite = true)
            }
        }
        separation.controller.refreshModelState()
        activeSeparation = separation
        return separation
    }

    private fun buildBoomingPlayer(
        separation: Media3SourceSeparation,
        balanceProcessor: BalanceAudioProcessor,
        replayGainProcessor: ReplayGainAudioProcessor,
        enableAudioFloatOutput: Boolean,
        skipSilence: Boolean,
    ): ExoPlayer {
        val renderersFactory = BoomingMusicRenderersFactory(
            context = context,
            balanceProcessor = balanceProcessor,
            replayGainProcessor = replayGainProcessor,
            audioSinkWrapper = separation.playbackHooks::wrapAudioSink,
        )
            .setEnableAudioFloatOutput(enableAudioFloatOutput)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setMediaCodecSelector(AlacWorkaroundCodecSelector())
            .setEnableDecoderFallback(true)

        val player = runOnMainSync {
            ExoPlayer.Builder(context, renderersFactory)
                .setTrackSelector(separation.playbackHooks.createTrackSelector(context))
                .setAudioAttributes(AudioAttributes.DEFAULT, false)
                .setSkipSilenceEnabled(skipSilence)
                .build()
                .also { exo ->
                    separation.playbackHooks.attachPlayer(exo)
                }
        }
        activePlayer = player
        return player
    }

    private suspend fun waitForCondition(
        timeoutMs: Long,
        diagnostic: () -> String = { "" },
        predicate: suspend () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(50)
        }
        val extra = diagnostic()
        val suffix = if (extra.isNotBlank()) " ($extra)" else ""
        assertTrue("Condition timed out after ${timeoutMs}ms$suffix", predicate())
    }

    private fun <T> runOnMainSync(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return block()
        }
        val latch = CountDownLatch(1)
        var result: T? = null
        var failure: Throwable? = null
        Handler(Looper.getMainLooper()).post {
            try {
                result = block()
            } catch (t: Throwable) {
                failure = t
            } finally {
                latch.countDown()
            }
        }
        assertTrue("Main-thread action timed out", latch.await(15, TimeUnit.SECONDS))
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun writeSineWav(
        file: File,
        sampleRateHz: Int,
        channels: Int,
        durationSec: Int,
    ) {
        val totalFrames = sampleRateHz * durationSec
        val dataSize = totalFrames * channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(channels.toShort())
        header.putInt(sampleRateHz)
        header.putInt(sampleRateHz * channels * 2)
        header.putShort((channels * 2).toShort())
        header.putShort(16)
        header.put("data".toByteArray())
        header.putInt(dataSize)

        val out = ByteArrayOutputStream(44 + dataSize)
        out.write(header.array())
        val pcm = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until totalFrames) {
            val t = frame.toDouble() / sampleRateHz.toDouble()
            for (ch in 0 until channels) {
                val freq = 220.0 + ch * 110.0
                val sample = (sin(2.0 * PI * freq * t) * 0.35 * Short.MAX_VALUE).toInt().toShort()
                pcm.putShort(sample)
            }
        }
        out.write(pcm.array())
        file.writeBytes(out.toByteArray())
    }
}
