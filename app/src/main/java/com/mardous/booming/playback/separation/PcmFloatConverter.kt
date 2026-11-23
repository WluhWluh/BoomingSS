package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.PcmEncoding
import com.mardous.booming.core.model.separation.SeparationAudioFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Lossless-symmetric interleaved PCM <-> normalized Float32 converter for all 9 linear PCM
 * encodings supported by Media3.
 *
 * Uses symmetric scaling (`32768f` for 16-bit, `8388608f` for 24-bit, `2147483648.0` for 32-bit)
 * with rounding and hard clamping to avoid attenuation bias and wrap-around pops.
 * Non-finite float inputs/outputs (`NaN`, `±Infinity`) are sanitized to `0f`.
 */
object PcmFloatConverter {

    private const val SCALE_8 = 128.0f
    private const val INV_SCALE_8 = 1.0f / 128.0f
    private const val SCALE_16 = 32_768.0f
    private const val INV_SCALE_16 = 1.0f / 32_768.0f
    private const val SCALE_24 = 8_388_608.0f
    private const val INV_SCALE_24 = 1.0f / 8_388_608.0f
    private const val SCALE_32 = 2_147_483_648.0
    private const val INV_SCALE_32 = 1.0 / 2_147_483_648.0

    private const val INT24_MIN = -8_388_608
    private const val INT24_MAX = 8_388_607

    fun availableFrames(buffer: ByteBuffer, format: SeparationAudioFormat): Int {
        val frameBytes = format.frameSizeBytes
        if (frameBytes <= 0) return 0
        return buffer.remaining() / frameBytes
    }

    /**
     * Reads [frameCount] interleaved frames from [source] (advancing its position) into
     * [dest] starting at [destOffset].
     *
     * @return Number of non-finite (`NaN`/`Infinity`) samples sanitized to `0f` during conversion.
     */
    fun pcmToFloat(
        source: ByteBuffer,
        dest: FloatArray,
        destOffset: Int,
        frameCount: Int,
        channelCount: Int,
        encoding: PcmEncoding,
    ): Int {
        if (frameCount <= 0) return 0
        require(channelCount > 0) { "channelCount must be > 0, got $channelCount" }
        val totalSamples = frameCount * channelCount
        val totalBytes = totalSamples * encoding.bytesPerSample
        require(source.remaining() >= totalBytes) {
            "Insufficient source bytes: remaining=${source.remaining()}, required=$totalBytes"
        }
        require(destOffset >= 0 && destOffset + totalSamples <= dest.size) {
            "dest bounds exceeded: offset=$destOffset, samples=$totalSamples, size=${dest.size}"
        }

        val dup = source.duplicate()
        var outIdx = destOffset
        var nonFiniteCount = 0

        when (encoding) {
            PcmEncoding.PCM_8BIT -> {
                // Android/WAV 8-bit PCM is unsigned [0, 255] centered at 128.
                for (i in 0 until totalSamples) {
                    val unsigned = dup.get().toInt() and 0xFF
                    dest[outIdx++] = (unsigned - 128) * INV_SCALE_8
                }
            }

            PcmEncoding.PCM_16BIT -> {
                dup.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until totalSamples) {
                    dest[outIdx++] = dup.short * INV_SCALE_16
                }
            }

            PcmEncoding.PCM_16BIT_BE -> {
                dup.order(ByteOrder.BIG_ENDIAN)
                for (i in 0 until totalSamples) {
                    dest[outIdx++] = dup.short * INV_SCALE_16
                }
            }

            PcmEncoding.PCM_24BIT -> {
                for (i in 0 until totalSamples) {
                    val b0 = dup.get().toInt() and 0xFF
                    val b1 = dup.get().toInt() and 0xFF
                    val b2 = dup.get().toInt() // sign-extended MSB
                    val sample24 = (b2 shl 16) or (b1 shl 8) or b0
                    dest[outIdx++] = sample24 * INV_SCALE_24
                }
            }

            PcmEncoding.PCM_24BIT_BE -> {
                for (i in 0 until totalSamples) {
                    val b0 = dup.get().toInt() // sign-extended MSB
                    val b1 = dup.get().toInt() and 0xFF
                    val b2 = dup.get().toInt() and 0xFF
                    val sample24 = (b0 shl 16) or (b1 shl 8) or b2
                    dest[outIdx++] = sample24 * INV_SCALE_24
                }
            }

            PcmEncoding.PCM_32BIT -> {
                dup.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until totalSamples) {
                    dest[outIdx++] = (dup.int.toDouble() * INV_SCALE_32).toFloat()
                }
            }

            PcmEncoding.PCM_32BIT_BE -> {
                dup.order(ByteOrder.BIG_ENDIAN)
                for (i in 0 until totalSamples) {
                    dest[outIdx++] = (dup.int.toDouble() * INV_SCALE_32).toFloat()
                }
            }

            PcmEncoding.PCM_FLOAT -> {
                dup.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until totalSamples) {
                    val v = dup.float
                    if (v.isFinite()) {
                        dest[outIdx++] = v
                    } else {
                        nonFiniteCount++
                        dest[outIdx++] = 0f
                    }
                }
            }

            PcmEncoding.PCM_64BIT_FLOAT -> {
                dup.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until totalSamples) {
                    val v = dup.double.toFloat()
                    if (v.isFinite()) {
                        dest[outIdx++] = v
                    } else {
                        nonFiniteCount++
                        dest[outIdx++] = 0f
                    }
                }
            }
        }

        source.position(dup.position())
        return nonFiniteCount
    }

    /**
     * Writes [frameCount] interleaved frames from [source] starting at [sourceOffset] into
     * [dest] (advancing its position). Non-finite samples are safely written as `0`.
     */
    fun floatToPcm(
        source: FloatArray,
        sourceOffset: Int,
        dest: ByteBuffer,
        frameCount: Int,
        channelCount: Int,
        encoding: PcmEncoding,
    ) {
        if (frameCount <= 0) return
        require(channelCount > 0) { "channelCount must be > 0, got $channelCount" }
        val totalSamples = frameCount * channelCount
        val totalBytes = totalSamples * encoding.bytesPerSample
        require(sourceOffset >= 0 && sourceOffset + totalSamples <= source.size) {
            "source bounds exceeded: offset=$sourceOffset, samples=$totalSamples, size=${source.size}"
        }
        require(dest.remaining() >= totalBytes) {
            "Insufficient dest bytes: remaining=${dest.remaining()}, required=$totalBytes"
        }

        val dup = dest.duplicate()
        var inIdx = sourceOffset

        when (encoding) {
            PcmEncoding.PCM_8BIT -> {
                for (i in 0 until totalSamples) {
                    val s = sanitize(source[inIdx++])
                    val q = (s * SCALE_8).roundToInt().coerceIn(-128, 127) + 128
                    dup.put(q.toByte())
                }
            }

            PcmEncoding.PCM_16BIT -> {
                dup.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until totalSamples) {
                    val s = sanitize(source[inIdx++])
                    val q = (s * SCALE_16).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    dup.putShort(q.toShort())
                }
            }

            PcmEncoding.PCM_16BIT_BE -> {
                dup.order(ByteOrder.BIG_ENDIAN)
                for (i in 0 until totalSamples) {
                    val s = sanitize(source[inIdx++])
                    val q = (s * SCALE_16).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    dup.putShort(q.toShort())
                }
            }

            PcmEncoding.PCM_24BIT -> {
                for (i in 0 until totalSamples) {
                    val s = sanitize(source[inIdx++])
                    val q = (s * SCALE_24).roundToInt().coerceIn(INT24_MIN, INT24_MAX)
                    dup.put((q and 0xFF).toByte())
                    dup.put(((q ushr 8) and 0xFF).toByte())
                    dup.put(((q ushr 16) and 0xFF).toByte())
                }
            }

            PcmEncoding.PCM_24BIT_BE -> {
                for (i in 0 until totalSamples) {
                    val s = sanitize(source[inIdx++])
                    val q = (s * SCALE_24).roundToInt().coerceIn(INT24_MIN, INT24_MAX)
                    dup.put(((q ushr 16) and 0xFF).toByte())
                    dup.put(((q ushr 8) and 0xFF).toByte())
                    dup.put((q and 0xFF).toByte())
                }
            }

            PcmEncoding.PCM_32BIT -> {
                dup.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until totalSamples) {
                    val s = sanitize(source[inIdx++])
                    val q = (s.toDouble() * SCALE_32)
                        .roundToLong()
                        .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                        .toInt()
                    dup.putInt(q)
                }
            }

            PcmEncoding.PCM_32BIT_BE -> {
                dup.order(ByteOrder.BIG_ENDIAN)
                for (i in 0 until totalSamples) {
                    val s = sanitize(source[inIdx++])
                    val q = (s.toDouble() * SCALE_32)
                        .roundToLong()
                        .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                        .toInt()
                    dup.putInt(q)
                }
            }

            PcmEncoding.PCM_FLOAT -> {
                dup.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until totalSamples) {
                    dup.putFloat(sanitize(source[inIdx++]))
                }
            }

            PcmEncoding.PCM_64BIT_FLOAT -> {
                dup.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until totalSamples) {
                    dup.putDouble(sanitize(source[inIdx++]).toDouble())
                }
            }
        }

        dest.position(dup.position())
    }

    private fun sanitize(value: Float): Float = if (value.isFinite()) value else 0f
}