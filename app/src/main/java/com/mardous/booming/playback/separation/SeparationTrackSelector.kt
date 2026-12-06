package com.mardous.booming.playback.separation

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight encoded-track snapshot captured during track selection before decoders strip
 * `Format.initializationData` (such as RFC 7845 `OpusHead`).
 */
@OptIn(UnstableApi::class)
internal data class SnoopedAudioFormat(
    val sampleMimeType: String?,
    val opusMappingFamily: Int?,
    val isOpusAmbisonics: Boolean,
) {
    companion object {
        fun fromFormat(format: Format): SnoopedAudioFormat {
            val mime = format.sampleMimeType
            val opusFamily = if (OpusHeadParser.MIME_AUDIO_OPUS.equals(mime, ignoreCase = true)) {
                OpusHeadParser.parseChannelMappingFamily(format.initializationData)
            } else {
                null
            }
            return SnoopedAudioFormat(
                sampleMimeType = mime,
                opusMappingFamily = opusFamily,
                isOpusAmbisonics = OpusHeadParser.isAmbisonicsMappingFamily(opusFamily),
            )
        }
    }
}

/**
 * Thread-safe bounded LRU cache mapping `mediaPeriodId.periodUid -> SnoopedAudioFormat`.
 */
internal class SnoopedAudioFormatCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be > 0, got $maxEntries" }
    }

    private val lock = Any()
    private val entries = object : LinkedHashMap<Any, SnoopedAudioFormat>(
        maxEntries,
        0.75f,
        /* accessOrder = */ true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Any, SnoopedAudioFormat>?,
        ): Boolean = size > maxEntries
    }

    fun put(periodUid: Any, info: SnoopedAudioFormat) {
        synchronized(lock) {
            entries[periodUid] = info
        }
    }

    fun get(periodUid: Any?): SnoopedAudioFormat? {
        if (periodUid == null) return null
        synchronized(lock) {
            return entries[periodUid]
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 64
    }
}

/**
 * Single-shot synchronous arming gate for paused zero-offset track reselection.
 */
internal class PausedCapabilitiesRefillGate {

    private val armed = AtomicBoolean(false)

    val isArmed: Boolean
        get() = armed.get()

    /** Arms the gate, runs [action] synchronously, and always disarms in `finally`. */
    fun trigger(action: () -> Unit) {
        armed.set(true)
        try {
            action()
        } finally {
            armed.set(false)
        }
    }

    /**
     * Consumes the single-shot armed token only when invoked for an audio renderer.
     * Non-audio renderers never steal the token.
     */
    fun consumeIfAudioRenderer(isAudioRenderer: Boolean): Boolean {
        if (!isAudioRenderer) return false
        return armed.compareAndSet(true, false)
    }
}

/**
 * Minimal contract consumed by `SourceSeparationAudioSink` to query snooped encoded formats and
 * trigger armed paused zero-offset refills without coupling unit tests to `DefaultTrackSelector`.
 */
@OptIn(UnstableApi::class)
internal interface SeparationTrackBridge {
    fun findSnoopedAudioFormat(periodUid: Any?): SnoopedAudioFormat?
    fun triggerPausedZeroOffsetRefill(listener: AudioSink.Listener?)
}

/**
 * `ExoTrackSelection.Factory` decorator that snoops encoded audio [Format] metadata keyed by
 * `mediaPeriodId.periodUid` while delegating selection untouched to [delegate].
 */
@OptIn(UnstableApi::class)
internal class FormatSnoopingTrackSelectionFactory(
    private val cache: SnoopedAudioFormatCache,
    private val delegate: ExoTrackSelection.Factory = AdaptiveTrackSelection.Factory(),
) : ExoTrackSelection.Factory {

    override fun createTrackSelections(
        definitions: Array<ExoTrackSelection.Definition?>,
        bandwidthMeter: BandwidthMeter,
        mediaPeriodId: MediaSource.MediaPeriodId,
        timeline: Timeline,
    ): Array<ExoTrackSelection?> {
        for (def in definitions) {
            if (def != null && def.tracks.isNotEmpty()) {
                val fmt = def.group.getFormat(def.tracks[0])
                if (snoopAudioCandidate(mediaPeriodId.periodUid, def.group.type, fmt)) {
                    break
                }
            }
        }
        return delegate.createTrackSelections(definitions, bandwidthMeter, mediaPeriodId, timeline)
    }

    internal fun snoopAudioCandidate(
        periodUid: Any,
        trackType: Int,
        format: Format,
    ): Boolean {
        if (trackType == C.TRACK_TYPE_AUDIO || MimeTypes.isAudio(format.sampleMimeType)) {
            cache.put(periodUid, SnoopedAudioFormat.fromFormat(format))
            return true
        }
        return false
    }
}

/**
 * Lightweight [DefaultTrackSelector] subclass providing zero-race encoded audio format snooping
 * and single-shot armed paused zero-offset refill.
 */
@OptIn(UnstableApi::class)
internal class SeparationTrackSelector private constructor(
    context: Context,
    private val snoopedCache: SnoopedAudioFormatCache,
    private val refillGate: PausedCapabilitiesRefillGate,
) : DefaultTrackSelector(
    context,
    FormatSnoopingTrackSelectionFactory(snoopedCache),
), SeparationTrackBridge {

    constructor(context: Context) : this(
        context = context,
        snoopedCache = SnoopedAudioFormatCache(),
        refillGate = PausedCapabilitiesRefillGate(),
    )

    override fun findSnoopedAudioFormat(periodUid: Any?): SnoopedAudioFormat? {
        return snoopedCache.get(periodUid)
    }

    override fun triggerPausedZeroOffsetRefill(listener: AudioSink.Listener?) {
        if (listener == null) return
        refillGate.trigger {
            listener.onAudioCapabilitiesChanged()
        }
    }

    override fun onRendererCapabilitiesChanged(renderer: Renderer) {
        if (refillGate.consumeIfAudioRenderer(renderer.trackType == C.TRACK_TYPE_AUDIO)) {
            invalidateForRendererCapabilitiesChange(renderer)
            return
        }
        super.onRendererCapabilitiesChanged(renderer)
    }

    override fun release() {
        snoopedCache.clear()
        super.release()
    }
}