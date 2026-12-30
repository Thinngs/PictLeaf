package com.eidric.imagetopdf.ui.scanner

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.eidric.imagetopdf.scanner.enhancement.EnhancementMode
import com.eidric.imagetopdf.scanner.enhancement.ScanEnhancementSettings
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.model.ScanQuad
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec
import com.eidric.imagetopdf.ui.theme.ImageToPDFTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Device tests of the single page editor.
 *
 * The screen composes against a deterministic local host that mirrors the
 * ViewModel's draft callbacks, so every interaction (crop drag, mode switch,
 * rotation, apply) is driven exactly as in production without decoding a real
 * photo. The tests never assert on pixels: they assert the state transitions
 * that end up in `ScanPageSpec` and the preview state machine.
 */
@RunWith(AndroidJUnit4::class)
class ScanEditorScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    // Each test gets a fresh instance. Also release non-cancellable fakes on assertion failure.
    private val controller = PreviewController()

    @After
    fun releasePendingRenders() {
        controller.close()
    }

    private fun spec(
        id: Long = 1L,
        confidence: DetectionConfidence = DetectionConfidence.HIGH,
        origin: QuadOrigin = QuadOrigin.AUTO,
        quad: ScanQuad? = null,
        enhancement: ScanEnhancementSettings = ScanEnhancementSettings.DEFAULT
    ): ScanPageSpec = testSpec(
        imageId = id,
        uri = Uri.parse("content://scanner/test/$id"),
        confidence = confidence,
        quadOrigin = origin,
        quad = quad,
        enhancement = enhancement
    )

    /** Test only stand-in for the ViewModel: it owns the draft of one editor. */
    @Composable
    private fun EditorHost(
        spec: ScanPageSpec,
        initialQuad: ScanQuad,
        enabled: Boolean,
        loadSource: suspend (Long, Uri) -> Bitmap?,
        renderPreview: suspend (Long, ScanQuad, ScanEnhancementSettings, Int, Boolean) -> EditorPreview?,
        onApply: () -> Unit,
        onCancel: () -> Unit,
        onQuadChanged: (ScanQuad) -> Unit
    ) {
        var draft by remember {
            mutableStateOf(ScanEditorDraft.of(spec).copy(quad = initialQuad))
        }
        ScanEditorScreen(
            pageId = spec.imageId,
            pageNumber = 1,
            pageCount = 2,
            uri = spec.uri,
            draft = draft,
            enabled = enabled,
            onCancel = onCancel,
            onQuadChange = { points ->
                val quad = ScanQuad.of(points[0], points[1], points[2], points[3])
                // Mirrors ScannerViewModel.updateDraftQuad: a manual drag clears
                // the explicit full-frame intent.
                draft = draft.copy(quad = quad, fullFrameRequested = false)
                onQuadChanged(quad)
            },
            onEnhancementChange = { settings -> draft = draft.copy(enhancement = settings) },
            onRotate = { draft = draft.copy(quarterTurns = (draft.quarterTurns + 1) % 4) },
            onReset = { draft = draft.reset() },
            onUseFullFrame = {
                // Mirrors ScannerViewModel.useFullFrameDraft.
                draft = draft.copy(
                    quad = ScanPageSpec.FULL_FRAME_QUAD,
                    fullFrameRequested = true
                )
            },
            onApply = onApply,
            loadSource = loadSource,
            renderPreview = renderPreview
        )
    }

    private fun setEditor(
        pageSpec: ScanPageSpec = spec(),
        initialQuad: ScanQuad = pageSpec.quad,
        enabled: Boolean = true,
        loadSource: suspend (Long, Uri) -> Bitmap? = { _, _ -> newThumbnail(400, 300) },
        renderPreview: suspend (Long, ScanQuad, ScanEnhancementSettings, Int, Boolean) -> EditorPreview? =
            { _, _, settings, _, _ ->
                EditorPreview(newThumbnail(200, 150), settings.mode, settings.mode)
            },
        onApply: () -> Unit = {},
        onCancel: () -> Unit = {},
        onQuadChanged: (ScanQuad) -> Unit = {}
    ) {
        composeRule.setContent {
            ImageToPDFTheme {
                EditorHost(
                    spec = pageSpec,
                    initialQuad = initialQuad,
                    enabled = enabled,
                    loadSource = loadSource,
                    renderPreview = renderPreview,
                    onApply = onApply,
                    onCancel = onCancel,
                    onQuadChanged = onQuadChanged
                )
            }
        }
    }

    private fun awaitTag(tag: String) {
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitSourceLoaded() = awaitTag(ScanEditorTestTags.CROP_CANVAS)

    // ------------------------------------------------------------------
    // Controllable preview requests
    // ------------------------------------------------------------------

    /**
     * A preview renderer whose results are released by the test.
     *
     * Every call is recorded and suspended on its own [CompletableDeferred]
     * under [NonCancellable], so a request that the screen cancels (because the
     * draft changed) can still complete later exactly like a real renderer that
     * ignores cancellation for a while. That is what makes the "late result"
     * cases deterministic without any sleep.
     */
    private class PreviewController {

        private val lock = Any()
        private val gates = mutableListOf<CompletableDeferred<EditorPreview?>>()
        private val requestCount = AtomicInteger()
        private val resumedCount = AtomicInteger()

        val requests: Int get() = requestCount.get()
        val resumed: Int get() = resumedCount.get()

        val pending: Int
            get() = synchronized(lock) { gates.size }

        private var closed = false

        fun close() {
            val pending = synchronized(lock) {
                closed = true
                gates.toList().also { gates.clear() }
            }
            pending.forEach { it.complete(null) }
        }

        suspend fun render(): EditorPreview? {
            val gate = CompletableDeferred<EditorPreview?>()
            synchronized(lock) {
                if (closed) return null
                gates += gate
            }
            requestCount.incrementAndGet()
            val result = withContext(NonCancellable) { kotlinx.coroutines.withTimeout(10_000) { gate.await() } }
            resumedCount.incrementAndGet()
            return result
        }

        /** Releases the newest pending request (the one the UI currently wants). */
        fun completeNewest(result: EditorPreview?) {
            val gate = synchronized(lock) {
                check(gates.isNotEmpty()) { "No pending preview request." }
                gates.removeAt(gates.lastIndex)
            }
            gate.complete(result)
        }

        /** Releases the oldest pending request (a cancelled, late request). */
        fun completeOldest(result: EditorPreview?) {
            val gate = synchronized(lock) {
                check(gates.isNotEmpty()) { "No pending preview request." }
                gates.removeAt(0)
            }
            gate.complete(result)
        }
    }

    private fun previewOf(
        appliedMode: EnhancementMode,
        requestedMode: EnhancementMode = EnhancementMode.BLACK_AND_WHITE
    ): EditorPreview = EditorPreview(
        bitmap = newThumbnail(200, 150),
        requestedMode = requestedMode,
        appliedMode = appliedMode
    )

    private fun blackAndWhiteSpec(): ScanPageSpec = spec(
        confidence = DetectionConfidence.MEDIUM,
        origin = QuadOrigin.AUTO,
        enhancement = ScanEnhancementSettings(mode = EnhancementMode.BLACK_AND_WHITE)
    )

    private fun setGatedEditor(controller: PreviewController) {
        setEditor(
            pageSpec = blackAndWhiteSpec(),
            renderPreview = { _, _, _, _, _ -> controller.render() }
        )
    }

    private fun awaitPreviewRequests(controller: PreviewController, count: Int) {
        composeRule.waitUntil(5_000L) { controller.requests >= count }
    }

    private fun assertTagExists(tag: String) {
        composeRule.onNodeWithTag(tag).assertExists()
    }

    private fun assertTagDoesNotExist(tag: String) {
        composeRule.onNodeWithTag(tag).assertDoesNotExist()
    }

    private fun awaitTagGone(tag: String) {
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
        }
    }

    // ------------------------------------------------------------------
    // Loading, crop overlay and pure navigation
    // ------------------------------------------------------------------

    /** Fit both logical windows on a single emulator without changing device settings. */
    private fun setWorkspace(width: Int, height: Int) {
        composeRule.setContent {
            BoxWithConstraints {
                val density = minOf(
                    constraints.maxWidth.toFloat() / width,
                    constraints.maxHeight.toFloat() / height
                )
                CompositionLocalProvider(LocalDensity provides Density(density)) {
                    Box(Modifier.size(width.dp, height.dp)) {
                        EditorWorkspace(
                            activeTab = 0,
                            tabs = { Spacer(Modifier.height(48.dp)) },
                            preview = { Box(Modifier.fillMaxSize().testTag("preview")) },
                            controls = {
                                Spacer(Modifier.height(700.dp))
                                Box(Modifier.size(48.dp).testTag("lastControl"))
                            }
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag("lastControl").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("preview").assertIsDisplayed()
    }

    @Test
    fun wideWorkspaceKeepsScrollableControlsBesidePreview() {
        setWorkspace(960, 400)
        val preview = composeRule.onNodeWithTag("preview").fetchSemanticsNode().boundsInRoot
        val last = composeRule.onNodeWithTag("lastControl").fetchSemanticsNode().boundsInRoot
        assertTrue(preview.right <= last.left || last.right <= preview.left)
    }

    @Test
    fun compactWorkspaceReservesSpaceAboveLongControlsForPreview() {
        setWorkspace(360, 300)
        val preview = composeRule.onNodeWithTag("preview").fetchSemanticsNode().boundsInRoot
        val last = composeRule.onNodeWithTag("lastControl").fetchSemanticsNode().boundsInRoot
        assertTrue(preview.bottom <= last.top)
        assertTrue(preview.height > last.height)
    }

    @Test
    fun theEditorLoadsTheRealSourcePreviewAndShowsTheCropOverlay() {
        val loadedUris = CopyOnWriteArrayList<Uri>()
        setEditor(
            loadSource = { _, uri ->
                loadedUris += uri
                newThumbnail(400, 300)
            }
        )

        awaitSourceLoaded()

        assertEquals(listOf(Uri.parse("content://scanner/test/1")), loadedUris.toList())
        composeRule.onNodeWithTag(ScanEditorTestTags.SOURCE).assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_CROP).assertIsSelected()
        composeRule.onNodeWithText("编辑第 1 / 2 页").assertExists()
        // Nothing has changed yet, so there is nothing to apply.
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).assertIsNotEnabled()
    }

    @Test
    fun cancellingTheEditorAppliesNothing() {
        var cancelled = false
        var applied = false
        setEditor(onApply = { applied = true }, onCancel = { cancelled = true })

        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.CANCEL).performClick()

        assertTrue("Cancel must reach the ViewModel", cancelled)
        assertFalse("Cancel must never commit", applied)
    }

    @Test
    fun aSourceThatCannotBeDecodedShowsAnErrorAndCanBeRetried() {
        var attempts = 0
        setEditor(
            loadSource = { _, _ ->
                attempts += 1
                if (attempts == 1) throw IOException("deliberate decode failure")
                newThumbnail(400, 300)
            }
        )

        awaitTag(ScanEditorTestTags.SOURCE_FAILED)
        composeRule.onNodeWithText("重新加载原图").performClick()
        awaitSourceLoaded()
        assertTrue(attempts >= 2)
    }

    // ------------------------------------------------------------------
    // Crop dragging
    // ------------------------------------------------------------------

    @Test
    fun draggingTheTopLeftCornerMovesOnlyThatCorner() {
        val quad = TEST_CROP_QUAD
        val moved = CopyOnWriteArrayList<ScanQuad>()
        setEditor(initialQuad = quad, onQuadChanged = { moved += it })

        awaitSourceLoaded()
        val canvas = composeRule.onNodeWithTag(ScanEditorTestTags.CROP_CANVAS)
        val size = canvas.fetchSemanticsNode().size
        val layout = PreviewLayout.of(400, 300, size.width.toFloat(), size.height.toFloat())
        val topLeft = layout.toCanvas(quad.topLeft)

        canvas.performTouchInput {
            down(Offset(topLeft.x, topLeft.y))
            moveBy(Offset(40f, 30f))
            up()
        }
        composeRule.waitForIdle()

        val result = moved.last()
        assertTrue("The corner must move right", result.topLeft.x > quad.topLeft.x)
        assertTrue("The corner must move down", result.topLeft.y > quad.topLeft.y)
        assertEquals("The other corners are fixed", quad.topRight, result.topRight)
        assertEquals(quad.bottomRight, result.bottomRight)
        assertEquals(quad.bottomLeft, result.bottomLeft)
    }

    @Test
    fun anInvalidDragIsRejectedAndKeepsTheLastValidCrop() {
        val quad = TEST_CROP_QUAD
        val moved = CopyOnWriteArrayList<ScanQuad>()
        setEditor(initialQuad = quad, onQuadChanged = { moved += it })

        awaitSourceLoaded()
        val canvas = composeRule.onNodeWithTag(ScanEditorTestTags.CROP_CANVAS)
        val size = canvas.fetchSemanticsNode().size
        val layout = PreviewLayout.of(400, 300, size.width.toFloat(), size.height.toFloat())
        val topLeft = layout.toCanvas(quad.topLeft)
        // Drag the top-left corner onto the bottom-right corner: degenerate and
        // self-intersecting, so the draft must keep the last valid quad.
        val bottomRight = layout.toCanvas(quad.bottomRight)

        canvas.performTouchInput {
            down(Offset(topLeft.x, topLeft.y))
            moveTo(Offset(bottomRight.x, bottomRight.y))
            up()
        }
        composeRule.waitForIdle()

        assertTrue("No invalid quad may be reported", moved.isEmpty())
        composeRule.onNodeWithTag(ScanEditorTestTags.CROP_WARNING).assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).assertIsNotEnabled()
    }

    @Test
    fun theWholeImageButtonReplacesTheCropAndEnablesApply() {
        setEditor()

        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.USE_FULL_IMAGE)
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        // The host mirrors useFullFrameDraft, so the draft quad now covers the
        // whole image and there is something to apply.
        composeRule.onNodeWithText("当前裁切：整张图片").assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).assertIsEnabled()
    }

    // ------------------------------------------------------------------
    // Enhancement
    // ------------------------------------------------------------------

    @Test
    fun theEffectTabShowsTheProcessedPreviewAndOnlyEffectiveSliders() {
        val previewSettings = CopyOnWriteArrayList<ScanEnhancementSettings>()
        setEditor(
            renderPreview = { _, _, settings, _, _ ->
                previewSettings += settings
                EditorPreview(newThumbnail(200, 150), settings.mode, settings.mode)
            }
        )

        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        awaitTag(ScanEditorTestTags.PREVIEW)

        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_BRIGHTNESS).assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_CONTRAST).assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_SHARPNESS).assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertDoesNotExist()
        assertTrue(previewSettings.isNotEmpty())
    }

    @Test
    fun everyEnhancementModeCanBeSelectedAndOriginalDisablesEverySlider() {
        setEditor()
        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()

        composeRule.onNodeWithTag(ScanEditorTestTags.mode(EnhancementMode.ORIGINAL))
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("原图模式不进行任何增强", substring = true).assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_BRIGHTNESS).assertDoesNotExist()
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_CONTRAST).assertDoesNotExist()
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_SHARPNESS).assertDoesNotExist()
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertDoesNotExist()
    }

    @Test
    fun blackAndWhiteDisablesSharpeningAndOffersOnlyTheThresholdBias() {
        setEditor()
        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()

        composeRule.onNodeWithTag(ScanEditorTestTags.mode(EnhancementMode.BLACK_AND_WHITE))
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_SHARPNESS).assertDoesNotExist()
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_BRIGHTNESS).assertDoesNotExist()
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_CONTRAST).assertDoesNotExist()
        composeRule.onNodeWithText("黑白模式只提供阈值偏移", substring = true).assertExists()
    }

    @Test
    fun changingAModeRegeneratesThePreviewForTheNewMode() {
        val requested = CopyOnWriteArrayList<EnhancementMode>()
        setEditor(
            renderPreview = { _, _, settings, _, _ ->
                requested += settings.mode
                EditorPreview(newThumbnail(200, 150), settings.mode, settings.mode)
            }
        )

        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        composeRule.waitUntil(5_000L) { requested.isNotEmpty() }
        assertEquals(EnhancementMode.AUTO_COLOR, requested.last())

        composeRule.onNodeWithTag(ScanEditorTestTags.mode(EnhancementMode.GRAYSCALE))
            .performScrollTo()
            .performClick()
        composeRule.waitUntil(5_000L) {
            requested.isNotEmpty() && requested.last() == EnhancementMode.GRAYSCALE
        }
    }

    @Test
    fun restoringTheDefaultEnhancementKeepsTheSelectedMode() {
        setEditor()
        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        composeRule.onNodeWithTag(ScanEditorTestTags.mode(EnhancementMode.GRAYSCALE))
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_BRIGHTNESS).assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.RESET_ENHANCEMENT)
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        // Still grayscale, and the sliders are still available.
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_BRIGHTNESS).assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.mode(EnhancementMode.GRAYSCALE))
            .assertIsSelected()
    }

    // ------------------------------------------------------------------
    // Crop intent (same quad, different origin)
    // ------------------------------------------------------------------

    @Test
    fun anAutoFullFramePageShowsAutoUntilTheWholeImageIsChosen() {
        setEditor(
            pageSpec = spec(
                confidence = DetectionConfidence.MEDIUM,
                origin = QuadOrigin.AUTO,
                quad = ScanPageSpec.FULL_FRAME_QUAD
            )
        )

        awaitSourceLoaded()
        // The committed quad already covers the image, but the committed origin
        // is AUTO: the label must say so, and nothing has changed yet.
        composeRule.onNodeWithText("当前裁切：自动检测").assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).assertIsNotEnabled()

        // The explicit choice is an effective change even though the four
        // corners stay exactly the same.
        composeRule.onNodeWithTag(ScanEditorTestTags.USE_FULL_IMAGE)
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("当前裁切：整张图片").assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).assertIsEnabled()
    }

    @Test
    fun draggingACornerAfterChoosingTheWholeImageRestoresTheManualIntent() {
        setEditor(
            pageSpec = spec(
                confidence = DetectionConfidence.MEDIUM,
                origin = QuadOrigin.AUTO,
                quad = ScanPageSpec.FULL_FRAME_QUAD
            )
        )

        awaitSourceLoaded()
        val canvas = composeRule.onNodeWithTag(ScanEditorTestTags.CROP_CANVAS)
        val size = canvas.fetchSemanticsNode().size
        val layout = PreviewLayout.of(400, 300, size.width.toFloat(), size.height.toFloat())
        val topLeft = layout.toCanvas(ScanPageSpec.FULL_FRAME_QUAD.topLeft)

        composeRule.onNodeWithTag(ScanEditorTestTags.USE_FULL_IMAGE)
            .performScrollTo()
            .performClick()
        canvas.performTouchInput {
            down(Offset(topLeft.x, topLeft.y))
            moveBy(Offset(40f, 30f))
            up()
        }
        composeRule.waitForIdle()

        // A manual drag clears the full-frame intent: the draft is manual again.
        composeRule.onNodeWithText("当前裁切：手动调整").assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).assertIsEnabled()
    }

    // ------------------------------------------------------------------
    // Black and white fallback
    // ------------------------------------------------------------------

    @Test
    fun aBinarizedBlackAndWhitePageKeepsTheThresholdEnabled() {
        setEditor()
        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        composeRule.onNodeWithTag(ScanEditorTestTags.mode(EnhancementMode.BLACK_AND_WHITE))
            .performScrollTo()
            .performClick()
        awaitTag(ScanEditorTestTags.PREVIEW)

        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertIsEnabled()
        composeRule.onNodeWithTag(ScanEditorTestTags.BW_FALLBACK).assertDoesNotExist()
    }

    @Test
    fun blackAndWhiteFallbackExplainsTheGrayscaleResultAndDisablesTheThreshold() {
        setEditor(renderPreview = grayscaleFallbackPreview)
        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        composeRule.onNodeWithTag(ScanEditorTestTags.mode(EnhancementMode.BLACK_AND_WHITE))
            .performScrollTo()
            .performClick()

        awaitTag(ScanEditorTestTags.BW_FALLBACK)
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertIsNotEnabled()
        composeRule.onNodeWithText("已回退为灰度显示", substring = true).assertExists()
    }

    @Test
    fun switchingAwayFromBlackAndWhiteHidesTheFallbackNotice() {
        setEditor(renderPreview = grayscaleFallbackPreview)
        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        composeRule.onNodeWithTag(ScanEditorTestTags.mode(EnhancementMode.BLACK_AND_WHITE))
            .performScrollTo()
            .performClick()
        awaitTag(ScanEditorTestTags.BW_FALLBACK)

        composeRule.onNodeWithTag(ScanEditorTestTags.mode(EnhancementMode.GRAYSCALE))
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(ScanEditorTestTags.BW_FALLBACK).assertDoesNotExist()
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertDoesNotExist()
    }

    /**
     * A preview stub that reports every BLACK_AND_WHITE request as applied
     * grayscale, like the engine does when its binarization guards reject a page.
     */
    private val grayscaleFallbackPreview: suspend (Long, ScanQuad, ScanEnhancementSettings, Int, Boolean) -> EditorPreview? =
        { _, _, settings, _, _ ->
            val applied = if (settings.mode == EnhancementMode.BLACK_AND_WHITE) {
                EnhancementMode.GRAYSCALE
            } else {
                settings.mode
            }
            EditorPreview(newThumbnail(200, 150), settings.mode, applied)
        }

    // ------------------------------------------------------------------
    // Async preview state ownership
    // ------------------------------------------------------------------

    @Test
    fun aStaleFallbackPreviewDoesNotDriveTheNewDraft() {
        setGatedEditor(controller)
        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        awaitPreviewRequests(controller, 1)
        controller.completeNewest(previewOf(EnhancementMode.GRAYSCALE))
        awaitTag(ScanEditorTestTags.BW_FALLBACK)
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertIsNotEnabled()

        // A new draft while the effect tab stays open. The old fallback result is
        // now only a bitmap, not a statement about the current draft.
        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()

        assertTagDoesNotExist(ScanEditorTestTags.BW_FALLBACK)
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertIsEnabled()
        assertTagExists(ScanEditorTestTags.PREVIEW_UPDATING)

        awaitPreviewRequests(controller, 2)
        // The new request is still pending: the state must remain "unknown".
        assertTagDoesNotExist(ScanEditorTestTags.BW_FALLBACK)
        assertTagExists(ScanEditorTestTags.PREVIEW_UPDATING)
        assertTrue("The new request must still be pending", controller.pending >= 1)
    }

    @Test
    fun aSuccessfulNewPreviewClearsTheStaleFallbackState() {
        setGatedEditor(controller)
        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        awaitPreviewRequests(controller, 1)
        controller.completeNewest(previewOf(EnhancementMode.GRAYSCALE))
        awaitTag(ScanEditorTestTags.BW_FALLBACK)

        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()
        awaitPreviewRequests(controller, 2)
        controller.completeNewest(previewOf(EnhancementMode.BLACK_AND_WHITE))

        awaitTagGone(ScanEditorTestTags.PREVIEW_UPDATING)
        assertTagDoesNotExist(ScanEditorTestTags.BW_FALLBACK)
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertIsEnabled()
    }

    @Test
    fun aNewFallbackOnlyAppliesToItsOwnResult() {
        setGatedEditor(controller)
        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        awaitPreviewRequests(controller, 1)
        controller.completeNewest(previewOf(EnhancementMode.GRAYSCALE))
        awaitTag(ScanEditorTestTags.BW_FALLBACK)

        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()
        awaitPreviewRequests(controller, 2)
        assertTagDoesNotExist(ScanEditorTestTags.BW_FALLBACK)

        controller.completeNewest(previewOf(EnhancementMode.GRAYSCALE))
        awaitTag(ScanEditorTestTags.BW_FALLBACK)
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertIsNotEnabled()
    }

    @Test
    fun aFailedPreviewIsVisibleAndRetryable() {
        setGatedEditor(controller)
        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        awaitPreviewRequests(controller, 1)
        controller.completeNewest(previewOf(EnhancementMode.GRAYSCALE))
        awaitTag(ScanEditorTestTags.BW_FALLBACK)

        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()
        awaitPreviewRequests(controller, 2)
        controller.completeNewest(null)

        awaitTag(ScanEditorTestTags.PREVIEW_FAILED)
        assertTagExists(ScanEditorTestTags.PREVIEW_RETRY)
        // The previous fallback conclusion must not survive the failure.
        assertTagDoesNotExist(ScanEditorTestTags.BW_FALLBACK)
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertIsEnabled()

        composeRule.onNodeWithTag(ScanEditorTestTags.PREVIEW_RETRY).performClick()
        awaitPreviewRequests(controller, 3)
        assertTagDoesNotExist(ScanEditorTestTags.PREVIEW_FAILED)
        assertTagExists(ScanEditorTestTags.PREVIEW_UPDATING)

        controller.completeNewest(previewOf(EnhancementMode.BLACK_AND_WHITE))
        awaitTagGone(ScanEditorTestTags.PREVIEW_UPDATING)
        assertTagDoesNotExist(ScanEditorTestTags.PREVIEW_FAILED)
        assertTagDoesNotExist(ScanEditorTestTags.BW_FALLBACK)
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertIsEnabled()
    }

    @Test
    fun aLatePreviewCannotOverwriteTheNewestResult() {
        setGatedEditor(controller)
        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        awaitPreviewRequests(controller, 1)
        controller.completeNewest(previewOf(EnhancementMode.GRAYSCALE))
        awaitTag(ScanEditorTestTags.BW_FALLBACK)

        // Two draft changes: the first request is cancelled but already waiting
        // on its gate, the second becomes the newest request.
        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()
        awaitPreviewRequests(controller, 2)
        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()
        awaitPreviewRequests(controller, 3)

        // The newest result arrives first and becomes the current preview.
        controller.completeNewest(previewOf(EnhancementMode.BLACK_AND_WHITE))
        awaitTagGone(ScanEditorTestTags.PREVIEW_UPDATING)

        // The cancelled request completes late. It must not be published: a late
        // success would already be stale and make the "updating" badge reappear.
        controller.completeOldest(previewOf(EnhancementMode.GRAYSCALE))
        composeRule.waitUntil(5_000L) { controller.resumed >= 3 }
        composeRule.waitForIdle()

        assertTagDoesNotExist(ScanEditorTestTags.PREVIEW_UPDATING)
        assertTagDoesNotExist(ScanEditorTestTags.BW_FALLBACK)
        composeRule.onNodeWithTag(ScanEditorTestTags.SLIDER_THRESHOLD).assertIsEnabled()
    }

    @Test
    fun closingTheEditorWhileAPreviewIsPendingPublishesNothing() {
        val visible = mutableStateOf(true)
        val page = blackAndWhiteSpec()

        composeRule.setContent {
            ImageToPDFTheme {
                if (visible.value) {
                    EditorHost(
                        spec = page,
                        initialQuad = page.quad,
                        enabled = true,
                        loadSource = { _, _ -> newThumbnail(400, 300) },
                        renderPreview = { _, _, _, _, _ -> controller.render() },
                        onApply = {},
                        onCancel = {},
                        onQuadChanged = {}
                    )
                }
            }
        }

        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        awaitPreviewRequests(controller, 1)

        composeRule.runOnIdle { visible.value = false }
        composeRule.onNodeWithTag(ScanEditorTestTags.SCREEN).assertDoesNotExist()

        controller.completeNewest(previewOf(EnhancementMode.GRAYSCALE))
        composeRule.waitUntil(5_000L) { controller.resumed >= 1 }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(ScanEditorTestTags.SCREEN).assertDoesNotExist()
        composeRule.onNodeWithTag(ScanEditorTestTags.BW_FALLBACK).assertDoesNotExist()
    }

    // ------------------------------------------------------------------
    // Rotation
    // ------------------------------------------------------------------

    @Test
    fun fourRotationsReturnToTheInitialOrientation() {
        setEditor()
        awaitSourceLoaded()

        composeRule.onNodeWithText("当前方向：0°").assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()
        composeRule.onNodeWithText("当前方向：90°").assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()
        composeRule.onNodeWithText("当前方向：180°").assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()
        composeRule.onNodeWithText("当前方向：270°").assertExists()
        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()
        composeRule.onNodeWithText("当前方向：0°").assertExists()
    }

    @Test
    fun rotationRegeneratesThePreviewWithTheNewOrientation() {
        val turns = CopyOnWriteArrayList<Int>()
        setEditor(
            renderPreview = { _, _, _, quarterTurns, _ ->
                turns += quarterTurns
                EditorPreview(
                    newThumbnail(200, 150),
                    EnhancementMode.AUTO_COLOR,
                    EnhancementMode.AUTO_COLOR
                )
            }
        )

        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.TAB_EFFECT).performClick()
        composeRule.waitUntil(5_000L) { turns.isNotEmpty() && turns.last() == 0 }

        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()
        composeRule.waitUntil(5_000L) { turns.last() == 1 }
        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()
        composeRule.waitUntil(5_000L) { turns.last() == 2 }
    }

    // ------------------------------------------------------------------
    // Apply
    // ------------------------------------------------------------------

    @Test
    fun applyIsOnlyEnabledWhenSomethingChangedAndCallsBackOnce() {
        var applies = 0
        setEditor(onApply = { applies += 1 })

        awaitSourceLoaded()
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).assertIsNotEnabled()

        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).performScrollTo().performClick()
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).assertIsEnabled()
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).performClick()

        assertEquals(1, applies)
    }

    @Test
    fun aDisabledEditorBlocksEveryChangeControl() {
        setEditor(enabled = false)
        awaitSourceLoaded()

        composeRule.onNodeWithTag(ScanEditorTestTags.ROTATE).assertIsNotEnabled()
        composeRule.onNodeWithTag(ScanEditorTestTags.USE_FULL_IMAGE).assertIsNotEnabled()
        composeRule.onNodeWithTag(ScanEditorTestTags.RESET_CROP).assertIsNotEnabled()
        composeRule.onNodeWithTag(ScanEditorTestTags.UNDO_ALL).assertIsNotEnabled()
        composeRule.onNodeWithTag(ScanEditorTestTags.APPLY).assertIsNotEnabled()
    }
}
