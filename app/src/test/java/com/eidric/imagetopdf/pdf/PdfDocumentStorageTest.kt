package com.eidric.imagetopdf.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PdfDocumentStorageTest {

    @Test
    fun memorySettingUsesBoundedMixedModeWithPrivateScratchDirectory() {
        val scratchDir = File("build/tmp/pdfbox-scratch-test")

        val setting = PdfDocumentStorage.memorySetting(scratchDir)

        assertTrue("main memory must be enabled", setting.useMainMemory())
        assertTrue("temp files must be enabled", setting.useTempFile())
        assertEquals(
            PdfDocumentStorage.MAIN_MEMORY_LIMIT_BYTES,
            setting.getMaxMainMemoryBytes()
        )
        assertEquals(32L * 1024L * 1024L, setting.getMaxMainMemoryBytes())
        assertEquals(scratchDir, setting.getTempDir())
    }

    @Test
    fun scratchDirectoriesAreUniqueAndBelowCacheDirectory() {
        val cacheDir = File("cache")

        val first = PdfDocumentStorage.newScratchDirectory(cacheDir)
        val second = PdfDocumentStorage.newScratchDirectory(cacheDir)

        assertEquals(cacheDir, first.parentFile)
        assertEquals(cacheDir, second.parentFile)
        assertTrue(first.name.startsWith(PdfDocumentStorage.SCRATCH_DIR_PREFIX))
        assertTrue(second.name.startsWith(PdfDocumentStorage.SCRATCH_DIR_PREFIX))
        assertNotEquals(first, second)
    }
}
