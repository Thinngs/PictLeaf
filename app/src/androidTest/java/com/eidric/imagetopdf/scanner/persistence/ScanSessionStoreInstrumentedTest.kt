package com.eidric.imagetopdf.scanner.persistence

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.eidric.imagetopdf.ui.scanner.FakeScanSessionStorage
import com.eidric.imagetopdf.ui.scanner.persistedPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device tests for [ScanSessionStore].
 *
 * The store is exercised through its real private-preferences implementation
 * (normal/corrupt/limit cases) and through a fake storage (write failures and
 * serialization). The ViewModel-level dirty flag is covered by
 * `ScannerViewModelInstrumentedTest`; here the evidence is that a failed write
 * leaves the previous session readable and unchanged.
 */
@RunWith(AndroidJUnit4::class)
class ScanSessionStoreInstrumentedTest {

    private lateinit var context: Context
    private lateinit var preferencesName: String
    private lateinit var store: ScanSessionStore

    @Before
    fun setUp() {
        context = androidx.test.platform.app.InstrumentationRegistry
            .getInstrumentation()
            .targetContext
        preferencesName = "scan_session_test_${System.nanoTime()}"
        store = ScanSessionStore(
            SharedPreferencesScanSessionStorage(
                context = context,
                preferencesName = preferencesName
            )
        )
    }

    @After
    fun tearDown() {
        context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun session(vararg imageIds: Long): PersistedScanSession =
        PersistedScanSession(pages = imageIds.map { persistedPage(it) })

    // ------------------------------------------------------------------
    // Real preferences
    // ------------------------------------------------------------------

    @Test
    fun aSessionRoundTripsThroughPreferences() = runBlocking {
        val original = session(1L, 2L, 3L)

        val result = store.save(original)
        assertTrue("The write must succeed: $result", result is ScanSessionWriteResult.Written)

        val loaded = store.load()
        assertNotNull(loaded)
        assertEquals(original, loaded)
        assertEquals(listOf(1L, 2L, 3L), requireNotNull(loaded).pages.map { it.imageId })
    }

    @Test
    fun missingDataReadsAsNull() = runBlocking {
        assertNull(store.load())
    }

    @Test
    fun corruptPreferencesAreHandledSafely() = runBlocking {
        context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
            .edit()
            .putString(SharedPreferencesScanSessionStorage.SESSION_KEY, "not a session at all")
            .commit()

        assertNull("Corrupt data must never crash the scanner", store.load())
    }

    @Test
    fun anEmptySessionRoundTripsAndCanBeCleared() = runBlocking {
        val empty = PersistedScanSession()

        val saved = store.save(empty)
        assertTrue(saved is ScanSessionWriteResult.Written)

        val loaded = store.load()
        assertNotNull(loaded)
        assertTrue(requireNotNull(loaded).isEmpty)

        assertTrue(store.clear())
        assertNull(store.load())
    }

    @Test
    fun anOverLimitSessionIsTrimmedAndReported() = runBlocking {
        val total = PersistedScanSession.MAX_PERSISTED_PAGES + 10
        val oversized = PersistedScanSession(
            pages = (1..total).map { persistedPage(it.toLong()) }
        )

        val result = store.save(oversized)
        assertTrue(result is ScanSessionWriteResult.Written)
        val written = result as ScanSessionWriteResult.Written
        assertEquals(10, written.omittedImageIds.size)
        assertTrue(written.omittedImageIds.isNotEmpty())

        val loaded = requireNotNull(store.load())
        assertEquals(PersistedScanSession.MAX_PERSISTED_PAGES, loaded.pages.size)
    }

    @Test
    fun multipleWritesLeaveTheLastSession() = runBlocking {
        assertTrue(store.save(session(1L)) is ScanSessionWriteResult.Written)
        assertTrue(store.save(session(2L, 3L)) is ScanSessionWriteResult.Written)

        val loaded = requireNotNull(store.load())
        assertEquals(listOf(2L, 3L), loaded.pages.map { it.imageId })
    }

    // ------------------------------------------------------------------
    // Fake storage: failures and serialization
    // ------------------------------------------------------------------

    @Test
    fun aFailedWriteIsReported() = runBlocking {
        val storage = FakeScanSessionStorage().apply { failWrites = true }
        val failingStore = ScanSessionStore(storage)

        val result = failingStore.save(session(1L))

        assertTrue(result is ScanSessionWriteResult.Failed)
        assertNull(failingStore.load())
    }

    @Test
    fun aFailedWriteKeepsThePreviousSessionReadable() = runBlocking {
        val storage = FakeScanSessionStorage()
        val fakeStore = ScanSessionStore(storage)
        val first = session(1L)
        assertTrue(fakeStore.save(first) is ScanSessionWriteResult.Written)

        storage.failWrites = true
        assertTrue(fakeStore.save(session(2L)) is ScanSessionWriteResult.Failed)

        assertEquals(first, fakeStore.load())
    }

    @Test
    fun aReadFailureIsHandledAsNoSession() = runBlocking {
        val storage = FakeScanSessionStorage().apply { failReads = true }
        val failingStore = ScanSessionStore(storage)

        assertNull(failingStore.load())
    }

    @Test
    fun aFailedClearLeavesTheSessionInPlace() = runBlocking {
        val storage = FakeScanSessionStorage()
        val fakeStore = ScanSessionStore(storage)
        assertTrue(fakeStore.save(session(1L)) is ScanSessionWriteResult.Written)

        storage.failClears = true
        assertFalse(fakeStore.clear())

        assertNotNull(fakeStore.load())
    }

    @Test
    fun concurrentWritesAreSerializedAndLeaveAValidSession() = runBlocking {
        val storage = FakeScanSessionStorage()
        val fakeStore = ScanSessionStore(storage)
        val expected = session(1L, 2L, 3L)

        val results = (1..8).map {
            async(Dispatchers.Default) { fakeStore.save(expected) }
        }.awaitAll()

        assertTrue(results.all { it is ScanSessionWriteResult.Written })
        val loaded = fakeStore.load()
        assertEquals(expected, loaded)
        assertTrue(storage.writeCount >= 1)
    }
}
