package com.eidric.imagetopdf.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * Device tests for the prepared-page seam in [PdfExporter].
 *
 * They need an emulator or a physical device because the page sources own real
 * [Bitmap] instances and the export pipeline uses PDFBox-Android.
 */
@RunWith(AndroidJUnit4::class)
class PdfExporterPagesInstrumentedTest {

    private lateinit var context: Context
    private lateinit var workDir: File

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        workDir = File(context.cacheDir, "pages-tests-${System.nanoTime()}")
        assertTrue("Unable to create the test directory", workDir.mkdirs())
        cleanupScratchDirectories()
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
        cleanupScratchDirectories()
    }

    @Test
    fun exportPagesPreservesOrderAndRecyclesPreparedBitmaps() = runBlocking {
        val first = solidBitmap(300, 200, Color.RED)
        val second = solidBitmap(200, 300, Color.GREEN)
        val output = outputFile()

        val result = PdfExporter.exportPages(
            context = context,
            pages = listOf(
                PdfPageSource.Prepared(Uri.parse("content://test/page/1")) { first },
                PdfPageSource.Prepared(Uri.parse("content://test/page/2")) { second }
            ),
            outputFile = output
        )

        assertEquals(2, result.pageCount)
        assertEquals(output, result.outputFile)
        assertTrue("The first prepared bitmap must be recycled", first.isRecycled)
        assertTrue("The second prepared bitmap must be recycled", second.isRecycled)

        PDDocument.load(output).use { document ->
            assertEquals(2, document.numberOfPages)
            assertMediaBox(document, pageIndex = 0, expectedWidth = 144f, expectedHeight = 96f)
            assertMediaBox(document, pageIndex = 1, expectedWidth = 96f, expectedHeight = 144f)

            val firstImage = embeddedImage(document, pageIndex = 0)
            try {
                assertColorNear(Color.RED, firstImage.getPixel(150, 100), tolerance = 60)
            } finally {
                firstImage.recycle()
            }

            val secondImage = embeddedImage(document, pageIndex = 1)
            try {
                assertColorNear(Color.GREEN, secondImage.getPixel(100, 150), tolerance = 60)
            } finally {
                secondImage.recycle()
            }
        }

        assertNoTemporaryPdfs()
        assertNoScratchDirectories()
    }

    @Test
    fun exportPagesMixesPreparedAndUriSources() = runBlocking {
        val prepared = solidBitmap(120, 90, Color.BLUE)
        val uriImage = solidImage("uri-page.png", 90, 120, Color.YELLOW)
        val output = outputFile()

        val result = PdfExporter.exportPages(
            context = context,
            pages = listOf(
                PdfPageSource.Prepared(Uri.parse("content://test/mixed/1")) { prepared },
                PdfPageSource.FromUri(Uri.fromFile(uriImage))
            ),
            outputFile = output
        )

        assertEquals(2, result.pageCount)
        assertTrue("The prepared bitmap must be recycled", prepared.isRecycled)

        PDDocument.load(output).use { document ->
            assertEquals(2, document.numberOfPages)
            assertMediaBox(document, pageIndex = 0, expectedWidth = 57.6f, expectedHeight = 43.2f)
            assertMediaBox(document, pageIndex = 1, expectedWidth = 43.2f, expectedHeight = 57.6f)

            val firstImage = embeddedImage(document, pageIndex = 0)
            try {
                assertColorNear(Color.BLUE, firstImage.getPixel(60, 45), tolerance = 60)
            } finally {
                firstImage.recycle()
            }
        }

        assertNoTemporaryPdfs()
        assertNoScratchDirectories()
    }

    @Test
    fun exportPagesEmptyListFailsWithoutCreatingOutput() {
        val output = outputFile()

        val error = assertThrows(PdfExportException.EmptyImageList::class.java) {
            runBlocking {
                PdfExporter.exportPages(context, emptyList(), output)
            }
        }

        assertTrue(error.message.orEmpty().isNotEmpty())
        assertFalse("An empty export must not create a file", output.exists())
        assertNoTemporaryPdfs()
        assertNoScratchDirectories()
    }

    @Test
    fun preparedRenderFailureBecomesPageFailureWithoutLeakingArtifacts() {
        val first = solidBitmap(80, 60, Color.RED)
        val output = outputFile()

        val error = assertThrows(PdfExportException.PageFailed::class.java) {
            runBlocking {
                PdfExporter.exportPages(
                    context = context,
                    pages = listOf(
                        PdfPageSource.Prepared(Uri.parse("content://test/fail/1")) { first },
                        PdfPageSource.Prepared(Uri.parse("content://test/fail/2")) {
                            throw IllegalStateException("renderer failed")
                        }
                    ),
                    outputFile = output
                )
            }
        }

        assertEquals(1, error.pageIndex)
        assertEquals(PdfExportException.PageFailureReason.DECODE_FAILED, error.reason)
        assertTrue("The first page bitmap must still be recycled", first.isRecycled)
        assertFalse("A failed export must not leave a partial PDF", output.exists())
        assertNoTemporaryPdfs()
        assertNoScratchDirectories()
    }

    @Test
    fun preparedRecycledBitmapBecomesPageFailure() {
        val recycled = solidBitmap(50, 50, Color.MAGENTA).apply { recycle() }
        val output = outputFile()

        val error = assertThrows(PdfExportException.PageFailed::class.java) {
            runBlocking {
                PdfExporter.exportPages(
                    context = context,
                    pages = listOf(
                        PdfPageSource.Prepared(Uri.parse("content://test/recycled")) { recycled }
                    ),
                    outputFile = output
                )
            }
        }

        assertEquals(0, error.pageIndex)
        assertEquals(PdfExportException.PageFailureReason.DECODE_FAILED, error.reason)
        assertFalse(output.exists())
        assertNoTemporaryPdfs()
        assertNoScratchDirectories()
    }

    @Test
    fun preparedCancellationIsPropagatedAndCleansUp() = runBlocking {
        val output = outputFile()
        val job = launch(Dispatchers.Default) {
            PdfExporter.exportPages(
                context = context,
                pages = listOf(
                    PdfPageSource.Prepared(Uri.parse("content://test/cancel")) {
                        awaitCancellation()
                    }
                ),
                outputFile = output
            )
        }

        try {
            delay(200)
            job.cancelAndJoin()
            assertTrue("The export job must be cancelled, not completed", job.isCancelled)
        } finally {
            if (job.isActive) job.cancelAndJoin()
        }

        assertFalse("A cancelled export must not create a PDF", output.exists())
        assertNoTemporaryPdfs()
        assertNoScratchDirectories()
    }

    @Test
    fun exportAndExportPagesDoNotDeadlock() = runBlocking {
        val uriImage = solidImage("concurrent-uri.png", 80, 80, Color.CYAN)
        val prepared = solidBitmap(80, 80, Color.MAGENTA)
        val firstOutput = outputFile()
        val secondOutput = outputFile()

        val results = withTimeout(20_000) {
            listOf(
                async(Dispatchers.IO) {
                    PdfExporter.export(
                        context = context,
                        imageUris = listOf(Uri.fromFile(uriImage)),
                        outputFile = firstOutput
                    )
                },
                async(Dispatchers.IO) {
                    PdfExporter.exportPages(
                        context = context,
                        pages = listOf(
                            PdfPageSource.Prepared(
                                Uri.parse("content://test/concurrent-prepared")
                            ) { prepared }
                        ),
                        outputFile = secondOutput
                    )
                }
            ).awaitAll()
        }

        assertEquals(2, results.size)
        assertTrue(firstOutput.isFile)
        assertTrue(secondOutput.isFile)
        assertTrue("The prepared bitmap must be recycled", prepared.isRecycled)

        assertNoTemporaryPdfs()
        assertNoScratchDirectories()
    }

    @Test
    fun preparedBitmapLongerThanMaxEdgeFailsWithInvalidImageSize() {
        val oversized = solidBitmap(200, 100, Color.RED)
        val output = outputFile()

        val error = assertThrows(PdfExportException.PageFailed::class.java) {
            runBlocking {
                PdfExporter.exportPages(
                    context = context,
                    pages = listOf(
                        PdfPageSource.Prepared(Uri.parse("content://test/oversized")) {
                            oversized
                        }
                    ),
                    outputFile = output,
                    options = PdfExportOptions(maxImageEdgePx = 150)
                )
            }
        }

        assertEquals(0, error.pageIndex)
        assertEquals(PdfExportException.PageFailureReason.INVALID_IMAGE_SIZE, error.reason)
        assertTrue("An oversized prepared bitmap must be recycled", oversized.isRecycled)
        assertFalse("A failed export must not create a PDF", output.exists())
        assertNoTemporaryPdfs()
        assertNoScratchDirectories()
    }

    @Test
    fun preparedBitmapAtMaxEdgeStillExports() = runBlocking {
        val prepared = solidBitmap(150, 100, Color.RED)
        val output = outputFile()

        val result = PdfExporter.exportPages(
            context = context,
            pages = listOf(
                PdfPageSource.Prepared(Uri.parse("content://test/at-limit")) { prepared }
            ),
            outputFile = output,
            options = PdfExportOptions(maxImageEdgePx = 150)
        )

        assertEquals(1, result.pageCount)
        assertTrue("The prepared bitmap must be recycled", prepared.isRecycled)
        assertTrue("A page at the exact long-edge limit must export", output.isFile)
        assertNoTemporaryPdfs()
        assertNoScratchDirectories()
    }

    @Test
    fun transparentPreparedBitmapIsRejectedAndRecycled() {
        val transparent = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888)
        Canvas(transparent).drawColor(Color.argb(128, 255, 0, 0))
        assertTrue("The test bitmap must carry an alpha channel", transparent.hasAlpha())
        val output = outputFile()

        val error = assertThrows(PdfExportException.PageFailed::class.java) {
            runBlocking {
                PdfExporter.exportPages(
                    context = context,
                    pages = listOf(
                        PdfPageSource.Prepared(Uri.parse("content://test/transparent")) {
                            transparent
                        }
                    ),
                    outputFile = output
                )
            }
        }

        assertEquals(0, error.pageIndex)
        assertEquals(PdfExportException.PageFailureReason.DECODE_FAILED, error.reason)
        assertTrue("A rejected transparent bitmap must be recycled", transparent.isRecycled)
        assertFalse("A failed export must not create a PDF", output.exists())
        assertNoTemporaryPdfs()
        assertNoScratchDirectories()
    }

    @Test
    fun preparedPageFailedIsRemappedToTheActualExportPage() {
        val first = solidBitmap(80, 60, Color.RED)
        val actualUri = Uri.parse("content://test/actual-page-2")
        val rendererFailure = PdfExportException.PageFailed(
            pageIndex = 7,
            uri = Uri.parse("content://test/renderer-wrong-page"),
            reason = PdfExportException.PageFailureReason.PDF_WRITE_FAILED,
            detail = "renderer reported a different page",
            cause = IllegalStateException("renderer boom")
        )
        val output = outputFile()

        val error = assertThrows(PdfExportException.PageFailed::class.java) {
            runBlocking {
                PdfExporter.exportPages(
                    context = context,
                    pages = listOf(
                        PdfPageSource.Prepared(Uri.parse("content://test/first")) { first },
                        PdfPageSource.Prepared(actualUri) { throw rendererFailure }
                    ),
                    outputFile = output
                )
            }
        }

        assertEquals(1, error.pageIndex)
        assertEquals(2, error.pageNumber)
        assertEquals(actualUri, error.uri)
        assertEquals(PdfExportException.PageFailureReason.PDF_WRITE_FAILED, error.reason)
        assertSame("The original renderer failure must be preserved as the cause", rendererFailure, error.cause)
        assertTrue(
            "The renderer failure message must be preserved",
            error.message.orEmpty().contains("renderer reported a different page")
        )
        assertTrue("The first page bitmap must still be recycled", first.isRecycled)
        assertFalse("A failed export must not create a PDF", output.exists())
        assertNoTemporaryPdfs()
        assertNoScratchDirectories()
    }

    @Test
    fun preparedReceivesConfiguredMaxImageEdge() = runBlocking {
        var requestedMaxEdge = -1
        val prepared = solidBitmap(40, 30, Color.DKGRAY)
        val output = outputFile()

        val result = PdfExporter.exportPages(
            context = context,
            pages = listOf(
                PdfPageSource.Prepared(Uri.parse("content://test/edge")) { maxEdgePx ->
                    requestedMaxEdge = maxEdgePx
                    prepared
                }
            ),
            outputFile = output,
            options = PdfExportOptions(maxImageEdgePx = 123)
        )

        assertEquals(1, result.pageCount)
        assertEquals(123, requestedMaxEdge)
        assertTrue(prepared.isRecycled)

        assertNoTemporaryPdfs()
        assertNoScratchDirectories()
    }

    private fun outputFile(): File =
        File(workDir, "pages-export-${System.nanoTime()}.pdf")

    private fun solidBitmap(width: Int, height: Int, color: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawColor(color)
        bitmap.setHasAlpha(false)
        return bitmap
    }

    private fun solidImage(name: String, width: Int, height: Int, color: Int): File {
        val bitmap = solidBitmap(width, height, color)
        try {
            val file = File(workDir, name)
            FileOutputStream(file).use { out ->
                assertTrue("Failed to encode test image $name", bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            }
            return file
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertMediaBox(
        document: PDDocument,
        pageIndex: Int,
        expectedWidth: Float,
        expectedHeight: Float
    ) {
        val box = document.getPage(pageIndex).mediaBox
        assertEquals("MediaBox width of page $pageIndex", expectedWidth, box.width, 0.01f)
        assertEquals("MediaBox height of page $pageIndex", expectedHeight, box.height, 0.01f)
    }

    private fun embeddedImage(document: PDDocument, pageIndex: Int): Bitmap {
        val resources = document.getPage(pageIndex).resources
            ?: throw AssertionError("Page $pageIndex has no resources")
        for (name in resources.xObjectNames) {
            val xObject = resources.getXObject(name)
            if (xObject is PDImageXObject) {
                return xObject.image
                    ?: throw AssertionError("Page $pageIndex contains an image without bitmap data")
            }
        }
        throw AssertionError("Page $pageIndex does not contain an image")
    }

    private fun assertColorNear(expected: Int, actual: Int, tolerance: Int) {
        assertTrue(
            "expected #${Integer.toHexString(expected)}, actual #${Integer.toHexString(actual)}",
            abs(Color.red(expected) - Color.red(actual)) <= tolerance &&
                abs(Color.green(expected) - Color.green(actual)) <= tolerance &&
                abs(Color.blue(expected) - Color.blue(actual)) <= tolerance
        )
    }

    private fun assertNoTemporaryPdfs() {
        val leftovers = workDir.listFiles()
            ?.filter { it.name.endsWith(PdfExporter.TEMP_FILE_SUFFIX) }
            ?: emptyList()
        assertTrue("Temporary PDF files left behind: $leftovers", leftovers.isEmpty())
    }

    private fun assertNoScratchDirectories() {
        val leftovers = context.cacheDir.listFiles()
            ?.filter {
                it.isDirectory && it.name.startsWith(PdfDocumentStorage.SCRATCH_DIR_PREFIX)
            }
            ?: emptyList()
        assertTrue("PDFBox scratch directories left behind: $leftovers", leftovers.isEmpty())
    }

    private fun cleanupScratchDirectories() {
        context.cacheDir.listFiles()
            ?.filter {
                it.isDirectory && it.name.startsWith(PdfDocumentStorage.SCRATCH_DIR_PREFIX)
            }
            ?.forEach { it.deleteRecursively() }
    }
}
