package com.eidric.imagetopdf.pdf

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Writes an already generated private PDF to a `content://` URI chosen through
 * the Storage Access Framework.
 *
 * The copy is streamed through [PdfStreamCopy]; the whole document is never
 * held in memory. Success is reported only after the output stream has been
 * closed without an error, because providers commonly flush buffered data while
 * closing.
 *
 * SAF providers have no general atomic-rename operation, so a failed copy can
 * leave a partial document. This class never deletes the target on its own: the
 * caller decides whether the URI is a document it has just created and calls
 * [deleteDocument] only then.
 */
internal object PdfDestinationWriter {

    private const val TAG = "PdfDestinationWriter"

    fun write(context: Context, source: File, destination: Uri): PdfSaveResult {
        if (!source.isFile) {
            return PdfSaveResult.Failure(
                failure = PdfSaveFailure.TEMP_FILE_MISSING,
                bytesWritten = 0,
                outputOpened = false
            )
        }

        val input = try {
            BufferedInputStream(
                FileInputStream(source),
                PdfStreamCopy.BUFFER_SIZE
            )
        } catch (e: SecurityException) {
            return PdfSaveResult.Failure(
                PdfSaveFailure.TEMP_FILE_MISSING, 0, outputOpened = false, cause = e
            )
        } catch (e: IOException) {
            return PdfSaveResult.Failure(
                PdfSaveFailure.TEMP_FILE_MISSING, 0, outputOpened = false, cause = e
            )
        } catch (e: OutOfMemoryError) {
            return PdfSaveResult.Failure(
                PdfSaveFailure.OUT_OF_MEMORY, 0, outputOpened = false, cause = e
            )
        }

        return try {
            writeToDestination(context, input, destination)
        } finally {
            try {
                input.close()
            } catch (e: IOException) {
                // The copy result is already determined; a failing close of the
                // private source stream must not replace it.
                Log.w(TAG, "Unable to close the staging PDF input.")
            }
        }
    }

    private fun writeToDestination(
        context: Context,
        input: InputStream,
        destination: Uri
    ): PdfSaveResult {
        val output = try {
            context.contentResolver.openOutputStream(destination)
        } catch (e: SecurityException) {
            return PdfSaveResult.Failure(
                PdfSaveFailure.DESTINATION_UNAVAILABLE, 0, outputOpened = false, cause = e
            )
        } catch (e: IllegalArgumentException) {
            return PdfSaveResult.Failure(
                PdfSaveFailure.DESTINATION_UNAVAILABLE, 0, outputOpened = false, cause = e
            )
        } catch (e: IOException) {
            return PdfSaveResult.Failure(
                PdfSaveFailure.DESTINATION_UNAVAILABLE, 0, outputOpened = false, cause = e
            )
        } catch (e: OutOfMemoryError) {
            return PdfSaveResult.Failure(
                PdfSaveFailure.OUT_OF_MEMORY, 0, outputOpened = false, cause = e
            )
        } catch (e: Exception) {
            return PdfSaveResult.Failure(
                PdfSaveFailure.DESTINATION_UNAVAILABLE, 0, outputOpened = false, cause = e
            )
        } ?: return PdfSaveResult.Failure(
            PdfSaveFailure.DESTINATION_UNAVAILABLE, 0, outputOpened = false
        )

        var written = 0L
        try {
            output.use { outputStream ->
                written = PdfStreamCopy.copy(input, outputStream)
            }
            return PdfSaveResult.Success
        } catch (e: StreamCopyException) {
            val cause = e.cause
            return PdfSaveResult.Failure(
                failure = if (cause != null && cause.indicatesStorageFull()) {
                    PdfSaveFailure.STORAGE_FULL
                } else {
                    PdfSaveFailure.COPY_FAILED
                },
                bytesWritten = e.bytesWritten,
                outputOpened = true,
                cause = cause
            )
        } catch (e: IOException) {
            // Includes a failure while closing the output stream after the copy
            // loop has already transferred every byte.
            return PdfSaveResult.Failure(
                failure = if (e.indicatesStorageFull()) {
                    PdfSaveFailure.STORAGE_FULL
                } else {
                    PdfSaveFailure.COPY_FAILED
                },
                bytesWritten = written,
                outputOpened = true,
                cause = e
            )
        } catch (e: SecurityException) {
            return PdfSaveResult.Failure(
                PdfSaveFailure.COPY_FAILED, written, outputOpened = true, cause = e
            )
        } catch (e: OutOfMemoryError) {
            return PdfSaveResult.Failure(
                PdfSaveFailure.OUT_OF_MEMORY, written, outputOpened = true, cause = e
            )
        } catch (e: Exception) {
            return PdfSaveResult.Failure(
                PdfSaveFailure.COPY_FAILED, written, outputOpened = true, cause = e
            )
        }
    }

    /**
     * Best-effort deletion of a destination document that this app has just
     * created and failed to fill. Only `content://` URIs are handled; a missing
     * or non-content target is never deleted.
     *
     * @return true when the provider reported that a document was removed.
     */
    fun deleteDocument(context: Context, uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        return try {
            context.contentResolver.delete(uri, null, null) > 0
        } catch (e: Exception) {
            Log.w(TAG, "Unable to delete the newly created destination document.")
            false
        }
    }
}
