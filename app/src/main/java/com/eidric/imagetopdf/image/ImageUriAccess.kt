package com.eidric.imagetopdf.image

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import java.util.concurrent.Executors

/**
 * URI level helpers for picked images: readability check, persistable read
 * permission and media type detection.
 *
 * Kept as a stateless object on purpose: no database, no cache. Exporters must
 * call [isReadable] again right before actually reading an image for the PDF.
 */
internal object ImageUriAccess {

    // Submit mutations on Main in selection order. Provider IPC may outlive
    // a configuration change, so capture only the application and URI values.
    private val grants = Executors.newSingleThreadExecutor()

    fun persist(context: Context, uris: List<Uri>) {
        val app = context.applicationContext
        val unique = uris.distinct()
        grants.execute { unique.forEach { persistReadPermission(app, it) } }
    }

    fun release(context: Context, uris: List<Uri>) {
        val app = context.applicationContext
        val unique = uris.distinct()
        grants.execute { unique.forEach { releaseReadPermission(app, it) } }
    }

    fun releaseAll(context: Context) {
        val app = context.applicationContext
        grants.execute { releaseAllPersistableReadPermissions(app) }
    }

    private const val TAG = "ImageUriAccess"

    /**
     * Lightweight readability check: opens and immediately closes an asset file
     * descriptor without reading any content.
     *
     * This performs IPC/provider work, so callers must invoke it off the main
     * thread.
     */
    fun isReadable(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
    } catch (e: Exception) {
        Log.w(TAG, "URI is not readable: ${e.javaClass.simpleName}")
        false
    }

    /**
     * Best-effort upgrade of the temporary read grant to a persistable one.
     *
     * Not every provider supports this (the Photo Picker on some Android
     * versions throws SecurityException), so failures are ignored. The
     * temporary grant remains valid for the current process in any case.
     */
    private fun persistReadPermission(context: Context, uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: Exception) {
            // Expected for providers without persistable grants; the image is
            // still readable for this session.
            Log.d(TAG, "Persistable read permission is not supported")
        }
    }

    /**
     * Releases a persistable read grant. Safe to call when no grant is held:
     * the system then throws SecurityException, which is ignored.
     */
    private fun releaseReadPermission(context: Context, uri: Uri) {
        try {
            context.contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: Exception) {
            // Nothing persisted for this URI (or already released).
        }
    }

    /**
     * Drops every persistable read grant held by this app.
     *
     * Used when the app starts without any restorable image list: grants left
     * behind by a previous session can no longer be referenced and would
     * otherwise accumulate until the system quota is reached.
     */
    private fun releaseAllPersistableReadPermissions(context: Context) {
        val grants = try {
            context.contentResolver.persistedUriPermissions
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read persistable URI permissions", e)
            return
        }
        grants.filter { it.isReadPermission }.forEach { releaseReadPermission(context, it.uri) }
    }

    /**
     * Returns whether [uri] should be treated as an image.
     *
     * A provider that does not report a MIME type is *not* rejected: several
     * providers return null while the file is a perfectly valid image. Only an
     * explicit non-image MIME type is filtered out.
     */
    fun isImageType(context: Context, uri: Uri): Boolean {
        val mimeType = try {
            context.contentResolver.getType(uri)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to query MIME type: ${e.javaClass.simpleName}")
            null
        }
        // A missing/blank MIME type is treated as unknown, not as "not an
        // image": some providers do not implement getType() but still return
        // valid images. Only an explicit non-image type is filtered out.
        return mimeType.isNullOrBlank() || mimeType.startsWith("image/", ignoreCase = true)
    }
}
