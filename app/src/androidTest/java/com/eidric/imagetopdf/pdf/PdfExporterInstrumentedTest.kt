package com.eidric.imagetopdf.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * Device tests for the complete export pipeline: real decoding, EXIF handling,
 * JPEG encoding, PDF writing and PDF reading.
 *
 * These tests need an emulator or a physical device. They are not host tests.
 */
@RunWith(AndroidJUnit4::class)
class PdfExporterInstrumentedTest {

    private lateinit var context: Context
    private lateinit var workDir: File

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        workDir = File(context.cacheDir, "pdf-tests-${System.nanoTime()}")
        assertTrue("Unable to create the test directory", workDir.mkdirs())
        cleanupScratchDirectories()
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
        cleanupScratchDirectories()
    }

    @Test
    fun oneFullPickerBatchKeepsAllNinetyNinePagesInOrder() {
        assertEquals(99, com.eidric.imagetopdf.ui.main.MAX_IMAGES_PER_PICK)
        val inputs = List(99) { index ->
            Uri.fromFile(solidImage("page-$index.png", 100 + index, 80, Color.BLUE))
        }
        val output = outputFile()
        assertEquals(99, export(inputs, output).pageCount)
        PDDocument.load(output).use { document ->
            assertEquals(99, document.numberOfPages)
            inputs.indices.forEach { index ->
                assertMediaBox(document, index, (100 + index) * 0.48f, 38.4f)
            }
        }
        assertNoScratchDirectories()
    }

    @Test
    fun exportPreservesPageOrderAndDuplicates() {
        val red = solidImage("red.png", 300, 200, Color.RED)
        val green = solidImage("green.png", 200, 300, Color.GREEN)
        val blue = solidImage("blue.png", 120, 120, Color.BLUE)
        val output = outputFile()

        val result = export(
            listOf(red, green, blue, red).map(Uri::fromFile),
            output
        )

        assertEquals(4, result.pageCount)
        assertEquals(output, result.outputFile)
        assertTrue("The PDF file is empty", output.length() > 0)

        PDDocument.load(output).use { document ->
            assertEquals(4, document.numberOfPages)
            // 300x200 -> 144x96 pt, 200x300 -> 96x144 pt, 120x120 -> 57.6x57.6 pt.
            assertMediaBox(document, pageIndex = 0, expectedWidth = 144f, expectedHeight = 96f)
            assertMediaBox(document, pageIndex = 1, expectedWidth = 96f, expectedHeight = 144f)
            assertMediaBox(document, pageIndex = 2, expectedWidth = 57.6f, expectedHeight = 57.6f)
            assertMediaBox(document, pageIndex = 3, expectedWidth = 144f, expectedHeight = 96f)
        }

        // Rendering with the platform PdfRenderer also proves that the generated
        // file is a valid PDF that a reader can open.
        assertRenderedCenterColor(output, pageIndex = 0, width = 300, height = 200, Color.RED)
        assertRenderedCenterColor(output, pageIndex = 1, width = 200, height = 300, Color.GREEN)
        assertRenderedCenterColor(output, pageIndex = 2, width = 120, height = 120, Color.BLUE)
        assertRenderedCenterColor(output, pageIndex = 3, width = 300, height = 200, Color.RED)

        assertNoTemporaryPdfs(workDir)
        assertNoScratchDirectories()
    }

    @Test
    fun emptyImageListFailsWithoutCreatingOutput() {
        val output = outputFile()

        val error = assertThrows(PdfExportException.EmptyImageList::class.java) {
            runBlocking { PdfExporter.export(context, emptyList(), output) }
        }

        assertTrue(error.message.orEmpty().isNotEmpty())
        assertFalse("An empty export must not create a file", output.exists())
        assertNoTemporaryPdfs(workDir)
        assertNoScratchDirectories()
    }

    @Test
    fun unreadableImageReportsPageIndexAndLeavesNoPdf() {
        val valid = solidImage("valid.png", 100, 100, Color.WHITE)
        val missing = File(workDir, "missing.png")
        val output = outputFile()

        val error = assertThrows(PdfExportException.PageFailed::class.java) {
            runBlocking {
                PdfExporter.export(
                    context,
                    listOf(Uri.fromFile(valid), Uri.fromFile(missing)),
                    output
                )
            }
        }

        assertEquals(1, error.pageIndex)
        assertEquals(2, error.pageNumber)
        assertEquals(PdfExportException.PageFailureReason.UNREADABLE, error.reason)
        assertEquals(Uri.fromFile(missing), error.uri)
        assertFalse("A failed export must not leave a partial PDF", output.exists())
        assertNoTemporaryPdfs(workDir)
        assertNoScratchDirectories()
    }

    @Test
    fun corruptImageReportsDecodeFailure() {
        val corrupt = File(workDir, "corrupt.bin")
        corrupt.writeBytes(ByteArray(512) { 0x42 })
        val output = outputFile()

        val error = assertThrows(PdfExportException.PageFailed::class.java) {
            runBlocking { PdfExporter.export(context, listOf(Uri.fromFile(corrupt)), output) }
        }

        assertEquals(0, error.pageIndex)
        assertEquals(PdfExportException.PageFailureReason.DECODE_FAILED, error.reason)
        assertFalse(output.exists())
        assertNoTemporaryPdfs(workDir)
        assertNoScratchDirectories()
    }

    @Test
    fun transparentPixelsAreCompositedOnWhite() {
        val transparent = File(workDir, "transparent.png")
        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.TRANSPARENT)
            val canvas = Canvas(bitmap)
            val paint = Paint().apply { color = Color.RED }
            canvas.drawRect(25f, 25f, 75f, 75f, paint)
            FileOutputStream(transparent).use { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            }
        } finally {
            bitmap.recycle()
        }

        val output = outputFile()
        export(listOf(Uri.fromFile(transparent)), output)

        PDDocument.load(output).use { document ->
            assertPageImageHasNoSoftMask(document, pageIndex = 0)
            val embedded = embeddedImage(document, pageIndex = 0)
            try {
                assertEquals(100, embedded.width)
                assertEquals(100, embedded.height)
                // The transparent border must be white, never black.
                assertColorNear(Color.WHITE, embedded.getPixel(5, 5), tolerance = 20)
                assertColorNear(Color.RED, embedded.getPixel(50, 50), tolerance = 50)
            } finally {
                embedded.recycle()
            }
        }

        assertNoTemporaryPdfs(workDir)
        assertNoScratchDirectories()
    }

    @Test
    fun exifOrientationIsAppliedForAllSupportedValues() {
        val sourceFiles = (1..8).map { orientation ->
            quadrantJpeg("orientation-$orientation.jpg", orientation)
        }
        val output = outputFile()

        export(sourceFiles.map(Uri::fromFile), output)

        PDDocument.load(output).use { document ->
            assertEquals(8, document.numberOfPages)
            sourceFiles.forEachIndexed { index, _ ->
                val orientation = index + 1
                val swapped = orientation in 5..8
                val expectedPageWidth = if (swapped) 96f else 192f
                val expectedPageHeight = if (swapped) 192f else 96f

                assertMediaBox(
                    document,
                    pageIndex = index,
                    expectedWidth = expectedPageWidth,
                    expectedHeight = expectedPageHeight
                )

                val embedded = embeddedImage(document, pageIndex = index)
                try {
                    assertEquals(if (swapped) 200 else 400, embedded.width)
                    assertEquals(if (swapped) 400 else 200, embedded.height)
                    assertQuadrants(
                        bitmap = embedded,
                        expected = expectedQuadrants(orientation),
                        message = "EXIF orientation $orientation"
                    )
                } finally {
                    embedded.recycle()
                }
            }
        }

        assertNoTemporaryPdfs(workDir)
        assertNoScratchDirectories()
    }

    @Test
    fun maxImageEdgeCapsOnlyLargerImages() {
        val large = solidImage("large.png", 600, 400, Color.GREEN)
        val small = solidImage("small.png", 100, 50, Color.BLUE)
        val output = outputFile()

        export(
            uris = listOf(Uri.fromFile(large), Uri.fromFile(small)),
            file = output,
            options = PdfExportOptions(maxImageEdgePx = 300)
        )

        PDDocument.load(output).use { document ->
            // The 600x400 image is scaled to 300x200 -> 144x96 pt.
            assertMediaBox(document, pageIndex = 0, expectedWidth = 144f, expectedHeight = 96f)
            // The 100x50 image is below the limit and must not be upscaled -> 48x24 pt.
            assertMediaBox(document, pageIndex = 1, expectedWidth = 48f, expectedHeight = 24f)

            val largeImage = embeddedImage(document, pageIndex = 0)
            try {
                assertEquals(300, largeImage.width)
                assertEquals(200, largeImage.height)
            } finally {
                largeImage.recycle()
            }

            val smallImage = embeddedImage(document, pageIndex = 1)
            try {
                assertEquals(100, smallImage.width)
                assertEquals(50, smallImage.height)
            } finally {
                smallImage.recycle()
            }
        }

        assertNoTemporaryPdfs(workDir)
        assertNoScratchDirectories()
    }

    @Test
    fun failedExportDoesNotDeleteExistingOutput() {
        val source = solidImage("existing-source.png", 100, 100, Color.RED)
        val outputDir = File(workDir, "locked-output").apply {
            assertTrue("Unable to create the output directory", mkdirs())
        }
        val output = File(outputDir, "existing.pdf")
        val original = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D, 0x31, 0x2E, 0x34)
        output.writeBytes(original)

        try {
            assertTrue("Unable to make the output directory read-only", outputDir.setWritable(false))
            assertThrows(PdfExportException.OutputFileFailure::class.java) {
                runBlocking {
                    PdfExporter.export(context, listOf(Uri.fromFile(source)), output)
                }
            }
        } finally {
            outputDir.setWritable(true)
        }

        assertTrue("An existing output must survive a failed export", output.exists())
        assertArrayEquals("An existing output must not be modified", original, output.readBytes())
        assertNoTemporaryPdfs(outputDir)
        assertNoScratchDirectories()
    }

    @Test
    fun successfulExportReplacesExistingOutput() {
        val source = solidImage("replace-source.png", 100, 100, Color.GREEN)
        val output = outputFile()
        output.writeText("old output that must be replaced")

        val result = export(listOf(Uri.fromFile(source)), output)

        assertEquals(output, result.outputFile)
        assertTrue("The output PDF must exist", output.exists())
        PDDocument.load(output).use { document ->
            assertEquals(1, document.numberOfPages)
        }
        assertNoTemporaryPdfs(workDir)
        assertNoScratchDirectories()
    }

    @Test
    fun concurrentExportsToSameOutputProduceValidPdf() = runBlocking {
        val red = solidImage("concurrent-red.png", 100, 100, Color.RED)
        val blue = solidImage("concurrent-blue.png", 100, 100, Color.BLUE)
        val output = outputFile()

        val results = listOf(
            async(Dispatchers.IO) {
                PdfExporter.export(context, listOf(Uri.fromFile(red)), output)
            },
            async(Dispatchers.IO) {
                PdfExporter.export(context, listOf(Uri.fromFile(blue)), output)
            }
        ).awaitAll()

        assertEquals(2, results.size)
        assertTrue("The concurrent exports must leave a PDF", output.exists())
        PDDocument.load(output).use { document ->
            assertEquals(1, document.numberOfPages)
        }
        assertNoTemporaryPdfs(workDir)
        assertNoScratchDirectories()
    }

    @Test
    fun cancelledExportLeavesNoArtifacts() = runBlocking {
        val source = solidImage("cancel-source.png", 1500, 1500, Color.MAGENTA)
        val output = outputFile()
        val original = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D, 0x31, 0x2E, 0x34)
        output.writeBytes(original)
        val uris = List(8) { Uri.fromFile(source) }

        val job = launch(Dispatchers.Default) {
            PdfExporter.export(context, uris, output)
        }
        try {
            delay(20)
            job.cancelAndJoin()
            assertTrue("The export job must be cancelled, not failed otherwise", job.isCancelled)
        } finally {
            if (job.isActive) {
                job.cancelAndJoin()
            }
        }

        assertTrue("An existing output must survive cancellation", output.exists())
        assertArrayEquals("A cancelled export must not modify the existing output", original, output.readBytes())
        assertNoTemporaryPdfs(workDir)
        assertNoScratchDirectories()
    }

    private fun export(
        uris: List<Uri>,
        file: File = outputFile(),
        options: PdfExportOptions = PdfExportOptions()
    ): PdfExportResult = runBlocking {
        PdfExporter.export(context, uris, file, options)
    }

    private fun outputFile(): File =
        File(workDir, "export-${System.nanoTime()}.pdf")

    private fun solidImage(name: String, width: Int, height: Int, color: Int): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).drawColor(color)
            return writeBitmap(name, bitmap, Bitmap.CompressFormat.PNG)
        } finally {
            bitmap.recycle()
        }
    }

    private fun quadrantJpeg(name: String, orientation: Int): File {
        val width = 400
        val height = 200
        val halfWidth = width / 2
        val halfHeight = height / 2
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val paint = Paint()
            paint.color = COLOR_A
            canvas.drawRect(0f, 0f, halfWidth.toFloat(), halfHeight.toFloat(), paint)
            paint.color = COLOR_B
            canvas.drawRect(halfWidth.toFloat(), 0f, width.toFloat(), halfHeight.toFloat(), paint)
            paint.color = COLOR_C
            canvas.drawRect(0f, halfHeight.toFloat(), halfWidth.toFloat(), height.toFloat(), paint)
            paint.color = COLOR_D
            canvas.drawRect(
                halfWidth.toFloat(),
                halfHeight.toFloat(),
                width.toFloat(),
                height.toFloat(),
                paint
            )

            val file = writeBitmap(name, bitmap, Bitmap.CompressFormat.JPEG)
            ExifInterface(file.absolutePath).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                saveAttributes()
            }
            return file
        } finally {
            bitmap.recycle()
        }
    }

    private fun writeBitmap(
        name: String,
        bitmap: Bitmap,
        format: Bitmap.CompressFormat
    ): File {
        val file = File(workDir, name)
        FileOutputStream(file).use { out ->
            assertTrue("Failed to encode test image $name", bitmap.compress(format, 100, out))
        }
        return file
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

    /**
     * An ARGB Bitmap that was composited over white must be marked opaque.
     * Otherwise JPEGFactory adds a /SMask even though every alpha value is 255.
     */
    private fun assertPageImageHasNoSoftMask(document: PDDocument, pageIndex: Int) {
        val resources = document.getPage(pageIndex).resources
            ?: throw AssertionError("Page $pageIndex has no resources")
        for (name in resources.xObjectNames) {
            val xObject = resources.getXObject(name)
            if (xObject is PDImageXObject) {
                assertNull(
                    "Page $pageIndex unexpectedly contains an /SMask",
                    xObject.getCOSObject().getItem(COSName.SMASK)
                )
                return
            }
        }
        throw AssertionError("Page $pageIndex does not contain an image")
    }

    private fun scratchDirectories(): Set<String> =
        context.cacheDir.listFiles()
            ?.asSequence()
            ?.filter {
                it.isDirectory && it.name.startsWith(PdfDocumentStorage.SCRATCH_DIR_PREFIX)
            }
            ?.map { it.name }
            ?.toSet()
            ?: emptySet()

    private fun cleanupScratchDirectories() {
        context.cacheDir.listFiles()
            ?.filter {
                it.isDirectory && it.name.startsWith(PdfDocumentStorage.SCRATCH_DIR_PREFIX)
            }
            ?.forEach { it.deleteRecursively() }
    }

    private fun assertNoScratchDirectories() {
        val leftovers = scratchDirectories()
        assertTrue("PDFBox scratch directories left behind: $leftovers", leftovers.isEmpty())
    }

    private fun assertNoTemporaryPdfs(directory: File) {
        val leftovers = directory.listFiles()
            ?.filter { it.name.endsWith(PdfExporter.TEMP_FILE_SUFFIX) }
            ?: emptyList()
        assertTrue("Temporary PDF files left behind: $leftovers", leftovers.isEmpty())
    }

    private fun assertRenderedCenterColor(
        file: File,
        pageIndex: Int,
        width: Int,
        height: Int,
        expectedColor: Int
    ) {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                assertTrue("Page $pageIndex is missing", pageIndex < renderer.pageCount)
                renderer.openPage(pageIndex).use { page ->
                    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    var success = false
                    try {
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        success = true
                    } finally {
                        if (!success) {
                            bitmap.recycle()
                        }
                    }
                    try {
                        assertColorNear(
                            expected = expectedColor,
                            actual = bitmap.getPixel(width / 2, height / 2),
                            tolerance = 50,
                            message = "Rendered color of page $pageIndex"
                        )
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        }
    }

    private fun assertQuadrants(bitmap: Bitmap, expected: IntArray, message: String) {
        val halfWidth = bitmap.width / 2
        val halfHeight = bitmap.height / 2
        val centers = intArrayOf(
            halfWidth / 2, halfHeight / 2,
            halfWidth + halfWidth / 2, halfHeight / 2,
            halfWidth / 2, halfHeight + halfHeight / 2,
            halfWidth + halfWidth / 2, halfHeight + halfHeight / 2
        )
        for (quadrant in 0 until 4) {
            assertColorNear(
                expected = expected[quadrant],
                actual = bitmap.getPixel(centers[quadrant * 2], centers[quadrant * 2 + 1]),
                tolerance = 50,
                message = "$message, quadrant $quadrant"
            )
        }
    }

    private fun assertColorNear(
        expected: Int,
        actual: Int,
        tolerance: Int,
        message: String = ""
    ) {
        assertTrue(
            "$message: expected #${Integer.toHexString(expected)}, " +
                "actual #${Integer.toHexString(actual)}",
            abs(Color.red(expected) - Color.red(actual)) <= tolerance &&
                abs(Color.green(expected) - Color.green(actual)) <= tolerance &&
                abs(Color.blue(expected) - Color.blue(actual)) <= tolerance
        )
    }

    /**
     * Expected top-left, top-right, bottom-left and bottom-right colors after
     * applying the EXIF orientation to the A/B/C/D source quadrants.
     */
    private fun expectedQuadrants(orientation: Int): IntArray = when (orientation) {
        1 -> intArrayOf(COLOR_A, COLOR_B, COLOR_C, COLOR_D)
        2 -> intArrayOf(COLOR_B, COLOR_A, COLOR_D, COLOR_C)
        3 -> intArrayOf(COLOR_D, COLOR_C, COLOR_B, COLOR_A)
        4 -> intArrayOf(COLOR_C, COLOR_D, COLOR_A, COLOR_B)
        5 -> intArrayOf(COLOR_A, COLOR_C, COLOR_B, COLOR_D)
        6 -> intArrayOf(COLOR_C, COLOR_A, COLOR_D, COLOR_B)
        7 -> intArrayOf(COLOR_D, COLOR_B, COLOR_C, COLOR_A)
        8 -> intArrayOf(COLOR_B, COLOR_D, COLOR_A, COLOR_C)
        else -> throw IllegalArgumentException("Unsupported orientation $orientation")
    }

    private companion object {
        val COLOR_A: Int = Color.RED
        val COLOR_B: Int = Color.GREEN
        val COLOR_C: Int = Color.BLUE
        val COLOR_D: Int = Color.YELLOW
    }
}
