package com.mardous.booming.core.model.separation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceSeparationMixCurveTest {

    @Test
    fun gainsForBlendMatchesBidirectionalKeyPoints() {
        val pureVocal = SourceSeparationMixCurve.gainsForBlend(0.0f)
        assertEquals(1.0f, pureVocal.vocalGain, 1e-6f)
        assertEquals(0.0f, pureVocal.accompGain, 1e-6f)

        val vocalHeavy = SourceSeparationMixCurve.gainsForBlend(0.25f)
        assertEquals(1.0f, vocalHeavy.vocalGain, 1e-6f)
        assertEquals(0.5f, vocalHeavy.accompGain, 1e-6f)

        val center = SourceSeparationMixCurve.gainsForBlend(0.5f)
        assertEquals(SourceSeparationMixCurve.UNITY_GAINS, center)

        val accompHeavy = SourceSeparationMixCurve.gainsForBlend(0.75f)
        assertEquals(0.5f, accompHeavy.vocalGain, 1e-6f)
        assertEquals(1.0f, accompHeavy.accompGain, 1e-6f)

        val pureAccomp = SourceSeparationMixCurve.gainsForBlend(1.0f)
        assertEquals(0.0f, pureAccomp.vocalGain, 1e-6f)
        assertEquals(1.0f, pureAccomp.accompGain, 1e-6f)
    }

    @Test
    fun gainsAreMonotonicAcrossFullSliderRange() {
        var prev = SourceSeparationMixCurve.gainsForBlend(0.0f)
        for (step in 1..100) {
            val current = SourceSeparationMixCurve.gainsForBlend(step / 100.0f)
            assertTrue("vocalGain must be non-increasing at step=$step", current.vocalGain <= prev.vocalGain + 1e-6f)
            assertTrue("accompGain must be non-decreasing at step=$step", current.accompGain >= prev.accompGain - 1e-6f)
            assertTrue("at least one stem must remain unity", current.vocalGain == 1.0f || current.accompGain == 1.0f)
            prev = current
        }
    }

    @Test
    fun outOfRangeAndNonFiniteBlendsAreSanitizedSafely() {
        assertEquals(SourceSeparationMixCurve.gainsForBlend(0.0f), SourceSeparationMixCurve.gainsForBlend(-0.5f))
        assertEquals(SourceSeparationMixCurve.gainsForBlend(1.0f), SourceSeparationMixCurve.gainsForBlend(2.5f))
        assertEquals(SourceSeparationMixCurve.UNITY_GAINS, SourceSeparationMixCurve.gainsForBlend(Float.NaN))
        assertEquals(SourceSeparationMixCurve.UNITY_GAINS, SourceSeparationMixCurve.gainsForBlend(Float.POSITIVE_INFINITY))
        assertEquals(SourceSeparationMixCurve.UNITY_GAINS, SourceSeparationMixCurve.gainsForBlend(Float.NEGATIVE_INFINITY))
    }
}