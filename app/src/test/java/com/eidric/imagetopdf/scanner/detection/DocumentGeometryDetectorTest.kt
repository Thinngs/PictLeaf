package com.eidric.imagetopdf.scanner.detection

import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.DocumentDetectionResult
import com.eidric.imagetopdf.scanner.model.ScanPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * Host accuracy tests for the automatic detector.
 *
 * These are synthetic scenes, not real photographs. They prove that the geometry
 * pipeline finds and orders a page under controlled conditions and, just as
 * importantly, that a non-document scene is not reported as HIGH confidence.
 * Real-camera behaviour needs device testing with real photos and is not
 * established by this class.
 */
class DocumentGeometryDetectorTest {

    private val detector = DocumentGeometryDetector()

    @Test
    fun equallyStrongPagesRequireReviewEvenWithSharpContours() {
        val width = 1024
        val height = 512
        fun detectPages(count: Int): DocumentDetectionResult {
            val pixels = FloatArray(width * height) { index ->
                val x = index % width
                val y = index / width
                if (x < count * 512 && x % 512 in 96 until 416 && y in 56 until 456) 240f else 40f
            }
            return detector.detect(GrayImage(width, height, pixels))
        }

        assertEquals(DetectionConfidence.HIGH, detectPages(1).confidence)
        val pair = detectPages(2)
        assertEquals(2, pair.diagnostics.candidateCount)
        assertTrue(pair.score >= DetectionScoring.HIGH_SCORE_THRESHOLD)
        assertEquals(DetectionConfidence.MEDIUM, pair.confidence)
        assertNotNull(pair.quad)
    }

    @Test
    fun whitePaperOnDarkBackgroundIsDetectedWithHighConfidence() {
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = listOf(
                ScanPoint(0.15f, 0.12f),
                ScanPoint(0.85f, 0.12f),
                ScanPoint(0.85f, 0.88f),
                ScanPoint(0.15f, 0.88f)
            ),
            backgroundBase = 40f,
            paperValue = 238f,
            paperGradient = 4f
        )

        val result = detector.detect(scene.toGrayImage())

        report("white-paper", scene, result)
        assertEquals(DetectionConfidence.HIGH, result.confidence)
        assertCornerAccuracy(scene, result, maximumDiagonalFraction = 0.02f)
    }

    @Test
    fun tiltedPaperIsDetected() {
        val quad = SyntheticScenes.rotatedQuad(
            width = 1024,
            height = 1024,
            centerX = 512f,
            centerY = 512f,
            halfWidth = 360f,
            halfHeight = 280f,
            degrees = 12f
        )
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = quad,
            backgroundBase = 55f,
            paperValue = 236f
        )

        val result = detector.detect(scene.toGrayImage())

        report("tilted", scene, result)
        assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
        assertCornerAccuracy(scene, result, maximumDiagonalFraction = 0.035f)
    }

    @Test
    fun perspectiveTrapezoidIsDetected() {
        val quad = listOf(
            ScanPoint(0.28f, 0.12f),
            ScanPoint(0.72f, 0.16f),
            ScanPoint(0.86f, 0.86f),
            ScanPoint(0.14f, 0.90f)
        )
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = quad,
            backgroundBase = 46f,
            paperValue = 237f
        )

        val result = detector.detect(scene.toGrayImage())

        report("trapezoid", scene, result)
        assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
        assertCornerAccuracy(scene, result, maximumDiagonalFraction = 0.04f)
    }

    @Test
    fun landscapeDocumentOnLandscapeImageIsDetected() {
        val scene = SyntheticScenes.render(
            width = 1280,
            height = 900,
            paperCorners = listOf(
                ScanPoint(0.06f, 0.18f),
                ScanPoint(0.94f, 0.16f),
                ScanPoint(0.90f, 0.84f),
                ScanPoint(0.10f, 0.86f)
            ),
            backgroundBase = 38f
        )

        val result = detector.detect(scene.toGrayImage())

        report("landscape", scene, result)
        assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
        assertTrue(requireNotNull(result.quad).isLandscape(scene.width, scene.height))
        assertCornerAccuracy(scene, result, maximumDiagonalFraction = 0.03f)
    }

    @Test
    fun portraitDocumentOnPortraitImageIsDetected() {
        val scene = SyntheticScenes.render(
            width = 900,
            height = 1280,
            paperCorners = listOf(
                ScanPoint(0.16f, 0.05f),
                ScanPoint(0.86f, 0.08f),
                ScanPoint(0.84f, 0.95f),
                ScanPoint(0.14f, 0.92f)
            ),
            backgroundBase = 52f
        )

        val result = detector.detect(scene.toGrayImage())

        report("portrait", scene, result)
        assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
        assertTrue(requireNotNull(result.quad).isPortrait(scene.width, scene.height))
        assertCornerAccuracy(scene, result, maximumDiagonalFraction = 0.03f)
    }

    @Test
    fun paperNearTheImageEdgeIsDetected() {
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = listOf(
                ScanPoint(0.012f, 0.015f),
                ScanPoint(0.988f, 0.012f),
                ScanPoint(0.986f, 0.988f),
                ScanPoint(0.014f, 0.985f)
            ),
            backgroundBase = 35f,
            paperValue = 238f
        )

        val result = detector.detect(scene.toGrayImage())

        report("near-edge", scene, result)
        assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
        assertCornerAccuracy(scene, result, maximumDiagonalFraction = 0.03f)
    }

    @Test
    fun unevenLightingDoesNotBreakDetection() {
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = listOf(
                ScanPoint(0.18f, 0.14f),
                ScanPoint(0.84f, 0.16f),
                ScanPoint(0.82f, 0.86f),
                ScanPoint(0.16f, 0.84f)
            ),
            backgroundBase = 60f,
            backgroundLighting = 45f,
            paperValue = 225f,
            paperGradient = 30f
        )

        val result = detector.detect(scene.toGrayImage())

        report("uneven-light", scene, result)
        assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
        assertCornerAccuracy(scene, result, maximumDiagonalFraction = 0.04f)
    }

    @Test
    fun softOutOfFocusEdgesAreStillDetected() {
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = listOf(
                ScanPoint(0.16f, 0.13f),
                ScanPoint(0.85f, 0.15f),
                ScanPoint(0.83f, 0.87f),
                ScanPoint(0.14f, 0.85f)
            ),
            backgroundBase = 48f,
            backgroundNoise = 4f,
            paperValue = 233f,
            blurPasses = 2
        )

        val result = detector.detect(scene.toGrayImage())

        report("soft-blur", scene, result)
        assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
        assertCornerAccuracy(scene, result, maximumDiagonalFraction = 0.05f)
    }

    @Test
    fun partiallyBrokenEdgeIsStillDetected() {
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = listOf(
                ScanPoint(0.16f, 0.14f),
                ScanPoint(0.86f, 0.14f),
                ScanPoint(0.86f, 0.86f),
                ScanPoint(0.16f, 0.86f)
            ),
            backgroundBase = 44f,
            gaps = listOf(
                SyntheticScenes.EdgeGap(
                    sideIndex = 1,
                    centerFraction = 0.5f,
                    lengthPx = 6f,
                    depthPx = 8f
                )
            )
        )

        val result = detector.detect(scene.toGrayImage())

        report("broken-edge", scene, result)
        assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
        assertCornerAccuracy(scene, result, maximumDiagonalFraction = 0.05f)
    }

    @Test
    fun downsampledLargePhotoIsStillDetected() {
        val scene = SyntheticScenes.render(
            width = 2048,
            height = 1536,
            paperCorners = listOf(
                ScanPoint(0.17f, 0.14f),
                ScanPoint(0.85f, 0.15f),
                ScanPoint(0.83f, 0.87f),
                ScanPoint(0.15f, 0.86f)
            ),
            backgroundBase = 50f,
            backgroundNoise = 3f,
            paperValue = 235f,
            paperGradient = 14f
        )
        val analysis = SyntheticScenes.downscale(scene, AnalysisImageSize.DEFAULT_MAX_EDGE_PX)

        val result = detector.detect(analysis.toGrayImage())

        report("downsampled", analysis, result)
        assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
        assertCornerAccuracy(analysis, result, maximumDiagonalFraction = 0.04f)
    }

    @Test
    fun paperFillingTheWholeFrameIsNotFoundInsteadOfReturningImageCorners() {
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = listOf(
                ScanPoint(0f, 0f),
                ScanPoint(1f, 0f),
                ScanPoint(1f, 1f),
                ScanPoint(0f, 1f)
            ),
            backgroundBase = 40f,
            paperValue = 232f,
            paperGradient = 6f
        )

        val result = detector.detect(scene.toGrayImage())

        report("full-frame", scene, result)
        assertEquals(DetectionConfidence.NOT_FOUND, result.confidence)
        assertNull(result.quad)
    }

    @Test
    fun paperWithPrintedTextIsDetected() {
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = listOf(
                ScanPoint(0.15f, 0.12f),
                ScanPoint(0.85f, 0.12f),
                ScanPoint(0.85f, 0.88f),
                ScanPoint(0.15f, 0.88f)
            ),
            backgroundBase = 44f,
            drawTextLines = true
        )

        val result = detector.detect(scene.toGrayImage())

        report("printed-text", scene, result)
        assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
        assertTrue(result.diagnostics.bestInteriorEdgeDensity > 0.005f)
        assertCornerAccuracy(scene, result, maximumDiagonalFraction = 0.02f)
    }

    @Test
    fun paperWithACastShadowIsDetected() {
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = listOf(
                ScanPoint(0.16f, 0.13f),
                ScanPoint(0.85f, 0.14f),
                ScanPoint(0.84f, 0.87f),
                ScanPoint(0.15f, 0.86f)
            ),
            backgroundBase = 55f,
            shadowWidthPx = 16f
        )

        val result = detector.detect(scene.toGrayImage())

        report("cast-shadow", scene, result)
        assertTrue(result.confidence != DetectionConfidence.NOT_FOUND)
        assertCornerAccuracy(scene, result, maximumDiagonalFraction = 0.04f)
    }

    @Test
    fun documentOnComplexBackgroundIsNotReportedBlindly() {
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = listOf(
                ScanPoint(0.20f, 0.16f),
                ScanPoint(0.82f, 0.18f),
                ScanPoint(0.80f, 0.84f),
                ScanPoint(0.18f, 0.82f)
            ),
            backgroundBase = 70f,
            backgroundLighting = 20f,
            backgroundNoise = 4f,
            texturedBackground = true,
            paperValue = 234f
        )

        val result = detector.detect(scene.toGrayImage())

        report("textured-with-paper", scene, result)
        // On a cluttered scene a HIGH result is only acceptable if it is
        // actually accurate; otherwise the caller must get MEDIUM and confirm.
        if (result.confidence != DetectionConfidence.NOT_FOUND) {
            assertCornerAccuracy(scene, result, maximumDiagonalFraction = 0.06f)
        }
    }

    @Test
    fun photoWithoutDocumentIsNotHighConfidence() {
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = null,
            backgroundBase = 72f,
            backgroundLighting = 35f,
            backgroundNoise = 6f,
            texturedBackground = true
        )

        val result = detector.detect(scene.toGrayImage())

        report("no-document-texture", scene, result)
        assertTrue(
            "A texture-only scene must not be reported as a trustworthy document.",
            result.confidence != DetectionConfidence.HIGH
        )
        if (result.confidence == DetectionConfidence.NOT_FOUND) {
            assertNull(result.quad)
        }
    }

    @Test
    fun smoothGradientWithoutEdgesIsNotFound() {
        val scene = SyntheticScenes.render(
            width = 1024,
            height = 1024,
            paperCorners = null,
            backgroundBase = 120f,
            backgroundLighting = 50f,
            backgroundNoise = 0.5f,
            texturedBackground = false
        )

        val result = detector.detect(scene.toGrayImage())

        report("smooth-gradient", scene, result)
        assertEquals(DetectionConfidence.NOT_FOUND, result.confidence)
        assertNull(result.quad)
        assertTrue(result.diagnostics.notes.isNotEmpty())
    }

    @Test
    fun tinyImageIsRejectedWithoutAGuess() {
        val scene = SyntheticScenes.render(
            width = 20,
            height = 20,
            paperCorners = null,
            backgroundBase = 100f,
            backgroundNoise = 0f
        )

        val result = detector.detect(scene.toGrayImage())

        assertEquals(DetectionConfidence.NOT_FOUND, result.confidence)
        assertNull(result.quad)
        assertNotNull(result.diagnostics)
    }

    @Test
    fun sourceDimensionsArePreservedWhileAnalysisDimensionsDescribeTheProbe() {
        val scene = SyntheticScenes.render(
            width = 512,
            height = 384,
            paperCorners = listOf(
                ScanPoint(0.2f, 0.15f),
                ScanPoint(0.8f, 0.15f),
                ScanPoint(0.8f, 0.85f),
                ScanPoint(0.2f, 0.85f)
            ),
            backgroundBase = 45f
        )

        val result = detector.detect(
            scene.toGrayImage(),
            sourceWidth = 4000,
            sourceHeight = 3000
        )

        assertEquals(512, result.analysisWidth)
        assertEquals(384, result.analysisHeight)
        assertEquals(4000, result.sourceWidth)
        assertEquals(3000, result.sourceHeight)
        if (result.quad != null) {
            val sourcePixels = requireNotNull(result.quadInSourcePixels())
            assertTrue(sourcePixels.all { it.x in 0f..4000f && it.y in 0f..3000f })
        }
    }

    private fun assertCornerAccuracy(
        scene: SyntheticScene,
        result: DocumentDetectionResult,
        maximumDiagonalFraction: Float
    ) {
        val expected = requireNotNull(scene.expectedQuad) { "Scene has no ground truth." }
        val quad = requireNotNull(result.quad) {
            "Expected a detected quad, but confidence was ${result.confidence}."
        }
        val diagonal = hypot(scene.width.toFloat(), scene.height.toFloat())
        val detected = quad.toPixelCorners(scene.width, scene.height)
        val errors = List(4) { index ->
            val expectedPoint = ScanPoint(
                expected[index].x * scene.width,
                expected[index].y * scene.height
            )
            detected[index].distanceTo(expectedPoint)
        }
        val maximumError = errors.max()
        assertTrue(
            "Corner error ${maximumError / diagonal} of the image diagonal exceeds " +
                "$maximumDiagonalFraction. Errors=$errors confidence=${result.confidence}",
            maximumError / diagonal <= maximumDiagonalFraction
        )
    }

    private fun report(
        name: String,
        scene: SyntheticScene,
        result: DocumentDetectionResult
    ) {
        val diagonal = hypot(scene.width.toFloat(), scene.height.toFloat())
        val cornerErrors = if (result.quad != null && scene.expectedQuad != null) {
            val detected = result.quad.toPixelCorners(scene.width, scene.height)
            List(4) { index ->
                detected[index].distanceTo(
                    ScanPoint(
                        scene.expectedQuad[index].x * scene.width,
                        scene.expectedQuad[index].y * scene.height
                    )
                ) / diagonal
            }
        } else {
            emptyList()
        }
        println(
            "SCENE $name confidence=${result.confidence} score=${result.score} " +
                "errors=$cornerErrors " +
                "support=${result.diagnostics.bestEdgeSupport} " +
                "edgeDensity=${result.diagnostics.edgeDensity} " +
                "threshold=${result.diagnostics.edgeThreshold} " +
                "candidates=${result.diagnostics.candidateCount} " +
                "components=${result.diagnostics.componentCount} " +
                "notes=${result.diagnostics.notes} " +
                "rejections=${result.diagnostics.rejectedCandidateReasons}"
        )
    }
}
