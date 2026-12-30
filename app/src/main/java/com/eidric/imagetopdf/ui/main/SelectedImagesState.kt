package com.eidric.imagetopdf.ui.main

import androidx.core.net.toUri
import com.eidric.imagetopdf.scanner.processing.ScanPageSpecCodec
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot

internal const val MAX_SELECTED_PAGES = ScanPageSpecCodec.MAX_PAGES

/**
 * A single picked image.
 *
 * [id] is stable for the lifetime of the entry (including append, delete and
 * rotation restore) and is only used as the Compose list key / state handle.
 * It is not an identity of the underlying file: the same [Uri] may be added
 * several times as different entries.
 */
internal data class SelectedImage(
    val id: Long,
    val uri: Uri
)

/**
 * Holds the images the user has picked so far.
 *
 * Picker results append in order. Reordering and deletion identify individual
 * entries by id, including repeated picks of the same URI.
 *
 * [isRestored] is true when the state was rebuilt from saved state (configuration
 * change or process death). The UI validates those URIs again before showing them.
 */
@Stable
internal class SelectedImagesState(
    initialImages: List<SelectedImage> = emptyList(),
    val isRestored: Boolean = false
) {

    private val _images = mutableStateListOf<SelectedImage>().apply {
        addAll(initialImages)
    }
    private var nextId: Long = (initialImages.maxOfOrNull { it.id } ?: 0L) + 1L

    // listSaver treats an empty list as absent. Preserve a deliberate deletion,
    // but let a never-populated screen finish a pending disk restore on rotation.
    fun saveEntries(): List<String> =
        if (_images.isEmpty() && (isRestored || nextId > 1L)) listOf("empty")
        else _images.map { "${it.id}:${it.uri}" }

    val images: List<SelectedImage>
        get() = _images

    /**
     * Appends [newUris] in the given order. The same URI may be added more than
     * once; every entry receives its own stable id.
     */
    fun addAll(newUris: List<Uri>) {
        if (newUris.isEmpty()) return
        _images.addAll(newUris.map { SelectedImage(nextId++, it) })
    }

    /**
     * Apply both limits at mutation time, after asynchronous MIME checks.
     * Restore uses addAll directly so older selections remain intact.
     */
    fun appendPicked(uris: List<Uri>): List<Uri> {
        val remaining = (MAX_SELECTED_PAGES - images.size).coerceAtLeast(0)
        return uris.take(minOf(MAX_IMAGES_PER_PICK, remaining)).also(::addAll)
    }

    /**
     * Move to the destination's original page number. Observers (in particular
     * scanner sync) must never see a transient deletion of the moved page.
     */
    fun moveToPage(id: Long, destinationId: Long) {
        if (id == destinationId) return
        Snapshot.withMutableSnapshot {
            val from = _images.indexOfFirst { it.id == id }
            val to = _images.indexOfFirst { it.id == destinationId }
            if (from >= 0 && to >= 0) {
                _images.add(to, _images.removeAt(from))
            }
        }
    }

    /** @return the removed entry, or null when [id] is no longer in the list. */
    fun removeById(id: Long): SelectedImage? {
        val index = _images.indexOfFirst { it.id == id }
        if (index < 0) return null
        return _images.removeAt(index)
    }

    /** Removes all entries whose id is in [ids] and returns the removed entries. */
    fun removeByIds(ids: Set<Long>): List<SelectedImage> {
        if (ids.isEmpty()) return emptyList()
        val removed = _images.filter { it.id in ids }
        if (removed.isNotEmpty()) {
            _images.removeAll(removed.toSet())
        }
        return removed
    }

    /** Whether the list still contains an entry pointing at [uri]. */
    fun hasUri(uri: Uri): Boolean = _images.any { it.uri == uri }
}

/**
 * Saved-state entry format: "<id>:<uri>".
 *
 * The id is written first and only contains digits, so splitting on the first
 * ':' is safe even though content URIs contain their own colons.
 */
private val SelectedImagesStateSaver = listSaver<SelectedImagesState, String>(
    save = { state -> state.saveEntries() },
    restore = { savedEntries ->
        val images = savedEntries.mapNotNull { entry ->
            val separator = entry.indexOf(':')
            if (separator <= 0) return@mapNotNull null
            val id = entry.substring(0, separator).toLongOrNull() ?: return@mapNotNull null
            SelectedImage(id, entry.substring(separator + 1).toUri())
        }
        SelectedImagesState(initialImages = images, isRestored = true)
    }
)

@Composable
internal fun rememberSelectedImagesState(): SelectedImagesState =
    rememberSaveable(saver = SelectedImagesStateSaver) { SelectedImagesState() }
