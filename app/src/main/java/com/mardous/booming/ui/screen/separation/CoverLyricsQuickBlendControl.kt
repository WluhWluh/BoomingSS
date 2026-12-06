package com.mardous.booming.ui.screen.separation

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mardous.booming.R
import com.mardous.booming.core.model.separation.SourceSeparationMixCurve
import com.mardous.booming.core.model.separation.SourceSeparationUiState
import com.mardous.booming.playback.separation.SourceSeparationController
import kotlinx.coroutines.flow.first

internal enum class CoverLyricsQuickBlendTapZone {
    TOP_VOCALS,
    CENTER_DISABLE,
    BOTTOM_ACCOMPANIMENT,
}

internal data class CoverLyricsSeparationAvoidance(
    val endClearance: Dp,
    val extraBottomPadding: Dp,
)

internal data class CoverLyricsPressHeightOffsets(
    val topOffset: Dp,
    val bottomOffset: Dp,
)

/**
 * Stateful cover-lyrics separation control bound to [SourceSeparationController].
 */
@Composable
fun CoverLyricsSourceSeparationControl(
    controller: SourceSeparationController,
    availableHeight: Dp,
    onAvoidanceChanged: (endClearance: Dp, extraBottomPadding: Dp) -> Unit,
    onOpenSheet: (expandSetupIfNotReady: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by controller.uiState.collectAsStateWithLifecycle()
    CoverLyricsQuickBlendControl(
        uiState = uiState,
        availableHeight = availableHeight,
        onAvoidanceChanged = onAvoidanceChanged,
        onEnable = { controller.setEnabled(true) },
        onDisable = { controller.setEnabled(false) },
        onBlendPreview = controller::previewBlend,
        onBlendCommit = controller::commitBlend,
        onOpenSheet = onOpenSheet,
        modifier = modifier,
    )
}

/**
 * Expandable vertical 2-stem vocal/accompaniment quick blend control hosted on cover lyrics.
 *
 * Touch interaction supports tap-to-enable (or setup redirect when not ready), vertical dragging
 * with neutral-center haptic snapping, 3-zone taps (top = vocals, middle = disable, bottom =
 * accompaniment), and long-press to open the full control sheet. For TalkBack accessibility, the
 * entire control footprint is exposed as a single clickable button that opens the control sheet.
 */
@Composable
internal fun CoverLyricsQuickBlendControl(
    uiState: SourceSeparationUiState,
    availableHeight: Dp,
    onAvoidanceChanged: (endClearance: Dp, extraBottomPadding: Dp) -> Unit,
    onEnable: () -> Unit,
    onDisable: () -> Unit,
    onBlendPreview: (Float) -> Unit,
    onBlendCommit: (Float) -> Unit,
    onOpenSheet: (expandSetupIfNotReady: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val visible = uiState.quickControlsVisible
    val expanded = visible && uiState.enabled
    val currentOnAvoidanceChanged by rememberUpdatedState(onAvoidanceChanged)

    LaunchedEffect(visible, expanded, availableHeight) {
        val avoidance = coverLyricsSeparationAvoidance(
            availableHeight = availableHeight,
            visible = visible,
            expanded = expanded,
        )
        currentOnAvoidanceChanged(avoidance.endClearance, avoidance.extraBottomPadding)
    }
    DisposableEffect(Unit) {
        onDispose {
            currentOnAvoidanceChanged(0.dp, 0.dp)
        }
    }

    if (!visible) return

    var dragBlend by remember {
        mutableFloatStateOf(SourceSeparationMixCurve.sanitizeBlend(uiState.liveBlend))
    }
    var dragging by remember { mutableStateOf(false) }

    LaunchedEffect(uiState.liveBlend, expanded, dragging) {
        if (!dragging) {
            dragBlend = SourceSeparationMixCurve.sanitizeBlend(uiState.liveBlend)
        }
        if (!expanded) {
            dragging = false
        }
    }

    val transition = updateTransition(targetState = expanded, label = "CoverLyricsQuickBlend")
    val height by transition.animateDp(
        transitionSpec = { coverLyricsDpTransitionSpec() },
        label = "capsuleHeight",
    ) { isExpanded ->
        if (isExpanded) CoverLyricsQuickBlendSliderHeight else CoverLyricsButtonSize
    }
    val centerGap by transition.animateDp(
        transitionSpec = { coverLyricsDpTransitionSpec() },
        label = "centerGap",
    ) { isExpanded ->
        if (isExpanded) CoverLyricsQuickBlendCenterGap else 0.dp
    }
    val innerCornerRadius by transition.animateDp(
        transitionSpec = { coverLyricsDpTransitionSpec() },
        label = "innerCornerRadius",
    ) { isExpanded ->
        if (isExpanded) CoverLyricsQuickBlendInnerCornerRadius else 0.dp
    }
    val buttonBackgroundAlpha by transition.animateFloat(
        transitionSpec = { coverLyricsFloatTransitionSpec() },
        label = "buttonBackgroundAlpha",
    ) { isExpanded ->
        if (isExpanded) 0f else 1f
    }
    val trackAlpha by transition.animateFloat(
        transitionSpec = { coverLyricsFloatTransitionSpec() },
        label = "trackAlpha",
    ) { isExpanded ->
        if (isExpanded) 0.1f else 0f
    }
    val collapsedIconAlpha by transition.animateFloat(
        transitionSpec = { coverLyricsFloatTransitionSpec() },
        label = "collapsedIconAlpha",
    ) { isExpanded ->
        if (isExpanded) 0f else 1f
    }
    val endpointIconAlpha by transition.animateFloat(
        transitionSpec = { coverLyricsFloatTransitionSpec() },
        label = "endpointIconAlpha",
    ) { isExpanded ->
        if (isExpanded) 1f else 0f
    }
    val endpointIconOffset by transition.animateDp(
        transitionSpec = { coverLyricsDpTransitionSpec() },
        label = "endpointIconOffset",
    ) { isExpanded ->
        if (isExpanded) CoverLyricsQuickBlendEndpointIconOffset else 0.dp
    }
    val unsupportedDimAlpha by animateFloatAsState(
        targetValue = if (uiState.isUnsupportedTrack) UnsupportedControlAlpha else 1f,
        animationSpec = coverLyricsFloatTransitionSpec(),
        label = "unsupportedDimAlpha",
    )

    val pressEffect = rememberCoverLyricsPressEffectState()
    val collapsedInteractionSource = remember { MutableInteractionSource() }
    val segmentInteractionSources = remember {
        List(2) { MutableInteractionSource() }
    }
    val pressExpansion = pressEffect.expansion.value
    val pressOffsets = remember(pressEffect.pressZone) {
        coverLyricsQuickBlendPressHeightOffsets(pressEffect.pressZone)
    }

    val colorScheme = MaterialTheme.colorScheme
    val progressColor = colorScheme.onSurface
    val displayedBlend = dragBlend
    val baseTrackHeight = ((height - centerGap) / 2).coerceAtLeast(0.dp)
    val topTrackHeight = (baseTrackHeight + pressOffsets.topOffset * pressExpansion)
        .coerceAtLeast(0.dp)
    val bottomTrackHeight = (baseTrackHeight + pressOffsets.bottomOffset * pressExpansion)
        .coerceAtLeast(0.dp)
    val topOuterCornerRadius = coverLyricsQuickBlendOuterCornerRadius(
        isTopTrack = true,
        pressZone = pressEffect.pressZone,
        expansion = pressExpansion,
    )
    val bottomOuterCornerRadius = coverLyricsQuickBlendOuterCornerRadius(
        isTopTrack = false,
        pressZone = pressEffect.pressZone,
        expansion = pressExpansion,
    )

    val vocalsFillFraction = ((NeutralBlend - displayedBlend) / NeutralBlend).coerceIn(0f, 1f)
    val accompanimentFillFraction =
        ((displayedBlend - NeutralBlend) / NeutralBlend).coerceIn(0f, 1f)
    val vocalsFillHeight = topTrackHeight * vocalsFillFraction
    val accompanimentFillHeight = bottomTrackHeight * accompanimentFillFraction

    val topIconFillHeight = (
        CoverLyricsQuickBlendEndpointIconOffset + CoverLyricsQuickBlendIconSize -
            maxOf(
                CoverLyricsQuickBlendEndpointIconOffset,
                topTrackHeight - vocalsFillHeight,
            )
        ).coerceIn(0.dp, CoverLyricsQuickBlendIconSize)
    val bottomIconTopInTrack = bottomTrackHeight -
        CoverLyricsQuickBlendEndpointIconOffset -
        CoverLyricsQuickBlendIconSize
    val bottomIconFillHeight = (accompanimentFillHeight - bottomIconTopInTrack)
        .coerceIn(0.dp, CoverLyricsQuickBlendIconSize)

    val topTrackShape = RoundedCornerShape(
        topStart = topOuterCornerRadius,
        topEnd = topOuterCornerRadius,
        bottomStart = innerCornerRadius,
        bottomEnd = innerCornerRadius,
    )
    val bottomTrackShape = RoundedCornerShape(
        topStart = innerCornerRadius,
        topEnd = innerCornerRadius,
        bottomStart = bottomOuterCornerRadius,
        bottomEnd = bottomOuterCornerRadius,
    )

    val accessibilityDescription = stringResource(R.string.separation_control_cd)
    val accessibilityOpenLabel = stringResource(R.string.separation_control_action_open)
    val accessibilityStateDescription = when {
        !uiState.isReadyToEnable -> stringResource(R.string.separation_control_state_setup_required)
        uiState.isUnsupportedTrack -> stringResource(R.string.separation_control_state_unavailable)
        uiState.enabled -> stringResource(R.string.separation_control_state_on)
        else -> stringResource(R.string.separation_control_state_off)
    }

    val viewConfiguration = LocalViewConfiguration.current
    val touchSlop = viewConfiguration.touchSlop
    val longPressTimeoutMillis = viewConfiguration.longPressTimeoutMillis
    val hapticFeedback = LocalHapticFeedback.current
    val view = LocalView.current
    val density = LocalDensity.current
    val slotInsetPx = with(density) { CoverLyricsControlSlotInset.toPx() }
    val expandedGapPx = with(density) { CoverLyricsQuickBlendCenterGap.toPx() }

    val currentDisplayedBlend by rememberUpdatedState(displayedBlend)
    val currentIsReadyToEnable by rememberUpdatedState(uiState.isReadyToEnable)
    val currentOnEnable by rememberUpdatedState(onEnable)
    val currentOnDisable by rememberUpdatedState(onDisable)
    val currentOnBlendPreview by rememberUpdatedState(onBlendPreview)
    val currentOnBlendCommit by rememberUpdatedState(onBlendCommit)
    val currentOnOpenSheet by rememberUpdatedState(onOpenSheet)

    val gestureModifier = Modifier.pointerInput(
        expanded,
        touchSlop,
        longPressTimeoutMillis,
        hapticFeedback,
        view,
        slotInsetPx,
        expandedGapPx,
    ) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val pointerId = down.id
            val contentWidthPx = (size.width - slotInsetPx * 2f).coerceAtLeast(1f)
            val contentHeightPx = (size.height - slotInsetPx * 2f).coerceAtLeast(1f)

            fun toContentPosition(raw: Offset): Offset = Offset(
                x = (raw.x - slotInsetPx).coerceIn(0f, contentWidthPx),
                y = (raw.y - slotInsetPx).coerceIn(0f, contentHeightPx),
            )

            val downContentPos = toContentPosition(down.position)
            val pressedZone = if (expanded) {
                coverLyricsQuickBlendTapZone(downContentPos.y, contentHeightPx)
            } else {
                null
            }

            val activePress = when {
                !expanded -> startPressInteraction(
                    interactionSource = collapsedInteractionSource,
                    position = downContentPos,
                )

                pressedZone == CoverLyricsQuickBlendTapZone.TOP_VOCALS -> {
                    val segmentHeightPx = ((contentHeightPx - expandedGapPx) / 2f).coerceAtLeast(1f)
                    startPressInteraction(
                        interactionSource = segmentInteractionSources[0],
                        position = Offset(
                            x = downContentPos.x,
                            y = downContentPos.y.coerceIn(0f, segmentHeightPx),
                        ),
                    )
                }

                pressedZone == CoverLyricsQuickBlendTapZone.BOTTOM_ACCOMPANIMENT -> {
                    val segmentHeightPx = ((contentHeightPx - expandedGapPx) / 2f).coerceAtLeast(1f)
                    val bottomTop = segmentHeightPx + expandedGapPx
                    startPressInteraction(
                        interactionSource = segmentInteractionSources[1],
                        position = Offset(
                            x = downContentPos.x,
                            y = (downContentPos.y - bottomTop).coerceIn(0f, segmentHeightPx),
                        ),
                    )
                }

                else -> null
            }

            if (pressedZone != null) {
                pressEffect.press(pressedZone)
            }

            var releasedChange: PointerInputChange? = null
            var dragStartChange: PointerInputChange? = null
            var latestBlend = currentDisplayedBlend
            var wasInNeutralSnapZone = coverLyricsQuickBlendIsInNeutralSnapZone(
                y = downContentPos.y,
                heightPx = contentHeightPx,
            )

            fun updateDrag(change: PointerInputChange) {
                val posY = (change.position.y - slotInsetPx).coerceIn(0f, contentHeightPx)
                latestBlend = coverLyricsQuickBlendValueForY(
                    y = posY,
                    heightPx = contentHeightPx,
                )
                val isInNeutralSnapZone = coverLyricsQuickBlendIsInNeutralSnapZone(
                    y = posY,
                    heightPx = contentHeightPx,
                )
                if (!wasInNeutralSnapZone && isInNeutralSnapZone) {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.Confirm)
                }
                wasInNeutralSnapZone = isInNeutralSnapZone
                dragBlend = latestBlend
                currentOnBlendPreview(latestBlend)
                change.consume()
            }

            val longPressReached = withTimeoutOrNull(longPressTimeoutMillis) {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes
                        .firstOrNull { it.id == pointerId }
                        ?: continue

                    if (!change.pressed) {
                        releasedChange = change
                        return@withTimeoutOrNull false
                    }

                    if ((change.position - down.position).getDistance() > touchSlop) {
                        dragStartChange = change
                        return@withTimeoutOrNull false
                    }
                }
            } == null

            when {
                longPressReached -> {
                    cancelPressInteraction(activePress)
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    view.postOnAnimationDelayed(
                        { pressEffect.release() },
                        LongPressReturnStartDelayMs,
                    )
                    currentOnOpenSheet(!currentIsReadyToEnable)
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes
                            .firstOrNull { it.id == pointerId }
                            ?: continue
                        change.consume()
                        if (!change.pressed) break
                    }
                }

                releasedChange != null -> {
                    pressEffect.release()
                    releasePressInteraction(activePress)
                    val upY = (releasedChange.position.y - slotInsetPx).coerceIn(0f, contentHeightPx)
                    if (expanded) {
                        when (coverLyricsQuickBlendTapZone(upY, contentHeightPx)) {
                            CoverLyricsQuickBlendTapZone.TOP_VOCALS ->
                                currentOnBlendCommit(SourceSeparationMixCurve.PURE_VOCAL_BLEND)

                            CoverLyricsQuickBlendTapZone.CENTER_DISABLE ->
                                currentOnDisable()

                            CoverLyricsQuickBlendTapZone.BOTTOM_ACCOMPANIMENT ->
                                currentOnBlendCommit(SourceSeparationMixCurve.PURE_ACCOMP_BLEND)
                        }
                    } else if (!currentIsReadyToEnable) {
                        currentOnOpenSheet(true)
                    } else {
                        currentOnEnable()
                    }
                }

                expanded && dragStartChange != null -> {
                    pressEffect.release()
                    cancelPressInteraction(activePress)
                    dragging = true
                    try {
                        updateDrag(dragStartChange)
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes
                                .firstOrNull { it.id == pointerId }
                                ?: continue
                            if (!change.pressed) {
                                dragBlend = latestBlend
                                currentOnBlendCommit(latestBlend)
                                change.consume()
                                break
                            }
                            updateDrag(change)
                        }
                    } finally {
                        dragging = false
                    }
                }

                dragStartChange != null -> {
                    pressEffect.release()
                    cancelPressInteraction(activePress)
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes
                            .firstOrNull { it.id == pointerId }
                            ?: continue
                        if (!change.pressed) break
                    }
                }
            }
        }
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(
                width = CoverLyricsControlSlotSize,
                height = height + CoverLyricsControlSlotInset * 2,
            )
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = accessibilityDescription
                stateDescription = accessibilityStateDescription
                onClick(label = accessibilityOpenLabel) {
                    currentOnOpenSheet(!currentIsReadyToEnable)
                    true
                }
            }
            .then(gestureModifier),
    ) {
        Box(
            modifier = Modifier
                .size(
                    width = CoverLyricsButtonSize,
                    height = height,
                )
                .alpha(unsupportedDimAlpha),
        ) {
            // Top vocals track (fills upward from center divider).
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(topTrackHeight)
                    .background(progressColor.copy(alpha = trackAlpha), topTrackShape)
                    .clip(topTrackShape),
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(vocalsFillHeight)
                        .background(progressColor.copy(alpha = endpointIconAlpha)),
                )
            }

            // Bottom accompaniment track (fills downward from center divider).
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(bottomTrackHeight)
                    .background(progressColor.copy(alpha = trackAlpha), bottomTrackShape)
                    .clip(bottomTrackShape),
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(accompanimentFillHeight)
                        .background(progressColor.copy(alpha = endpointIconAlpha)),
                )
            }

            CoverLyricsQuickBlendEndpointIcon(
                painter = painterResource(R.drawable.ic_mic_24dp),
                unfilledColor = progressColor,
                filledColor = colorScheme.surface,
                filledHeight = topIconFillHeight,
                fillFromTop = false,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset { IntOffset(0, endpointIconOffset.roundToPx()) }
                    .alpha(endpointIconAlpha),
            )

            CoverLyricsQuickBlendEndpointIcon(
                painter = painterResource(R.drawable.ic_music_note_24dp),
                unfilledColor = progressColor,
                filledColor = colorScheme.surface,
                filledHeight = bottomIconFillHeight,
                fillFromTop = true,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset { IntOffset(0, -endpointIconOffset.roundToPx()) }
                    .alpha(endpointIconAlpha),
            )

            CoverLyricsSplitRippleOverlay(
                interactionSource = segmentInteractionSources[0],
                filledFraction = vocalsFillFraction,
                fillFromTop = false,
                unfilledRippleColor = progressColor,
                filledRippleColor = colorScheme.surface,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(topTrackHeight)
                    .clip(topTrackShape),
            )

            CoverLyricsSplitRippleOverlay(
                interactionSource = segmentInteractionSources[1],
                filledFraction = accompanimentFillFraction,
                fillFromTop = true,
                unfilledRippleColor = progressColor,
                filledRippleColor = colorScheme.surface,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(bottomTrackHeight)
                    .clip(bottomTrackShape),
            )

            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(progressColor.copy(alpha = buttonBackgroundAlpha), CircleShape)
                    .clip(CircleShape)
                    .hoverable(
                        interactionSource = collapsedInteractionSource,
                        enabled = !expanded,
                    )
                    .indication(
                        interactionSource = collapsedInteractionSource,
                        indication = ripple(color = colorScheme.surface),
                    ),
            )

            Icon(
                painter = painterResource(R.drawable.ic_stem_blend_outline_24dp),
                contentDescription = null,
                tint = colorScheme.surface,
                modifier = Modifier
                    .align(Alignment.Center)
                    .alpha(collapsedIconAlpha),
            )
        }
    }
}

// -----------------------------------------------------------------------------
// Pure Geometry & Mapping Functions (covered by JVM unit tests)
// -----------------------------------------------------------------------------

internal fun coverLyricsQuickBlendIsInNeutralSnapZone(y: Float, heightPx: Float): Boolean {
    if (heightPx <= 0f || !y.isFinite()) return false
    val rawBlend = (y / heightPx).coerceIn(0f, 1f)
    val snapStart = NeutralBlend - NeutralSnapThreshold
    val snapEnd = NeutralBlend + NeutralSnapThreshold
    return rawBlend in snapStart..snapEnd
}

internal fun coverLyricsQuickBlendValueForY(y: Float, heightPx: Float): Float {
    if (heightPx <= 0f || !y.isFinite()) return NeutralBlend
    val rawBlend = (y / heightPx).coerceIn(0f, 1f)
    val snapStart = NeutralBlend - NeutralSnapThreshold
    val snapEnd = NeutralBlend + NeutralSnapThreshold
    return when {
        rawBlend < snapStart -> (rawBlend / snapStart) * NeutralBlend
        rawBlend > snapEnd -> NeutralBlend + ((rawBlend - snapEnd) / (1f - snapEnd)) * NeutralBlend
        else -> NeutralBlend
    }
}

internal fun coverLyricsQuickBlendTapZone(
    y: Float,
    heightPx: Float,
): CoverLyricsQuickBlendTapZone {
    if (heightPx <= 0f || !y.isFinite()) return CoverLyricsQuickBlendTapZone.CENTER_DISABLE
    val clampedY = y.coerceIn(0f, heightPx)
    val topThird = heightPx / 3f
    val bottomThird = topThird * 2f
    return when {
        clampedY < topThird -> CoverLyricsQuickBlendTapZone.TOP_VOCALS
        clampedY > bottomThird -> CoverLyricsQuickBlendTapZone.BOTTOM_ACCOMPANIMENT
        else -> CoverLyricsQuickBlendTapZone.CENTER_DISABLE
    }
}

internal fun coverLyricsQuickBlendPressHeightOffsets(
    pressZone: CoverLyricsQuickBlendTapZone?,
): CoverLyricsPressHeightOffsets = when (pressZone) {
    CoverLyricsQuickBlendTapZone.TOP_VOCALS -> CoverLyricsPressHeightOffsets(
        topOffset = SegmentTapEndExpansion,
        bottomOffset = -SegmentTapEndExpansion,
    )

    CoverLyricsQuickBlendTapZone.BOTTOM_ACCOMPANIMENT -> CoverLyricsPressHeightOffsets(
        topOffset = -SegmentTapEndExpansion,
        bottomOffset = SegmentTapEndExpansion,
    )

    CoverLyricsQuickBlendTapZone.CENTER_DISABLE -> CoverLyricsPressHeightOffsets(
        topOffset = -SegmentTapCenterShrink,
        bottomOffset = -SegmentTapCenterShrink,
    )

    null -> CoverLyricsPressHeightOffsets(topOffset = 0.dp, bottomOffset = 0.dp)
}

internal fun coverLyricsQuickBlendOuterCornerRadius(
    isTopTrack: Boolean,
    pressZone: CoverLyricsQuickBlendTapZone?,
    expansion: Float,
): Dp {
    val baseCorner = CoverLyricsButtonSize / 2
    val matchesZone = (isTopTrack && pressZone == CoverLyricsQuickBlendTapZone.TOP_VOCALS) ||
        (!isTopTrack && pressZone == CoverLyricsQuickBlendTapZone.BOTTOM_ACCOMPANIMENT)
    if (!matchesZone) return baseCorner
    val clamped = expansion.coerceIn(0f, 1f)
    return baseCorner + (SegmentTapEndCornerRadius - baseCorner) * clamped
}

internal fun coverLyricsSeparationAvoidance(
    availableHeight: Dp,
    visible: Boolean,
    expanded: Boolean,
): CoverLyricsSeparationAvoidance {
    if (!visible || !expanded) {
        return CoverLyricsSeparationAvoidance(endClearance = 0.dp, extraBottomPadding = 0.dp)
    }
    val shouldNarrowLyrics = CoverLyricsQuickBlendSliderHeight >
        availableHeight * NarrowingHeightFraction
    return if (shouldNarrowLyrics) {
        CoverLyricsSeparationAvoidance(
            endClearance = CoverLyricsControlSlotSize,
            extraBottomPadding = 0.dp,
        )
    } else {
        CoverLyricsSeparationAvoidance(
            endClearance = 0.dp,
            extraBottomPadding = ExpandedExtraBottomPadding,
        )
    }
}

// -----------------------------------------------------------------------------
// Visual & Press Helpers
// -----------------------------------------------------------------------------

@Composable
private fun CoverLyricsQuickBlendEndpointIcon(
    painter: Painter,
    unfilledColor: Color,
    filledColor: Color,
    filledHeight: Dp,
    fillFromTop: Boolean,
    modifier: Modifier = Modifier,
) {
    val clippedHeight = filledHeight.coerceIn(0.dp, CoverLyricsQuickBlendIconSize)
    Canvas(modifier = modifier.size(CoverLyricsQuickBlendIconSize)) {
        val painterSize = size
        with(painter) {
            draw(
                size = painterSize,
                colorFilter = ColorFilter.tint(unfilledColor),
            )
            val clippedHeightPx = clippedHeight.toPx().coerceIn(0f, painterSize.height)
            if (clippedHeightPx > 0f) {
                val top = if (fillFromTop) 0f else painterSize.height - clippedHeightPx
                val bottom = if (fillFromTop) clippedHeightPx else painterSize.height
                clipRect(top = top, bottom = bottom) {
                    draw(
                        size = painterSize,
                        colorFilter = ColorFilter.tint(filledColor),
                    )
                }
            }
        }
    }
}

@Composable
private fun CoverLyricsSplitRippleOverlay(
    interactionSource: MutableInteractionSource,
    filledFraction: Float,
    fillFromTop: Boolean,
    unfilledRippleColor: Color,
    filledRippleColor: Color,
    modifier: Modifier = Modifier,
) {
    val normalizedFill = filledFraction.coerceIn(0f, 1f)
    Box(modifier = modifier) {
        CoverLyricsClippedRipple(
            interactionSource = interactionSource,
            filledFraction = normalizedFill,
            fillFromTop = fillFromTop,
            drawFilledRegion = false,
            color = unfilledRippleColor,
        )
        CoverLyricsClippedRipple(
            interactionSource = interactionSource,
            filledFraction = normalizedFill,
            fillFromTop = fillFromTop,
            drawFilledRegion = true,
            color = filledRippleColor,
        )
    }
}

@Composable
private fun CoverLyricsClippedRipple(
    interactionSource: MutableInteractionSource,
    filledFraction: Float,
    fillFromTop: Boolean,
    drawFilledRegion: Boolean,
    color: Color,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawWithContent {
                val filledHeight = size.height * filledFraction
                val filledTop = if (fillFromTop) 0f else size.height - filledHeight
                val filledBottom = if (fillFromTop) filledHeight else size.height
                val top = when {
                    drawFilledRegion -> filledTop
                    fillFromTop -> filledBottom
                    else -> 0f
                }
                val bottom = when {
                    drawFilledRegion -> filledBottom
                    fillFromTop -> size.height
                    else -> filledTop
                }
                if (bottom > top) {
                    clipRect(top = top, bottom = bottom) {
                        this@drawWithContent.drawContent()
                    }
                }
            }
            .indication(
                interactionSource = interactionSource,
                indication = ripple(color = color),
            ),
    )
}

private data class ActivePressHandle(
    val interactionSource: MutableInteractionSource,
    val interaction: PressInteraction.Press,
)

private fun startPressInteraction(
    interactionSource: MutableInteractionSource,
    position: Offset,
): ActivePressHandle? {
    val interaction = PressInteraction.Press(position)
    if (!interactionSource.tryEmit(interaction)) return null
    return ActivePressHandle(interactionSource, interaction)
}

private fun releasePressInteraction(handle: ActivePressHandle?) {
    handle ?: return
    handle.interactionSource.tryEmit(PressInteraction.Release(handle.interaction))
}

private fun cancelPressInteraction(handle: ActivePressHandle?) {
    handle ?: return
    handle.interactionSource.tryEmit(PressInteraction.Cancel(handle.interaction))
}

private class CoverLyricsPressEffectState {
    val expansion = Animatable(0f)
    var pressZone by mutableStateOf<CoverLyricsQuickBlendTapZone?>(null)
        private set
    var isPressed by mutableStateOf(false)
        private set
    var generation by mutableIntStateOf(0)
        private set

    fun press(zone: CoverLyricsQuickBlendTapZone) {
        pressZone = zone
        isPressed = true
        generation++
    }

    fun release() {
        if (pressZone != null) {
            isPressed = false
        }
    }

    fun finish(completedGeneration: Int) {
        if (generation == completedGeneration) {
            pressZone = null
            isPressed = false
        }
    }
}

@Composable
private fun rememberCoverLyricsPressEffectState(): CoverLyricsPressEffectState {
    val state = remember { CoverLyricsPressEffectState() }
    LaunchedEffect(state.generation) {
        if (state.generation == 0) return@LaunchedEffect
        val generation = state.generation
        state.expansion.snapTo(0f)
        state.expansion.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = PressExpansionDurationMs,
                easing = FastOutSlowInEasing,
            ),
        )
        snapshotFlow { state.isPressed }.first { pressed -> !pressed }
        state.expansion.animateTo(
            targetValue = 0f,
            animationSpec = tween(
                durationMillis = PressReturnDurationMs,
                easing = PressReturnEasing,
            ),
        )
        state.finish(generation)
    }
    return state
}

private fun coverLyricsDpTransitionSpec() = tween<Dp>(
    durationMillis = QuickControlTransitionDurationMs,
    easing = FastOutSlowInEasing,
)

private fun coverLyricsFloatTransitionSpec() = tween<Float>(
    durationMillis = QuickControlFadeDurationMs,
    easing = FastOutSlowInEasing,
)

private val CoverLyricsButtonSize = 40.dp
private val CoverLyricsControlSlotSize = 48.dp
private val CoverLyricsControlSlotInset =
    (CoverLyricsControlSlotSize - CoverLyricsButtonSize) / 2
private val CoverLyricsQuickBlendSliderHeight = 120.dp
private val CoverLyricsQuickBlendCenterGap = 4.dp
private val CoverLyricsQuickBlendIconSize = 24.dp
private val CoverLyricsQuickBlendEndpointIconOffset = 8.dp
private val CoverLyricsQuickBlendInnerCornerRadius = 8.dp
private val SegmentTapEndExpansion = 4.dp
private val SegmentTapCenterShrink = 4.dp
private val SegmentTapEndCornerRadius = 10.dp
private val ExpandedExtraBottomPadding = 80.dp
private const val NarrowingHeightFraction = 0.40f
private const val NeutralBlend = SourceSeparationMixCurve.DEFAULT_BLEND
private const val NeutralSnapThreshold = 0.10f
private const val UnsupportedControlAlpha = 0.45f
private const val QuickControlTransitionDurationMs = 260
private const val QuickControlFadeDurationMs = 220
private const val PressExpansionDurationMs = 100
private const val PressReturnDurationMs = 160
private const val LongPressReturnStartDelayMs = 32L
private val PressReturnEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)