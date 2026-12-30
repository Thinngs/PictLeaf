package com.eidric.imagetopdf.pdf

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PdfExportCacheTest {

    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("imagetopdf-cache-test").toFile()
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    @Test
    fun newExportFileIsUniqueAndInsideTheExportsDirectory() {
        val first = PdfExportCache.newExportFile(cacheDir)
        val second = PdfExportCache.newExportFile(cacheDir)

        assertNotEquals("Two exports must never share a path", first, second)
        assertTrue("The reserved file must exist", first.isFile)
        assertTrue("The reserved file must exist", second.isFile)
        assertEquals(0L, first.length())
        assertEquals(0L, second.length())
        assertEquals(
            File(cacheDir.absoluteFile, PdfExportCache.EXPORTS_DIRECTORY_NAME),
            first.parentFile
        )
        assertTrue(first.name.startsWith(PdfExportCache.EXPORT_FILE_PREFIX))
        assertTrue(first.name.endsWith(PdfExportCache.EXPORT_FILE_SUFFIX))
    }

    @Test
    fun newExportFileNeverReusesAnExistingStagingFile() {
        val existing = PdfExportCache.newExportFile(cacheDir)
        existing.writeText("previous export")

        val next = PdfExportCache.newExportFile(cacheDir)

        assertNotEquals(existing, next)
        assertEquals("previous export", existing.readText())
    }

    @Test
    fun cleanupRemovesOnlyFilesOwnedByTheExportFlow() {
        val exportsDir = File(cacheDir, PdfExportCache.EXPORTS_DIRECTORY_NAME).apply {
            assertTrue(mkdirs())
        }
        val stagedPdf = File(exportsDir, "imagetopdf-1234.pdf").apply {
            writeText("staged")
        }
        val exporterTemp = File(exportsDir, "pdf-imagetopdf-1234.pdf-5678.part").apply {
            writeText("partial")
        }
        val unrelatedImage = File(exportsDir, "holiday.jpg").apply {
            writeText("jpg")
        }
        val unrelatedPdf = File(exportsDir, "notes.pdf").apply {
            writeText("notes")
        }
        val ownedNameOutsideExports = File(cacheDir, "imagetopdf-outside.pdf").apply {
            writeText("outside")
        }
        val nestedDirectory = File(exportsDir, "imagetopdf-nested.pdf").apply {
            assertTrue(mkdirs())
        }
        val nestedFile = File(nestedDirectory, "keep.pdf").apply {
            writeText("keep")
        }

        PdfExportCache.cleanupStaleExports(cacheDir)

        assertFalse("Staged PDF must be removed", stagedPdf.exists())
        assertFalse("Exporter .part file must be removed", exporterTemp.exists())
        assertTrue("Unrelated image must be kept", unrelatedImage.exists())
        assertTrue("Unrelated PDF must be kept", unrelatedPdf.exists())
        assertTrue("Files outside exports/ must be kept", ownedNameOutsideExports.exists())
        assertTrue("Cleanup must not delete directories", nestedDirectory.isDirectory)
        assertTrue("Cleanup must not recurse", nestedFile.exists())
    }

    @Test
    fun cleanupIsSafeWhenTheExportsDirectoryDoesNotExist() {
        PdfExportCache.cleanupStaleExports(cacheDir)
        assertFalse(File(cacheDir, PdfExportCache.EXPORTS_DIRECTORY_NAME).exists())
    }

    @Test
    fun oneShotCleanupRunsAtMostOnceAndKeepsTheActiveExport() {
        val exportsDir = File(cacheDir, PdfExportCache.EXPORTS_DIRECTORY_NAME).apply {
            assertTrue(mkdirs())
        }
        val stale = File(exportsDir, "imagetopdf-stale.pdf").apply { writeText("stale") }
        val cleanup = OneShotExportCleanup()

        assertTrue("The first caller must run the cleanup", cleanup.cleanupOnce(cacheDir))
        assertFalse("The stale file must be removed", stale.exists())

        // Another ViewModel starts while the first export is still running.
        val active = PdfExportCache.newExportFile(cacheDir)
        assertFalse("A second cleanup must not run", cleanup.cleanupOnce(cacheDir))
        assertTrue("The active export file must survive", active.isFile)
        assertEquals(0L, active.length())
    }

    @Test
    fun failedOneShotCleanupCanBeRetried() {
        val attempts = AtomicInteger(0)
        var fail = true
        val cleanup = OneShotExportCleanup {
            attempts.incrementAndGet()
            if (fail) throw IOException("cleanup failed")
        }

        assertThrows(IOException::class.java) { cleanup.cleanupOnce(cacheDir) }

        fail = false
        assertTrue("A failed cleanup must not block a retry", cleanup.cleanupOnce(cacheDir))
        assertFalse("A successful cleanup stays claimed", cleanup.cleanupOnce(cacheDir))
        assertEquals(2, attempts.get())
    }

    @Test
    fun concurrentCallerCannotExportBeforeDirectoryScanFinishes() {
        val scanning = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val cleanup = OneShotExportCleanup {
            scanning.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val first = Thread { cleanup.cleanupOnce(cacheDir) }
        val second = Thread {
            secondStarted.countDown()
            cleanup.cleanupOnce(cacheDir)
            returned.countDown()
        }
        first.start()
        try {
            assertTrue(scanning.await(2, TimeUnit.SECONDS))
            second.start()
            assertTrue(secondStarted.await(2, TimeUnit.SECONDS))
            assertFalse(returned.await(150, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            first.join(2000)
            second.join(2000)
        }
        assertEquals(0L, returned.count)
    }

    @Test
    fun oneShotCleanupRunsOnceUnderConcurrentCallers() {
        val runs = AtomicInteger(0)
        val start = CountDownLatch(1)
        val cleanup = OneShotExportCleanup { runs.incrementAndGet() }
        val callers = (1..8).map {
            Thread {
                start.await()
                cleanup.cleanupOnce(cacheDir)
            }
        }

        callers.forEach { it.start() }
        start.countDown()
        callers.forEach { it.join() }

        assertEquals("Exactly one caller may run the cleanup", 1, runs.get())
    }

    @Test
    fun ownedNamePatternCoversOutputAndExporterTemporaryFiles() {
        assertTrue(PdfExportCache.isOwnedExportFile("imagetopdf-abc.pdf"))
        assertTrue(PdfExportCache.isOwnedExportFile("pdf-imagetopdf-abc.pdf-123.part"))
        assertFalse(PdfExportCache.isOwnedExportFile("imagetopdf-abc.txt"))
        assertFalse(PdfExportCache.isOwnedExportFile("pdf-other.part"))
        assertFalse(PdfExportCache.isOwnedExportFile("notes.pdf"))
        assertFalse(PdfExportCache.isOwnedExportFile("imagetopdf-"))
    }
}
