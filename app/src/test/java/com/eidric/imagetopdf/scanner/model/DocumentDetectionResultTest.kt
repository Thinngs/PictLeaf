package com.eidric.imagetopdf.scanner.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests for the detection result contract.
 *
 * The most important invariant is that a NOT_FOUND result can never carry a
 * quad. This is what prevents a caller from silently receiving a "whole image"
 * fallback after a failed detection.
 */
class DocumentDetectionResultTest {

    private val quad = ScanQuad.of(
        ScanPoint(0.2f, 0.2f),
        ScanPoint(0.8f, 0.2f),
        ScanPoint(0.8f, 0.8f),
        ScanPoint(0.2f, 0.8f)
    )

    private fun diagnostics() = DetectionDiagnostics()

    @Test
    fun notFoundCannotCarryAQuad() {
        assertThrows(IllegalArgumentException::class.java) {
            DocumentDetectionResult(
                confidence = DetectionConfidence.NOT_FOUND,
                quad = quad,
                score = 0f,
                analysisWidth = 100,
                analysisHeight = 100,
                sourceWidth = 1000,
                sourceHeight = 1000,
                diagnostics = diagnostics()
            )
        }
    }

    @Test
    fun highConfidenceMustCarryAQuad() {
        assertThrows(IllegalArgumentException::class.java) {
            DocumentDetectionResult(
                confidence = DetectionConfidence.HIGH,
                quad = null,
                score = 0.9f,
                analysisWidth = 100,
                analysisHeight = 100,
                sourceWidth = 1000,
                sourceHeight = 1000,
                diagnostics = diagnostics()
            )
        }
    }

    @Test
    fun notFoundWithoutAQuadIsAccepted() {
        val result = DocumentDetectionResult(
            confidence = DetectionConfidence.NOT_FOUND,
            quad = null,
            score = 0f,
            analysisWidth = 100,
            analysisHeight = 100,
            sourceWidth = 1000,
            sourceHeight = 1000,
            diagnostics = diagnostics()
        )

        assertNull(result.quad)
        assertNull(result.quadInSourcePixels())
        assertTrue(!result.hasQuad)
    }

    @Test
    fun normalizedQuadMapsToSourceAndAnalysisPixels() {
        val result = DocumentDetectionResult(
            confidence = DetectionConfidence.HIGH,
            quad = quad,
            score = 0.9f,
            analysisWidth = 500,
            analysisHeight = 250,
            sourceWidth = 4000,
            sourceHeight = 3000,
            diagnostics = diagnostics()
        )

        val sourcePixels = requireNotNull(result.quadInSourcePixels())
        assertEquals(800f, sourcePixels[0].x, 0.001f)
        assertEquals(600f, sourcePixels[0].y, 0.001f)
        assertEquals(3200f, sourcePixels[2].x, 0.001f)
        assertEquals(2400f, sourcePixels[2].y, 0.001f)

        val analysisPixels = requireNotNull(result.quadInAnalysisPixels())
        assertEquals(100f, analysisPixels[0].x, 0.001f)
        assertEquals(50f, analysisPixels[0].y, 0.001f)
        assertEquals(400f, analysisPixels[2].x, 0.001f)
        assertEquals(200f, analysisPixels[2].y, 0.001f)
    }

    @Test
    fun invalidScoresAndDimensionsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            DocumentDetectionResult(
                confidence = DetectionConfidence.MEDIUM,
                quad = quad,
                score = 1.5f,
                analysisWidth = 100,
                analysisHeight = 100,
                sourceWidth = 100,
                sourceHeight = 100,
                diagnostics = diagnostics()
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DocumentDetectionResult(
                confidence = DetectionConfidence.MEDIUM,
                quad = quad,
                score = 0.5f,
                analysisWidth = 0,
                analysisHeight = 100,
                sourceWidth = 100,
                sourceHeight = 100,
                diagnostics = diagnostics()
            )
        }
    }

    @Test
    fun diagnosticsRejectMalformedFractions() {
        assertThrows(IllegalArgumentException::class.java) {
            DetectionDiagnostics(edgeDensity = -0.1f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DetectionDiagnostics(bestEdgeSupport = listOf(1.2f))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DetectionDiagnostics(bestEdgeContinuity = listOf(-0.1f))
        }
    }
}
