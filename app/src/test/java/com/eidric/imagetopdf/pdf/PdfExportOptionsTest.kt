package com.eidric.imagetopdf.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PdfExportOptionsTest {

    @Test
    fun defaultsMatchProductRequirements() {
        val options = PdfExportOptions()

        assertEquals(0.85f, options.jpegQuality, 0f)
        assertEquals(3000, options.maxImageEdgePx)
        assertEquals(150, options.referenceDpi)
    }

    @Test
    fun jpegQualityMustBeWithinZeroToOne() {
        assertThrows(IllegalArgumentException::class.java) { PdfExportOptions(jpegQuality = -0.01f) }
        assertThrows(IllegalArgumentException::class.java) { PdfExportOptions(jpegQuality = 1.01f) }
        assertThrows(IllegalArgumentException::class.java) { PdfExportOptions(jpegQuality = Float.NaN) }
    }

    @Test
    fun maxImageEdgeMustBePositive() {
        assertThrows(IllegalArgumentException::class.java) { PdfExportOptions(maxImageEdgePx = 0) }
        assertThrows(IllegalArgumentException::class.java) { PdfExportOptions(maxImageEdgePx = -1) }
    }

    @Test
    fun referenceDpiMustBePositive() {
        assertThrows(IllegalArgumentException::class.java) { PdfExportOptions(referenceDpi = 0) }
        assertThrows(IllegalArgumentException::class.java) { PdfExportOptions(referenceDpi = -150) }
    }
}
