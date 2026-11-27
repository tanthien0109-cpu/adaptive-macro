package com.adaptivemacro.repository

import android.content.Context
import com.adaptivemacro.model.ActionPayload
import com.adaptivemacro.model.AdaptiveMacroProfile
import com.adaptivemacro.model.NormalizedRect
import com.adaptivemacro.model.RecordedInteraction
import com.adaptivemacro.model.Resolution
import com.adaptivemacro.model.ScreenStateNode
import com.adaptivemacro.model.StateTransition
import com.adaptivemacro.model.TargetAnchor
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.math.hypot
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class AdaptiveProfileRepository(private val profilesDir: File) {

    constructor(context: Context) : this(File(context.filesDir, "profiles"))

    private val jsonFormatter = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun saveProfile(profile: AdaptiveMacroProfile) = withContext(Dispatchers.IO) {
        if (!profilesDir.exists() && !profilesDir.mkdirs()) {
            throw IllegalStateException("Failed to create profiles directory: ${profilesDir.absolutePath}")
        }
        val targetFile = resolveProfileFile(profile.profileId)
        val tempFile = File.createTempFile(".${targetFile.nameWithoutExtension}-", ".tmp", profilesDir)
        val serialized = toJson(profile)
        try {
            tempFile.writeText(serialized, Charsets.UTF_8)
            moveAtomically(tempFile, targetFile)
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    suspend fun loadProfile(profileId: String): AdaptiveMacroProfile? = withContext(Dispatchers.IO) {
        val targetFile = runCatching { resolveProfileFile(profileId) }.getOrNull() ?: return@withContext null
        if (!targetFile.exists() || !targetFile.isFile || targetFile.length() > MAX_PROFILE_JSON_BYTES) {
            return@withContext null
        }
        return@withContext try {
            fromJson(targetFile.readText(Charsets.UTF_8))
        } catch (_: SerializationException) {
            null
        }
    }

    suspend fun listProfiles(): List<AdaptiveMacroProfile> = withContext(Dispatchers.IO) {
        if (!profilesDir.exists() || !profilesDir.isDirectory) {
            return@withContext emptyList()
        }
        val files = profilesDir.listFiles { file ->
            file.isFile &&
                file.extension.equals("json", ignoreCase = true) &&
                file.length() <= MAX_PROFILE_JSON_BYTES
        } ?: return@withContext emptyList()

        files.mapNotNull { file ->
            try {
                fromJson(file.readText(Charsets.UTF_8))
            } catch (_: Exception) {
                null
            }
        }.sortedByDescending { it.updatedAtEpochMs }
    }

    suspend fun deleteProfile(profileId: String): Boolean = withContext(Dispatchers.IO) {
        val targetFile = runCatching { resolveProfileFile(profileId) }.getOrNull() ?: return@withContext false
        val templatesDir = runCatching { resolveProfileTemplatesDir(profileId) }.getOrNull()
        val deletedJson = if (targetFile.exists() && targetFile.isFile) {
            targetFile.delete()
        } else {
            false
        }
        if (templatesDir != null && templatesDir.exists()) {
            templatesDir.deleteRecursively()
        }
        deletedJson
    }

    suspend fun deleteAllProfiles(): Int = withContext(Dispatchers.IO) {
        if (!profilesDir.exists() || !profilesDir.isDirectory) return@withContext 0
        var removedCount = 0
        profilesDir.listFiles { file ->
            file.isFile && file.extension.equals("json", ignoreCase = true)
        }?.forEach { file ->
            if (file.delete()) {
                removedCount++
            }
        }
        val templatesDir = File(profilesDir, "templates")
        if (templatesDir.exists()) {
            templatesDir.deleteRecursively()
        }
        removedCount
    }

    fun saveTemplatePatch(profileId: String, anchorId: String, pngBytes: ByteArray): String {
        validateIdentifier(profileId, "profileId")
        validateIdentifier(anchorId, "anchorId")
        val relativePath = "templates/$profileId/$anchorId.png"
        val targetFile = resolveTemplateFile(relativePath)
        val parentDir = targetFile.parentFile
            ?: throw IllegalStateException("Missing parent directory for template: ${targetFile.absolutePath}")
        if (!parentDir.exists() && !parentDir.mkdirs()) {
            throw IllegalStateException("Failed to create template directory: ${parentDir.absolutePath}")
        }
        val tempFile = File.createTempFile(".$anchorId-", ".png.tmp", parentDir)
        try {
            tempFile.writeBytes(pngBytes)
            moveAtomically(tempFile, targetFile)
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
        return relativePath
    }

    fun resolveTemplateFile(relativePath: String): File {
        return resolveSafeTemplateFile(profilesDir, relativePath)
            ?: throw IllegalArgumentException("Invalid template path: $relativePath")
    }

    fun resolveSafeTemplateFileOrNull(relativePath: String): File? {
        return resolveSafeTemplateFile(profilesDir, relativePath)
    }

    fun toJson(profile: AdaptiveMacroProfile): String = jsonFormatter.encodeToString(profile)

    fun fromJson(json: String): AdaptiveMacroProfile = jsonFormatter.decodeFromString(json)

    private fun validateIdentifier(value: String, fieldName: String) {
        require(SAFE_ID_REGEX.matches(value)) {
            "Invalid $fieldName: $value"
        }
    }

    companion object {
        private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
        private const val MAX_PROFILE_JSON_BYTES = 4L * 1024L * 1024L

        fun resolveSafeTemplateFile(profilesDir: File, relativePath: String): File? {
            val normalizedRel = relativePath.trim()
            if (normalizedRel.isEmpty() ||
                normalizedRel.contains('\\') ||
                normalizedRel.contains("..") ||
                normalizedRel.startsWith("/") ||
                !normalizedRel.startsWith("templates/") ||
                !normalizedRel.endsWith(".png")
            ) {
                return null
            }
            val templatesRoot = File(profilesDir, "templates").toPath().toAbsolutePath().normalize()
            val candidate = File(profilesDir, normalizedRel).toPath().toAbsolutePath().normalize()
            if (!candidate.startsWith(templatesRoot) || candidate == templatesRoot) {
                return null
            }
            return candidate.toFile()
        }
    }

    private fun resolveProfileTemplatesDir(profileId: String): File {
        validateIdentifier(profileId, "profileId")
        val templatesRoot = File(profilesDir, "templates")
        val targetDir = File(templatesRoot, profileId)
        val normalizedRoot = templatesRoot.toPath().normalize()
        val normalizedTarget = targetDir.toPath().normalize()
        require(normalizedTarget.parent == normalizedRoot) {
            "Resolved templates directory escapes profiles directory"
        }
        return targetDir
    }

    private fun resolveProfileFile(profileId: String): File {
        validateIdentifier(profileId, "profileId")
        val target = File(profilesDir, "$profileId.json")
        val normalizedDir = profilesDir.toPath().normalize()
        val normalizedTarget = target.toPath().normalize()
        require(normalizedTarget.parent == normalizedDir) {
            "Resolved profile path escapes profiles directory"
        }
        return target
    }

    private fun moveAtomically(source: File, destination: File) {
        try {
            Files.move(
                source.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }
}

object ProfileCompiler {

    private const val GLOBAL_PHASH_HAMMING_THRESHOLD = 10
    private const val PATCH_PHASH_HAMMING_THRESHOLD = 8
    private const val SPATIAL_PROXIMITY_THRESHOLD = 0.08f

    private class StateCluster(
        val stateId: String,
        val representativeGlobalPHash: Long,
        val interactions: MutableList<IndexedInteraction> = mutableListOf(),
        val anchorClusters: MutableList<AnchorCluster> = mutableListOf()
    )

    private class AnchorCluster(
        val anchorId: String,
        val representativePatchPHash: Long,
        val interactions: MutableList<IndexedInteraction> = mutableListOf()
    ) {
        var meanNormX: Float = 0f
        var meanNormY: Float = 0f

        fun add(item: IndexedInteraction) {
            val count = interactions.size
            meanNormX = ((meanNormX * count) + item.normX) / (count + 1)
            meanNormY = ((meanNormY * count) + item.normY) / (count + 1)
            interactions.add(item)
        }
    }

    private data class IndexedInteraction(
        val chronologicalIndex: Int,
        val interaction: RecordedInteraction,
        val normX: Float,
        val normY: Float
    )

    private data class TransitionKey(
        val fromStateId: String,
        val viaAnchorId: String,
        val toStateId: String
    )

    private data class TransitionAccumulator(
        var count: Int = 0,
        var totalDurationMs: Long = 0L
    )

    fun compile(
        name: String,
        targetPackage: String,
        interactions: List<RecordedInteraction>,
        existingProfileId: String? = null,
        preserveInputOrder: Boolean = false,
        templateWriter: ((profileId: String, anchorId: String, pngBytes: ByteArray) -> String)? = null
    ): AdaptiveMacroProfile {
        val nowMs = System.currentTimeMillis()
        val profileId = existingProfileId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

        if (interactions.isEmpty()) {
            return AdaptiveMacroProfile(
                profileId = profileId,
                name = name,
                targetPackage = targetPackage,
                createdAtEpochMs = nowMs,
                updatedAtEpochMs = nowMs,
                captureResolution = Resolution(width = 0, height = 0),
                states = emptyList(),
                transitions = emptyList()
            )
        }

        val ordered = if (preserveInputOrder) interactions else interactions.sortedBy { it.timestampMs }
        val resolution = Resolution(
            width = ordered.first().screenWidth.coerceAtLeast(0),
            height = ordered.first().screenHeight.coerceAtLeast(0)
        )

        val stateClusters = mutableListOf<StateCluster>()
        val assignedStateByIndex = arrayOfNulls<String>(ordered.size)
        val assignedAnchorByIndex = arrayOfNulls<String>(ordered.size)

        ordered.forEachIndexed { index, interaction ->
            val (normX, normY) = normalizedCenter(interaction)
            val indexed = IndexedInteraction(
                chronologicalIndex = index,
                interaction = interaction,
                normX = normX,
                normY = normY
            )

            // Cluster screen states by closest global pHash within <= 10 bits.
            val matchedState = stateClusters
                .map { cluster -> cluster to hammingDistance(interaction.globalPHash, cluster.representativeGlobalPHash) }
                .filter { (_, distance) -> distance <= GLOBAL_PHASH_HAMMING_THRESHOLD }
                .minByOrNull { (_, distance) -> distance }
                ?.first
                ?: StateCluster(
                    stateId = "state_${stateClusters.size + 1}",
                    representativeGlobalPHash = interaction.globalPHash
                ).also { stateClusters.add(it) }

            matchedState.interactions.add(indexed)
            assignedStateByIndex[index] = matchedState.stateId

            // Within the matched state, deduplicate repeated taps by patch pHash <= 8 AND spatial proximity <= 0.08.
            val matchedAnchor = matchedState.anchorClusters
                .mapNotNull { anchor ->
                    val hashDist = hammingDistance(interaction.patchPHash, anchor.representativePatchPHash)
                    val spatialDist = hypot(normX - anchor.meanNormX, normY - anchor.meanNormY)
                    if (hashDist <= PATCH_PHASH_HAMMING_THRESHOLD && spatialDist <= SPATIAL_PROXIMITY_THRESHOLD) {
                        Triple(anchor, hashDist, spatialDist)
                    } else {
                        null
                    }
                }
                .minWithOrNull(compareBy<Triple<AnchorCluster, Int, Float>> { it.second }.thenBy { it.third })
                ?.first
                ?: AnchorCluster(
                    anchorId = "${matchedState.stateId}_anchor_${matchedState.anchorClusters.size + 1}",
                    representativePatchPHash = interaction.patchPHash
                ).also { matchedState.anchorClusters.add(it) }

            matchedAnchor.add(indexed)
            assignedAnchorByIndex[index] = matchedAnchor.anchorId
        }

        val stateNodes = stateClusters.mapIndexed { stateIdx, stateCluster ->
            val totalAnchorsInState = stateCluster.anchorClusters.size
            val anchors = stateCluster.anchorClusters.mapIndexed { anchorIdx, anchorCluster ->
                val customLabel = anchorCluster.interactions
                    .firstNotNullOfOrNull { it.interaction.customLabel?.trim()?.takeIf { lbl -> lbl.isNotEmpty() } }
                buildTargetAnchor(
                    profileId = profileId,
                    label = customLabel ?: "Target ${anchorIdx + 1}",
                    priority = if (preserveInputOrder) (totalAnchorsInState - anchorIdx) else 0,
                    anchorCluster = anchorCluster,
                    sortedInteractions = ordered,
                    templateWriter = templateWriter
                )
            }
            val stateEmbeddings = stateCluster.interactions.mapNotNull { it.interaction.stateEmbedding }
            val avgStateEmbedding = averageAndNormalizeEmbedding(stateEmbeddings)
            ScreenStateNode(
                stateId = stateCluster.stateId,
                label = "Screen ${stateIdx + 1}",
                globalPHash = stateCluster.representativeGlobalPHash,
                globalPHashHammingThreshold = GLOBAL_PHASH_HAMMING_THRESHOLD,
                stateEmbedding = avgStateEmbedding,
                targetAnchors = anchors
            )
        }

        val transitionAccumulators = LinkedHashMap<TransitionKey, TransitionAccumulator>()
        for (i in 0 until ordered.size - 1) {
            val fromStateId = assignedStateByIndex[i] ?: continue
            val viaAnchorId = assignedAnchorByIndex[i] ?: continue
            val toStateId = assignedStateByIndex[i + 1] ?: continue
            val deltaMs = (ordered[i + 1].timestampMs - ordered[i].timestampMs).coerceAtLeast(0L)

            val key = TransitionKey(fromStateId, viaAnchorId, toStateId)
            val acc = transitionAccumulators.getOrPut(key) { TransitionAccumulator() }
            acc.count += 1
            acc.totalDurationMs += deltaMs
        }

        val transitions = transitionAccumulators.map { (key, acc) ->
            StateTransition(
                fromStateId = key.fromStateId,
                viaAnchorId = key.viaAnchorId,
                toStateId = key.toStateId,
                observedCount = acc.count,
                avgTransitionMs = acc.totalDurationMs / acc.count
            )
        }

        return AdaptiveMacroProfile(
            profileId = profileId,
            name = name,
            targetPackage = targetPackage,
            createdAtEpochMs = nowMs,
            updatedAtEpochMs = nowMs,
            captureResolution = resolution,
            states = stateNodes,
            transitions = transitions
        )
    }

    private fun buildTargetAnchor(
        profileId: String,
        label: String,
        priority: Int,
        anchorCluster: AnchorCluster,
        sortedInteractions: List<RecordedInteraction>,
        templateWriter: ((profileId: String, anchorId: String, pngBytes: ByteArray) -> String)?
    ): TargetAnchor {
        val rawItems = anchorCluster.interactions
        val mergedBounds = mergeNormalizedBounds(rawItems.map { it.interaction })

        // Pick the interaction with the richest ORB descriptor set as representative.
        val representative = rawItems.maxWithOrNull(
            compareBy<IndexedInteraction> { it.interaction.orbKeypointCount }
                .thenBy { if (it.interaction.orbDescriptorsBase64.isNotEmpty()) 1 else 0 }
                .thenBy { if (it.interaction.templatePatchPngBytes != null) 1 else 0 }
        )?.interaction ?: rawItems.first().interaction

        val embeddings = rawItems.mapNotNull { it.interaction.semanticEmbedding }
        val representativeEmbedding = averageAndNormalizeEmbedding(embeddings)

        val hasTemplateBytes = representative.templatePatchPngBytes != null
        val templatePatchPath = representative.templatePatchPngBytes?.let { pngBytes ->
            templateWriter?.invoke(profileId, anchorCluster.anchorId, pngBytes)
        }
        val templateRefWidth = if (hasTemplateBytes) representative.templateReferenceWidthPx else 0
        val templateRefHeight = if (hasTemplateBytes) representative.templateReferenceHeightPx else 0

        val outgoingDelaysMs = rawItems.mapNotNull { indexed ->
            val nextIdx = indexed.chronologicalIndex + 1
            if (nextIdx < sortedInteractions.size) {
                (sortedInteractions[nextIdx].timestampMs - indexed.interaction.timestampMs).coerceAtLeast(0L)
            } else {
                null
            }
        }

        val basePayload = ActionPayload()
        val inferredPostDelayMs = if (outgoingDelaysMs.isNotEmpty()) {
            outgoingDelaysMs.average().roundToLong().coerceAtLeast(basePayload.minPostDelayMs)
        } else {
            basePayload.postDelayMeanMs
        }

        return TargetAnchor(
            anchorId = anchorCluster.anchorId,
            label = label,
            normalizedBounds = mergedBounds,
            patchPHash = representative.patchPHash,
            orbDescriptorsBase64 = representative.orbDescriptorsBase64,
            orbKeypointCount = representative.orbKeypointCount,
            semanticEmbedding = representativeEmbedding,
            templatePatchPath = templatePatchPath,
            templateReferenceWidthPx = templateRefWidth,
            templateReferenceHeightPx = templateRefHeight,
            actionPayload = basePayload.copy(postDelayMeanMs = inferredPostDelayMs),
            priority = priority
        )
    }

    private fun mergeNormalizedBounds(interactions: List<RecordedInteraction>): NormalizedRect {
        var minLeft = 1f
        var minTop = 1f
        var maxRight = 0f
        var maxBottom = 0f

        for (item in interactions) {
            val w = item.screenWidth.coerceAtLeast(1).toFloat()
            val h = item.screenHeight.coerceAtLeast(1).toFloat()
            val halfPatchW = (item.patchSizePx.coerceAtLeast(1).toFloat() / 2f) / w
            val halfPatchH = (item.patchSizePx.coerceAtLeast(1).toFloat() / 2f) / h
            val cx = (item.rawX / w).coerceIn(0f, 1f)
            val cy = (item.rawY / h).coerceIn(0f, 1f)

            val left = (cx - halfPatchW).coerceIn(0f, 1f)
            val top = (cy - halfPatchH).coerceIn(0f, 1f)
            val right = (cx + halfPatchW).coerceIn(left, 1f)
            val bottom = (cy + halfPatchH).coerceIn(top, 1f)

            if (left < minLeft) minLeft = left
            if (top < minTop) minTop = top
            if (right > maxRight) maxRight = right
            if (bottom > maxBottom) maxBottom = bottom
        }

        return NormalizedRect(
            left = minLeft.coerceIn(0f, 1f),
            top = minTop.coerceIn(0f, 1f),
            right = maxRight.coerceIn(minLeft, 1f),
            bottom = maxBottom.coerceIn(minTop, 1f)
        )
    }

    private fun averageAndNormalizeEmbedding(embeddings: List<List<Float>>): List<Float>? {
        if (embeddings.isEmpty()) return null
        val dim = embeddings.first().size
        if (dim == 0) return null
        val compatible = embeddings.filter { it.size == dim }
        if (compatible.isEmpty()) return null

        val sum = FloatArray(dim)
        for (vec in compatible) {
            for (i in 0 until dim) {
                sum[i] += vec[i]
            }
        }
        val count = compatible.size.toFloat()
        var normSq = 0.0
        for (i in 0 until dim) {
            sum[i] /= count
            normSq += (sum[i] * sum[i]).toDouble()
        }
        val norm = sqrt(normSq).toFloat()
        if (norm <= 1e-6f) {
            return sum.toList()
        }
        for (i in 0 until dim) {
            sum[i] /= norm
        }
        return sum.toList()
    }

    private fun normalizedCenter(interaction: RecordedInteraction): Pair<Float, Float> {
        val w = interaction.screenWidth.coerceAtLeast(1).toFloat()
        val h = interaction.screenHeight.coerceAtLeast(1).toFloat()
        return (interaction.rawX / w).coerceIn(0f, 1f) to (interaction.rawY / h).coerceIn(0f, 1f)
    }

    private fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)
}
