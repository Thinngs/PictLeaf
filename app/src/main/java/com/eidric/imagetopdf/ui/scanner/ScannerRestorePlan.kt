package com.eidric.imagetopdf.ui.scanner

import com.eidric.imagetopdf.scanner.persistence.PersistedScanPage
import com.eidric.imagetopdf.scanner.persistence.PersistedScanSession

/**
 * Decision of the UI side of the scanner restore handshake.
 *
 * The session itself is never installed by this decision: it only says what the
 * screen has to do with `SelectedImagesState` before the ViewModel is allowed to
 * install or drop the pending [RestoreRequest].
 *
 * The decision is pure Kotlin on purpose. The complete matrix can therefore be
 * verified by host JVM tests without an Android `Uri` or a real screen.
 */
internal sealed interface ScannerRestoreDecision {

    /**
     * The current list is fresh and empty: append the persisted pages once and
     * confirm the resulting id mapping.
     */
    data object Seed : ScannerRestoreDecision

    /**
     * The current list already contains exactly the persisted pages in the
     * persisted order. [idRemap] maps every persisted imageId onto the id that
     * `SelectedImagesState` already assigned.
     */
    data class Confirm(val idRemap: Map<Long, Long>) : ScannerRestoreDecision

    /**
     * The old session cannot be matched safely. It must be rejected explicitly;
     * `confirmImagesBound(emptyMap())` is *not* equivalent because it would
     * still install the old pages.
     */
    data object Reject : ScannerRestoreDecision
}

/**
 * Computes the restore decision from the authoritative image list and the
 * persisted session.
 *
 * The matrix implemented here is:
 *
 * | current list            | isRestored | result  |
 * |-------------------------|------------|---------|
 * | empty                   | false      | Seed    |
 * | empty                   | true       | Reject  |
 * | non-empty, same order   | true       | Confirm |
 * | non-empty, any mismatch | any        | Reject  |
 * | non-empty               | false      | Reject  |
 *
 * A list that is merely *not restored* is never enough to seed: a fresh picker
 * result can arrive before the handshake runs, and appending the old session to
 * it would merge two unrelated lists.
 */
internal fun decideScannerRestore(
    currentImageIds: List<Long>,
    currentUris: List<String>,
    isRestored: Boolean,
    session: PersistedScanSession
): ScannerRestoreDecision {
    if (currentImageIds.size != currentUris.size) return ScannerRestoreDecision.Reject
    if (session.pages.isEmpty()) return ScannerRestoreDecision.Reject

    if (currentUris.isEmpty()) {
        return if (isRestored) {
            ScannerRestoreDecision.Reject
        } else {
            ScannerRestoreDecision.Seed
        }
    }

    if (!isRestored) return ScannerRestoreDecision.Reject

    val remap = matchPersistedPageIds(
        pages = session.pages,
        imageIds = currentImageIds,
        uris = currentUris
    ) ?: return ScannerRestoreDecision.Reject

    return ScannerRestoreDecision.Confirm(remap)
}

/**
 * Maps persisted pages onto existing image ids by position, verifying the URI
 * sequence at the same time.
 *
 * Requirements checked here:
 *
 * - the entry counts are identical;
 * - the URI sequence is identical, so duplicate URIs keep their position
 *   semantics and a reordered list is rejected;
 * - every persisted id is valid and unique;
 * - every live id is valid and unique;
 * - the mapping is one-to-one.
 *
 * @return the mapping, or `null` when the lists cannot be matched safely.
 */
internal fun matchPersistedPageIds(
    pages: List<PersistedScanPage>,
    imageIds: List<Long>,
    uris: List<String>
): Map<Long, Long>? {
    if (pages.size != imageIds.size || pages.size != uris.size) return null

    val remap = LinkedHashMap<Long, Long>(pages.size)
    val usedIds = HashSet<Long>(pages.size)
    for (index in pages.indices) {
        val page = pages[index]
        val imageId = imageIds[index]
        if (page.imageId <= 0L || imageId <= 0L) return null
        if (!usedIds.add(imageId)) return null
        if (page.uri != uris[index]) return null
        if (remap.put(page.imageId, imageId) != null) return null
    }
    return remap
}

/**
 * Builds the id mapping of a freshly seeded list.
 *
 * The caller records the list size before `addAll`, appends the persisted pages
 * in order and passes exactly the appended entries here. The verification is the
 * same as [matchPersistedPageIds], so a concurrent modification or a broken
 * append is reported instead of installing a wrong page.
 */
internal fun seededPageIdRemap(
    pages: List<PersistedScanPage>,
    seededIds: List<Long>,
    seededUris: List<String>
): Map<Long, Long>? = matchPersistedPageIds(pages, seededIds, seededUris)

/**
 * Whether the screen may release the persistable grants of an otherwise empty
 * list.
 *
 * The restore barrier is the single gate: while it is [ScannerRestoreState.Loading]
 * the empty list may still be about to be seeded, so clearing grants would make
 * the restored session unreadable. Only a [ScannerRestoreState.Ready] empty list
 * is known to be a real, user visible empty selection.
 */
internal fun shouldReleaseUnreferencedGrants(
    restore: ScannerRestoreState,
    listIsEmpty: Boolean
): Boolean = restore == ScannerRestoreState.Ready && listIsEmpty
