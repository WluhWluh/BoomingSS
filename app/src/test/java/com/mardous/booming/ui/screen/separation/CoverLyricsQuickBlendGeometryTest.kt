package com.mardous.booming.ui.screen.separation

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverLyricsQuickBlendGeometryTest {

    @Test
    fun verticalYMapsLinearlyWithNeutralMagneticSnapZone() {
        val height = 100f

        // Endpoints and clamping.
        assertEquals(0.0f, coverLyricsQuickBlendValueForY(-10f, height), 1e-6f)
        assertEquals(0.0f, coverLyricsQuickBlendValueForY(0f, height), 1e-6f)
        assertEquals(1.0f, coverLyricsQuickBlendValueForY(100f, height), 1e-6f)
        assertEquals(1.0f, coverLyricsQuickBlendValueForY(120f, height), 1e-6f)

        // Neutral magnetic snap zone [40%, 60%] -> exact 0.5f.
        assertTrue(coverLyricsQuickBlendIsInNeutralSnapZone(40f, height))
        assertTrue(coverLyricsQuickBlendIsInNeutralSnapZone(50f, height))
        assertTrue(coverLyricsQuickBlendIsInNeutralSnapZone(60f, height))
        assertEquals(0.5f, coverLyricsQuickBlendValueForY(40f, height), 1e-6f)
        assertEquals(0.5f, coverLyricsQuickBlendValueForY(50f, height), 1e-6f)
        assertEquals(0.5f, coverLyricsQuickBlendValueForY(60f, height), 1e-6f)

        // Smooth linear segments outside [40%, 60%].
        assertFalse(coverLyricsQuickBlendIsInNeutralSnapZone(20f, height))
        assertFalse(coverLyricsQuickBlendIsInNeutralSnapZone(80f, height))
        assertEquals(0.25f, coverLyricsQuickBlendValueForY(20f, height), 1e-6f)
        assertEquals(0.75f, coverLyricsQuickBlendValueForY(80f, height), 1e-6f)

        // Non-positive or non-finite inputs fall back safely to unity.
        assertFalse(coverLyricsQuickBlendIsInNeutralSnapZone(50f, 0f))
        assertFalse(coverLyricsQuickBlendIsInNeutralSnapZone(Float.NaN, height))
        assertEquals(0.5f, coverLyricsQuickBlendValueForY(50f, 0f), 1e-6f)
        assertEquals(0.5f, coverLyricsQuickBlendValueForY(Float.NaN, height), 1e-6f)
    }

    @Test
    fun tapZoneSplitsCapsuleCleanlyIntoTopMiddleAndBottomThirds() {
        val height = 120f
        assertEquals(
            CoverLyricsQuickBlendTapZone.TOP_VOCALS,
            coverLyricsQuickBlendTapZone(0f, height),
        )
        assertEquals(
            CoverLyricsQuickBlendTapZone.TOP_VOCALS,
            coverLyricsQuickBlendTapZone(39.9f, height),
        )
        assertEquals(
            CoverLyricsQuickBlendTapZone.CENTER_DISABLE,
            coverLyricsQuickBlendTapZone(40.0f, height),
        )
        assertEquals(
            CoverLyricsQuickBlendTapZone.CENTER_DISABLE,
            coverLyricsQuickBlendTapZone(60.0f, height),
        )
        assertEquals(
            CoverLyricsQuickBlendTapZone.CENTER_DISABLE,
            coverLyricsQuickBlendTapZone(80.0f, height),
        )
        assertEquals(
            CoverLyricsQuickBlendTapZone.BOTTOM_ACCOMPANIMENT,
            coverLyricsQuickBlendTapZone(80.1f, height),
        )
        assertEquals(
            CoverLyricsQuickBlendTapZone.BOTTOM_ACCOMPANIMENT,
            coverLyricsQuickBlendTapZone(120f, height),
        )
    }

    @Test
    fun centerPressShrinksBothHalvesWithoutSofteningOuterCorners() {
        val topPress = coverLyricsQuickBlendPressHeightOffsets(CoverLyricsQuickBlendTapZone.TOP_VOCALS)
        assertEquals(4.dp, topPress.topOffset)
        assertEquals((-4).dp, topPress.bottomOffset)
        assertEquals(
            10.dp,
            coverLyricsQuickBlendOuterCornerRadius(
                isTopTrack = true,
                pressZone = CoverLyricsQuickBlendTapZone.TOP_VOCALS,
                expansion = 1f,
            ),
        )
        assertEquals(
            20.dp,
            coverLyricsQuickBlendOuterCornerRadius(
                isTopTrack = false,
                pressZone = CoverLyricsQuickBlendTapZone.TOP_VOCALS,
                expansion = 1f,
            ),
        )

        val bottomPress = coverLyricsQuickBlendPressHeightOffsets(
            CoverLyricsQuickBlendTapZone.BOTTOM_ACCOMPANIMENT,
        )
        assertEquals((-4).dp, bottomPress.topOffset)
        assertEquals(4.dp, bottomPress.bottomOffset)

        val centerPress = coverLyricsQuickBlendPressHeightOffsets(
            CoverLyricsQuickBlendTapZone.CENTER_DISABLE,
        )
        assertEquals((-4).dp, centerPress.topOffset)
        assertEquals((-4).dp, centerPress.bottomOffset)
        assertEquals(
            20.dp,
            coverLyricsQuickBlendOuterCornerRadius(
                isTopTrack = true,
                pressZone = CoverLyricsQuickBlendTapZone.CENTER_DISABLE,
                expansion = 1f,
            ),
        )
        assertEquals(
            20.dp,
            coverLyricsQuickBlendOuterCornerRadius(
                isTopTrack = false,
                pressZone = CoverLyricsQuickBlendTapZone.CENTER_DISABLE,
                expansion = 1f,
            ),
        )
    }

    @Test
    fun overlayAvoidanceUsesBottomPaddingOnTallScreensAndTrailingClearanceOnShortScreens() {
        // Hidden or collapsed always reports zero avoidance.
        assertEquals(
            CoverLyricsSeparationAvoidance(endClearance = 0.dp, extraBottomPadding = 0.dp),
            coverLyricsSeparationAvoidance(availableHeight = 400.dp, visible = false, expanded = true),
        )
        assertEquals(
            CoverLyricsSeparationAvoidance(endClearance = 0.dp, extraBottomPadding = 0.dp),
            coverLyricsSeparationAvoidance(availableHeight = 400.dp, visible = true, expanded = false),
        )

        // Tall portrait container (120 <= 400 * 0.40 = 160): add bottom padding, keep full width.
        assertEquals(
            CoverLyricsSeparationAvoidance(endClearance = 0.dp, extraBottomPadding = 80.dp),
            coverLyricsSeparationAvoidance(availableHeight = 400.dp, visible = true, expanded = true),
        )

        // Short / landscape container (120 > 240 * 0.40 = 96): keep bottom padding, narrow trailing edge.
        assertEquals(
            CoverLyricsSeparationAvoidance(endClearance = 48.dp, extraBottomPadding = 0.dp),
            coverLyricsSeparationAvoidance(availableHeight = 240.dp, visible = true, expanded = true),
        )
    }
}