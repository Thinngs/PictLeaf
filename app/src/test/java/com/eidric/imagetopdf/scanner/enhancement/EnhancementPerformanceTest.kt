package com.eidric.imagetopdf.scanner.enhancement

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.system.measureNanoTime

/**
 * Host performance smoke test at the maximum scanner resolution.
 *
 * This is **not** a device benchmark: a desktop JVM is several times faster than
 * a phone and the Android build adds bitmap decoding and `getPixels`. The
 * purpose is to catch an accidental algorithmic blow-up and to print the real
 * pixel-buffer sizes and the measured allocation for the report.
 *
 * The time limit is intentionally generous.
 */
class EnhancementPerformanceTest {

    private val width = 2560
    private val height = 1920

    @Test
    fun maximumResolutionEnhancementStaysWithinBudget() {
        val scene = EnhancementScenes.document(
            width = width,
            height = height,
            coverage = 0.02f,
            paperLevel = 228,
            inkLevel = 50,
            noise = EnhancementScenes.NoiseType.GAUSSIAN,
            noiseAmplitude = 3f
        )
        val pixels = scene.pixels
        val megapixels = width.toLong() * height / 1_000_000.0

        println(
            "PERF size=${width}x$height megapixels=$megapixels " +
                "sourceBytes=${width.toLong() * height * 4} " +
                "lumaBytes=${width.toLong() * height} " +
                "maskBytes=${width.toLong() * height} " +
                "integralPairBytes=${width.toLong() * height * 8 * 2} " +
                "windowBytes=${width * (8 + 8 + 8 + 8)}"
        )

        val modes = listOf(
            EnhancementMode.AUTO_COLOR,
            EnhancementMode.GRAYSCALE,
            EnhancementMode.BLACK_AND_WHITE
        )
        val settings = modes.associateWith { ScanEnhancementSettings(mode = it) }

        // One warm-up run per mode lets the JIT compile the hot loops.
        for (mode in modes) {
            ScanEnhancementEngine.enhance(pixels, width, height, settings.getValue(mode))
        }

        for (mode in modes) {
            val elapsed = measureNanoTime {
                ScanEnhancementEngine.enhance(pixels, width, height, settings.getValue(mode))
            } / 1_000_000.0
            println("PERF mode=$mode elapsedMs=$elapsed")
            assertTrue(
                "Enhancement of $mode took ${elapsed}ms at ${width}x$height, " +
                    "which suggests an algorithmic blow-up.",
                elapsed < 15_000.0
            )
        }
    }

    @Test
    fun allocationStaysWithinTheDocumentedBudget() {
        val scene = EnhancementScenes.document(
            width = 1024,
            height = 1365,
            coverage = 0.02f,
            paperLevel = 228,
            inkLevel = 50
        )
        val settings = ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
        // Warm-up.
        ScanEnhancementEngine.enhance(scene.pixels, scene.width, scene.height, settings)

        val bean = java.lang.management.ManagementFactory.getThreadMXBean()
            as? com.sun.management.ThreadMXBean
        if (bean != null) {
            val threadId = Thread.currentThread().id
            val before = bean.getThreadAllocatedBytes(threadId)
            ScanEnhancementEngine.enhance(scene.pixels, scene.width, scene.height, settings)
            val allocated = bean.getThreadAllocatedBytes(threadId) - before
            val megabytes = allocated / (1024.0 * 1024.0)
            println("PERF allocatedBytes=$allocated allocatedMb=$megabytes")
            assertTrue(
                "Binarization allocated ${megabytes}MB; two Long integral images would " +
                    "be ${scene.pixelCount * 8 * 2 / (1024.0 * 1024.0)}MB, so the sliding " +
                    "window should stay far below that.",
                allocated < scene.pixelCount.toLong() * 8 * 2
            )
        }
    }
}
