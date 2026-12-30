package com.eidric.imagetopdf.ui.main

import android.net.Uri
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import com.eidric.imagetopdf.ui.scanner.ExportBlock
import com.eidric.imagetopdf.ui.scanner.FakeScanPageProcessor
import com.eidric.imagetopdf.ui.scanner.PreviewLayout
import com.eidric.imagetopdf.ui.scanner.ReviewState
import com.eidric.imagetopdf.ui.scanner.ScanEditorTestTags
import com.eidric.imagetopdf.ui.scanner.ScanPageState
import com.eidric.imagetopdf.ui.scanner.ScannerGridTestTags
import com.eidric.imagetopdf.ui.scanner.ScannerRestoreState
import com.eidric.imagetopdf.ui.scanner.ScannerViewModel
import com.eidric.imagetopdf.ui.scanner.newScannerViewModel
import com.eidric.imagetopdf.ui.scanner.targetApplication
import com.eidric.imagetopdf.ui.theme.ImageToPDFTheme
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compose integration tests of the single main screen with both workflows.
 *
 * The scanner ViewModel uses the deterministic fake processor, so the tests do
 * not decode real images. They verify mode switching, list retention (including
 * duplicate URIs), delete synchronization and the MEDIUM confirmation export
 * gate.
 */
@RunWith(AndroidJUnit4::class)
class MainScreenScannerModeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var processor: FakeScanPageProcessor
    private lateinit var scannerViewModel: ScannerViewModel
    private lateinit var exportViewModel: PdfExportViewModel

    @Before
    fun setUp() {
        processor = FakeScanPageProcessor()
        scannerViewModel = newScannerViewModel(processor = processor)
        exportViewModel = PdfExportViewModel(targetApplication())
    }

    @After
    fun tearDown() {
        scannerViewModel.viewModelScope.cancel()
        exportViewModel.viewModelScope.cancel()
    }

    private fun setContent(state: SelectedImagesState) {
        composeRule.setContent {
            ImageToPDFTheme {
                MainScreen(
                    exportViewModel = exportViewModel,
                    scannerViewModel = scannerViewModel,
                    selectedImages = remember { state }
                )
            }
        }
    }

    private fun awaitScannerReady() {
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.restore == ScannerRestoreState.Ready
        }
    }

    @Test
    fun appendLimitsPreserveDuplicatesAndAllowRefillingDeletedSlots() {
        val state = SelectedImagesState()
        val batch = List(105) { Uri.parse("content://test/repeated") }
        assertEquals(99, state.appendPicked(batch).size)
        assertEquals(99, state.appendPicked(batch).size)
        assertEquals(58, state.appendPicked(batch).size)
        assertTrue(state.appendPicked(batch).isEmpty())
        assertEquals(256, state.images.map { it.id }.distinct().size)
        state.removeById(1L)
        assertEquals(1, state.appendPicked(batch).size)
        assertEquals(257L, state.images.last().id)
    }

    @Test
    fun theDefaultModeIsPlainPdf() {
        setContent(SelectedImagesState())
        composeRule.onNodeWithTag(MainScreenTestTags.MODE_PDF).assertIsSelected()
        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).assertIsNotSelected()
    }

    @Test
    fun switchingModesKeepsTheListDuplicatesAndOrder() {
        val shared = Uri.parse("content://scanner/test/shared")
        val other = Uri.parse("content://scanner/test/other")
        val images = listOf(
            SelectedImage(1L, shared),
            SelectedImage(2L, shared),
            SelectedImage(3L, other)
        )
        val state = SelectedImagesState(initialImages = images)
        setContent(state)
        awaitScannerReady()

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.onNodeWithTag(ScannerGridTestTags.STATUS).assertExists()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pageOrder == listOf(1L, 2L, 3L)
        }

        // Duplicate URIs stay independent pages; ordering follows the list.
        composeRule.onNodeWithTag(ScannerGridTestTags.page(1L)).assertExists()
        composeRule.onNodeWithTag(ScannerGridTestTags.page(2L)).assertExists()
        composeRule.onNodeWithTag(ScannerGridTestTags.page(3L)).assertExists()

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_PDF).performClick()
        composeRule.onNodeWithText("已选择 3 张图片").assertExists()
        assertEquals(images, state.images)
    }

    @Test
    fun movingDuplicatePagesInBothModesPreservesReadyScans() {
        val shared = Uri.parse("content://scanner/test/shared")
        val state = SelectedImagesState(
            listOf(SelectedImage(1L, shared), SelectedImage(2L, shared))
        )
        setContent(state)
        awaitScannerReady()
        composeRule.onNodeWithText("调整顺序").performClick()
        composeRule.onNodeWithContentDescription("第 1 张图片").performClick()
        composeRule.onNodeWithContentDescription("第 2 张图片").performClick()
        composeRule.onNodeWithText("完成排序").performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pageOrder == listOf(2L, 1L)
        }
        assertEquals(listOf(2L, 1L), state.images.map { it.id })
        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.waitUntil(5_000L) {
            val pages = scannerViewModel.state.value.pages
            pages.size == 2 && pages.values.all { it is ScanPageState.Ready }
        }
        val original = scannerViewModel.state.value.pages
        composeRule.onNodeWithText("调整顺序").performClick()
        composeRule.onNodeWithContentDescription("第 2 张图片").performClick()
        composeRule.onNodeWithContentDescription("第 1 张图片").performClick()
        composeRule.onNodeWithText("完成排序").performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pageOrder == listOf(1L, 2L)
        }
        assertEquals(listOf(1L, 2L), state.images.map { it.id })
        assertEquals(original, scannerViewModel.state.value.pages)
        assertEquals(2, processor.scanCalls.size)
    }

    @Test
    fun plainPdfModeNeverRunsScannerDecoding() {
        val state = SelectedImagesState(
            initialImages = listOf(SelectedImage(1L, Uri.parse("content://scanner/test/1")))
        )
        setContent(state)
        awaitScannerReady()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pageOrder == listOf(1L)
        }
        composeRule.waitForIdle()

        assertTrue("PDF mode must not scan", processor.scanCalls.isEmpty())
        assertFalse(
            "PDF mode must not activate the scanner",
            scannerViewModel.state.value.active
        )
    }

    @Test
    fun deletingAPageSynchronizesTheScannerSession() {
        val state = SelectedImagesState(
            initialImages = listOf(
                SelectedImage(1L, Uri.parse("content://scanner/test/1")),
                SelectedImage(2L, Uri.parse("content://scanner/test/2"))
            )
        )
        setContent(state)
        awaitScannerReady()

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.waitUntil(5_000L) { scannerViewModel.state.value.pages.size == 2 }

        composeRule.onNodeWithContentDescription("删除第 1 页").performClick()

        composeRule.waitUntil(5_000L) { state.images.size == 1 }
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pageOrder == listOf(2L)
        }
        composeRule.onNodeWithText("已选择 1 张图片").assertExists()
    }

    @Test
    fun aMediumPageBlocksExportUntilItIsConfirmed() {
        processor.confidence = DetectionConfidence.MEDIUM
        processor.quadOrigin = QuadOrigin.AUTO
        val state = SelectedImagesState(
            initialImages = listOf(SelectedImage(1L, Uri.parse("content://scanner/test/1")))
        )
        setContent(state)
        awaitScannerReady()

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pages[1L] is ScanPageState.Ready
        }
        composeRule.onNodeWithTag(MainScreenTestTags.EXPORT_BUTTON).assertIsNotEnabled()

        composeRule.onNodeWithTag(ScannerGridTestTags.page(1L)).performClick()
        composeRule.onNodeWithTag(ScannerGridTestTags.REVIEW_DIALOG).assertExists()
        composeRule.onNodeWithText("接受自动裁切").performScrollTo().performClick()

        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.exportBlock == ExportBlock.None
        }
        composeRule.waitUntil(5_000L) {
            val page = scannerViewModel.state.value.pages[1L] as? ScanPageState.Ready
            page != null && page.review != ReviewState.PENDING
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ScannerGridTestTags.REVIEW_DIALOG).assertDoesNotExist()
        composeRule.onNodeWithTag(MainScreenTestTags.EXPORT_BUTTON).assertIsEnabled()
    }

    @Test
    fun twoMediumPagesMustBeConfirmedOneByOne() {
        processor.confidence = DetectionConfidence.MEDIUM
        processor.quadOrigin = QuadOrigin.AUTO
        val state = SelectedImagesState(
            initialImages = listOf(
                SelectedImage(1L, Uri.parse("content://scanner/test/1")),
                SelectedImage(2L, Uri.parse("content://scanner/test/2"))
            )
        )
        setContent(state)
        awaitScannerReady()

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pages[1L] is ScanPageState.Ready &&
                scannerViewModel.state.value.pages[2L] is ScanPageState.Ready
        }
        composeRule.onNodeWithTag(MainScreenTestTags.EXPORT_BUTTON).assertIsNotEnabled()

        composeRule.onNodeWithTag(ScannerGridTestTags.page(1L)).performClick()
        composeRule.onNodeWithTag(ScannerGridTestTags.REVIEW_DIALOG).assertExists()
        composeRule.onNodeWithText("接受自动裁切").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.exportBlock is ExportBlock.PendingReview
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ScannerGridTestTags.REVIEW_DIALOG).assertDoesNotExist()
        composeRule.onNodeWithTag(MainScreenTestTags.EXPORT_BUTTON).assertIsNotEnabled()

        composeRule.onNodeWithTag(ScannerGridTestTags.page(2L)).performClick()
        composeRule.onNodeWithTag(ScannerGridTestTags.REVIEW_DIALOG).assertExists()
        composeRule.onNodeWithText("接受自动裁切").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.exportBlock == ExportBlock.None
        }
        composeRule.onNodeWithTag(MainScreenTestTags.EXPORT_BUTTON).assertIsEnabled()
    }

    @Test
    fun deletingAPendingPageUpdatesTheReviewGate() {
        processor.confidence = DetectionConfidence.MEDIUM
        processor.quadOrigin = QuadOrigin.AUTO
        val state = SelectedImagesState(
            initialImages = listOf(
                SelectedImage(1L, Uri.parse("content://scanner/test/1")),
                SelectedImage(2L, Uri.parse("content://scanner/test/2"))
            )
        )
        setContent(state)
        awaitScannerReady()

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pages[1L] is ScanPageState.Ready &&
                scannerViewModel.state.value.pages[2L] is ScanPageState.Ready
        }

        composeRule.onNodeWithTag(ScannerGridTestTags.page(1L)).performClick()
        composeRule.onNodeWithText("接受自动裁切").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.exportBlock is ExportBlock.PendingReview
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("删除第 2 页").performClick()

        composeRule.waitUntil(5_000L) { state.images.size == 1 }
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.exportBlock == ExportBlock.None
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(MainScreenTestTags.EXPORT_BUTTON).assertIsEnabled()
    }

    @Test
    fun switchingBackAndForthDoesNotRescanReadyPages() {
        processor.confidence = DetectionConfidence.HIGH
        processor.quadOrigin = QuadOrigin.AUTO
        val state = SelectedImagesState(
            initialImages = listOf(SelectedImage(1L, Uri.parse("content://scanner/test/1")))
        )
        setContent(state)
        awaitScannerReady()

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pages[1L] is ScanPageState.Ready
        }
        val scansAfterFirstPass = processor.scanCalls.size
        assertEquals(1, scansAfterFirstPass)

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_PDF).performClick()
        composeRule.waitUntil(5_000L) { !scannerViewModel.state.value.active }
        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.waitUntil(5_000L) { scannerViewModel.state.value.active }
        composeRule.waitForIdle()

        assertEquals(
            "A Ready page must never be detected again on a mode switch",
            scansAfterFirstPass,
            processor.scanCalls.size
        )
        assertTrue(scannerViewModel.state.value.pages[1L] is ScanPageState.Ready)
    }

    @Test
    fun theSelectedModeSurvivesStateRestoration() {
        val state = SelectedImagesState()
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            ImageToPDFTheme {
                MainScreen(
                    exportViewModel = exportViewModel,
                    scannerViewModel = scannerViewModel,
                    selectedImages = remember { state }
                )
            }
        }

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).assertIsSelected()

        restorationTester.emulateSavedInstanceStateRestore()

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).assertIsSelected()
    }

    // ------------------------------------------------------------------
    // Manual crop / enhancement editor
    // ------------------------------------------------------------------

    @Test
    fun theEditEntryOpensTheEditorAndCancelReturnsToTheGrid() {
        val state = SelectedImagesState(
            initialImages = listOf(SelectedImage(1L, Uri.parse("content://scanner/test/1")))
        )
        setContent(state)
        awaitScannerReady()

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pages[1L] is ScanPageState.Ready
        }
        val committed = (
            scannerViewModel.state.value.pages[1L] as ScanPageState.Ready
            ).spec

        composeRule.onNodeWithTag(ScannerGridTestTags.edit(1L)).performClick()
        composeRule.onNodeWithTag(ScanEditorTestTags.SCREEN).assertExists()

        composeRule.onNodeWithTag(ScanEditorTestTags.CANCEL).performClick()
        composeRule.waitUntil(5_000L) { scannerViewModel.state.value.editor == null }
        composeRule.onNodeWithTag(ScanEditorTestTags.SCREEN).assertDoesNotExist()

        assertEquals(
            "Cancelling must not change the committed page",
            committed,
            (scannerViewModel.state.value.pages[1L] as ScanPageState.Ready).spec
        )
        composeRule.onNodeWithTag(ScannerGridTestTags.GRID).assertExists()
    }

    @Test
    fun aManualCropInTheEditorAppliesOnlyToTheEditedPage() {
        val state = SelectedImagesState(
            initialImages = listOf(
                SelectedImage(1L, Uri.parse("content://scanner/test/1")),
                SelectedImage(2L, Uri.parse("content://scanner/test/2"))
            )
        )
        setContent(state)
        awaitScannerReady()

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pages[1L] is ScanPageState.Ready &&
                scannerViewModel.state.value.pages[2L] is ScanPageState.Ready
        }
        val secondBefore = (
            scannerViewModel.state.value.pages[2L] as ScanPageState.Ready
            ).spec

        composeRule.onNodeWithTag(ScannerGridTestTags.edit(1L)).performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag(ScanEditorTestTags.CROP_CANVAS)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }

        // The fake source preview is 120 x 90 and the committed page is the full
        // image, so the top-left handle sits at the image top-left of the fit
        // layout. The same PreviewLayout implementation is used to locate it.
        val canvas = composeRule.onNodeWithTag(ScanEditorTestTags.CROP_CANVAS)
        val size = canvas.fetchSemanticsNode().size
        val layout = PreviewLayout.of(120, 90, size.width.toFloat(), size.height.toFloat())
        val topLeft = layout.toCanvas(ScanPageSpec.FULL_FRAME_QUAD.topLeft)
        canvas.performTouchInput {
            down(Offset(topLeft.x, topLeft.y))
            moveBy(Offset(30f, 20f))
            up()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).assertIsEnabled()
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).performClick()

        composeRule.waitUntil(5_000L) { scannerViewModel.state.value.editor == null }
        val first = scannerViewModel.state.value.pages[1L] as ScanPageState.Ready
        val second = scannerViewModel.state.value.pages[2L] as ScanPageState.Ready

        assertEquals(QuadOrigin.MANUAL, first.spec.quadOrigin)
        assertNotEquals(
            "The manual crop must replace the full frame",
            ScanPageSpec.FULL_FRAME_QUAD.corners,
            first.spec.quad.corners
        )
        assertTrue(first.spec.reviewConfirmed)
        assertEquals("The other page must stay untouched", secondBefore, second.spec)
        assertEquals(QuadOrigin.FULL_FRAME, second.spec.quadOrigin)
    }

    @Test
    fun aPendingMediumPageCanBeConfirmedByUsingTheWholeImageInTheEditor() {
        processor.confidence = DetectionConfidence.MEDIUM
        processor.quadOrigin = QuadOrigin.AUTO
        val state = SelectedImagesState(
            initialImages = listOf(SelectedImage(1L, Uri.parse("content://scanner/test/1")))
        )
        setContent(state)
        awaitScannerReady()

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pages[1L] is ScanPageState.Ready
        }
        composeRule.onNodeWithTag(MainScreenTestTags.EXPORT_BUTTON).assertIsNotEnabled()

        // The MEDIUM review panel offers the manual editor; the editor's
        // "use the whole image" is an explicit crop decision, so applying it
        // must clear the pending confirmation gate.
        composeRule.onNodeWithTag(ScannerGridTestTags.page(1L)).performClick()
        composeRule.onNodeWithTag(ScannerGridTestTags.REVIEW_DIALOG).assertExists()
        composeRule.onNodeWithText("手动调整裁切").performScrollTo().performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag(ScanEditorTestTags.SCREEN)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }

        composeRule.onNodeWithTag(ScanEditorTestTags.USE_FULL_IMAGE)
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).performClick()

        composeRule.waitUntil(5_000L) {
            val page = scannerViewModel.state.value.pages[1L] as? ScanPageState.Ready
            scannerViewModel.state.value.editor == null &&
                page?.spec?.quadOrigin == QuadOrigin.FULL_FRAME &&
                scannerViewModel.state.value.exportBlock == ExportBlock.None
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(MainScreenTestTags.EXPORT_BUTTON).assertIsEnabled()
    }

    @Test
    fun leavingTheEditorKeepsThePlainPdfModeWorking() {
        val state = SelectedImagesState(
            initialImages = listOf(SelectedImage(1L, Uri.parse("content://scanner/test/1")))
        )
        setContent(state)
        awaitScannerReady()

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_SCANNER).performClick()
        composeRule.waitUntil(5_000L) {
            scannerViewModel.state.value.pages[1L] is ScanPageState.Ready
        }
        composeRule.onNodeWithTag(ScannerGridTestTags.edit(1L)).performClick()
        composeRule.onNodeWithTag(ScanEditorTestTags.CANCEL).performClick()
        composeRule.waitUntil(5_000L) { scannerViewModel.state.value.editor == null }

        composeRule.onNodeWithTag(MainScreenTestTags.MODE_PDF).performClick()
        composeRule.onNodeWithText("已选择 1 张图片").assertExists()
        assertEquals(1, state.images.size)
        assertEquals(1L, state.images.single().id)
    }
}
