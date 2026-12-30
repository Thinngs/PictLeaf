package com.eidric.imagetopdf.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-side tests for the pure page geometry. These do not need an emulator or
 * a device.
 */
class PageGeometryTest {

    @Test
    fun portraitImageProducesPortraitPage() {
        val page = PageGeometry.pageSizeFor(imageWidthPx = 1500, imageHeightPx = 3000)

        assertEquals(720f, page.widthPoints, 0.001f)
        assertEquals(1440f, page.heightPoints, 0.001f)
        assertTrue(page.isPortrait)
        assertFalse(page.isLandscape)
        assertTrue(PageGeometry.matchesImageAspect(page, 1500, 3000))
    }

    @Test
    fun landscapeImageProducesLandscapePage() {
        val page = PageGeometry.pageSizeFor(imageWidthPx = 3000, imageHeightPx = 1500)

        assertEquals(1440f, page.widthPoints, 0.001f)
        assertEquals(720f, page.heightPoints, 0.001f)
        assertTrue(page.isLandscape)
        assertFalse(page.isPortrait)
        assertTrue(PageGeometry.matchesImageAspect(page, 3000, 1500))
    }

    @Test
    fun squareImageProducesSquarePage() {
        val page = PageGeometry.pageSizeFor(imageWidthPx = 1500, imageHeightPx = 1500)

        assertEquals(720f, page.widthPoints, 0.001f)
        assertEquals(720f, page.heightPoints, 0.001f)
        assertFalse(page.isPortrait)
        assertFalse(page.isLandscape)
    }

    @Test
    fun swappedDimensionsProduceSwappedPageDimensions() {
        val portrait = PageGeometry.pageSizeFor(1500, 3000)
        val landscape = PageGeometry.pageSizeFor(3000, 1500)

        assertEquals(portrait.widthPoints, landscape.heightPoints, 0.001f)
        assertEquals(portrait.heightPoints, landscape.widthPoints, 0.001f)
    }

    @Test
    fun pageAspectRatioMatchesNonStandardImageDimensions() {
        val page = PageGeometry.pageSizeFor(imageWidthPx = 4032, imageHeightPx = 3024)

        assertEquals(1935.36f, page.widthPoints, 0.01f)
        assertEquals(1451.52f, page.heightPoints, 0.01f)
        assertTrue(PageGeometry.matchesImageAspect(page, 4032, 3024))
    }

    @Test
    fun referenceDpiChangesPhysicalSizeButNotAspectRatio() {
        val pageAt150 = PageGeometry.pageSizeFor(1500, 3000, referenceDpi = 150)
        val pageAt300 = PageGeometry.pageSizeFor(1500, 3000, referenceDpi = 300)

        assertEquals(pageAt150.widthPoints / 2f, pageAt300.widthPoints, 0.001f)
        assertEquals(pageAt150.heightPoints / 2f, pageAt300.heightPoints, 0.001f)
        assertEquals(pageAt150.aspectRatio, pageAt300.aspectRatio, 0.0001)
    }

    @Test
    fun tinyImageStillProducesPositivePageDimensions() {
        val page = PageGeometry.pageSizeFor(imageWidthPx = 1, imageHeightPx = 1)

        assertTrue(page.widthPoints > 0f)
        assertTrue(page.heightPoints > 0f)
    }

    @Test
    fun panoramaStillProducesPositivePageDimensions() {
        val page = PageGeometry.pageSizeFor(imageWidthPx = 100_000, imageHeightPx = 1)

        assertTrue(page.widthPoints > 0f)
        assertTrue(page.heightPoints > 0f)
        assertTrue(page.isLandscape)
        assertTrue(PageGeometry.matchesImageAspect(page, 100_000, 1))
    }

    @Test
    fun aspectRatioComparisonUsesTolerance() {
        val page = PageGeometry.pageSizeFor(imageWidthPx = 1500, imageHeightPx = 3000)

        // 1500 / 3001 differs from 0.5 by less than the default tolerance.
        assertTrue(PageGeometry.matchesImageAspect(page, 1500, 3001))
        // A genuinely different ratio must fail.
        assertFalse(PageGeometry.matchesImageAspect(page, 1000, 3000))
    }

    @Test
    fun invalidImageDimensionsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            PageGeometry.pageSizeFor(imageWidthPx = 0, imageHeightPx = 100)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PageGeometry.pageSizeFor(imageWidthPx = 100, imageHeightPx = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PageGeometry.pageSizeFor(imageWidthPx = -1, imageHeightPx = 100)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PageGeometry.pageSizeFor(imageWidthPx = 100, imageHeightPx = -1)
        }
    }

    @Test
    fun invalidReferenceDpiIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            PageGeometry.pageSizeFor(imageWidthPx = 100, imageHeightPx = 100, referenceDpi = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PageGeometry.pageSizeFor(imageWidthPx = 100, imageHeightPx = 100, referenceDpi = -150)
        }
    }

    @Test
    fun pageSizeRejectsZeroNegativeAndNonFiniteValues() {
        assertThrows(IllegalArgumentException::class.java) { PageGeometry.PageSize(0f, 100f) }
        assertThrows(IllegalArgumentException::class.java) { PageGeometry.PageSize(100f, 0f) }
        assertThrows(IllegalArgumentException::class.java) { PageGeometry.PageSize(-1f, 100f) }
        assertThrows(IllegalArgumentException::class.java) { PageGeometry.PageSize(100f, -1f) }
        assertThrows(IllegalArgumentException::class.java) { PageGeometry.PageSize(Float.NaN, 100f) }
        assertThrows(IllegalArgumentException::class.java) { PageGeometry.PageSize(100f, Float.POSITIVE_INFINITY) }
    }
}
