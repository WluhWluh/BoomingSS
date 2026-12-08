package com.mardous.booming.playback.separation

import android.content.Context
import androidx.annotation.StringRes
import com.mardous.booming.R
import io.github.wluhwluh.separation.core.model.SessionCreationFailureReason
import io.github.wluhwluh.separation.media3.model.SeparationPlaybackEvent
import io.github.wluhwluh.separation.media3.model.SeparationUnsupportedReason

/**
 * Translates structured headless [SeparationPlaybackEvent] values from `:separation-media3`
 * into Booming Music's localized Toast messages.
 */
object SeparationPlaybackEventFormatter {
    @StringRes
    fun stringResFor(event: SeparationPlaybackEvent): Int = when (event) {
        is SeparationPlaybackEvent.UnsupportedTrackBypassed -> when (event.reason) {
            SeparationUnsupportedReason.FORMAT_OR_CHANNEL_UNSUPPORTED ->
                R.string.separation_event_unsupported_format

            SeparationUnsupportedReason.PASSTHROUGH_NO_PCM_FALLBACK ->
                R.string.separation_event_unsupported_passthrough

            SeparationUnsupportedReason.OPUS_AMBISONICS ->
                R.string.separation_event_unsupported_ambisonics
        }

        is SeparationPlaybackEvent.OverloadAutoDisabled ->
            R.string.separation_event_overload_disabled

        is SeparationPlaybackEvent.SessionInitFailed -> when (event.reason) {
            SessionCreationFailureReason.MODEL_FILE_MISSING ->
                R.string.separation_event_model_missing

            SessionCreationFailureReason.INVALID_TFLITE_FORMAT,
            SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH,
            -> R.string.separation_event_model_invalid

            SessionCreationFailureReason.RUNTIME_UNAVAILABLE ->
                R.string.separation_event_runtime_unavailable

            SessionCreationFailureReason.SESSION_INIT_FAILED ->
                R.string.separation_event_init_failed
        }

        is SeparationPlaybackEvent.RuntimeFaultDisabled ->
            R.string.separation_event_runtime_fault

        SeparationPlaybackEvent.BitPerfectConflictDisabled ->
            R.string.separation_event_bit_perfect_conflict
    }

    fun format(context: Context, event: SeparationPlaybackEvent): String =
        context.getString(stringResFor(event))
}
