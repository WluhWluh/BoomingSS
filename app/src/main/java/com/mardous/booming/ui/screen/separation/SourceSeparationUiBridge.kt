package com.mardous.booming.ui.screen.separation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.fragment.app.FragmentManager

/**
 * Minimal cross-flavor UI bridge allowing upstream cover-lyrics screens to mount optional
 * source-separation controls and open the control bottom sheet without depending on
 * flavor-specific runtime, layout geometry, or UI implementations.
 */
interface SourceSeparationUiBridge {
    /**
     * Renders the cover-lyrics separation control when enabled in user preferences.
     *
     * @param modifier Layout modifier supplied by the host overlay container.
     * @param availableHeight Available height of the host cover-lyrics container.
     * @param onAvoidanceChanged Reports requested trailing clearance and extra bottom padding
     * whenever the control's layout footprint changes.
     * @param onOpenSheet Callback invoked to open the full control sheet; `expandSetupIfNotReady`
     * indicates the user tapped while model or runtime setup is incomplete.
     */
    @Composable
    fun CoverLyricsQuickControl(
        modifier: Modifier,
        availableHeight: Dp,
        onAvoidanceChanged: (endClearance: Dp, extraBottomPadding: Dp) -> Unit,
        onOpenSheet: (expandSetupIfNotReady: Boolean) -> Unit,
    )

    /**
     * Opens the single-page source separation control bottom sheet if not already shown.
     */
    fun openControlSheet(
        fragmentManager: FragmentManager,
        expandSetupIfNotReady: Boolean = false,
    )
}