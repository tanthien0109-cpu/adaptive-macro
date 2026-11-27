package com.adaptivemacro.ui

import android.graphics.BitmapFactory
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
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.adaptivemacro.model.AdaptiveMacroProfile
import com.adaptivemacro.model.TargetAnchor
import com.adaptivemacro.repository.AdaptiveProfileRepository
import com.adaptivemacro.ui.theme.AdaptiveSpacing
import java.util.Locale

private val INSPECT_MAX_WIDTH = 720.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileInspectScreen(
    profile: AdaptiveMacroProfile,
    appLabel: String,
    repository: AdaptiveProfileRepository,
    onBack: () -> Unit,
    onSaveProfile: (AdaptiveMacroProfile) -> Unit,
    onLaunchOverlay: (AdaptiveMacroProfile) -> Unit
) {
    var editedProfile by remember(profile.profileId) { mutableStateOf(profile) }
    var editingAnchor by remember { mutableStateOf<Pair<String, TargetAnchor>?>(null) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Inspect & Edit Profile",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                },
                actions = {
                    TextButton(
                        enabled = editedProfile.name.isNotBlank(),
                        onClick = {
                            onSaveProfile(editedProfile.copy(updatedAtEpochMs = System.currentTimeMillis()))
                        }
                    ) {
                        Icon(Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Save")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 3.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = AdaptiveSpacing.md, vertical = AdaptiveSpacing.sm),
                    horizontalArrangement = Arrangement.spacedBy(AdaptiveSpacing.xs)
                ) {
                    FilledTonalButton(
                        enabled = editedProfile.name.isNotBlank(),
                        onClick = {
                            onSaveProfile(editedProfile.copy(updatedAtEpochMs = System.currentTimeMillis()))
                        },
                        shape = CircleShape,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Save Edits")
                    }
                    Button(
                        onClick = { onLaunchOverlay(editedProfile) },
                        shape = CircleShape,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Launch Overlay")
                    }
                }
            }
        }
    ) { innerPadding ->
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
            item(key = "edit_header") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = INSPECT_MAX_WIDTH),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(AdaptiveSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.xs)
                    ) {
                        OutlinedTextField(
                            value = editedProfile.name,
                            onValueChange = { updated -> editedProfile = editedProfile.copy(name = updated) },
                            label = { Text("Profile Name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = "Package: $appLabel (${editedProfile.targetPackage.ifBlank { "Any foreground app" }})",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            itemsIndexed(
                items = editedProfile.states,
                key = { _, state -> state.stateId }
            ) { _, state ->
                ElevatedCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = INSPECT_MAX_WIDTH),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.elevatedCardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(AdaptiveSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = state.label,
                                style = MaterialTheme.typography.titleMedium
                            )
                            Surface(
                                shape = CircleShape,
                                color = if (state.stateEmbedding != null) {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHighest
                                }
                            ) {
                                Text(
                                    text = if (state.stateEmbedding != null) "T2 State Embedding" else "pHash State",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (state.stateEmbedding != null) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }

                        state.targetAnchors.forEach { anchor ->
                            val templateBitmap = remember(anchor.anchorId, anchor.templatePatchPath) {
                                anchor.templatePatchPath?.let { rel ->
                                    val file = repository.resolveSafeTemplateFileOrNull(rel)
                                    if (file != null && file.exists()) {
                                        runCatching { BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap() }.getOrNull()
                                    } else {
                                        null
                                    }
                                }
                            }
                            val cx = (anchor.normalizedBounds.left + anchor.normalizedBounds.right) / 2f
                            val cy = (anchor.normalizedBounds.top + anchor.normalizedBounds.bottom) / 2f

                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth()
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
                                            .size(56.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (templateBitmap != null) {
                                            Image(
                                                bitmap = templateBitmap,
                                                contentDescription = anchor.label,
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
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = anchor.label,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = String.format(
                                                Locale.US,
                                                "Center (%.2f, %.2f) • ORB %d • Delay %dms",
                                                cx,
                                                cy,
                                                anchor.orbKeypointCount,
                                                anchor.actionPayload.postDelayMeanMs
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            text = if (anchor.semanticEmbedding != null) {
                                                "Tier 2 embedding (${anchor.semanticEmbedding.size}-D)"
                                            } else {
                                                "Tier 1 OpenCV anchor"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }

                                    IconButton(
                                        onClick = { editingAnchor = state.stateId to anchor },
                                        modifier = Modifier.size(48.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Edit,
                                            contentDescription = "Rename ${anchor.label}"
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    editingAnchor?.let { (stateId, anchor) ->
        var labelDraft by remember(anchor.anchorId) { mutableStateOf(anchor.label) }
        AlertDialog(
            onDismissRequest = { editingAnchor = null },
            title = { Text("Rename Anchor") },
            text = {
                OutlinedTextField(
                    value = labelDraft,
                    onValueChange = { labelDraft = it },
                    label = { Text("Anchor Label") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = labelDraft.isNotBlank(),
                    onClick = {
                        val trimmed = labelDraft.trim()
                        editedProfile = editedProfile.copy(
                            states = editedProfile.states.map { st ->
                                if (st.stateId != stateId) st else st.copy(
                                    targetAnchors = st.targetAnchors.map { an ->
                                        if (an.anchorId != anchor.anchorId) an else an.copy(label = trimmed)
                                    }
                                )
                            }
                        )
                        editingAnchor = null
                    }
                ) {
                    Text("Update")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingAnchor = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}
