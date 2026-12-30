package com.eidric.imagetopdf.ui.scanner

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import com.eidric.imagetopdf.ui.main.SelectedImage
import com.eidric.imagetopdf.ui.theme.ImageToPDFTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device tests of the scanner page grid, its state presentation and the small
 * per page dialogs. No ViewModel is involved: every page state is constructed
 * directly so each visual branch is deterministic.
 */
@RunWith(AndroidJUnit4::class)
class ScannerGridInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun image(id: Long, uri: String = "content://scanner/test/$id"): SelectedImage =
        SelectedImage(id, Uri.parse(uri))

    private fun mediumSpec(id: Long, uri: Uri): ScanPageSpec =
        testSpec(
            imageId = id,
            uri = uri,
            confidence = DetectionConfidence.MEDIUM,
            quadOrigin = QuadOrigin.AUTO,
            reviewConfirmed = false
        )

    private fun setGrid(
        images: List<SelectedImage>,
        pages: Map<Long, ScanPageState>,
        onRemove: (Long) -> Unit = {},
        onOpen: (Long) -> Unit = {},
        onEdit: (Long) -> Unit = {}
    ) {
        composeRule.setContent {
            ImageToPDFTheme {
                ScannerGrid(
                    images = images,
                    pages = pages,
                    enabled = true,
                    onRemoveImage = onRemove,
                    onOpenPage = onOpen,
                    onEditPage = onEdit,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    @Test
    fun everyReadyPageOffersAnEditEntry() {
        val high = image(21L)
        val pending = image(22L)
        val fullFrame = image(23L)
        val manual = image(24L)
        val edited = mutableListOf<Long>()

        setGrid(
            images = listOf(high, pending, fullFrame, manual),
            pages = mapOf(
                21L to ScanPageState.Ready(
                    spec = testSpec(
                        imageId = 21L,
                        uri = high.uri,
                        confidence = DetectionConfidence.HIGH,
                        quadOrigin = QuadOrigin.AUTO
                    ),
                    thumbnail = newThumbnail(),
                    warnings = emptySet()
                ),
                22L to ScanPageState.Ready(
                    spec = testSpec(
                        imageId = 22L,
                        uri = pending.uri,
                        confidence = DetectionConfidence.MEDIUM,
                        quadOrigin = QuadOrigin.AUTO
                    ),
                    thumbnail = newThumbnail(),
                    warnings = emptySet()
                ),
                23L to ScanPageState.Ready(
                    spec = testSpec(
                        imageId = 23L,
                        uri = fullFrame.uri,
                        confidence = DetectionConfidence.NOT_FOUND,
                        quadOrigin = QuadOrigin.FULL_FRAME
                    ),
                    thumbnail = newThumbnail(),
                    warnings = emptySet()
                ),
                24L to ScanPageState.Ready(
                    spec = testSpec(
                        imageId = 24L,
                        uri = manual.uri,
                        confidence = DetectionConfidence.NOT_FOUND,
                        quadOrigin = QuadOrigin.MANUAL,
                        reviewConfirmed = true
                    ),
                    thumbnail = newThumbnail(),
                    warnings = emptySet()
                )
            ),
            onEdit = { edited += it }
        )

        for (id in listOf(21L, 22L, 23L, 24L)) {
            composeRule.onNodeWithTag(ScannerGridTestTags.edit(id)).performClick()
        }
        assertEquals(listOf(21L, 22L, 23L, 24L), edited)
    }

    @Test
    fun aFailedPageHasNoEditEntry() {
        setGrid(
            images = listOf(image(25L)),
            pages = mapOf(25L to ScanPageState.Failed(ScanFailureCode.DECODE_FAILED))
        )

        composeRule.onNodeWithTag(ScannerGridTestTags.edit(25L)).assertDoesNotExist()
    }

    @Test
    fun aPendingMediumPageShowsTheBadgeAndOpensOnClick() {
        val entry = image(1L)
        var openedId: Long? = null
        setGrid(
            images = listOf(entry),
            pages = mapOf(
                1L to ScanPageState.Ready(
                    spec = mediumSpec(1L, entry.uri),
                    thumbnail = newThumbnail(),
                    warnings = emptySet()
                )
            ),
            onOpen = { openedId = it }
        )

        composeRule.onNodeWithText("待确认").assertExists()
        composeRule.onNodeWithTag(ScannerGridTestTags.page(1L)).performClick()
        assertEquals(1L, openedId)
    }

    @Test
    fun aFailedPageShowsFailureAndOpensOnClick() {
        val entry = image(2L)
        var openedId: Long? = null
        setGrid(
            images = listOf(entry),
            pages = mapOf(2L to ScanPageState.Failed(ScanFailureCode.SOURCE_UNREADABLE)),
            onOpen = { openedId = it }
        )

        composeRule.onNodeWithText("失败").assertExists()
        composeRule.onNodeWithText("点击查看原因", substring = true).assertExists()
        composeRule.onNodeWithTag(ScannerGridTestTags.page(2L)).performClick()
        assertEquals(2L, openedId)
    }

    @Test
    fun aProcessingPageShowsProgress() {
        val entry = image(3L)
        setGrid(
            images = listOf(entry),
            pages = mapOf(3L to ScanPageState.Processing)
        )

        composeRule.onNodeWithText("正在扫描", substring = true).assertExists()
    }

    @Test
    fun aReadyPageWithoutThumbnailShowsThePlaceholder() {
        val entry = image(4L)
        setGrid(
            images = listOf(entry),
            pages = mapOf(
                4L to ScanPageState.Ready(
                    spec = testSpec(
                        imageId = 4L,
                        uri = entry.uri,
                        confidence = DetectionConfidence.NOT_FOUND,
                        quadOrigin = QuadOrigin.FULL_FRAME
                    ),
                    thumbnail = null,
                    warnings = emptySet()
                )
            )
        )

        composeRule.onNodeWithText("预览待重建").assertExists()
        composeRule.onNodeWithText("使用原图", substring = true).assertExists()
    }

    @Test
    fun theDeleteButtonRemovesOnlyThatPage() {
        val first = image(5L)
        val second = image(6L)
        var removedId: Long? = null
        var openedId: Long? = null
        setGrid(
            images = listOf(first, second),
            pages = mapOf(
                5L to ScanPageState.Unscanned,
                6L to ScanPageState.Unscanned
            ),
            onRemove = { removedId = it },
            onOpen = { openedId = it }
        )

        composeRule.onNodeWithContentDescription("删除第 1 页").performClick()

        assertEquals(5L, removedId)
        assertNull(openedId)
        composeRule.onNodeWithTag(ScannerGridTestTags.page(6L)).assertExists()
    }

    @Test
    fun duplicateUrisStayIndependentTiles() {
        val shared = "content://scanner/test/shared"
        setGrid(
            images = listOf(image(7L, shared), image(8L, shared)),
            pages = mapOf(
                7L to ScanPageState.Unscanned,
                8L to ScanPageState.Unscanned
            )
        )

        composeRule.onNodeWithTag(ScannerGridTestTags.page(7L)).assertExists()
        composeRule.onNodeWithTag(ScannerGridTestTags.page(8L)).assertExists()
    }

    @Test
    fun theReviewDialogShowsMediumConfidenceAndAcceptsTheCrop() {
        val entry = image(9L)
        val page = ScanPageState.Ready(
            spec = mediumSpec(9L, entry.uri),
            thumbnail = newThumbnail(),
            warnings = emptySet()
        )
        var accepted = false
        var usedFullImage = false
        composeRule.setContent {
            ImageToPDFTheme {
                ScannerReviewDialog(
                    image = entry,
                    pageNumber = 1,
                    page = page,
                    onDismiss = {},
                    onAccept = { accepted = true },
                    onUseFullImage = { usedFullImage = true },
                    onRetry = {},
                    onRemove = {}
                )
            }
        }

        composeRule.onNodeWithTag(ScannerGridTestTags.REVIEW_DIALOG).assertExists()
        composeRule.onNodeWithText("检测置信度：中等（MEDIUM）").assertExists()
        composeRule.onNodeWithText("当前状态：待确认").assertExists()

        composeRule.onNodeWithText("接受自动裁切").performScrollTo().performClick()
        assertTrue(accepted)
        assertFalse(usedFullImage)
    }

    @Test
    fun reviewDialogWithoutThumbnailShowsPlaceholder() {
        val entry = image(12L)
        val page = ScanPageState.Ready(
            spec = mediumSpec(12L, entry.uri),
            thumbnail = null,
            warnings = emptySet()
        )
        composeRule.setContent {
            ImageToPDFTheme {
                ScannerReviewDialog(
                    image = entry,
                    pageNumber = 1,
                    page = page,
                    onDismiss = {},
                    onAccept = {},
                    onUseFullImage = {},
                    onRetry = {},
                    onRemove = {}
                )
            }
        }

        composeRule.onNodeWithTag(ScannerGridTestTags.REVIEW_DIALOG).assertExists()
        composeRule.onNodeWithTag(ScannerGridTestTags.REVIEW_PREVIEW_PLACEHOLDER).assertExists()
        composeRule.onNodeWithText("自动裁切预览正在重建", substring = true).assertExists()
        // The original image must not masquerade as the crop preview.
        composeRule.onNodeWithContentDescription("第 1 页缩略图").assertDoesNotExist()
    }

    @Test
    fun acceptAutoCropIsDisabledWithoutThumbnail() {
        val entry = image(13L)
        val page = ScanPageState.Ready(
            spec = mediumSpec(13L, entry.uri),
            thumbnail = null,
            warnings = emptySet()
        )
        composeRule.setContent {
            ImageToPDFTheme {
                ScannerReviewDialog(
                    image = entry,
                    pageNumber = 1,
                    page = page,
                    onDismiss = {},
                    onAccept = {},
                    onUseFullImage = {},
                    onRetry = {},
                    onRemove = {}
                )
            }
        }

        composeRule.onNodeWithText("接受自动裁切").assertIsNotEnabled()
        composeRule.onNodeWithText("使用整张原图").assertIsEnabled()
        composeRule.onNodeWithText("重新检测").assertIsEnabled()
        composeRule.onNodeWithText("移除该图片").assertIsEnabled()
    }

    @Test
    fun reviewDialogEnablesAcceptanceAfterThumbnailRebuild() {
        val entry = image(14L)
        val basePage = ScanPageState.Ready(
            spec = mediumSpec(14L, entry.uri),
            thumbnail = null,
            warnings = emptySet()
        )
        val thumbnail = mutableStateOf<Bitmap?>(null)
        var acceptedId: Long? = null
        composeRule.setContent {
            ImageToPDFTheme {
                ScannerReviewDialog(
                    image = entry,
                    pageNumber = 1,
                    page = basePage.copy(thumbnail = thumbnail.value),
                    onDismiss = {},
                    onAccept = { acceptedId = basePage.spec.imageId },
                    onUseFullImage = {},
                    onRetry = {},
                    onRemove = {}
                )
            }
        }

        composeRule.onNodeWithText("接受自动裁切").assertIsNotEnabled()
        composeRule.onNodeWithTag(ScannerGridTestTags.REVIEW_PREVIEW_PLACEHOLDER).assertExists()

        composeRule.runOnIdle { thumbnail.value = newThumbnail() }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(ScannerGridTestTags.REVIEW_PREVIEW_PLACEHOLDER).assertDoesNotExist()
        composeRule.onNodeWithText("接受自动裁切").assertIsEnabled()
        composeRule.onNodeWithText("接受自动裁切").performScrollTo().performClick()
        assertEquals(14L, acceptedId)
    }

    @Test
    fun theFailureDialogShowsAReadableReasonAndOffersRetry() {
        val entry = image(10L)
        val page = ScanPageState.Failed(ScanFailureCode.SOURCE_UNREADABLE)
        var retried = false
        composeRule.setContent {
            ImageToPDFTheme {
                ScannerFailureDialog(
                    image = entry,
                    pageNumber = 1,
                    page = page,
                    onDismiss = {},
                    onRetry = { retried = true },
                    onUseFullImage = {},
                    onRemove = {}
                )
            }
        }

        composeRule.onNodeWithTag(ScannerGridTestTags.FAILURE_DIALOG).assertExists()
        composeRule.onNodeWithText("无法读取图片，请重新选择或检查访问权限。").assertExists()
        composeRule.onNodeWithText("重新检测").performScrollTo().performClick()
        assertTrue(retried)
    }

    @Test
    fun theFailureReasonNeverContainsAStackTrace() {
        val entry = image(11L)
        var retried = false
        composeRule.setContent {
            ImageToPDFTheme {
                ScannerFailureDialog(
                    image = entry,
                    pageNumber = 1,
                    page = ScanPageState.Failed(ScanFailureCode.UNEXPECTED),
                    onDismiss = {},
                    onRetry = { retried = true },
                    onUseFullImage = {},
                    onRemove = {}
                )
            }
        }

        composeRule.onNodeWithText("扫描处理失败，可以重新尝试。").assertExists()
        composeRule.onNodeWithText("Exception").assertDoesNotExist()
        composeRule.onNodeWithText("关闭").performScrollTo().performClick()
        assertFalse(retried)
    }
}
