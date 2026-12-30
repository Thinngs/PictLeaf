package com.eidric.imagetopdf.scanner.enhancement

/**
 * Shared conversion from a synthetic [Scene] to the inputs of the pure stages.
 *
 * The engine does the same work internally; these helpers let the stage tests
 * (tone curve, noise estimator, binarizer) run on exactly the same pixels as
 * the end-to-end tests.
 */
internal object LumaFixtures {

    fun luma(scene: Scene): ByteArray {
        val plane = ByteArray(scene.pixelCount)
        for (index in plane.indices) {
            plane[index] = EnhancementMetrics.luminance(scene.pixels[index]).toByte()
        }
        return plane
    }

    fun statistics(
        scene: Scene,
        params: AutoToneParams = AutoToneParams.DEFAULT
    ): ToneStatistics {
        val plane = luma(scene)
        val histogram = AutoTone.histogramOf(plane, scene.width, scene.height)
        return AutoTone.analyze(histogram, scene.pixelCount, params).statistics
    }

    /** Mean chroma of the bright pixels, as the engine measures it. */
    fun paperChroma(scene: Scene, paperLevel: Int): Float {
        var chromaSum = 0L
        var count = 0L
        for (index in 0 until scene.pixelCount) {
            val level = EnhancementMetrics.luminance(scene.pixels[index])
            if (level in (paperLevel - 8)..paperLevel) {
                chromaSum += EnhancementMetrics.chroma(scene.pixels[index]).toLong()
                count++
            }
        }
        return if (count == 0L) 0f else chromaSum.toFloat() / count
    }

    /** Full binarization of a scene with the production defaults. */
    fun binarize(
        scene: Scene,
        params: BinarizationParams = BinarizationParams.DEFAULT,
        guards: BinarizationGuards = BinarizationGuards.DEFAULT
    ): BinarizationOutcome {
        val plane = luma(scene)
        val histogram = AutoTone.histogramOf(plane, scene.width, scene.height)
        val statistics = AutoTone.analyze(histogram, scene.pixelCount, AutoToneParams.DEFAULT)
            .statistics
        val noise = NoiseEstimator.estimate(plane, scene.width, scene.height)
        return SauvolaBinarizer(params, guards).binarize(
            luma = plane,
            width = scene.width,
            height = scene.height,
            statistics = statistics,
            paperChroma = paperChroma(scene, statistics.paperLevel),
            noiseSigma = noise.sigma
        )
    }
}
