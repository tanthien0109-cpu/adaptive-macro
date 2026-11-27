package com.adaptivemacro.vision

import com.adaptivemacro.accessibility.GestureHumanizer
import com.adaptivemacro.model.ActionPayload
import com.adaptivemacro.model.GestureType
import com.adaptivemacro.model.NormalizedRect
import com.adaptivemacro.model.RecordedInteraction
import com.adaptivemacro.repository.AdaptiveProfileRepository
import com.adaptivemacro.repository.ProfileCompiler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Locale
import kotlin.math.sqrt

/**
 * Deterministic pure-JVM micro-benchmarks guarding hot-path vision, compiler, serialization,
 * and coordinate/gesture synthesis latencies.
 */
class PerformanceBenchmarkTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun benchmark_coreVisionCompilerAndSerializationHotPaths() {
        // 1. Tier 0 fast 9x8 dHash computation
        val gray9x8 = IntArray(72) { idx -> ((idx * 17) % 255) }
        var dHashSink = 0L
        repeat(500) { dHashSink = dHashSink xor PerceptualHash.computeDHashFromGray9x8(gray9x8) }
        val dHashIters = 10_000
        val dHashStartNs = System.nanoTime()
        repeat(dHashIters) {
            dHashSink = dHashSink xor PerceptualHash.computeDHashFromGray9x8(gray9x8)
        }
        val dHashTotalNs = System.nanoTime() - dHashStartNs
        val dHashUsPerOp = dHashTotalNs.toDouble() / dHashIters / 1_000.0

        // 2. ProfileCompiler with 20 interactions carrying full 1024-D state + anchor embeddings
        val embAnchor = List(1024) { i -> ((i % 13) + 1) / 256f }
        val embState = List(1024) { i -> ((i % 7) + 1) / 256f }
        val stateHashes = longArrayOf(
            0x0000_0000_0000_0000L,
            0x0000_0000_FFFF_FFFFuL.toLong(),
            0xFFFF_FFFF_0000_0000uL.toLong(),
            0x5555_5555_AAAA_AAAAuL.toLong()
        )
        val patchHashes = longArrayOf(
            0x0000_0000_0000_0000L,
            0x0000_FFFF_0000_FFFFuL.toLong(),
            0xFFFF_0000_FFFF_0000uL.toLong(),
            0x3333_CCCC_3333_CCCCuL.toLong()
        )
        val sampleInteractions = (0 until 20).map { i ->
            val stateBucket = i / 5
            val anchorBucket = i % 4
            RecordedInteraction(
                interactionId = "bench-$i",
                timestampMs = 1_000L + i * 750L,
                rawX = 200f + anchorBucket * 180f,
                rawY = 400f + anchorBucket * 240f,
                screenWidth = 1080,
                screenHeight = 2400,
                patchPHash = patchHashes[anchorBucket],
                orbDescriptorsBase64 = "b3JiLWRlc2NyaXB0b3I=",
                orbKeypointCount = 24,
                globalPHash = stateHashes[stateBucket],
                semanticEmbedding = embAnchor,
                stateEmbedding = embState,
                customLabel = "Action ${anchorBucket + 1}",
                patchSizePx = 128
            )
        }
        var compiledSink = ProfileCompiler.compile("Warm", "com.haugland.woa", sampleInteractions)
        val compileIters = 50
        val compileStartNs = System.nanoTime()
        repeat(compileIters) {
            compiledSink = ProfileCompiler.compile(
                name = "Benchmark $it",
                targetPackage = "com.haugland.woa",
                interactions = sampleInteractions,
                preserveInputOrder = true
            )
        }
        val compileTotalNs = System.nanoTime() - compileStartNs
        val compileMsPerOp = compileTotalNs.toDouble() / compileIters / 1_000_000.0
        assertEquals(4, compiledSink.states.size)

        // 3. JSON serialization + deserialization round-trip with 1024-D embeddings
        val repo = AdaptiveProfileRepository(tempFolder.newFolder("bench_repo"))
        val roundTripIters = 100
        var jsonSizeBytes = 0
        val jsonStartNs = System.nanoTime()
        repeat(roundTripIters) {
            val json = repo.toJson(compiledSink)
            jsonSizeBytes = json.length
            val parsed = repo.fromJson(json)
            assertEquals(compiledSink.profileId, parsed.profileId)
        }
        val jsonTotalNs = System.nanoTime() - jsonStartNs
        val jsonMsPerOp = jsonTotalNs.toDouble() / roundTripIters / 1_000_000.0

        // 4. Coordinate denormalization + humanized tap + cosine similarity
        val rect = NormalizedRect(0.25f, 0.40f, 0.35f, 0.55f)
        val gestureIters = 10_000
        var coordAcc = 0.0
        val gestureStartNs = System.nanoTime()
        repeat(gestureIters) {
            val b = rect.toPixelBounds(2400, 1080)
            val pt = GestureHumanizer.sampleTapCoordinates(b.left, b.top, b.right, b.bottom, 0.15f)
            val dur = GestureHumanizer.sampleGestureDurationMs(ActionPayload(gestureType = GestureType.TAP))
            coordAcc += pt.x + pt.y + dur + (if (dHashSink != 0L) 0.0 else 0.0)
        }
        val gestureTotalNs = System.nanoTime() - gestureStartNs
        val gestureUsPerOp = gestureTotalNs.toDouble() / gestureIters / 1_000.0

        val cosIters = 5_000
        var cosAcc = 0.0
        val cosStartNs = System.nanoTime()
        repeat(cosIters) {
            cosAcc += cosine(embAnchor, embState)
        }
        val cosTotalNs = System.nanoTime() - cosStartNs
        val cosUsPerOp = cosTotalNs.toDouble() / cosIters / 1_000.0

        println(
            String.format(
                Locale.US,
                "BENCHMARK_RESULTS dHash=%.3fus compile20x1024D=%.3fms jsonRoundTrip(%dB)=%.3fms tapSample=%.3fus cosine1024D=%.3fus (sink=%.1f)",
                dHashUsPerOp,
                compileMsPerOp,
                jsonSizeBytes,
                jsonMsPerOp,
                gestureUsPerOp,
                cosUsPerOp,
                coordAcc + cosAcc
            )
        )

        // Loose CI sanity ceilings (well above typical fast desktop times)
        assertTrue("dHash too slow: ${dHashUsPerOp}us", dHashUsPerOp < 1_000.0)
        assertTrue("compile too slow: ${compileMsPerOp}ms", compileMsPerOp < 500.0)
        assertTrue("json round-trip too slow: ${jsonMsPerOp}ms", jsonMsPerOp < 500.0)
    }

    private fun cosine(a: List<Float>, b: List<Float>): Double {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            val va = a[i].toDouble()
            val vb = b[i].toDouble()
            dot += va * vb
            na += va * va
            nb += vb * vb
        }
        val denom = sqrt(na) * sqrt(nb)
        return if (denom > 1e-12) dot / denom else 0.0
    }
}
