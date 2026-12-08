package com.mardous.booming.playback.separation

import com.mardous.booming.R
import io.github.wluhwluh.separation.core.model.SessionCreationFailureReason
import io.github.wluhwluh.separation.media3.model.SeparationPlaybackEvent
import io.github.wluhwluh.separation.media3.model.SeparationUnsupportedReason
import io.github.wluhwluh.separation.media3.model.UnsupportedNoticeTrigger
import org.junit.Assert.assertEquals
import org.junit.Test

class SeparationPlaybackEventFormatterTest {
    @Test
    fun `maps every playback event variant to expected booming string resource`() {
        assertEquals(
            R.string.separation_event_unsupported_format,
            SeparationPlaybackEventFormatter.stringResFor(
                SeparationPlaybackEvent.UnsupportedTrackBypassed(
                    reason = SeparationUnsupportedReason.FORMAT_OR_CHANNEL_UNSUPPORTED,
                    trigger = UnsupportedNoticeTrigger.ENABLED_ON_UNSUPPORTED_TRACK,
                ),
            ),
        )
        assertEquals(
            R.string.separation_event_unsupported_passthrough,
            SeparationPlaybackEventFormatter.stringResFor(
                SeparationPlaybackEvent.UnsupportedTrackBypassed(
                    reason = SeparationUnsupportedReason.PASSTHROUGH_NO_PCM_FALLBACK,
                    trigger = UnsupportedNoticeTrigger.TRACK_CHANGED_TO_UNSUPPORTED,
                ),
            ),
        )
        assertEquals(
            R.string.separation_event_unsupported_ambisonics,
            SeparationPlaybackEventFormatter.stringResFor(
                SeparationPlaybackEvent.UnsupportedTrackBypassed(
                    reason = SeparationUnsupportedReason.OPUS_AMBISONICS,
                    trigger = UnsupportedNoticeTrigger.BLEND_COMMITTED_WHILE_UNSUPPORTED,
                ),
            ),
        )
        assertEquals(
            R.string.separation_event_overload_disabled,
            SeparationPlaybackEventFormatter.stringResFor(
                SeparationPlaybackEvent.OverloadAutoDisabled(
                    consecutiveOverloadBlocks = 5,
                    lastElapsedMs = 120.0,
                    effectiveBudgetMs = 92.88,
                ),
            ),
        )
        assertEquals(
            R.string.separation_event_model_missing,
            SeparationPlaybackEventFormatter.stringResFor(
                SeparationPlaybackEvent.SessionInitFailed(
                    reason = SessionCreationFailureReason.MODEL_FILE_MISSING,
                ),
            ),
        )
        assertEquals(
            R.string.separation_event_model_invalid,
            SeparationPlaybackEventFormatter.stringResFor(
                SeparationPlaybackEvent.SessionInitFailed(
                    reason = SessionCreationFailureReason.INVALID_TFLITE_FORMAT,
                ),
            ),
        )
        assertEquals(
            R.string.separation_event_model_invalid,
            SeparationPlaybackEventFormatter.stringResFor(
                SeparationPlaybackEvent.SessionInitFailed(
                    reason = SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH,
                ),
            ),
        )
        assertEquals(
            R.string.separation_event_runtime_unavailable,
            SeparationPlaybackEventFormatter.stringResFor(
                SeparationPlaybackEvent.SessionInitFailed(
                    reason = SessionCreationFailureReason.RUNTIME_UNAVAILABLE,
                ),
            ),
        )
        assertEquals(
            R.string.separation_event_init_failed,
            SeparationPlaybackEventFormatter.stringResFor(
                SeparationPlaybackEvent.SessionInitFailed(
                    reason = SessionCreationFailureReason.SESSION_INIT_FAILED,
                ),
            ),
        )
        assertEquals(
            R.string.separation_event_runtime_fault,
            SeparationPlaybackEventFormatter.stringResFor(
                SeparationPlaybackEvent.RuntimeFaultDisabled(detail = "boom"),
            ),
        )
        assertEquals(
            R.string.separation_event_bit_perfect_conflict,
            SeparationPlaybackEventFormatter.stringResFor(
                SeparationPlaybackEvent.BitPerfectConflictDisabled,
            ),
        )
    }
}
