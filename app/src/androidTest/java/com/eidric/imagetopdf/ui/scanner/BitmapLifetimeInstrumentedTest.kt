package com.eidric.imagetopdf.ui.scanner

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.eidric.imagetopdf.pdf.PdfExporter
import com.eidric.imagetopdf.pdf.PdfPageSource
import com.eidric.imagetopdf.ui.main.SelectedImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Device tests for the bitmap ownership rules of [ScannerViewModel].
 *
 * `Bitmap.isRecycled` is the observable proof:
 *
 * - a published preview is never recycled, whatever happens to its page;
 * - a late, never published preview is recycled exactly once;
 * - a preview and an export page are never the same bitmap;
 * - the exporter owns and recycles export bitmaps.
 */
@RunWith(AndroidJUnit4::class)
class BitmapLifetimeInstrumentedTest {

    private fun image(id: Long, uri: String = "content://scanner/bitmap/$id") =
        SelectedImage(id, Uri.parse(uri))

    private fun ScannerUiState.ready(id: Long): ScanPageState.Ready {
        val page = pages[id]
        assertTrue("Page $id should be Ready but was $page", page is ScanPageState.Ready)
        return page as ScanPageState.Ready
    }

    private fun viewModelWithStore(
        processor: FakeScanPageProcessor,
        storage: FakeScanSessionStorage
    ): Pair<ScannerViewModel, ViewModelStore> {
        val viewModelStore = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                newScannerViewModel(processor, storage) as T
        }
        val viewModel = ViewModelProvider(viewModelStore, factory)[ScannerViewModel::class.java]
        return viewModel to viewModelStore
    }

    @Test
    fun deletingAPageDoesNotRecycleItsPublishedPreview() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val state = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        val thumbnail = state.ready(1L).thumbnail
        assertNotNull(thumbnail)

        onMain { viewModel.bindImages(emptyList()) }
        assertTrue(viewModel.state.value.pages.isEmpty())

        assertFalse("A published preview must never be recycled", thumbnail!!.isRecycled)
    }

    @Test
    fun replacingAPreviewDoesNotRecycleTheOldOne() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val first = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        val oldThumbnail = first.ready(1L).thumbnail
        assertNotNull(oldThumbnail)

        onMain { viewModel.retry(1L) }
        val rescanned = viewModel.awaitState {
            it.pages[1L] is ScanPageState.Ready && processor.scanCalls.size >= 2
        }
        val newThumbnail = rescanned.ready(1L).thumbnail

        assertFalse("The replaced preview must stay alive", oldThumbnail!!.isRecycled)
        assertNotSame(oldThumbnail, newThumbnail)
    }

    @Test
    fun aLateUnpublishedPreviewIsRecycled() {
        val processor = FakeScanPageProcessor()
        val gate = CompletableDeferred<Unit>()
        processor.nonCancellableScanGate = gate
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        viewModel.awaitState { it.pages[1L] == ScanPageState.Processing }

        onMain { viewModel.bindImages(emptyList()) }
        gate.complete(Unit)

        val abandoned = awaitNotNull("The abandoned scan must produce a bitmap") {
            processor.lastScanThumbnail
        }
        awaitTrue("The never published bitmap must be recycled") {
            abandoned.isRecycled
        }
        assertTrue(viewModel.state.value.pages.isEmpty())
    }

    @Test
    fun onClearedDoesNotRecyclePublishedPreviews() {
        val processor = FakeScanPageProcessor()
        val storage = FakeScanSessionStorage()
        val (viewModel, viewModelStore) = viewModelWithStore(processor, storage)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val state = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        val thumbnail = state.ready(1L).thumbnail
        assertNotNull(thumbnail)

        onMain { viewModelStore.clear() }

        assertFalse("onCleared must only drop the reference", thumbnail!!.isRecycled)
        assertTrue(viewModel.state.value.pages.isEmpty())
    }

    @Test
    fun trimMemoryDropsTheReferenceWithoutRecycling() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(listOf(image(1L)))
        }
        val state = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        val thumbnail = state.ready(1L).thumbnail
        assertNotNull(thumbnail)

        onMain { viewModel.trimMemory() }

        val trimmed = viewModel.state.value.ready(1L)
        assertNull(trimmed.thumbnail)
        assertEquals(state.ready(1L).spec, trimmed.spec)
        assertFalse("trimMemory must not recycle a published bitmap", thumbnail!!.isRecycled)
    }

    @Test
    fun previewAndExportBitmapsAreDifferentInstances() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        val order = listOf(image(1L))
        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(order)
        }
        val state = viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }
        val thumbnail = state.ready(1L).thumbnail

        val pages = viewModel.buildExportPages(order)
        assertNotNull(pages)
        val exportBitmap = runBlocking {
            (requireNotNull(pages)[0] as PdfPageSource.Prepared).render(512)
        }
        try {
            assertNotSame("The export must render a fresh page", thumbnail, exportBitmap)
            assertFalse(thumbnail!!.isRecycled)
            assertFalse(exportBitmap.isRecycled)
            assertTrue(processor.renderPageSpecs.isNotEmpty())
        } finally {
            exportBitmap.recycle()
        }
    }

    @Test
    fun exportBitmapsAreRecycledByThePdfExporter() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()

        val order = listOf(image(1L))
        onMain {
            viewModel.setActive(true)
            viewModel.bindImages(order)
        }
        viewModel.awaitState { it.pages[1L] is ScanPageState.Ready }

        val pages = viewModel.buildExportPages(order)
        assertNotNull(pages)

        val output = File(
            targetContext().cacheDir,
            "scanner-bitmap-export-${System.nanoTime()}.pdf"
        )
        try {
            val result = runBlocking {
                PdfExporter.exportPages(
                    context = targetContext(),
                    pages = requireNotNull(pages),
                    outputFile = output
                )
            }
            assertEquals(1, result.pageCount)
            assertEquals(1, processor.renderedExportBitmaps.size)
            assertTrue(
                "Every export bitmap is owned by PdfExporter and must be recycled",
                processor.renderedExportBitmaps.all { it.isRecycled }
            )
        } finally {
            output.delete()
        }
    }

    @Test
    fun repeatedScanAndDeleteCyclesKeepPublishedBitmapsAlive() {
        val processor = FakeScanPageProcessor()
        val viewModel = newScannerViewModel(processor)
        viewModel.awaitRestoreReady()
        onMain { viewModel.setActive(true) }

        val published = ArrayList<Bitmap>()
        repeat(30) { index ->
            val id = index + 1L
            onMain { viewModel.bindImages(listOf(image(id))) }
            val state = viewModel.awaitState { it.pages[id] is ScanPageState.Ready }
            val thumbnail = state.ready(id).thumbnail
            assertNotNull(thumbnail)
            published += requireNotNull(thumbnail)

            onMain { viewModel.bindImages(emptyList()) }
            viewModel.awaitState { it.pages[id] == null }
        }

        assertEquals(30, published.size)
        assertTrue(
            "No published preview may be recycled during repeated scans",
            published.none { it.isRecycled }
        )
        assertTrue(viewModel.state.value.pages.isEmpty())
    }

    private fun awaitTrue(
        message: String,
        timeoutMillis: Long = 5_000L,
        condition: () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10L)
        }
        assertTrue(message, condition())
    }

    private fun <T : Any> awaitNotNull(
        message: String,
        timeoutMillis: Long = 5_000L,
        producer: () -> T?
    ): T {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            producer()?.let { return it }
            Thread.sleep(10L)
        }
        val value = producer()
        assertNotNull(message, value)
        return requireNotNull(value)
    }
}
