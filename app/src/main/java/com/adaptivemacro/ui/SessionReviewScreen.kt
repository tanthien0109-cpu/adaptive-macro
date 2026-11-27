package com.adaptivemacro.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.adaptivemacro.engine.CompileProgressState
import com.adaptivemacro.engine.MacroEngineMode
import com.adaptivemacro.model.AdaptiveMacroProfile
import com.adaptivemacro.model.RecordedInteraction
import com.adaptivemacro.ui.theme.AdaptiveMacroTheme
import com.adaptivemacro.ui.theme.AdaptiveSpacing
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val REVIEW_MAX_WIDTH = 720.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionReviewScreen(
    interactions: List<RecordedInteraction>,
    mode: MacroEngineMode,
    compileProgress: CompileProgressState,
    compiledProfile: AdaptiveMacroProfile?,
    targetPackage: String,
    targetAppLabel: String,
    tier2ModelLoaded: Boolean,
    watchdogMessage: String?,
    onRemoveInteraction: (String) -> Unit,
    onMoveInteraction: (Int, Int) -> Unit,
    onRenameInteraction: (String, String) -> Unit,
    onAnalyzeAndCompile: (String) -> Unit,
    onDiscardAndBack: () -> Unit,
    onPlayCompiledProfile: (AdaptiveMacroProfile) -> Unit,
    onDoneCompiled: () -> Unit
) {
    val defaultName = remember(targetPackage) {
        val shortName = targetPackage.substringAfterLast('.')
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
            .ifBlank { "Macro" }
        val stamp = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        "$shortName $stamp"
    }
    var profileName by rememberSaveable(defaultName) { mutableStateOf(defaultName) }
    var editingTarget by remember { mutableStateOf<RecordedInteraction?>(null) }

    val isCompiling = mode == MacroEngineMode.COMPILING

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (compiledProfile != null) "Compiled Profile" else "Review & Compile",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(
                        enabled = !isCompiling,
                        onClick = if (compiledProfile != null) onDoneCompiled else onDiscardAndBack
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back to dashboard"
                        )
                    }
                },
                actions = {
                    if (compiledProfile == null && !isCompiling) {
                        TextButton(onClick = onDiscardAndBack) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("Discard")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        bottomBar = {
            if (compiledProfile == null) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    tonalElevation = 3.dp
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .imePadding()
                            .padding(horizontal = AdaptiveSpacing.md, vertical = AdaptiveSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.xs)
                    ) {
                        if (isCompiling) {
                            Text(
                                text = compileProgress.stageLabel.ifBlank { "Compiling macro..." },
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                            LinearProgressIndicator(
                                progress = { compileProgress.progress.coerceIn(0.05f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp),
                                strokeCap = StrokeCap.Round
                            )
                        }
                        Button(
                            onClick = { onAnalyzeAndCompile(profileName.trim()) },
                            enabled = !isCompiling && interactions.isNotEmpty() && profileName.isNotBlank(),
                            shape = CircleShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(AdaptiveSpacing.xs))
                            Text(
                                text = if (isCompiling) {
                                    "Analyzing ${interactions.size} Taps..."
                                } else {
                                    "Analyze & Compile Profile"
                                },
                                style = MaterialTheme.typography.titleSmall
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        if (compiledProfile != null) {
            CompiledProfileSummaryContent(
                profile = compiledProfile,
                appLabel = targetAppLabel,
                modifier = Modifier
                    .fillMaxSize()
                    .consumeWindowInsets(innerPadding)
                    .padding(innerPadding)
                    .padding(AdaptiveSpacing.md),
                onPlayClick = { onPlayCompiledProfile(compiledProfile) },
                onBackToDashboard = onDoneCompiled
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .consumeWindowInsets(innerPadding)
                    .padding(innerPadding)
                    .imePadding(),
                contentPadding = PaddingValues(
                    horizontal = AdaptiveSpacing.md,
                    vertical = AdaptiveSpacing.sm
                ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
            ) {
                item(key = "profile_meta") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = REVIEW_MAX_WIDTH),
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(AdaptiveSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
                        ) {
                            OutlinedTextField(
                                value = profileName,
                                onValueChange = { profileName = it },
                                label = { Text("Profile Name") },
                                singleLine = true,
                                enabled = !isCompiling,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Target: $targetAppLabel",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Surface(
                                    shape = CircleShape,
                                    color = if (tier2ModelLoaded) {
                                        MaterialTheme.colorScheme.tertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHighest
                                    }
                                ) {
                                    Text(
                                        text = if (tier2ModelLoaded) "CV + Tier 2 AI Ready" else "OpenCV Ready",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (tier2ModelLoaded) {
                                            MaterialTheme.colorScheme.onTertiaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                            if (!watchdogMessage.isNullOrBlank()) {
                                Text(
                                    text = watchdogMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }

                item(key = "taps_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = REVIEW_MAX_WIDTH)
                            .padding(top = AdaptiveSpacing.xxs),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Captured Anchors (${interactions.size})",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "Prune or reorder before compiling",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                itemsIndexed(
                    items = interactions,
                    key = { _, item -> item.interactionId }
                ) { index, item ->
                    val prevTimestamp = interactions.getOrNull(index - 1)?.timestampMs ?: item.timestampMs
                    val deltaMs = (item.timestampMs - prevTimestamp).coerceAtLeast(0L)
                    RecordedTapReviewCard(
                        index = index,
                        totalCount = interactions.size,
                        interaction = item,
                        deltaMs = deltaMs,
                        enabled = !isCompiling,
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = REVIEW_MAX_WIDTH),
                        onMoveUp = { onMoveInteraction(index, index - 1) },
                        onMoveDown = { onMoveInteraction(index, index + 1) },
                        onRenameClick = { editingTarget = item },
                        onDeleteClick = { onRemoveInteraction(item.interactionId) }
                    )
                }
            }
        }
    }

    editingTarget?.let { target ->
        var draftLabel by remember(target.interactionId) {
            mutableStateOf(target.customLabel ?: "")
        }
        AlertDialog(
            onDismissRequest = { editingTarget = null },
            title = { Text("Label Anchor") },
            text = {
                OutlinedTextField(
                    value = draftLabel,
                    onValueChange = { draftLabel = it },
                    label = { Text("Anchor name (e.g. Confirm Stand)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRenameInteraction(target.interactionId, draftLabel)
                        editingTarget = null
                    }
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingTarget = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun RecordedTapReviewCard(
    index: Int,
    totalCount: Int,
    interaction: RecordedInteraction,
    deltaMs: Long,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRenameClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val thumbBytes = interaction.previewThumbnailPngBytes ?: interaction.templatePatchPngBytes
    val thumbnailBitmap = remember(interaction.interactionId, thumbBytes) {
        thumbBytes?.let { bytes ->
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
        }
    }

    val normX = if (interaction.screenWidth > 0) (interaction.rawX / interaction.screenWidth).coerceIn(0f, 1f) else 0.5f
    val normY = if (interaction.screenHeight > 0) (interaction.rawY / interaction.screenHeight).coerceIn(0f, 1f) else 0.5f
    val deltaText = when {
        index == 0 -> "+0ms (Start)"
        deltaMs >= 1000L -> String.format(Locale.US, "+%.2fs", deltaMs / 1000.0)
        else -> "+${deltaMs}ms"
    }

    ElevatedCard(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AdaptiveSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center
            ) {
                if (thumbnailBitmap != null) {
                    Image(
                        bitmap = thumbnailBitmap,
                        contentDescription = "Anchor ${index + 1} patch thumbnail",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.TouchApp,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = interaction.customLabel?.takeIf { it.isNotBlank() } ?: "Anchor ${index + 1}",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (interaction.semanticEmbedding != null) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            Text(
                                text = "T2 AI",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
                Text(
                    text = String.format(Locale.US, "Pos: (%.2f, %.2f) • %s", normX, normY, deltaText),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "ORB keypoints: ${interaction.orbKeypointCount} • ${if (interaction.stateEmbedding != null) "Screen embedding synced" else "pHash state"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row {
                    IconButton(
                        enabled = enabled && index > 0,
                        onClick = onMoveUp,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ArrowUpward,
                            contentDescription = "Move up",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        enabled = enabled && index < totalCount - 1,
                        onClick = onMoveDown,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ArrowDownward,
                            contentDescription = "Move down",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Row {
                    IconButton(
                        enabled = enabled,
                        onClick = onRenameClick,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Edit,
                            contentDescription = "Label anchor",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        enabled = enabled,
                        onClick = onDeleteClick,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "Remove tap",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompiledProfileSummaryContent(
    profile: AdaptiveMacroProfile,
    appLabel: String,
    modifier: Modifier = Modifier,
    onPlayClick: () -> Unit,
    onBackToDashboard: () -> Unit
) {
    val semantics = AdaptiveMacroTheme.semanticColors
    val totalAnchors = profile.states.sumOf { it.targetAnchors.size }
    val stateEmbeddings = profile.states.count { it.stateEmbedding != null }
    val anchorEmbeddings = profile.states.sumOf { st -> st.targetAnchors.count { it.semanticEmbedding != null } }

    Box(modifier = modifier, contentAlignment = Alignment.TopCenter) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = REVIEW_MAX_WIDTH),
            shape = MaterialTheme.shapes.extraLarge,
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            ),
            border = BorderStroke(1.dp, semantics.success.copy(alpha = 0.45f))
        ) {
            Column(
                modifier = Modifier.padding(AdaptiveSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.md)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = semantics.success,
                        modifier = Modifier.size(32.dp)
                    )
                    Column {
                        Text(
                            text = profile.name,
                            style = MaterialTheme.typography.headlineSmall
                        )
                        Text(
                            text = appLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(AdaptiveSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.xs)
                    ) {
                        SummaryStatRow("Compiled Screen States", "${profile.states.size} ($stateEmbeddings Tier 2 embeddings)")
                        SummaryStatRow("Compiled Target Anchors", "$totalAnchors ($anchorEmbeddings Tier 2 embeddings)")
                        SummaryStatRow("State Transitions", profile.transitions.size.toString())
                        SummaryStatRow(
                            "Capture Aspect Reference",
                            "${profile.captureResolution.width} × ${profile.captureResolution.height} (normalized)"
                        )
                    }
                }

                Button(
                    onClick = onPlayClick,
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(AdaptiveSpacing.xs))
                    Text("Launch Overlay & Play", style = MaterialTheme.typography.titleSmall)
                }

                OutlinedButton(
                    onClick = onBackToDashboard,
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                ) {
                    Text("Back to Dashboard")
                }
            }
        }
    }
}

@Composable
private fun SummaryStatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold
        )
    }
}
