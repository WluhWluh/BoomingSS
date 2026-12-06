package com.mardous.booming.playback.separation

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.trackselection.TrackSelector
import com.mardous.booming.core.model.separation.SeparationPlaybackEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Playback-layer integration contract between `PlaybackService` / `BoomingMusicRenderersFactory`
 * and the real-time source separation coordinator.
 */
@OptIn(UnstableApi::class)
interface SourceSeparationPlaybackHooks {
    /**
     * `true` while separation is active, loading, prefilling, in `BYPASS_UNSUPPORTED`, or inside
     * the `15 s` `GRACE_UNITY` window, instructing `PlaybackService` to disable hardware offload.
     */
    val isAudioOffloadBlocked: StateFlow<Boolean>

    /** Transient one-shot user-facing events to be surfaced on the main thread. */
    val playbackEvents: SharedFlow<SeparationPlaybackEvent>

    /** Creates the custom [TrackSelector] used to snoop encoded audio metadata and coordinate paused refills. */
    fun createTrackSelector(context: Context): TrackSelector

    /** Wraps the underlying `DefaultAudioSink` with the separation decorator. */
    fun wrapAudioSink(delegate: AudioSink): AudioSink

    /** Attaches the active [Player] on the application thread to observe pause/seekable state safely. */
    fun attachPlayer(player: Player)

    /** Notifies separation of USB DAC Bit-Perfect exclusivity changes. */
    fun onBitPerfectStateChanged(active: Boolean)

    /** Notifies separation that the active audio output route changed (e.g. speaker, wired, Bluetooth). */
    fun onAudioRouteChanged() {}

    /** Formats a user-facing Toast message for [event], or returns `null` if no prompt is needed. */
    fun formatEventMessage(context: Context, event: SeparationPlaybackEvent): String? = null

    /** Cancels timers, detaches the player listener, and synchronously releases native session handles. */
    fun release()
}

/**
 * Combines the user's audio-offload preference with separation's offload-block signal and
 * suppresses duplicate emissions caused by unrelated sound-setting updates (volume, balance, tempo).
 */
fun effectiveAudioOffloadFlow(
    userAudioOffload: Flow<Boolean>,
    separationOffloadBlocked: Flow<Boolean>,
): Flow<Boolean> {
    return combine(
        userAudioOffload,
        separationOffloadBlocked,
    ) { offloadEnabled, blocked ->
        offloadEnabled && !blocked
    }.distinctUntilChanged()
}