package com.adaptivemacro.overlay

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloseFullscreen
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RateReview
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.adaptivemacro.engine.MacroEngineMode
import com.adaptivemacro.engine.MacroEngineUiState
import com.adaptivemacro.ui.theme.AdaptiveMacroTheme

private val HudPillShape = RoundedCornerShape(28.dp)

/**
 * Compact, draggable translucent Material 3 pill overlay designed to stay out of the way of
 * 3D game HUDs while surfacing clear Record / Stop & Return / Play + T0-T1-T2 telemetry states.
 */
@Composable
fun FloatingOverlayHud(
    state: MacroEngineUiState,
    onDrag: (Float, Float) -> Unit,
    onRecordClick: () -> Unit,
    onStopAndReturnClick: () -> Unit,
    onPlayClick: () -> Unit,
    onPauseClick: () -> Unit,
    onStopClick: () -> Unit
) {
    var expanded by remember { mutableStateOf(true) }

    AdaptiveMacroTheme(darkTheme = true, dynamicColor = true) {
        val statusVisual = state.mode.toStatusVisual()

        AnimatedContent(
            targetState = expanded,
            transitionSpec = {
                (fadeIn(tween(180)) + scaleIn(initialScale = 0.92f))
                    .togetherWith(fadeOut(tween(140)) + scaleOut(targetScale = 0.92f))
                    .using(
                        SizeTransform(clip = false) { _, _ ->
                            spring(stiffness = Spring.StiffnessMediumLow)
                        }
                    )
            },
            label = "hud_expand_collapse"
        ) { isExpanded ->
            if (!isExpanded) {
                CollapsedPillBubble(
                    mode = state.mode,
                    recordedTapCount = state.recordedTapCount,
                    statusVisual = statusVisual,
                    onTap = { expanded = true },
                    onDrag = onDrag
                )
            } else {
                CompactTranslucentPill(
                    state = state,
                    statusVisual = statusVisual,
                    onCollapse = { expanded = false },
                    onDrag = onDrag,
                    onRecordClick = onRecordClick,
                    onStopAndReturnClick = onStopAndReturnClick,
                    onPlayClick = onPlayClick,
                    onPauseClick = onPauseClick,
                    onStopClick = onStopClick
                )
            }
        }
    }
}

@Composable
private fun CollapsedPillBubble(
    mode: MacroEngineMode,
    recordedTapCount: Int,
    statusVisual: HudStatusVisual,
    onTap: () -> Unit,
    onDrag: (Float, Float) -> Unit
) {
    val bubbleIcon = when (mode) {
        MacroEngineMode.RECORDING -> Icons.Rounded.FiberManualRecord
        MacroEngineMode.RUNNING -> Icons.Rounded.PlayArrow
        MacroEngineMode.PAUSED,
        MacroEngineMode.WATCHDOG_PAUSED -> Icons.Rounded.Pause
        MacroEngineMode.REVIEWING -> Icons.Rounded.RateReview
        else -> Icons.Rounded.TouchApp
    }

    Box(
        modifier = Modifier
            .size(56.dp)
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    onDrag(dragAmount.x, dragAmount.y)
                }
            }
            .clickable(onClick = onTap),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
            border = BorderStroke(1.2.dp, statusVisual.dotColor.copy(alpha = 0.85f)),
            shadowElevation = 6.dp,
            modifier = Modifier.size(52.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = bubbleIcon,
                    contentDescription = "Expand macro pill",
                    tint = statusVisual.dotColor,
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        if (mode == MacroEngineMode.RECORDING || (mode == MacroEngineMode.REVIEWING && recordedTapCount > 0)) {
            Surface(
                shape = CircleShape,
                color = AdaptiveMacroTheme.semanticColors.recording,
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                Text(
                    text = recordedTapCount.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = AdaptiveMacroTheme.semanticColors.onRecording,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(3.dp)
                    .size(11.dp)
                    .clip(CircleShape)
                    .background(statusVisual.dotColor)
            )
        }
    }
}

@Composable
private fun CompactTranslucentPill(
    state: MacroEngineUiState,
    statusVisual: HudStatusVisual,
    onCollapse: () -> Unit,
    onDrag: (Float, Float) -> Unit,
    onRecordClick: () -> Unit,
    onStopAndReturnClick: () -> Unit,
    onPlayClick: () -> Unit,
    onPauseClick: () -> Unit,
    onStopClick: () -> Unit
) {
    val semantics = AdaptiveMacroTheme.semanticColors
    val isLiveActivity = state.mode == MacroEngineMode.RECORDING || state.mode == MacroEngineMode.RUNNING
    val pulseAlpha = if (isLiveActivity) {
        val transition = rememberInfiniteTransition(label = "hud_live_dot")
        val animated by transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.30f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 650),
                repeatMode = RepeatMode.Reverse
            ),
            label = "hud_pulse_alpha"
        )
        animated
    } else {
        1f
    }

    Surface(
        shape = HudPillShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.85f)),
        shadowElevation = 6.dp,
        modifier = Modifier
            .widthIn(min = 212.dp, max = 304.dp)
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    onDrag(dragAmount.x, dragAmount.y)
                }
            }
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.DragIndicator,
                    contentDescription = "Drag overlay pill",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )

                // Status pill dot + label
                Surface(
                    shape = CircleShape,
                    color = statusVisual.pillContainer.copy(alpha = 0.92f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .alpha(pulseAlpha)
                                .clip(CircleShape)
                                .background(statusVisual.dotColor)
                        )
                        Text(
                            text = statusVisual.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = statusVisual.pillContent,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }

                when (state.mode) {
                    MacroEngineMode.RECORDING -> {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest
                        ) {
                            Text(
                                text = "${state.recordedTapCount} tap${if (state.recordedTapCount == 1) "" else "s"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        PillActionButton(
                            icon = Icons.Rounded.Stop,
                            label = "Stop & Return",
                            containerColor = semantics.success,
                            contentColor = semantics.onSuccess,
                            onClick = onStopAndReturnClick
                        )
                    }

                    MacroEngineMode.COMPILING -> {
                        Spacer(Modifier.weight(1f))
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    MacroEngineMode.RUNNING -> {
                        Spacer(Modifier.weight(1f))
                        PillActionButton(
                            icon = Icons.Rounded.Pause,
                            label = "Pause",
                            containerColor = semantics.warningContainer,
                            contentColor = semantics.onWarningContainer,
                            onClick = onPauseClick
                        )
                        IconButton(
                            onClick = onStopClick,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Stop,
                                contentDescription = "Stop playback",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(17.dp)
                            )
                        }
                    }

                    MacroEngineMode.IDLE,
                    MacroEngineMode.REVIEWING,
                    MacroEngineMode.PAUSED,
                    MacroEngineMode.WATCHDOG_PAUSED -> {
                        Spacer(Modifier.weight(1f))
                        PillActionButton(
                            icon = Icons.Rounded.FiberManualRecord,
                            label = "Record",
                            containerColor = semantics.recordingContainer,
                            contentColor = semantics.onRecordingContainer,
                            onClick = onRecordClick
                        )
                        if (state.recordedTapCount > 0) {
                            PillActionButton(
                                icon = Icons.Rounded.RateReview,
                                label = "Review",
                                containerColor = semantics.success,
                                contentColor = semantics.onSuccess,
                                onClick = onStopAndReturnClick
                            )
                        } else if (state.activeProfileId != null) {
                            PillActionButton(
                                icon = Icons.Rounded.PlayArrow,
                                label = "Play",
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                onClick = onPlayClick
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onCollapse,
                    modifier = Modifier.size(30.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloseFullscreen,
                        contentDescription = "Minimize pill",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            // Playing mini-telemetry row: Active Vision Tier (T0 / T1 / T2) + last match confidence
            if (state.mode == MacroEngineMode.RUNNING ||
                state.mode == MacroEngineMode.PAUSED ||
                state.mode == MacroEngineMode.WATCHDOG_PAUSED
            ) {
                val confPct = (state.lastConfidence * 100f).toInt().coerceIn(0, 100)
                val targetLabel = state.lastMatchedAnchor
                    ?: state.lastMatchedState
                    ?: state.activeProfileName
                    ?: "Scanning frame"
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = when (state.activeVisionTier) {
                            "T2" -> MaterialTheme.colorScheme.tertiaryContainer
                            "T1" -> MaterialTheme.colorScheme.primaryContainer
                            else -> MaterialTheme.colorScheme.surfaceContainerHighest
                        }
                    ) {
                        Text(
                            text = state.activeVisionTier,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = when (state.activeVisionTier) {
                                "T2" -> MaterialTheme.colorScheme.onTertiaryContainer
                                "T1" -> MaterialTheme.colorScheme.onPrimaryContainer
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = "$confPct% • $targetLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            if (state.mode == MacroEngineMode.WATCHDOG_PAUSED || !state.watchdogMessage.isNullOrBlank()) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Warning,
                            contentDescription = "Alert",
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = state.watchdogMessage ?: "Paused safely",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PillActionButton(
    icon: ImageVector,
    label: String,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        shape = CircleShape,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor
        ),
        modifier = Modifier.height(34.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(15.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private data class HudStatusVisual(
    val label: String,
    val dotColor: Color,
    val pillContainer: Color,
    val pillContent: Color
)

@Composable
private fun MacroEngineMode.toStatusVisual(): HudStatusVisual {
    val semantics = AdaptiveMacroTheme.semanticColors
    return when (this) {
        MacroEngineMode.IDLE -> HudStatusVisual(
            label = "IDLE",
            dotColor = MaterialTheme.colorScheme.primary,
            pillContainer = MaterialTheme.colorScheme.primaryContainer,
            pillContent = MaterialTheme.colorScheme.onPrimaryContainer
        )
        MacroEngineMode.RECORDING -> HudStatusVisual(
            label = "REC",
            dotColor = semantics.recording,
            pillContainer = semantics.recordingContainer,
            pillContent = semantics.onRecordingContainer
        )
        MacroEngineMode.REVIEWING -> HudStatusVisual(
            label = "REVIEW",
            dotColor = MaterialTheme.colorScheme.tertiary,
            pillContainer = MaterialTheme.colorScheme.tertiaryContainer,
            pillContent = MaterialTheme.colorScheme.onTertiaryContainer
        )
        MacroEngineMode.COMPILING -> HudStatusVisual(
            label = "COMPILE",
            dotColor = MaterialTheme.colorScheme.tertiary,
            pillContainer = MaterialTheme.colorScheme.tertiaryContainer,
            pillContent = semantics.onSuccess
        )
        MacroEngineMode.RUNNING -> HudStatusVisual(
            label = "PLAYING",
            dotColor = semantics.success,
            pillContainer = semantics.successContainer,
            pillContent = semantics.onSuccessContainer
        )
        MacroEngineMode.PAUSED,
        MacroEngineMode.WATCHDOG_PAUSED -> HudStatusVisual(
            label = "PAUSED",
            dotColor = semantics.warning,
            pillContainer = semantics.warningContainer,
            pillContent = semantics.onWarningContainer
        )
    }
}

@Preview(name = "HUD Playing")
@Composable
private fun FloatingOverlayHudPreview() {
    FloatingOverlayHud(
        state = MacroEngineUiState(
            isCapturing = true,
            mode = MacroEngineMode.RUNNING,
            activeProfileId = "demo",
            activeProfileName = "World of Airports",
            activeVisionTier = "T2",
            lastConfidence = 0.94f,
            lastMatchedAnchor = "Stand Dispatch"
        ),
        onDrag = { _, _ -> },
        onRecordClick = {},
        onStopAndReturnClick = {},
        onPlayClick = {},
        onPauseClick = {},
        onStopClick = {}
    )
}
