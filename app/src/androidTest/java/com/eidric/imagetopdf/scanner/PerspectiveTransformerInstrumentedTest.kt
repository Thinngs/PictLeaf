package com.eidric.imagetopdf.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.eidric.imagetopdf.scanner.model.ScanPoint
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.transform.PerspectiveGeometry
import com.eidric.imagetopdf.scanner.transform.PerspectiveTransformException
import com.eidric.imagetopdf.scanner.transform.PerspectiveTransformer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * Device tests for the native perspective correction.
 *
 * The source image is a real perspective-warped page: the page content is drawn
 * in document coordinates and then mapped onto a trapezoid with Matrix. After
 * correction, pixel probes verify that the content is upright, that all four
 * corners survived (no wedge-shaped gap), that colors map to the right corners
 * and that the output is opaque. Checking only "a bitmap was created" would not
 * prove any of that.
 */
@RunWith(AndroidJUnit4::class)
class PerspectiveTransformerInstrumentedTest {

    private val sourceWidth = 1400
    private val sourceHeight = 1000
    private val documentWidth = 800
    private val documentHeight = 600

    private val quadPixels = listOf(
        ScanPoint(140f, 160f),
        ScanPoint(1240f, 120f),
        ScanPoint(1150f, 880f),
        ScanPoint(90f, 820f)
    )

    private lateinit var source: Bitmap
    private lateinit var quad: ScanQuad

    private val transformer = PerspectiveTransformer()

    @Before
    fun setUp() {
        source = renderPerspectiveDocument()
        quad = ScanQuad.fromPixelCorners(quadPixels, sourceWidth, sourceHeight)
    }

    @After
    fun tearDown() {
        if (!source.isRecycled) source.recycle()
    }

    @Test
    fun quadCornersMatchTheRenderedDocument() {
        val corners = quad.toPixelCorners(sourceWidth, sourceHeight)

        corners.forEachIndexed { index, corner ->
            assertEquals(quadPixels[index].x, corner.x, 0.01f)
            assertEquals(quadPixels[index].y, corner.y, 0.01f)
        }
    }

    @Test
    fun correctsThePerspectiveAndPreservesPixelContent() {
        val output = transformer.transform(source, quad)
        try {
            val expectedSize = PerspectiveGeometry.outputSizeFor(quad, sourceWidth, sourceHeight)
            assertEquals(expectedSize.width, output.width)
            assertEquals(expectedSize.height, output.height)
            assertFalse("The corrected page must be opaque", output.hasAlpha())
            assertEquals("Density must be explicit, not implicit", source.density, output.density)

            val width = output.width.toFloat()
            val height = output.height.toFloat()

            // Document coordinate -> output coordinate is the identity of the
            // page: no rotation, mirroring or extra margin is allowed.
            fun outputX(documentX: Float) = documentX / documentWidth * width
            fun outputY(documentY: Float) = documentY / documentHeight * height

            // Corner markers: red TL, green TR, blue BR, yellow BL.
            assertRedDominant(output, outputX(135f), outputY(135f), "top-left marker")
            assertGreenDominant(output, outputX(665f), outputY(135f), "top-right marker")
            assertBlueDominant(output, outputX(665f), outputY(465f), "bottom-right marker")
            assertYellowDominant(output, outputX(135f), outputY(465f), "bottom-left marker")

            // Orientation bars: the black bar near the document top must end up
            // at the top, the one near the left edge at the left.
            assertDark(output, outputX(400f), outputY(62f), "top bar")
            assertDark(output, outputX(62f), outputY(300f), "left bar")
            assertNotDark(output, outputX(720f), outputY(300f), "right page area")
            assertNotDark(output, outputX(400f), outputY(540f), "bottom page area")

            // A black dot in the document centre must land in the output centre.
            assertDark(output, width / 2f, height / 2f, "centre dot")

            // No content clipping and no wedge-shaped white gap: just inside
            // every output edge the page (or its printed frame) must be visible.
            assertPageContent(output, width / 2f, 3f, "top edge midpoint")
            assertPageContent(output, width - 3f, height / 2f, "right edge midpoint")
            assertPageContent(output, width / 2f, height - 3f, "bottom edge midpoint")
            assertPageContent(output, 3f, height / 2f, "left edge midpoint")
            assertPageContent(output, 3f, 3f, "top-left corner")
            assertPageContent(output, width - 3f, 3f, "top-right corner")
            assertPageContent(output, width - 3f, height - 3f, "bottom-right corner")
            assertPageContent(output, 3f, height - 3f, "bottom-left corner")
        } finally {
            output.recycle()
        }
    }

    @Test
    fun outputLongEdgeIsCappedAndKeepsTheAspectRatio() {
        val capped = PerspectiveTransformer(maxOutputEdgePx = 400)
        val output = capped.transform(source, quad)
        try {
            assertEquals(400, maxOf(output.width, output.height))
            assertFalse(output.hasAlpha())
            val expectedSize = PerspectiveGeometry.outputSizeFor(
                quad,
                sourceWidth,
                sourceHeight,
                maxOutputEdgePx = 400
            )
            assertEquals(expectedSize.width, output.width)
            assertEquals(expectedSize.height, output.height)
            // Content must still be present, not an empty white page.
            val centre = output.getPixel(output.width / 2, output.height / 2)
            assertTrue("Centre pixel should be the black dot", isDark(centre))
        } finally {
            output.recycle()
        }
    }

    @Test
    fun degenerateQuadIsRejected() {
        val tiny = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            val tinyQuad = ScanQuad.fromUnordered(
                listOf(
                    ScanPoint(0.2f, 0.2f),
                    ScanPoint(0.202f, 0.2f),
                    ScanPoint(0.202f, 0.201f),
                    ScanPoint(0.2f, 0.201f)
                )
            )

            assertThrows(PerspectiveTransformException::class.java) {
                transformer.transform(tiny, tinyQuad)
            }
        } finally {
            tiny.recycle()
        }
    }

    @Test
    fun recycledSourceIsRejected() {
        val recycled = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        recycled.recycle()

        assertThrows(PerspectiveTransformException::class.java) {
            transformer.transform(recycled, quad)
        }
    }

    @Test
    fun sourceBitmapIsNeitherRecycledNorModified() {
        val before = IntArray(source.width * source.height)
        source.getPixels(before, 0, source.width, 0, 0, source.width, source.height)

        val output = transformer.transform(source, quad)
        output.recycle()

        assertFalse(source.isRecycled)
        val after = IntArray(source.width * source.height)
        source.getPixels(after, 0, source.width, 0, 0, source.width, source.height)
        assertTrue(before.contentEquals(after))
    }

    @Test
    fun transformAsyncWorksOffTheMainThread() {
        val output = runBlocking { transformer.transformAsync(source, quad) }
        try {
            assertFalse(output.hasAlpha())
            assertTrue(output.width > 0 && output.height > 0)
        } finally {
            output.recycle()
        }
    }

    // ---------------------------------------------------------------------
    // Document rendering and pixel assertions
    // ---------------------------------------------------------------------

    private fun renderPerspectiveDocument(): Bitmap {
        val bitmap = Bitmap.createBitmap(sourceWidth, sourceHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(22, 22, 26))

        val documentCorners = floatArrayOf(
            0f, 0f,
            documentWidth.toFloat(), 0f,
            documentWidth.toFloat(), documentHeight.toFloat(),
            0f, documentHeight.toFloat()
        )
        val destination = FloatArray(8)
        quadPixels.forEachIndexed { index, point ->
            destination[index * 2] = point.x
            destination[index * 2 + 1] = point.y
        }
        val matrix = Matrix()
        if (!matrix.setPolyToPoly(documentCorners, 0, destination, 0, 4)) {
            fail("Unable to build the test page homography.")
        }

        canvas.save()
        canvas.concat(matrix)

        val pagePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(244, 243, 238)
        }
        canvas.drawRect(
            0f, 0f, documentWidth.toFloat(), documentHeight.toFloat(), pagePaint
        )

        // A printed frame just inside the page edge proves that no thin sliver
        // of content is clipped by the correction.
        val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(186, 184, 176)
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        canvas.drawRect(9f, 9f, documentWidth - 9f, documentHeight - 9f, framePaint)

        val black = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        canvas.drawRect(0f, 45f, documentWidth.toFloat(), 80f, black)
        canvas.drawRect(45f, 0f, 80f, documentHeight.toFloat(), black)

        val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        markerPaint.color = Color.RED
        canvas.drawRect(100f, 100f, 170f, 170f, markerPaint)
        markerPaint.color = Color.GREEN
        canvas.drawRect(
            documentWidth - 170f, 100f, documentWidth - 100f, 170f, markerPaint
        )
        markerPaint.color = Color.BLUE
        canvas.drawRect(
            documentWidth - 170f, documentHeight - 170f,
            documentWidth - 100f, documentHeight - 100f, markerPaint
        )
        markerPaint.color = Color.YELLOW
        canvas.drawRect(
            100f, documentHeight - 170f, 170f, documentHeight - 100f, markerPaint
        )

        canvas.drawCircle(documentWidth / 2f, documentHeight / 2f, 50f, black)
        canvas.restore()
        return bitmap
    }

    private fun sample(bitmap: Bitmap, x: Float, y: Float): Int {
        val clampedX = x.toInt().coerceIn(0, bitmap.width - 1)
        val clampedY = y.toInt().coerceIn(0, bitmap.height - 1)
        return bitmap.getPixel(clampedX, clampedY)
    }

    private fun isDark(color: Int): Boolean =
        Color.red(color) < 90 && Color.green(color) < 90 && Color.blue(color) < 90

    private fun assertDark(bitmap: Bitmap, x: Float, y: Float, label: String) {
        val color = sample(bitmap, x, y)
        if (!isDark(color)) {
            fail("$label at ($x, $y) should be dark but was ${describe(color)}")
        }
    }

    private fun assertNotDark(bitmap: Bitmap, x: Float, y: Float, label: String) {
        val color = sample(bitmap, x, y)
        if (isDark(color)) {
            fail("$label at ($x, $y) should be page content but was ${describe(color)}")
        }
    }

    private fun assertRedDominant(bitmap: Bitmap, x: Float, y: Float, label: String) {
        val color = sample(bitmap, x, y)
        if (!(Color.red(color) > 170 && Color.green(color) < 110 && Color.blue(color) < 110)) {
            fail("$label at ($x, $y) should be red but was ${describe(color)}")
        }
    }

    private fun assertGreenDominant(bitmap: Bitmap, x: Float, y: Float, label: String) {
        val color = sample(bitmap, x, y)
        if (!(Color.green(color) > 140 && Color.red(color) < 120 && Color.blue(color) < 120)) {
            fail("$label at ($x, $y) should be green but was ${describe(color)}")
        }
    }

    private fun assertBlueDominant(bitmap: Bitmap, x: Float, y: Float, label: String) {
        val color = sample(bitmap, x, y)
        if (!(Color.blue(color) > 170 && Color.red(color) < 120 && Color.green(color) < 120)) {
            fail("$label at ($x, $y) should be blue but was ${describe(color)}")
        }
    }

    private fun assertYellowDominant(bitmap: Bitmap, x: Float, y: Float, label: String) {
        val color = sample(bitmap, x, y)
        if (!(Color.red(color) > 170 && Color.green(color) > 150 && Color.blue(color) < 120)) {
            fail("$label at ($x, $y) should be yellow but was ${describe(color)}")
        }
    }

    /**
     * The page interior is light grey (page or printed frame). Pure white means
     * a wedge-shaped hole where the perspective mapping did not cover the page;
     * black means content was clipped away.
     */
    private fun assertPageContent(bitmap: Bitmap, x: Float, y: Float, label: String) {
        val color = sample(bitmap, x, y)
        val red = Color.red(color)
        val green = Color.green(color)
        val blue = Color.blue(color)
        val alpha = Color.alpha(color)
        val looksLikePage = alpha == 255 &&
            red in 150..252 &&
            green in 150..252 &&
            blue in 150..252 &&
            abs(red - green) <= 20 &&
            abs(green - blue) <= 20
        if (!looksLikePage) {
            fail("$label at ($x, $y) looks clipped or empty: ${describe(color)}")
        }
    }

    private fun describe(color: Int): String =
        "ARGB(${Color.alpha(color)}, ${Color.red(color)}, ${Color.green(color)}, " +
            "${Color.blue(color)})"
}
