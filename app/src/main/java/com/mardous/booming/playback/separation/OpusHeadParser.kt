package com.mardous.booming.playback.separation

/**
 * RFC 7845 `OpusHead` identification-header parser detecting Ambisonics (`mapping_family in {2, 3}`).
 */
internal object OpusHeadParser {

    const val MIME_AUDIO_OPUS: String = "audio/opus"
    const val MIN_OPUS_HEAD_BYTES: Int = 19
    const val CHANNEL_MAPPING_FAMILY_OFFSET: Int = 18

    private val OPUS_HEAD_MAGIC = byteArrayOf(
        'O'.code.toByte(),
        'p'.code.toByte(),
        'u'.code.toByte(),
        's'.code.toByte(),
        'H'.code.toByte(),
        'e'.code.toByte(),
        'a'.code.toByte(),
        'd'.code.toByte(),
    )

    /**
     * Parses the unsigned `channel_mapping_family` byte at offset 18 from a single `OpusHead`
     * header payload, or returns `null` if [header] is missing, truncated, or lacks `"OpusHead"`.
     */
    fun parseChannelMappingFamily(header: ByteArray?): Int? {
        if (header == null || header.size < MIN_OPUS_HEAD_BYTES) return null
        for (i in OPUS_HEAD_MAGIC.indices) {
            if (header[i] != OPUS_HEAD_MAGIC[i]) return null
        }
        return header[CHANNEL_MAPPING_FAMILY_OFFSET].toInt() and 0xFF
    }

    /** Finds and parses the first valid `OpusHead` entry in Media3 `Format.initializationData`. */
    fun parseChannelMappingFamily(initializationData: List<ByteArray>?): Int? {
        if (initializationData.isNullOrEmpty()) return null
        for (i in initializationData.indices) {
            val family = parseChannelMappingFamily(initializationData[i])
            if (family != null) return family
        }
        return null
    }

    /** RFC 8486 defines mapping families `2` (ACN/SN3D) and `3` (projection matrix) as Ambisonics. */
    fun isAmbisonicsMappingFamily(mappingFamily: Int?): Boolean {
        return mappingFamily == 2 || mappingFamily == 3
    }

    /** Returns `true` when [sampleMimeType] is Opus and [initializationData] declares Ambisonics. */
    fun isOpusAmbisonics(
        sampleMimeType: String?,
        initializationData: List<ByteArray>?,
    ): Boolean {
        if (!MIME_AUDIO_OPUS.equals(sampleMimeType, ignoreCase = true)) return false
        return isAmbisonicsMappingFamily(parseChannelMappingFamily(initializationData))
    }
}