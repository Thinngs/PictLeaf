package com.eidric.imagetopdf.ui.main

import android.net.Uri
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.eidric.imagetopdf.scanner.model.DetectionConfidence
import com.eidric.imagetopdf.scanner.persistence.PersistedScanPage
import com.eidric.imagetopdf.scanner.persistence.PersistedScanSession
import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.ui.scanner.ExportBlock
import com.eidric.imagetopdf.ui.scanner.FakeScanPageProcessor
import com.eidric.imagetopdf.ui.scanner.FakeScanSessionStorage
import com.eidric.imagetopdf.ui.scanner.ReviewState
import com.eidric.imagetopdf.ui.scanner.ScanPageState
import com.eidric.imagetopdf.ui.scanner.ScanPersistenceFailure
import com.eidric.imagetopdf.ui.scanner.ScannerRestoreState
import com.eidric.imagetopdf.ui.scanner.ScannerViewModel
import com.eidric.imagetopdf.ui.scanner.awaitRestoreReady
import com.eidric.imagetopdf.ui.scanner.awaitState
import com.eidric.imagetopdf.ui.scanner.newScannerViewModel
import com.eidric.imagetopdf.ui.scanner.onMain
import com.eidric.imagetopdf.ui.scanner.sessionOf
import com.eidric.imagetopdf.ui.scanner.targetContext
import com.eidric.imagetopdf.ui.scanner.testSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device tests of the S5 restore handshake.
 *
 * Every test drives the real [SelectedImagesState]: seeding goes through
 * `addAll`, the restored cases use the exact state shape the Saver produces
 * (`isRestored = true`), and the ViewModel is only asked to confirm or reject
 * through the production handshake helper. `confirmImagesBound` is never called
 * directly by a test to fabricate a binding.
 */
@RunWith(AndroidJUnit4::class)
class ScannerRestoreHandshakeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val viewModels = mutableListOf<ScannerViewModel>()

    @After
    fun tearDown() {
        viewModels.forEach { it.viewModelScope.cancel() }
        viewModels.clear()
    }

    private fun createViewModel(storage: FakeScanSessionStorage): ScannerViewModel =
        newScannerViewModel(
            processor = FakeScanPageProcessor(),
            storage = storage
        ).also { viewModels += it }

    private fun awaitRequest(viewModel: ScannerViewModel) {
        runBlocking {
            withTimeout(5_000L) { viewModel.restoreRequest.first { it != null } }
        }
    }

    private fun resolve(
        viewModel: ScannerViewModel,
        state: SelectedImagesState
    ): ScannerRestoreResolution = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            resolveScannerRestore(
                imagesState = state,
                scannerViewModel = viewModel,
                context = targetContext()
            )
        }
    }

    private fun awaitTrue(timeoutMillis: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10L)
        }
        assertTrue("Condition was not met in time", condition())
    }

    private fun storedSession(vararg pages: PersistedScanPage): FakeScanSessionStorage =
        FakeScanSessionStorage().apply {
            text = PersistedScanSession(pages = pages.toList()).encode().text
        }

    /**
     * Seeds a real [SelectedImagesState] from the store and waits until the
     * confirmation flush has persisted both the store and the SavedStateHandle.
     */
    private fun seedNonEmptySession(
        storage: FakeScanSessionStorage,
        savedStateHandle: SavedStateHandle = SavedStateHandle()
    ): Pair<ScannerViewModel, SelectedImagesState> {
        val viewModel = newScannerViewModel(
            processor = FakeScanPageProcessor(),
            storage = storage,
            savedStateHandle = savedStateHandle
        ).also { viewModels += it }
        awaitRequest(viewModel)
        val state = SelectedImagesState()
        assertFalse(resolve(viewModel, state).rejected)
        viewModel.awaitState { !it.persistence.dirty }
        assertNotNull("The seeded session should be persisted", storage.text)
        return viewModel to state
    }

    @Test
    fun aFreshEmptyListIsSeededExactlyOnceAndKeepsDuplicateUris() {
        val shared = "content://scanner/test/shared"
        val storage = FakeScanSessionStorage().apply {
            text = sessionOf(
                testSpec(1L, Uri.parse(shared)),
                testSpec(2L, Uri.parse(shared))
            ).encode().text
        }
        val viewModel = createViewModel(storage)
        awaitRequest(viewModel)

        val state = SelectedImagesState()
        val result = resolve(viewModel, state)

        assertTrue(result.handled)
        assertFalse(result.rejected)
        assertEquals(2, state.images.size)
        assertEquals(listOf(shared, shared), state.images.map { it.uri.toString() })
        assertEquals(2, state.images.map { it.id }.toSet().size)
        assertFalse("Seeding must not leave isRestored set", state.isRestored)

        val restored = viewModel.state.value
        assertEquals(ScannerRestoreState.Ready, restored.restore)
        assertEquals(state.images.map { it.id }, restored.pageOrder)
        assertNull(viewModel.restoreRequest.value)
        state.images.forEachIndexed { index, image ->
            val page = restored.pages[image.id] as? ScanPageState.Ready
            assertNotNull("Seeded page ${image.id} should keep its spec", page)
            val ready = requireNotNull(page)
            assertEquals(image.id, ready.spec.imageId)
            assertEquals(shared, ready.spec.uri.toString())
            assertEquals(index, restored.pageOrder.indexOf(image.id))
        }

        // Running the effect again must not append the session a second time.
        val second = resolve(viewModel, state)
        assertFalse(second.handled)
        assertEquals(2, state.images.size)
        assertEquals(state.images.map { it.id }, viewModel.state.value.pageOrder)
    }

    @Test
    fun aFreshNonEmptyListRejectsTheOldSessionAndKeepsThePickedImage() {
        val storage = storedSession(
            PersistedScanPage(1L, "content://scanner/test/old", null)
        )
        val viewModel = createViewModel(storage)
        awaitRequest(viewModel)

        val picked = SelectedImage(42L, Uri.parse("content://scanner/test/new"))
        val state = SelectedImagesState(initialImages = listOf(picked), isRestored = false)
        val result = resolve(viewModel, state)

        assertTrue(result.handled)
        assertTrue(result.rejected)
        assertEquals(listOf(picked), state.images)
        assertTrue(viewModel.state.value.pages.isEmpty())
        assertEquals(ScannerRestoreState.Ready, viewModel.state.value.restore)
        assertNull(viewModel.restoreRequest.value)

        // The stale snapshot must not survive the rejection.
        awaitTrue { storage.text == null }
    }

    @Test
    fun aRestoredEmptyListRejectsInsteadOfSeedingAgain() {
        val storage = storedSession(
            PersistedScanPage(1L, "content://scanner/test/old", null)
        )
        val viewModel = createViewModel(storage)
        awaitRequest(viewModel)

        val state = SelectedImagesState(initialImages = emptyList(), isRestored = true)
        val result = resolve(viewModel, state)

        assertTrue(result.handled)
        assertTrue(result.rejected)
        assertTrue(state.images.isEmpty())
        assertTrue(viewModel.state.value.pages.isEmpty())
        assertNull(viewModel.restoreRequest.value)

        awaitTrue { storage.text == null }

        // A new process must not resurrect the rejected session.
        val second = createViewModel(storage)
        second.awaitRestoreReady()
        assertNull(second.restoreRequest.value)
        assertTrue(second.state.value.pages.isEmpty())
        assertEquals(ScannerRestoreState.Ready, second.state.value.restore)
    }

    @Test
    fun aRestoredMatchingListIsConfirmedWithoutAddingOrReordering() {
        val shared = "content://scanner/test/shared"
        val storage = FakeScanSessionStorage().apply {
            text = sessionOf(
                testSpec(1L, Uri.parse(shared)),
                testSpec(2L, Uri.parse(shared))
            ).encode().text
        }
        val viewModel = createViewModel(storage)
        awaitRequest(viewModel)

        val first = SelectedImage(10L, Uri.parse(shared))
        val second = SelectedImage(11L, Uri.parse(shared))
        val state = SelectedImagesState(
            initialImages = listOf(first, second),
            isRestored = true
        )
        val result = resolve(viewModel, state)

        assertTrue(result.handled)
        assertFalse(result.rejected)
        assertEquals(listOf(first, second), state.images)

        val restored = viewModel.state.value
        assertEquals(listOf(10L, 11L), restored.pageOrder)
        assertNull(viewModel.restoreRequest.value)
        val pageA = restored.pages[10L] as? ScanPageState.Ready
        val pageB = restored.pages[11L] as? ScanPageState.Ready
        assertNotNull(pageA)
        assertNotNull(pageB)
        val readyA = requireNotNull(pageA)
        val readyB = requireNotNull(pageB)
        assertEquals(10L, readyA.spec.imageId)
        assertEquals(11L, readyB.spec.imageId)
        assertEquals(shared, readyA.spec.uri.toString())
        assertEquals(shared, readyB.spec.uri.toString())
    }

    @Test
    fun aRestoredReorderedListIsRejectedAndKeepsTheCurrentOrder() {
        val sharedA = "content://scanner/test/a"
        val sharedB = "content://scanner/test/b"
        val storage = storedSession(
            PersistedScanPage(1L, sharedA, null),
            PersistedScanPage(2L, sharedB, null)
        )
        val viewModel = createViewModel(storage)
        awaitRequest(viewModel)

        val reordered = listOf(
            SelectedImage(10L, Uri.parse(sharedB)),
            SelectedImage(11L, Uri.parse(sharedA))
        )
        val state = SelectedImagesState(initialImages = reordered, isRestored = true)
        val result = resolve(viewModel, state)

        assertTrue(result.handled)
        assertTrue(result.rejected)
        assertEquals(reordered, state.images)
        assertTrue(viewModel.state.value.pages.isEmpty())
        assertEquals(ScannerRestoreState.Ready, viewModel.state.value.restore)
    }

    @Test
    fun aRestoredUriMismatchIsRejected() {
        val storage = storedSession(
            PersistedScanPage(1L, "content://scanner/test/a", null)
        )
        val viewModel = createViewModel(storage)
        awaitRequest(viewModel)

        val state = SelectedImagesState(
            initialImages = listOf(SelectedImage(10L, Uri.parse("content://scanner/test/x"))),
            isRestored = true
        )
        val result = resolve(viewModel, state)

        assertTrue(result.handled)
        assertTrue(result.rejected)
        assertEquals(1, state.images.size)
        assertTrue(viewModel.state.value.pages.isEmpty())
    }

    @Test
    fun rejectingTwiceIsIdempotentAndDoesNotInstallPages() {
        val processor = FakeScanPageProcessor()
        val storage = storedSession(
            PersistedScanPage(1L, "content://scanner/test/old", null)
        )
        val viewModel = newScannerViewModel(processor = processor, storage = storage)
            .also { viewModels += it }
        awaitRequest(viewModel)

        val state = SelectedImagesState(initialImages = emptyList(), isRestored = true)
        val first = resolve(viewModel, state)
        val second = resolve(viewModel, state)

        assertTrue(first.rejected)
        assertFalse(second.handled)
        assertTrue(viewModel.state.value.pages.isEmpty())
        assertTrue("A rejected session must never be scanned", processor.scanCalls.isEmpty())
    }

    @Test
    fun rejectAfterConfirmationIsANoOp() {
        val storage = storedSession(
            PersistedScanPage(1L, "content://scanner/test/a", null)
        )
        val viewModel = createViewModel(storage)
        awaitRequest(viewModel)

        val state = SelectedImagesState()
        val result = resolve(viewModel, state)
        assertFalse(result.rejected)
        val confirmedOrder = viewModel.state.value.pageOrder
        assertTrue(confirmedOrder.isNotEmpty())

        onMain { viewModel.rejectRestore() }

        assertEquals(confirmedOrder, viewModel.state.value.pageOrder)
        assertEquals(1, viewModel.state.value.pages.size)
        assertNull(viewModel.restoreRequest.value)
    }

    @Test
    fun rejectWithoutAPendingRequestChangesNothing() {
        val viewModel = createViewModel(FakeScanSessionStorage())
        viewModel.awaitRestoreReady()
        val before = viewModel.state.value

        onMain { viewModel.rejectRestore() }

        assertEquals(before.restore, viewModel.state.value.restore)
        assertEquals(before.pageOrder, viewModel.state.value.pageOrder)
        assertEquals(before.pages, viewModel.state.value.pages)
        assertNull(viewModel.restoreRequest.value)
    }

    @Test
    fun clearingTheRealListToEmptyPreventsRestoringTheOldSession() {
        val shared = "content://scanner/test/shared"
        val storage = FakeScanSessionStorage().apply {
            text = sessionOf(
                testSpec(1L, Uri.parse(shared)),
                testSpec(2L, Uri.parse(shared))
            ).encode().text
        }
        val viewModel = createViewModel(storage)
        awaitRequest(viewModel)

        val state = SelectedImagesState()
        assertFalse(resolve(viewModel, state).rejected)

        // Remove through the real state, then synchronize exactly like MainScreen
        // does through the single bind channel.
        onMain { state.removeByIds(state.images.map { it.id }.toSet()) }
        assertTrue(state.images.isEmpty())
        onMain { viewModel.bindImages(state.images.toList()) }
        assertTrue(viewModel.state.value.pages.isEmpty())

        runBlocking { viewModel.flushNow() }
        awaitTrue { storage.text == null }

        val second = createViewModel(storage)
        second.awaitRestoreReady()
        assertNull(second.restoreRequest.value)
        assertTrue(second.state.value.pages.isEmpty())
    }

    @Test
    fun clearingTheLastPageImmediatelyClearsPersistedSession() {
        val shared = "content://scanner/test/shared"
        val storage = FakeScanSessionStorage().apply {
            text = sessionOf(testSpec(1L, Uri.parse(shared))).encode().text
        }
        val handle = SavedStateHandle()
        val (viewModel, state) = seedNonEmptySession(storage, handle)
        assertNotNull(handle.get<String>(ScannerViewModel.SAVED_SESSION_KEY))

        onMain {
            state.removeByIds(state.images.map { it.id }.toSet())
            viewModel.bindImages(state.images.toList())
        }

        // The debounce is 400 ms. The non-empty -> empty bind must start the
        // clear immediately, so the clear signal has to arrive well before the
        // debounce could fire. This is a bounded await, not a fixed sleep.
        val cleared = runBlocking {
            withTimeoutOrNull(350L) { storage.firstClearCompleted.await() }
        }
        assertNotNull(
            "The empty session was not cleared before the debounce window",
            cleared
        )
        // firstClearCompleted signals the storage call; wait for the flush state
        // update before asserting the SavedStateHandle cleanup.
        viewModel.awaitState { !it.persistence.dirty }
        assertNull(storage.text)
        assertNull(handle.get<String>(ScannerViewModel.SAVED_SESSION_KEY))

        // A repeated empty bind must stay idempotent and must not schedule a
        // second destructive operation.
        onMain { viewModel.bindImages(emptyList()) }
        assertTrue(viewModel.state.value.pages.isEmpty())
        assertNull(storage.text)
    }

    @Test
    fun deletedAllPagesCannotBeRestoredByANewViewModel() {
        val storage = FakeScanSessionStorage().apply {
            text = sessionOf(
                testSpec(1L, Uri.parse("content://scanner/test/old"))
            ).encode().text
        }
        val (viewModel, state) = seedNonEmptySession(storage)

        onMain {
            state.removeByIds(state.images.map { it.id }.toSet())
            viewModel.bindImages(state.images.toList())
        }
        runBlocking { withTimeout(5_000L) { storage.firstClearCompleted.await() } }
        assertNull(storage.text)

        val second = newScannerViewModel(
            processor = FakeScanPageProcessor(),
            storage = storage
        ).also { viewModels += it }
        second.awaitRestoreReady()
        assertNull(second.restoreRequest.value)

        val fresh = SelectedImagesState()
        val result = resolve(second, fresh)
        assertFalse(result.handled)
        assertTrue(fresh.images.isEmpty())
        assertTrue(second.state.value.pages.isEmpty())
    }

    @Test
    fun initialEmptyBindingDoesNotClearPendingRestoreSession() {
        val storage = storedSession(
            PersistedScanPage(1L, "content://scanner/test/old", null)
        )
        val viewModel = createViewModel(storage)
        awaitRequest(viewModel)
        assertEquals(ScannerRestoreState.Loading, viewModel.state.value.restore)

        val state = SelectedImagesState()
        onMain { viewModel.bindImages(state.images.toList()) }

        assertNotNull(storage.text)
        assertNotNull(viewModel.restoreRequest.value)
        assertEquals(ScannerRestoreState.Loading, viewModel.state.value.restore)

        // The pending handshake must still be able to seed the session.
        val result = resolve(viewModel, state)
        assertTrue(result.handled)
        assertFalse(result.rejected)
        assertEquals(1, state.images.size)
    }

    @Test
    fun failedImmediateClearRetainsPersistenceFailure() {
        val storage = FakeScanSessionStorage().apply {
            text = sessionOf(
                testSpec(1L, Uri.parse("content://scanner/test/old"))
            ).encode().text
            failClears = true
        }
        val handle = SavedStateHandle()
        val (viewModel, state) = seedNonEmptySession(storage, handle)

        onMain {
            state.removeByIds(state.images.map { it.id }.toSet())
            viewModel.bindImages(state.images.toList())
        }

        runBlocking { withTimeout(5_000L) { storage.firstClearCompleted.await() } }
        viewModel.awaitState {
            it.persistence.lastFailure == ScanPersistenceFailure.StorageWriteFailed
        }
        val persistence = viewModel.state.value.persistence
        assertTrue(persistence.dirty)
        assertEquals(ScanPersistenceFailure.StorageWriteFailed, persistence.lastFailure)
        assertNotNull(
            "A failed clear must not pretend the old session is gone",
            storage.text
        )
        assertNotNull(handle.get<String>(ScannerViewModel.SAVED_SESSION_KEY))
    }

    @Test
    fun latePreviousFlushCannotResurrectSessionAfterClear() {
        val storage = FakeScanSessionStorage().apply {
            text = sessionOf(
                testSpec(1L, Uri.parse("content://scanner/test/old"))
            ).encode().text
        }
        val (viewModel, state) = seedNonEmptySession(storage)

        // Dirty the session through the normal debounced path. The extra page
        // makes the persisted snapshot non-empty without deleting the seeded one.
        val extra = SelectedImage(99L, Uri.parse("content://scanner/test/extra"))
        onMain { viewModel.bindImages(state.images + extra) }
        assertTrue(viewModel.state.value.persistence.dirty)

        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        storage.writeEntered = entered
        storage.writeGate = gate
        val oldFlush = viewModel.viewModelScope.async(Dispatchers.Default) {
            viewModel.flushNow()
        }
        try {
            runBlocking { withTimeout(5_000L) { entered.await() } }

            // The immediate clear must win even if an earlier write holds the mutex.
            onMain {
                state.removeByIds(state.images.map { it.id }.toSet())
                viewModel.bindImages(state.images.toList())
            }
        } finally {
            gate.complete(Unit)
        }
        runBlocking { withTimeout(5_000L) { storage.firstClearCompleted.await() } }
        runBlocking { withTimeout(5_000L) { oldFlush.await() } }
        assertNull(storage.text)
    }

    @Test
    fun aConfirmedMediumSpecSurvivesTheRestore() {
        val shared = "content://scanner/test/confirmed"
        val storage = FakeScanSessionStorage().apply {
            text = sessionOf(
                testSpec(
                    imageId = 1L,
                    uri = Uri.parse(shared),
                    confidence = DetectionConfidence.MEDIUM,
                    quadOrigin = QuadOrigin.AUTO,
                    reviewConfirmed = true
                )
            ).encode().text
        }
        val viewModel = createViewModel(storage)
        awaitRequest(viewModel)

        val state = SelectedImagesState()
        val result = resolve(viewModel, state)

        assertTrue(result.handled)
        assertFalse(result.rejected)
        val id = state.images.single().id
        val page = viewModel.state.value.pages[id] as? ScanPageState.Ready
        assertNotNull(page)
        val ready = requireNotNull(page)
        assertTrue(ready.spec.reviewConfirmed)
        assertEquals(ReviewState.CONFIRMED, ready.review)
        assertEquals(ExportBlock.None, viewModel.state.value.exportBlock)
    }

    @Test
    fun theSeededSessionUsesTheRealListIds() {
        val storage = storedSession(
            PersistedScanPage(1L, "content://scanner/test/a", null)
        )
        val viewModel = createViewModel(storage)
        awaitRequest(viewModel)

        val state = SelectedImagesState()
        resolve(viewModel, state)
        val newId = state.images.single().id
        assertEquals(listOf(newId), viewModel.state.value.pageOrder)
        assertTrue(viewModel.state.value.pages[newId] is ScanPageState.Unscanned)
        assertTrue(newId > 0L)
    }

    @Test
    fun realSaverPreservesDeletionButAllowsPendingColdStart() {
        val tester = StateRestorationTester(composeRule)
        lateinit var state: SelectedImagesState
        tester.setContent {
            val current = rememberSelectedImagesState()
            SideEffect { state = current }
        }
        tester.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle {
            assertFalse(state.isRestored)
            state.addAll(listOf(Uri.parse("content://scanner/test/deleted")))
            state.removeById(state.images.single().id)
        }
        repeat(2) {
            tester.emulateSavedInstanceStateRestore()
            composeRule.runOnIdle {
                assertTrue(state.isRestored)
                assertTrue(state.images.isEmpty())
            }
        }
        val vm = createViewModel(storedSession(
            PersistedScanPage(1L, "content://scanner/test/deleted", null)
        ))
        awaitRequest(vm)
        assertTrue(resolve(vm, state).rejected)
        assertTrue(state.images.isEmpty())
    }

    @Test
    fun theRealSaverRestoreIsMatchedByTheHandshake() {
        val uriA = "content://scanner/test/a"
        val uriB = "content://scanner/test/b"
        val storage = FakeScanSessionStorage().apply {
            text = sessionOf(
                testSpec(7L, Uri.parse(uriA)),
                testSpec(8L, Uri.parse(uriB))
            ).encode().text
        }
        val viewModel = createViewModel(storage)
        awaitRequest(viewModel)

        // Exercise the real SelectedImagesState saver instead of synthesizing
        // its output: add through addAll, then let rememberSaveable save and
        // restore the composition exactly like a configuration change.
        val restorationTester = StateRestorationTester(composeRule)
        var liveState: SelectedImagesState? = null
        restorationTester.setContent {
            val state = rememberSelectedImagesState()
            SideEffect { liveState = state }
        }
        composeRule.waitForIdle()
        val beforeRestore = requireNotNull(liveState)
        onMain {
            beforeRestore.addAll(listOf(Uri.parse(uriA), Uri.parse(uriB)))
        }
        composeRule.waitForIdle()

        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()

        val restored = requireNotNull(liveState)
        assertTrue("The Saver must mark the list as restored", restored.isRestored)
        assertEquals(listOf(uriA, uriB), restored.images.map { it.uri.toString() })

        val result = resolve(viewModel, restored)

        assertTrue(result.handled)
        assertFalse(result.rejected)
        assertEquals(restored.images.map { it.id }, viewModel.state.value.pageOrder)
        assertTrue(viewModel.state.value.pages.values.all { it is ScanPageState.Ready })
        val firstPage = viewModel.state.value.pages[restored.images[0].id]
        val secondPage = viewModel.state.value.pages[restored.images[1].id]
        assertEquals(restored.images[0].id, (firstPage as ScanPageState.Ready).spec.imageId)
        assertEquals(restored.images[1].id, (secondPage as ScanPageState.Ready).spec.imageId)
    }
}
