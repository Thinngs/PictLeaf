package com.eidric.imagetopdf.scanner.detection

import com.eidric.imagetopdf.scanner.model.ScanPoint
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.system.measureNanoTime

/**
 * Host performance smoke test for the pure detector.
 *
 * This measures the JVM implementation on a 1024x1024 analysis image. It is
 * **not** a device measurement: the Android build adds bitmap decoding and
 * ARGB extraction, and a phone's CPU is much slower than a desktop JVM. The
 * assertion is intentionally extremely generous; its purpose is to catch an
 * accidental O(n^4) blow-up, not to claim a production latency.
 */
class DocumentGeometryDetectionPerformanceTest {

    @Test
    @Suppress("DEPRECATION")
    fun oneMegapixelDetectionCompletesInAReasonableTime() {
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = listOf(
                ScanPoint(0.17f, 0.14f),
                ScanPoint(0.84f, 0.15f),
                ScanPoint(0.83f, 0.86f),
                ScanPoint(0.16f, 0.85f)
            ),
            backgroundBase = 48f
        )
        val image = scene.toGrayImage()
        val detector = DocumentGeometryDetector()

        // Warm-up runs let the JIT compile the hot loops before measuring.
        repeat(2) { detector.detect(image) }

        val timesMs = (0 until 5).map { index ->
            val elapsed = measureNanoTime { detector.detect(image) } / 1_000_000.0
            println("JVM DETECT run=$index elapsedMs=$elapsed")
            elapsed
        }
        val average = timesMs.average()
        println("JVM DETECT summary averageMs=$average minMs=${timesMs.min()} maxMs=${timesMs.max()}")

        val allocationBean = java.lang.management.ManagementFactory.getThreadMXBean()
            as? com.sun.management.ThreadMXBean
        if (allocationBean != null) {
            val threadId = Thread.currentThread().id
            val before = allocationBean.getThreadAllocatedBytes(threadId)
            detector.detect(image)
            val allocated = allocationBean.getThreadAllocatedBytes(threadId) - before
            println("JVM DETECT allocatedBytes=$allocated allocatedMb=${allocated / (1024.0 * 1024.0)}")
        }

        assertTrue(
            "Detection took ${average}ms on the JVM, which suggests an algorithmic blow-up.",
            average < 5_000.0
        )
    }
}
