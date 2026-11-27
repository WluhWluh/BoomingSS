package com.mardous.booming.ui.screen.separation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mardous.booming.R
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.ModelTransferSource
import com.mardous.booming.core.model.separation.ModelTransferState
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.RuntimeUnavailableReason
import com.mardous.booming.core.model.separation.SeparationSessionPhase
import com.mardous.booming.core.model.separation.SeparationUnsupportedReason
import com.mardous.booming.core.model.separation.SourceSeparationMixCurve
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import com.mardous.booming.core.model.separation.SourceSeparationUiState
import com.mardous.booming.playback.separation.SourceSeparationController
import com.mardous.booming.ui.component.compose.BottomSheetDialogSurface
import com.mardous.booming.ui.theme.SliderTokens
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * Single-page source separation bottom sheet content combining the expandable enable/mix/status
 * card with collapsible inline Model and Runtime configuration sections.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SourceSeparationSheetScreen(
    controller: SourceSeparationController,
    expandSetupIfNotReady: Boolean,
    onLaunchLocalImport: () -> Unit,
) {
    val uiState by controller.uiState.collectAsStateWithLifecycle()
    val hapticFeedback = LocalHapticFeedback.current

    var modelExpanded by rememberSaveable { mutableStateOf(false) }
    var runtimeExpanded by rememberSaveable { mutableStateOf(false) }
    var appliedInitialAutoExpand by rememberSaveable { mutableStateOf(false) }
    var modelHighlightToken by remember { mutableIntStateOf(0) }
    var runtimeHighlightToken by remember { mutableIntStateOf(0) }

    LaunchedEffect(expandSetupIfNotReady, uiState.isHydrating) {
        if (expandSetupIfNotReady && !uiState.isHydrating && !appliedInitialAutoExpand) {
            appliedInitialAutoExpand = true
            val expandModel = !uiState.isModelReady
            val expandRuntime = !uiState.isRuntimeReady
            if (expandModel) modelExpanded = true
            if (expandRuntime) runtimeExpanded = true
            if (expandModel || expandRuntime) {
                delay(InitialHighlightDelayMs)
                if (expandModel) modelHighlightToken++
                if (expandRuntime) runtimeHighlightToken++
            }
        }
    }

    BottomSheetDialogSurface(
        title = { Text(text = stringResource(R.string.separation_sheet_title)) },
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        ) {
            // Card Group 1: Enable separation + expandable square-ended mix slider + single-line status.
            SeparationEnableCard(
                uiState = uiState,
                onToggleRequested = { wantEnabled ->
                    if (wantEnabled && !uiState.isReadyToEnable) {
                        hapticFeedback.performHapticFeedback(HapticFeedbackType.ToggleOff)
                        if (!uiState.isModelReady) {
                            modelExpanded = true
                            modelHighlightToken++
                        }
                        if (!uiState.isRuntimeReady) {
                            runtimeExpanded = true
                            runtimeHighlightToken++
                        }
                    } else {
                        hapticFeedback.performHapticFeedback(
                            if (wantEnabled) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff,
                        )
                        controller.setEnabled(wantEnabled)
                    }
                },
                onPreviewBlend = controller::previewBlend,
                onCommitBlend = controller::commitBlend,
                onResetBlend = {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.Confirm)
                    controller.resetBlend()
                },
            )

            // Card Group 2: Collapsible Model & Runtime rows (collapsed by default).
            Column(
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp)),
            ) {
                CollapsibleSetupSection(
                    title = stringResource(R.string.separation_section_model),
                    summary = modelSummaryText(uiState),
                    expanded = modelExpanded,
                    highlightToken = modelHighlightToken,
                    onToggleExpanded = { modelExpanded = !modelExpanded },
                ) {
                    ModelSectionContent(
                        uiState = uiState,
                        onDownloadOfficial = controller::downloadOfficialModel,
                        onDownloadFromUrl = controller::downloadModelFromUrl,
                        onImportFile = onLaunchLocalImport,
                        onCancelTransfer = controller::cancelModelTransfer,
                        onDeleteModel = controller::deleteModel,
                    )
                }

                CollapsibleSetupSection(
                    title = stringResource(R.string.separation_section_runtime),
                    summary = runtimeSummaryText(uiState),
                    expanded = runtimeExpanded,
                    highlightToken = runtimeHighlightToken,
                    onToggleExpanded = { runtimeExpanded = !runtimeExpanded },
                ) {
                    RuntimeSectionContent(
                        uiState = uiState,
                        onPrepareRuntime = controller::prepareRuntime,
                        onRecheck = controller::refreshEnvironment,
                    )
                }
            }
        }
    }
}

// -----------------------------------------------------------------------------
// Card Group 1: Enable separation + Mix Slider + Single-Line Status
// -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SeparationEnableCard(
    uiState: SourceSeparationUiState,
    onToggleRequested: (Boolean) -> Unit,
    onPreviewBlend: (Float) -> Unit,
    onCommitBlend: (Float) -> Unit,
    onResetBlend: () -> Unit,
) {
    val hapticFeedback = LocalHapticFeedback.current

    var sliderBlend by remember {
        mutableFloatStateOf(SourceSeparationMixCurve.sanitizeBlend(uiState.liveBlend))
    }
    LaunchedEffect(uiState.liveBlend) {
        sliderBlend = SourceSeparationMixCurve.sanitizeBlend(uiState.liveBlend)
    }
    val blendSliderState = rememberSliderState(sliderBlend, trackRange = 0f..1f)
    LaunchedEffect(sliderBlend) {
        blendSliderState.value = sliderBlend
    }

    val sliderCd = stringResource(R.string.separation_mix_slider_cd)
    val mixStateDescription = mixAccessibilityStateDescription(sliderBlend)
    val statusLine = expandedStatusLineText(uiState)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(
                    enabled = !uiState.isHydrating,
                    value = uiState.enabled,
                    role = Role.Switch,
                    onValueChange = onToggleRequested,
                )
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.separation_enable_label),
                maxLines = 1,
                style = MaterialTheme.typography.labelLargeEmphasized,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )

            Switch(
                enabled = !uiState.isHydrating,
                checked = uiState.enabled,
                onCheckedChange = null,
            )
        }

        AnimatedVisibility(visible = uiState.enabled) {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 4.dp, bottom = 16.dp),
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(if (uiState.isUnsupportedTrack) UnsupportedSliderAlpha else 1f),
                    ) {
                        Slider(
                            state = blendSliderState,
                            onValueChange = { value ->
                                sliderBlend = value
                                onPreviewBlend(value)
                            },
                            onValueChangeFinished = {
                                hapticFeedback.performHapticFeedback(
                                    HapticFeedbackType.SegmentFrequentTick,
                                )
                                onCommitBlend(sliderBlend)
                            },
                            track = { state ->
                                SliderDefaults.CenteredTrack(
                                    sliderState = state,
                                    trackCornerSize = SliderTokens.TrackCornerSize,
                                    modifier = Modifier.height(SliderTokens.LargeTrackHeight),
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics {
                                    contentDescription = sliderCd
                                    stateDescription = mixStateDescription
                                },
                        )

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.separation_mix_vocals),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Start,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )

                            IconButton(
                                onClick = {
                                    sliderBlend = SourceSeparationMixCurve.DEFAULT_BLEND
                                    onResetBlend()
                                },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_restart_alt_24dp),
                                    tint = MaterialTheme.colorScheme.secondary,
                                    contentDescription = stringResource(R.string.separation_mix_reset_cd),
                                    modifier = Modifier.size(18.dp),
                                )
                            }

                            Text(
                                text = stringResource(R.string.separation_mix_accompaniment),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.End,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                if (statusLine != null) {
                    Text(
                        text = statusLine,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }
    }
}

// -----------------------------------------------------------------------------
// Card Group 2: Collapsible Model & Runtime Rows
// -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CollapsibleSetupSection(
    title: String,
    summary: String,
    expanded: Boolean,
    highlightToken: Int,
    onToggleExpanded: () -> Unit,
    content: @Composable () -> Unit,
) {
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "collapsibleSectionArrow",
    )
    val stateLabel = stringResource(
        if (expanded) R.string.separation_section_expanded else R.string.separation_section_collapsed,
    )
    val highlightProgress = remember { Animatable(0f) }
    LaunchedEffect(highlightToken) {
        if (highlightToken > 0) {
            highlightProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = HighlightFadeInDurationMs,
                    easing = FastOutSlowInEasing,
                ),
            )
            delay(HighlightHoldDurationMs)
            highlightProgress.animateTo(
                targetValue = 0f,
                animationSpec = tween(
                    durationMillis = HighlightFadeOutDurationMs,
                    easing = FastOutSlowInEasing,
                ),
            )
        }
    }
    val baseContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val highlightOverlayColor = MaterialTheme.colorScheme.onSurface

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .drawBehind {
                drawRect(baseContainerColor)
                val alpha = highlightProgress.value * HighlightOverlayMaxAlpha
                if (alpha > 0f) {
                    drawRect(highlightOverlayColor.copy(alpha = alpha))
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleExpanded)
                .semantics { stateDescription = stateLabel }
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelLargeEmphasized,
                )
                Text(
                    text = summary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Icon(
                painter = painterResource(R.drawable.ic_keyboard_arrow_down_24dp),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.rotate(arrowRotation),
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            ) {
                content()
            }
        }
    }
}

private enum class ModelSourceMode {
    OFFICIAL_URL,
    CUSTOM_URL,
    LOCAL_FILE,
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ModelSectionContent(
    uiState: SourceSeparationUiState,
    onDownloadOfficial: () -> Unit,
    onDownloadFromUrl: (String) -> Unit,
    onImportFile: () -> Unit,
    onCancelTransfer: () -> Unit,
    onDeleteModel: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    var sourceMode by remember { mutableStateOf(ModelSourceMode.OFFICIAL_URL) }
    var lastUrlMode by remember { mutableStateOf(ModelSourceMode.OFFICIAL_URL) }
    var customUrlInput by remember { mutableStateOf("") }
    var sourceMenuExpanded by remember { mutableStateOf(false) }

    when (val model = uiState.localModelState) {
        is LocalModelState.Present -> {
            Text(
                text = stringResource(
                    R.string.separation_model_installed_detail,
                    formatByteSize(model.byteSize),
                    model.sha256.take(12),
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            if (uiState.hasCustomModelHashMismatch) {
                Text(
                    text = stringResource(R.string.separation_model_custom_hash_notice),
                    color = MaterialTheme.colorScheme.tertiary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!uiState.isTransferringModel) {
                OutlinedButton(
                    onClick = onDeleteModel,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete_24dp),
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(text = stringResource(R.string.separation_model_action_delete_current))
                }
            }
        }

        LocalModelState.Missing -> {
            Text(
                text = stringResource(R.string.separation_model_missing_detail),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }

    when (val transfer = uiState.transferState) {
        is ModelTransferState.Transferring -> {
            val labelRes = when (transfer.source) {
                ModelTransferSource.OFFICIAL -> if (transfer.usingMirror) {
                    R.string.separation_model_transfer_official_mirror
                } else {
                    R.string.separation_model_transfer_official
                }

                ModelTransferSource.CUSTOM_URL -> R.string.separation_model_transfer_custom_url
                ModelTransferSource.LOCAL_URI -> R.string.separation_model_transfer_local_uri
            }
            Text(
                text = stringResource(labelRes),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            val total = transfer.totalBytes
            if (total != null && total > 0L) {
                val fraction = (transfer.downloadedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            OutlinedButton(
                onClick = onCancelTransfer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_close_24dp),
                    contentDescription = null,
                    modifier = Modifier.size(ButtonDefaults.IconSize),
                )
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(text = stringResource(R.string.separation_model_action_cancel))
            }
        }

        is ModelTransferState.LastTransferFailed -> {
            Text(
                text = transfer.reason,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        ModelTransferState.Idle -> Unit
    }

    if (!uiState.isTransferringModel) {
        val trimmedCustomUrl = customUrlInput.trim()
        val isCustomUrlValid = trimmedCustomUrl.startsWith("https://", ignoreCase = true) &&
            trimmedCustomUrl.length > "https://".length

        Column(modifier = Modifier.fillMaxWidth()) {
            AnimatedVisibility(
                visible = sourceMode != ModelSourceMode.LOCAL_FILE,
                enter = fadeIn(
                    animationSpec = tween(
                        durationMillis = UrlFieldFadeInDurationMs,
                        easing = FastOutSlowInEasing,
                    ),
                ) + expandVertically(
                    animationSpec = tween(
                        durationMillis = UrlFieldExpandDurationMs,
                        easing = FastOutSlowInEasing,
                    ),
                    expandFrom = Alignment.Top,
                ),
                exit = fadeOut(
                    animationSpec = tween(
                        durationMillis = UrlFieldFadeOutDurationMs,
                        easing = FastOutSlowInEasing,
                    ),
                ) + shrinkVertically(
                    animationSpec = tween(
                        durationMillis = UrlFieldExpandDurationMs,
                        easing = FastOutSlowInEasing,
                    ),
                    shrinkTowards = Alignment.Top,
                ),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    val isOfficialUrl = lastUrlMode == ModelSourceMode.OFFICIAL_URL
                    OutlinedTextField(
                        value = if (isOfficialUrl) {
                            CausalBand5ModelContract.OFFICIAL_MODEL_SPEC.primaryUrl
                        } else {
                            customUrlInput
                        },
                        onValueChange = { input ->
                            if (!isOfficialUrl) {
                                customUrlInput = input.replace("\n", "").replace("\r", "")
                            }
                        },
                        readOnly = isOfficialUrl,
                        singleLine = false,
                        minLines = UrlFieldFixedLines,
                        maxLines = UrlFieldFixedLines,
                        textStyle = MaterialTheme.typography.bodySmall,
                        placeholder = {
                            Text(
                                text = stringResource(R.string.separation_model_url_hint),
                                style = MaterialTheme.typography.bodySmall,
                                minLines = UrlFieldFixedLines,
                                maxLines = UrlFieldFixedLines,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                }
            }

            val leadingLabelRes = if (uiState.isModelReady) {
                when (sourceMode) {
                    ModelSourceMode.OFFICIAL_URL -> R.string.separation_model_action_replace_official
                    ModelSourceMode.CUSTOM_URL -> R.string.separation_model_action_replace_custom
                    ModelSourceMode.LOCAL_FILE -> R.string.separation_model_action_replace_local
                }
            } else {
                when (sourceMode) {
                    ModelSourceMode.OFFICIAL_URL -> R.string.separation_model_action_download_official
                    ModelSourceMode.CUSTOM_URL -> R.string.separation_model_action_download_custom
                    ModelSourceMode.LOCAL_FILE -> R.string.separation_model_action_import_local
                }
            }
            val leadingEnabled = sourceMode != ModelSourceMode.CUSTOM_URL || isCustomUrlValid

            SplitButtonLayout(
                modifier = Modifier.fillMaxWidth(),
                leadingButton = {
                    SplitButtonDefaults.TonalLeadingButton(
                        onClick = {
                            when (sourceMode) {
                                ModelSourceMode.OFFICIAL_URL -> onDownloadOfficial()
                                ModelSourceMode.CUSTOM_URL -> onDownloadFromUrl(trimmedCustomUrl)
                                ModelSourceMode.LOCAL_FILE -> onImportFile()
                            }
                        },
                        enabled = leadingEnabled,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            painter = painterResource(
                                if (sourceMode == ModelSourceMode.LOCAL_FILE) {
                                    R.drawable.ic_folder_24dp
                                } else {
                                    R.drawable.ic_download_24dp
                                },
                            ),
                            contentDescription = null,
                            modifier = Modifier.size(SplitButtonDefaults.LeadingIconSize),
                        )
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(
                            text = stringResource(leadingLabelRes),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                trailingButton = {
                    Box {
                        SplitButtonDefaults.TonalTrailingButton(
                            checked = sourceMenuExpanded,
                            onCheckedChange = { sourceMenuExpanded = it },
                        ) {
                            val menuArrowRotation by animateFloatAsState(
                                targetValue = if (sourceMenuExpanded) 180f else 0f,
                                label = "modelSourceMenuArrow",
                            )
                            Icon(
                                painter = painterResource(R.drawable.ic_keyboard_arrow_down_24dp),
                                contentDescription = stringResource(R.string.separation_model_source_menu_cd),
                                modifier = Modifier
                                    .size(SplitButtonDefaults.TrailingIconSize)
                                    .graphicsLayer { rotationZ = menuArrowRotation },
                            )
                        }

                        DropdownMenu(
                            expanded = sourceMenuExpanded,
                            onDismissRequest = { sourceMenuExpanded = false },
                        ) {
                            ModelSourceMode.entries.forEach { mode ->
                                val selected = mode == sourceMode
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = stringResource(
                                                when (mode) {
                                                    ModelSourceMode.OFFICIAL_URL ->
                                                        R.string.separation_model_source_official_url

                                                    ModelSourceMode.CUSTOM_URL ->
                                                        R.string.separation_model_source_custom_url

                                                    ModelSourceMode.LOCAL_FILE ->
                                                        R.string.separation_model_source_local_file
                                                },
                                            ),
                                        )
                                    },
                                    trailingIcon = if (selected) {
                                        {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_check_24dp),
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    onClick = {
                                        if (mode != sourceMode) {
                                            focusManager.clearFocus()
                                            if (mode != ModelSourceMode.LOCAL_FILE) {
                                                customUrlInput = ""
                                                lastUrlMode = mode
                                            }
                                            sourceMode = mode
                                        }
                                        sourceMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun RuntimeSectionContent(
    uiState: SourceSeparationUiState,
    onPrepareRuntime: () -> Unit,
    onRecheck: () -> Unit,
) {
    val runtime = uiState.runtimeState
    val detailText = when (runtime) {
        is SourceSeparationRuntimeState.Ready -> when (runtime.backendId) {
            RuntimeBackendId.DOWNLOADED_TRIMMED_CPU ->
                stringResource(R.string.separation_runtime_backend_downloaded)

            RuntimeBackendId.PLAY_SERVICES_CPU,
            RuntimeBackendId.NONE,
            -> stringResource(R.string.separation_runtime_backend_play_services)
        }

        SourceSeparationRuntimeState.Idle,
        SourceSeparationRuntimeState.Probing,
        -> stringResource(R.string.separation_runtime_detail_checking)

        is SourceSeparationRuntimeState.Preparing ->
            stringResource(R.string.separation_runtime_detail_preparing)

        SourceSeparationRuntimeState.Disabled ->
            stringResource(R.string.separation_runtime_detail_variant_disabled)

        is SourceSeparationRuntimeState.Unavailable -> when (runtime.reason) {
            RuntimeUnavailableReason.UNSUPPORTED_ABI ->
                stringResource(R.string.separation_runtime_detail_unsupported_abi)

            RuntimeUnavailableReason.PLAY_SERVICES_UNAVAILABLE ->
                stringResource(R.string.separation_runtime_detail_play_services_missing)

            RuntimeUnavailableReason.PLAY_MODULE_NOT_INSTALLED ->
                stringResource(R.string.separation_runtime_detail_module_missing)

            RuntimeUnavailableReason.PLAY_MODULE_INIT_FAILED ->
                stringResource(R.string.separation_runtime_detail_init_failed)

            RuntimeUnavailableReason.DOWNLOADABLE_RUNTIME_REQUIRED ->
                stringResource(R.string.separation_runtime_detail_downloadable_required)

            RuntimeUnavailableReason.DOWNLOADABLE_RUNTIME_PENDING_RESTART ->
                stringResource(R.string.separation_runtime_detail_pending_restart)

            RuntimeUnavailableReason.VARIANT_DISABLED ->
                stringResource(R.string.separation_runtime_detail_variant_disabled)
        }
    }

    Text(
        text = detailText,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )

    if (runtime is SourceSeparationRuntimeState.Probing ||
        runtime is SourceSeparationRuntimeState.Preparing
    ) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }

    val unavailableReason = (runtime as? SourceSeparationRuntimeState.Unavailable)?.reason
    val canPrepare = unavailableReason == RuntimeUnavailableReason.PLAY_MODULE_NOT_INSTALLED ||
        unavailableReason == RuntimeUnavailableReason.PLAY_MODULE_INIT_FAILED ||
        unavailableReason == RuntimeUnavailableReason.DOWNLOADABLE_RUNTIME_REQUIRED
    val canRecheck = runtime !is SourceSeparationRuntimeState.Preparing &&
        runtime !is SourceSeparationRuntimeState.Probing &&
        unavailableReason != RuntimeUnavailableReason.UNSUPPORTED_ABI &&
        runtime !is SourceSeparationRuntimeState.Disabled

    if (canPrepare || canRecheck) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (canPrepare) {
                val isRetry = unavailableReason == RuntimeUnavailableReason.PLAY_MODULE_INIT_FAILED
                FilledTonalButton(
                    onClick = onPrepareRuntime,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(
                            if (isRetry) {
                                R.string.separation_runtime_action_retry
                            } else {
                                R.string.separation_runtime_action_prepare
                            },
                        ),
                    )
                }
            }

            if (canRecheck) {
                OutlinedButton(
                    onClick = onRecheck,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(R.string.separation_runtime_action_recheck))
                }
            }
        }
    }
}

// -----------------------------------------------------------------------------
// Formatting & Summary Helpers
// -----------------------------------------------------------------------------

@Composable
private fun expandedStatusLineText(uiState: SourceSeparationUiState): String? =
    when (uiState.sessionPhase) {
        SeparationSessionPhase.RUNNING_WET -> {
            if (!uiState.isPlaying) {
                stringResource(R.string.separation_status_performance_load_idle)
            } else {
                val load = uiState.performanceLoadPercent
                if (load != null) {
                    stringResource(R.string.separation_status_performance_load, load)
                } else {
                    stringResource(R.string.separation_status_starting)
                }
            }
        }

        SeparationSessionPhase.LOADING_MODEL ->
            stringResource(R.string.separation_status_loading_model)

        SeparationSessionPhase.PREFILLING ->
            stringResource(R.string.separation_status_starting)

        SeparationSessionPhase.BYPASS_UNSUPPORTED -> when (uiState.unsupportedReason) {
            SeparationUnsupportedReason.PASSTHROUGH_NO_PCM_FALLBACK ->
                stringResource(R.string.separation_status_unavailable_passthrough)

            SeparationUnsupportedReason.OPUS_AMBISONICS ->
                stringResource(R.string.separation_status_unavailable_ambisonics)

            SeparationUnsupportedReason.FORMAT_OR_CHANNEL_UNSUPPORTED,
            null,
            -> stringResource(R.string.separation_status_unavailable_format)
        }

        SeparationSessionPhase.IDLE ->
            if (uiState.enabled && !uiState.isPlaying) {
                stringResource(R.string.separation_status_performance_load_idle)
            } else {
                null
            }

        SeparationSessionPhase.GRACE_UNITY,
        SeparationSessionPhase.DEGRADED,
        -> null
    }

@Composable
private fun modelSummaryText(uiState: SourceSeparationUiState): String {
    if (uiState.isHydrating) {
        return stringResource(R.string.separation_summary_checking)
    }
    return when (val transfer = uiState.transferState) {
        is ModelTransferState.Transferring -> {
            val total = transfer.totalBytes
            if (transfer.source == ModelTransferSource.LOCAL_URI) {
                stringResource(R.string.separation_summary_importing)
            } else if (total != null && total > 0L) {
                val pct = ((transfer.downloadedBytes * 100L) / total).toInt().coerceIn(0, 100)
                stringResource(R.string.separation_summary_downloading_percent, pct)
            } else {
                stringResource(R.string.separation_summary_downloading)
            }
        }

        ModelTransferState.Idle,
        is ModelTransferState.LastTransferFailed,
        -> when {
            !uiState.isModelReady -> stringResource(R.string.separation_summary_not_installed)
            uiState.hasCustomModelHashMismatch -> stringResource(R.string.separation_summary_ready_custom)
            else -> stringResource(R.string.separation_summary_ready)
        }
    }
}

@Composable
private fun runtimeSummaryText(uiState: SourceSeparationUiState): String {
    if (uiState.isHydrating) {
        return stringResource(R.string.separation_summary_checking)
    }
    return when (val runtime = uiState.runtimeState) {
        is SourceSeparationRuntimeState.Ready -> stringResource(R.string.separation_summary_ready)
        SourceSeparationRuntimeState.Idle,
        SourceSeparationRuntimeState.Probing,
        -> stringResource(R.string.separation_summary_checking)

        is SourceSeparationRuntimeState.Preparing ->
            stringResource(R.string.separation_summary_preparing)

        SourceSeparationRuntimeState.Disabled ->
            stringResource(R.string.separation_summary_not_available)

        is SourceSeparationRuntimeState.Unavailable -> when (runtime.reason) {
            RuntimeUnavailableReason.UNSUPPORTED_ABI,
            RuntimeUnavailableReason.PLAY_SERVICES_UNAVAILABLE,
            RuntimeUnavailableReason.VARIANT_DISABLED,
            -> stringResource(R.string.separation_summary_not_available)

            RuntimeUnavailableReason.PLAY_MODULE_NOT_INSTALLED,
            RuntimeUnavailableReason.PLAY_MODULE_INIT_FAILED,
            RuntimeUnavailableReason.DOWNLOADABLE_RUNTIME_REQUIRED,
            RuntimeUnavailableReason.DOWNLOADABLE_RUNTIME_PENDING_RESTART,
            -> stringResource(R.string.separation_summary_not_ready)
        }
    }
}

@Composable
private fun mixAccessibilityStateDescription(blend: Float): String {
    val gains = SourceSeparationMixCurve.gainsForBlend(blend)
    val vocalPct = (gains.vocalGain * 100f).roundToInt()
    val accompPct = (gains.accompGain * 100f).roundToInt()
    return when {
        vocalPct == 100 && accompPct == 100 -> stringResource(R.string.separation_mix_state_balanced)
        accompPct == 0 -> stringResource(R.string.separation_mix_state_vocals_only)
        vocalPct == 0 -> stringResource(R.string.separation_mix_state_accompaniment_only)
        else -> stringResource(R.string.separation_mix_state_ratio, vocalPct, accompPct)
    }
}

private fun formatByteSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}

private const val UnsupportedSliderAlpha = 0.45f
private const val HighlightOverlayMaxAlpha = 0.12f
private const val InitialHighlightDelayMs = 180L
private const val HighlightFadeInDurationMs = 150
private const val HighlightHoldDurationMs = 120L
private const val HighlightFadeOutDurationMs = 360
private const val UrlFieldFixedLines = 3
private const val UrlFieldFadeInDurationMs = 180
private const val UrlFieldFadeOutDurationMs = 140
private const val UrlFieldExpandDurationMs = 220