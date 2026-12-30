package com.eidric.imagetopdf.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class PdfFileNameTest {

    @Test
    fun defaultNameUsesLocalTimestampToSecondResolution() {
        val name = PdfFileName.defaultName(LocalDateTime.of(2026, 11, 18, 13, 0, 0))

        assertEquals("ImageToPDF_20261118_130000.pdf", name)
    }

    @Test
    fun defaultNamePadsEveryTimeComponent() {
        val name = PdfFileName.defaultName(LocalDateTime.of(2026, 1, 2, 3, 4, 5))

        assertEquals("ImageToPDF_20260102_030405.pdf", name)
    }

    @Test
    fun defaultNameContainsExactlyOnePdfExtension() {
        val name = PdfFileName.defaultName(LocalDateTime.of(2026, 11, 18, 23, 59, 59))

        assertTrue(name.endsWith(".pdf"))
        assertFalse(name.endsWith(".pdf.pdf"))
    }
}
