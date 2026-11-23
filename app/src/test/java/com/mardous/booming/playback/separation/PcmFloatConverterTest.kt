package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.PcmEncoding
import com.mardous.booming.core.model.separation.SeparationAudioFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcmFloatConverterTest {

    @Test
    fun `PCM_8BIT round-trips all 256 byte values bit-exactly`() {
        val raw = ByteArray(256) { it.toByte() }
        val src = ByteBuffer.wrap(raw)
        val floats = FloatArray(256)
        val nf = PcmFloatConverter.pcmToFloat(src, floats, 0, frameCount = 128, channelCount = 2, encoding = PcmEncoding.PCM_8BIT)
        assertEquals(0, nf)
        assertEquals(256, src.position())
        assertEquals(-1.0f, floats[0], 0f)
        assertEquals(0.0f, floats[128], 0f)
        assertEquals(127f / 128f, floats[255], 0f)

        val dst = ByteBuffer.allocate(256)
        PcmFloatConverter.floatToPcm(floats, 0, dst, frameCount = 128, channelCount = 2, encoding = PcmEncoding.PCM_8BIT)
        assertArrayEquals(raw, dst.array())
    }

    @Test
    fun `PCM_16BIT LE and BE round-trip extreme and typical samples bit-exactly`() {
        val samples = shortArrayOf(Short.MIN_VALUE, -16384, -1, 0, 1, 16384, Short.MAX_VALUE, -12345)
        for ((enc, order) in listOf(
            PcmEncoding.PCM_16BIT to ByteOrder.LITTLE_ENDIAN,
            PcmEncoding.PCM_16BIT_BE to ByteOrder.BIG_ENDIAN,
        )) {
            val src = ByteBuffer.allocate(samples.size * 2).order(order)
            samples.forEach { src.putShort(it) }
            src.flip()
            // Deliberately set opposite buffer order to verify converter doesn't mutate caller order
            val callerOrder = if (order == ByteOrder.LITTLE_ENDIAN) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
            src.order(callerOrder)

            val floats = FloatArray(samples.size)
            PcmFloatConverter.pcmToFloat(src, floats, 0, frameCount = 4, channelCount = 2, encoding = enc)
            assertEquals(callerOrder, src.order())
            assertEquals(-1.0f, floats[0], 0f)
            assertEquals(0.0f, floats[3], 0f)

            val dst = ByteBuffer.allocate(samples.size * 2).order(callerOrder)
            PcmFloatConverter.floatToPcm(floats, 0, dst, frameCount = 4, channelCount = 2, encoding = enc)
            assertEquals(callerOrder, dst.order())
            assertArrayEquals(src.array(), dst.array())
        }
    }

    @Test
    fun `PCM_24BIT LE and BE round-trip full signed 24-bit boundaries bit-exactly`() {
        val samples = intArrayOf(-8_388_608, -4_194_304, -1, 0, 1, 4_194_304, 8_388_607, -3_210_987)
        for (enc in listOf(PcmEncoding.PCM_24BIT, PcmEncoding.PCM_24BIT_BE)) {
            val src = ByteBuffer.allocate(samples.size * 3)
            for (v in samples) {
                if (enc == PcmEncoding.PCM_24BIT) {
                    src.put((v and 0xFF).toByte())
                    src.put(((v ushr 8) and 0xFF).toByte())
                    src.put(((v ushr 16) and 0xFF).toByte())
                } else {
                    src.put(((v ushr 16) and 0xFF).toByte())
                    src.put(((v ushr 8) and 0xFF).toByte())
                    src.put((v and 0xFF).toByte())
                }
            }
            src.flip()

            val floats = FloatArray(samples.size)
            PcmFloatConverter.pcmToFloat(src, floats, 0, frameCount = 4, channelCount = 2, encoding = enc)
            assertEquals(-1.0f, floats[0], 0f)
            assertEquals(0.0f, floats[3], 0f)

            val dst = ByteBuffer.allocate(samples.size * 3)
            PcmFloatConverter.floatToPcm(floats, 0, dst, frameCount = 4, channelCount = 2, encoding = enc)
            assertArrayEquals(src.array(), dst.array())
        }
    }

    @Test
    fun `PCM_32BIT LE and BE preserve extremes without wrap-around overflow`() {
        val samples = intArrayOf(Int.MIN_VALUE, -1_073_741_824, 0, 1_073_741_824, Int.MAX_VALUE, -536_870_912)
        for ((enc, order) in listOf(
            PcmEncoding.PCM_32BIT to ByteOrder.LITTLE_ENDIAN,
            PcmEncoding.PCM_32BIT_BE to ByteOrder.BIG_ENDIAN,
        )) {
            val src = ByteBuffer.allocate(samples.size * 4).order(order)
            samples.forEach { src.putInt(it) }
            src.flip()

            val floats = FloatArray(samples.size)
            PcmFloatConverter.pcmToFloat(src, floats, 0, frameCount = 3, channelCount = 2, encoding = enc)
            assertEquals(-1.0f, floats[0], 0f)
            assertEquals(0.0f, floats[2], 0f)
            assertEquals(1.0f, floats[4], 1e-6f)

            val dst = ByteBuffer.allocate(samples.size * 4).order(order)
            PcmFloatConverter.floatToPcm(floats, 0, dst, frameCount = 3, channelCount = 2, encoding = enc)
            dst.flip()
            assertEquals(Int.MIN_VALUE, dst.int)
            assertEquals(-1_073_741_824, dst.int)
            assertEquals(0, dst.int)
            assertEquals(1_073_741_824, dst.int)
            assertEquals(Int.MAX_VALUE, dst.int) // must clamp to MAX_VALUE, never wrap to MIN_VALUE
            assertEquals(-536_870_912, dst.int)
        }
    }

    @Test
    fun `PCM_FLOAT and PCM_64BIT_FLOAT sanitize NaN and Infinity on read and write`() {
        // Float32 read sanitization (reproduces Samsung c2.sec.flac.decoder float NaNs)
        val f32Src = ByteBuffer.allocate(5 * 4).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(0.25f)
            .putFloat(Float.NaN)
            .putFloat(Float.POSITIVE_INFINITY)
            .putFloat(Float.NEGATIVE_INFINITY)
            .putFloat(-0.5f)
            .apply { flip() }
        val f32Out = FloatArray(5)
        val nf32 = PcmFloatConverter.pcmToFloat(f32Src, f32Out, 0, frameCount = 5, channelCount = 1, encoding = PcmEncoding.PCM_FLOAT)
        assertEquals(3, nf32)
        assertArrayEquals(floatArrayOf(0.25f, 0f, 0f, 0f, -0.5f), f32Out, 0f)

        // Float64 read & write sanitization
        val f64Src = ByteBuffer.allocate(4 * 8).order(ByteOrder.LITTLE_ENDIAN)
            .putDouble(0.75)
            .putDouble(Double.NaN)
            .putDouble(Double.POSITIVE_INFINITY)
            .putDouble(-0.125)
            .apply { flip() }
        val f64Out = FloatArray(4)
        val nf64 = PcmFloatConverter.pcmToFloat(f64Src, f64Out, 0, frameCount = 2, channelCount = 2, encoding = PcmEncoding.PCM_64BIT_FLOAT)
        assertEquals(2, nf64)
        assertArrayEquals(floatArrayOf(0.75f, 0f, 0f, -0.125f), f64Out, 0f)

        // Float write clamps/sanitizes non-finite to 0
        val badFloats = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0.5f)
        val f32Dst = ByteBuffer.allocate(4 * 4).order(ByteOrder.LITTLE_ENDIAN)
        PcmFloatConverter.floatToPcm(badFloats, 0, f32Dst, frameCount = 2, channelCount = 2, encoding = PcmEncoding.PCM_FLOAT)
        f32Dst.flip()
        assertEquals(0f, f32Dst.float, 0f)
        assertEquals(0f, f32Dst.float, 0f)
        assertEquals(0f, f32Dst.float, 0f)
        assertEquals(0.5f, f32Dst.float, 0f)
    }

    @Test
    fun `floatToPcm hard-clamps out-of-range floats without wrap-around`() {
        val hot = floatArrayOf(1.5f, -1.5f, Float.NaN, Float.POSITIVE_INFINITY)
        val dst16 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        PcmFloatConverter.floatToPcm(hot, 0, dst16, frameCount = 2, channelCount = 2, encoding = PcmEncoding.PCM_16BIT)
        dst16.flip()
        assertEquals(Short.MAX_VALUE, dst16.short)
        assertEquals(Short.MIN_VALUE, dst16.short)
        assertEquals(0.toShort(), dst16.short)
        assertEquals(0.toShort(), dst16.short)

        val fmt = SeparationAudioFormat(48_000, 6, PcmEncoding.PCM_24BIT)
        assertEquals(18, fmt.frameSizeBytes)
        assertEquals(2, PcmFloatConverter.availableFrames(ByteBuffer.allocate(40), fmt))
    }
}