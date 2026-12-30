package com.eidric.imagetopdf.scanner.enhancement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The noise estimator is the replacement for the rejected 4x4-block standard
 * deviation gate. These tests pin down the two properties that matter:
 *
 * 1. it measures sensor noise, not text (coverage independence),
 * 2. it still reports real noise and texture.
 */
class NoiseEstimatorTest {

    @Test
    fun aFlatPageHasNoNoise() {
        val scene = EnhancementScenes.blank(width = 200, height = 150, level = 210)
        val estimate = NoiseEstimator.estimate(
            LumaFixtures.luma(scene),
            scene.width,
            scene.height
        )

        assertEquals(0f, estimate.sigma, 0.001f)
        assertEquals(0, estimate.medianAbsDifference)
        assertEquals(200L * 149 + 150L * 199, estimate.sampleCount)
    }

    @Test
    fun gaussianNoiseIsMeasuredWithinTolerance() {
        val scene = EnhancementScenes.blank(
            width = 256,
            height = 256,
            level = 200,
            noise = EnhancementScenes.NoiseType.GAUSSIAN,
            noiseAmplitude = 6f
        )
        val estimate = NoiseEstimator.estimate(
            LumaFixtures.luma(scene),
            scene.width,
            scene.height
        )

        println("NOISE gaussian6 sigma=${estimate.sigma} median=${estimate.medianAbsDifference}")
        assertTrue(
            "Gaussian sigma 6 was estimated as ${estimate.sigma}",
            estimate.sigma in 4.5f..7.5f
        )
    }

    @Test
    fun uniformNoiseIsMeasuredWithinTolerance() {
        val scene = EnhancementScenes.blank(
            width = 256,
            height = 256,
            level = 200,
            noise = EnhancementScenes.NoiseType.UNIFORM,
            noiseAmplitude = 20f
        )
        val estimate = NoiseEstimator.estimate(
            LumaFixtures.luma(scene),
            scene.width,
            scene.height
        )

        println("NOISE uniform20 sigma=${estimate.sigma} median=${estimate.medianAbsDifference}")
        assertTrue(
            "Uniform +/-20 was estimated as ${estimate.sigma}",
            estimate.sigma in 9f..16f
        )
    }

    @Test
    fun textCoverageDoesNotInflateTheEstimator() {
        val coverageCases = listOf(0.005f, 0.01f, 0.05f)
        val estimates = mutableListOf<Pair<Float, Float>>()

        for (coverage in coverageCases) {
            val scene = EnhancementScenes.document(
                width = 600,
                height = 600,
                coverage = coverage,
                paperLevel = 235,
                inkLevel = 45
            )
            val plane = LumaFixtures.luma(scene)
            val estimate = NoiseEstimator.estimate(plane, scene.width, scene.height)
            val statistics = LumaFixtures.statistics(scene)
            estimates += estimate.sigma to statistics.stdDevLuma

            println(
                "NOISE coverage=$coverage sigma=${estimate.sigma} " +
                    "globalStd=${statistics.stdDevLuma} " +
                    "measuredCoverage=${scene.inkCoverage}"
            )
            assertTrue(
                "Clean ${coverage * 100}% text must not look noisy, " +
                    "estimated sigma ${estimate.sigma}",
                estimate.sigma < 1.0f
            )
            assertTrue(
                "The scene must contain text, coverage was ${scene.inkCoverage}",
                scene.inkCoverage > coverage * 0.8f
            )
        }

        // The old global-standard-deviation idea would grow with ink coverage.
        assertTrue(
            "Sanity check: the global standard deviation does grow with coverage",
            estimates[2].second > estimates[0].second * 2f
        )
        assertTrue(
            "The noise estimate must not grow with coverage",
            estimates[2].first < 1.0f
        )
    }

    @Test
    fun denseTextDoesNotLookLikeNoise() {
        val scene = EnhancementScenes.document(
            width = 400,
            height = 400,
            coverage = 0.20f,
            paperLevel = 235,
            inkLevel = 45
        )
        val plane = LumaFixtures.luma(scene)
        val estimate = NoiseEstimator.estimate(plane, scene.width, scene.height)
        val statistics = LumaFixtures.statistics(scene)

        println(
            "NOISE denseText sigma=${estimate.sigma} globalStd=${statistics.stdDevLuma}"
        )
        assertTrue(
            "Dense text is content, not noise (sigma ${estimate.sigma})",
            estimate.sigma < 2f
        )
        assertTrue(
            "Sanity check: the global std is large for dense text " +
                "(${statistics.stdDevLuma})",
            statistics.stdDevLuma > 40f
        )
    }

    @Test
    fun noisySparseTextKeepsItsNoiseEstimate() {
        val sigmas = mutableListOf<Float>()
        for (coverage in listOf(0.005f, 0.01f, 0.05f)) {
            val scene = EnhancementScenes.document(
                width = 600,
                height = 600,
                coverage = coverage,
                paperLevel = 235,
                inkLevel = 45,
                noise = EnhancementScenes.NoiseType.GAUSSIAN,
                noiseAmplitude = 2f
            )
            val estimate = NoiseEstimator.estimate(
                LumaFixtures.luma(scene),
                scene.width,
                scene.height
            )
            sigmas += estimate.sigma
            println("NOISE noisyCoverage=$coverage sigma=${estimate.sigma}")
            assertTrue(
                "Sigma 2 noise was estimated as ${estimate.sigma} at $coverage",
                estimate.sigma in 1.4f..3.2f
            )
        }
        val spread = sigmas.max() - sigmas.min()
        assertTrue("The estimate must be coverage independent, spread $spread", spread < 1.0f)
    }

    @Test
    fun paperTextureIsReportedAsModerateNoise() {
        val scene = EnhancementScenes.document(
            width = 400,
            height = 400,
            coverage = 0.03f,
            paperLevel = 235,
            inkLevel = 45,
            noise = EnhancementScenes.NoiseType.PAPER_TEXTURE,
            noiseAmplitude = 8f
        )
        val estimate = NoiseEstimator.estimate(
            LumaFixtures.luma(scene),
            scene.width,
            scene.height
        )

        println("NOISE paperTexture sigma=${estimate.sigma}")
        assertTrue(
            "Paper grain should be reported, was ${estimate.sigma}",
            estimate.sigma in 0.5f..6f
        )
    }

    @Test
    fun jpegLikeNoiseIsMeasured() {
        val scene = EnhancementScenes.document(
            width = 400,
            height = 400,
            coverage = 0.03f,
            paperLevel = 235,
            inkLevel = 45,
            noise = EnhancementScenes.NoiseType.JPEG_LIKE,
            noiseAmplitude = 8f
        )
        val estimate = NoiseEstimator.estimate(
            LumaFixtures.luma(scene),
            scene.width,
            scene.height
        )

        println("NOISE jpegLike sigma=${estimate.sigma}")
        assertTrue(
            "JPEG blocking should be visible to the estimator, was ${estimate.sigma}",
            estimate.sigma in 0.5f..10f
        )
    }

    @Test
    fun rejectsInvalidPlanes() {
        assertThrows(IllegalArgumentException::class.java) {
            NoiseEstimator.estimate(ByteArray(4), 0, 4)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NoiseEstimator.estimate(ByteArray(4), 3, 3)
        }
        assertThrows(IllegalArgumentException::class.java) {
            NoiseEstimator.estimate(ByteArray(0), 2, 2)
        }
    }
}
