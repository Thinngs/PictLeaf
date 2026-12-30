package com.eidric.imagetopdf.ui.scanner

import com.eidric.imagetopdf.scanner.persistence.PersistedScanPage
import com.eidric.imagetopdf.scanner.persistence.PersistedScanSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests of the pure restore decision matrix.
 *
 * The matrix is deliberately free of Android types: `PersistedScanPage.uri` is
 * a String, so every branch of the handshake can be verified on the JVM.
 */
class ScannerRestorePlanTest {

    private fun page(imageId: Long, uri: String): PersistedScanPage =
        PersistedScanPage(imageId = imageId, uri = uri, spec = null)

    private fun session(vararg pages: PersistedScanPage): PersistedScanSession =
        PersistedScanSession(pages = pages.toList())

    @Test
    fun aFreshEmptyListSeedsTheSession() {
        val decision = decideScannerRestore(
            currentImageIds = emptyList(),
            currentUris = emptyList(),
            isRestored = false,
            session = session(page(1L, "content://test/a"), page(2L, "content://test/b"))
        )
        assertEquals(ScannerRestoreDecision.Seed, decision)
    }

    @Test
    fun aFreshNonEmptyListRejectsTheOldSession() {
        val decision = decideScannerRestore(
            currentImageIds = listOf(10L),
            currentUris = listOf("content://test/a"),
            isRestored = false,
            session = session(page(1L, "content://test/old"))
        )
        assertEquals(ScannerRestoreDecision.Reject, decision)
    }

    @Test
    fun aRestoredEmptyListRejectsInsteadOfSeedingAgain() {
        val decision = decideScannerRestore(
            currentImageIds = emptyList(),
            currentUris = emptyList(),
            isRestored = true,
            session = session(page(1L, "content://test/a"))
        )
        assertEquals(ScannerRestoreDecision.Reject, decision)
    }

    @Test
    fun aRestoredMatchingListConfirmsAOneToOneMapping() {
        val decision = decideScannerRestore(
            currentImageIds = listOf(10L, 11L),
            currentUris = listOf("content://test/a", "content://test/b"),
            isRestored = true,
            session = session(
                page(1L, "content://test/a"),
                page(2L, "content://test/b")
            )
        )
        assertTrue(decision is ScannerRestoreDecision.Confirm)
        assertEquals(
            mapOf(1L to 10L, 2L to 11L),
            (decision as ScannerRestoreDecision.Confirm).idRemap
        )
    }

    @Test
    fun aUriMismatchRejectsTheSession() {
        val decision = decideScannerRestore(
            currentImageIds = listOf(10L, 11L),
            currentUris = listOf("content://test/a", "content://test/changed"),
            isRestored = true,
            session = session(
                page(1L, "content://test/a"),
                page(2L, "content://test/b")
            )
        )
        assertEquals(ScannerRestoreDecision.Reject, decision)
    }

    @Test
    fun aReorderedListRejectsTheSessionEvenWhenTheUrisAreTheSameSet() {
        val decision = decideScannerRestore(
            currentImageIds = listOf(10L, 11L),
            currentUris = listOf("content://test/b", "content://test/a"),
            isRestored = true,
            session = session(
                page(1L, "content://test/a"),
                page(2L, "content://test/b")
            )
        )
        assertEquals(ScannerRestoreDecision.Reject, decision)
    }

    @Test
    fun duplicateUrisKeepIndependentPositionalIds() {
        val shared = "content://test/shared"
        val decision = decideScannerRestore(
            currentImageIds = listOf(10L, 11L),
            currentUris = listOf(shared, shared),
            isRestored = true,
            session = session(page(1L, shared), page(2L, shared))
        )
        assertTrue(decision is ScannerRestoreDecision.Confirm)
        assertEquals(
            mapOf(1L to 10L, 2L to 11L),
            (decision as ScannerRestoreDecision.Confirm).idRemap
        )
    }

    @Test
    fun aSizeMismatchIsRejected() {
        val decision = decideScannerRestore(
            currentImageIds = listOf(10L),
            currentUris = listOf("content://test/a"),
            isRestored = true,
            session = session(
                page(1L, "content://test/a"),
                page(2L, "content://test/b")
            )
        )
        assertEquals(ScannerRestoreDecision.Reject, decision)
    }

    @Test
    fun anEmptySessionIsNeverSeeded() {
        val decision = decideScannerRestore(
            currentImageIds = emptyList(),
            currentUris = emptyList(),
            isRestored = false,
            session = PersistedScanSession()
        )
        assertEquals(ScannerRestoreDecision.Reject, decision)
    }

    @Test
    fun aDuplicatePersistedIdIsNotMapped() {
        assertNull(
            matchPersistedPageIds(
                pages = listOf(page(1L, "content://test/a"), page(1L, "content://test/b")),
                imageIds = listOf(10L, 11L),
                uris = listOf("content://test/a", "content://test/b")
            )
        )
    }

    @Test
    fun aDuplicateLiveIdIsNotMapped() {
        assertNull(
            matchPersistedPageIds(
                pages = listOf(page(1L, "content://test/a"), page(2L, "content://test/b")),
                imageIds = listOf(10L, 10L),
                uris = listOf("content://test/a", "content://test/b")
            )
        )
    }

    @Test
    fun anInvalidIdIsNotMapped() {
        assertNull(
            matchPersistedPageIds(
                pages = listOf(page(0L, "content://test/a")),
                imageIds = listOf(10L),
                uris = listOf("content://test/a")
            )
        )
        assertNull(
            matchPersistedPageIds(
                pages = listOf(page(1L, "content://test/a")),
                imageIds = listOf(-1L),
                uris = listOf("content://test/a")
            )
        )
    }

    @Test
    fun aSeededAppendMapsTheNewIdsInOrder() {
        assertEquals(
            mapOf(7L to 21L, 8L to 22L),
            seededPageIdRemap(
                pages = listOf(page(7L, "content://test/a"), page(8L, "content://test/b")),
                seededIds = listOf(21L, 22L),
                seededUris = listOf("content://test/a", "content://test/b")
            )
        )
        assertNull(
            seededPageIdRemap(
                pages = listOf(page(7L, "content://test/a")),
                seededIds = listOf(21L),
                seededUris = listOf("content://test/b")
            )
        )
    }

    @Test
    fun grantsAreOnlyReleasedForAReadyEmptyList() {
        assertTrue(shouldReleaseUnreferencedGrants(ScannerRestoreState.Ready, listIsEmpty = true))
        assertFalse(
            shouldReleaseUnreferencedGrants(
                ScannerRestoreState.Loading,
                listIsEmpty = true
            )
        )
        assertFalse(
            shouldReleaseUnreferencedGrants(
                ScannerRestoreState.Ready,
                listIsEmpty = false
            )
        )
    }
}
