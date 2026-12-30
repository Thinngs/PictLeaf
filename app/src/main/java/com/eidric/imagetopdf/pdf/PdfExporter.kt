package com.eidric.imagetopdf.pdf

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.max

/**
 * Result of a successful export.
 *
 * @property outputFile absolute file that was written.
 * @property pageCount number of pages, equal to the number of input URIs.
 */
data class PdfExportResult(
    val outputFile: File,
    val pageCount: Int
)

/**
 * Creates a PDF from an ordered list of image URIs: one image per page, in
 * input order, with the page size following the corrected image aspect ratio.
 *
 * Exports are serialized inside this object. Each call owns its PDF document,
 * a private PDFBox scratch directory under `cacheDir`, and a unique temporary
 * output file next to the requested output file. The temporary file is moved to
 * [PdfExporter.export]'s `outputFile` only after the whole PDF has been saved,
 * so a failed export never deletes or truncates an existing output file.
 *
 * All decoding, transformation, JPEG encoding and PDF writing happens on
 * [Dispatchers.IO]. The caller is responsible for choosing the output file,
 * normally a temporary file in the app's private cache directory.
 *
 * @throws PdfExportException if the list is empty, an image cannot be processed,
 * scratch storage cannot be created, or the PDF cannot be written.
 */
object PdfExporter {

    private const val TAG = "PdfExporter"

    /** Suffix of the temporary PDF written before the final commit. */
    internal const val TEMP_FILE_SUFFIX = PdfStagingNames.EXPORTER_TEMP_SUFFIX

    /**
     * Serializes exports. This keeps two concurrent calls from racing on the
     * same output path and also avoids overlapping PDFBox work. It is a single
     * lock on purpose: an app exports one document at a time.
     */
    private val exportMutex = Mutex()

    /**
     * Exports [imageUris] into [outputFile] as a standard PDF.
     *
     * The same URI may appear several times; every occurrence becomes its own
     * page. The output file's parent directory is created when it does not
     * exist. The output is first written to a unique temporary file and only
     * replaces [outputFile] after a successful save. A failure leaves an
     * existing [outputFile] untouched and removes the temporary file.
     */
    suspend fun export(
        context: Context,
        imageUris: List<Uri>,
        outputFile: File,
        options: PdfExportOptions = PdfExportOptions()
    ): PdfExportResult = exportPages(
        context = context,
        pages = imageUris.map { PdfPageSource.FromUri(it) },
        outputFile = outputFile,
        options = options
    )

    /**
     * Exports [pages] into [outputFile] using the same PDF pipeline as
     * [export].
     *
     * This entry point is for callers that already own a page rendering step,
     * such as the scanner. It does not acquire [exportMutex] itself: both
     * public entry points delegate to [exportLocked], which is the single lock
     * acquisition point. Calling [export] or [exportPages] from inside a page
     * renderer would therefore be a re-entrant lock attempt and is not allowed.
     */
    internal suspend fun exportPages(
        context: Context,
        pages: List<PdfPageSource>,
        outputFile: File,
        options: PdfExportOptions = PdfExportOptions()
    ): PdfExportResult = exportLocked(
        context = context,
        pages = pages,
        outputFile = outputFile,
        options = options
    )

    /**
     * The only place that acquires [exportMutex].
     *
     * `org.jetbrains.kotlinx.coroutines.sync.Mutex` is not re-entrant, so no
     * code reachable from [exportBlocking] may call [export] or [exportPages].
     */
    private suspend fun exportLocked(
        context: Context,
        pages: List<PdfPageSource>,
        outputFile: File,
        options: PdfExportOptions
    ): PdfExportResult = exportMutex.withLock {
        withContext(Dispatchers.IO) {
            exportBlocking(context.applicationContext, pages, outputFile, options)
        }
    }

    private suspend fun exportBlocking(
        context: Context,
        pages: List<PdfPageSource>,
        outputFile: File,
        options: PdfExportOptions
    ): PdfExportResult {
        // Snapshot the input once so a caller mutating its backing list cannot
        // change the page count while the export is running.
        val sources = pages.toList()
        if (sources.isEmpty()) {
            throw PdfExportException.EmptyImageList()
        }

        val targetFile = outputFile.absoluteFile
        ensureParentDirectory(targetFile)
        if (targetFile.isDirectory) {
            throw PdfExportException.OutputFileFailure(targetFile)
        }

        // Must run before PDDocument or any other PDFBox API is used.
        try {
            PdfBoxInitializer.ensureInitialized(context)
        } catch (e: OutOfMemoryError) {
            throw PdfExportException.OutOfMemory(e)
        }

        // PDFBox's main-memory-only default would retain every embedded JPEG
        // until the document is closed. Mixed mode caps the heap part and
        // spills the rest to this private directory.
        val scratchDir = PdfDocumentStorage.newScratchDirectory(context.cacheDir)
        var document: PDDocument? = null
        var temporaryOutput: File? = null
        var committed = false

        try {
            prepareScratchDirectory(scratchDir)

            val doc = try {
                PDDocument(PdfDocumentStorage.memorySetting(scratchDir))
            } catch (e: OutOfMemoryError) {
                throw PdfExportException.OutOfMemory(e)
            }
            document = doc

            val tempFile = createTemporaryOutputFile(targetFile)
            temporaryOutput = tempFile

            val preprocessor = ImagePreprocessor(context, options.maxImageEdgePx)
            sources.forEachIndexed { pageIndex, source ->
                currentCoroutineContext().ensureActive()
                writePage(
                    document = doc,
                    preprocessor = preprocessor,
                    source = source,
                    pageIndex = pageIndex,
                    options = options
                )
            }

            currentCoroutineContext().ensureActive()
            doc.save(tempFile)

            // A cancellation that arrives during the blocking save must not
            // publish the new PDF over the caller's target.
            currentCoroutineContext().ensureActive()
            commitTemporaryOutput(tempFile, targetFile)
            committed = true
            return PdfExportResult(outputFile = targetFile, pageCount = sources.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: PdfExportException) {
            throw e
        } catch (e: IOException) {
            throw PdfExportException.OutputFileFailure(targetFile, e)
        } catch (e: SecurityException) {
            throw PdfExportException.OutputFileFailure(targetFile, e)
        } catch (e: OutOfMemoryError) {
            throw PdfExportException.OutOfMemory(e)
        } finally {
            // Cleanup is best effort and must never replace the exception that
            // is already propagating. The target file is never touched here.
            closeDocumentQuietly(document)
            if (!committed) {
                deleteFileQuietly(temporaryOutput)
            }
            deleteRecursivelyQuietly(scratchDir)
        }
    }

    private fun ensureParentDirectory(targetFile: File) {
        val parent = targetFile.parentFile
            ?: throw PdfExportException.OutputFileFailure(targetFile)
        if (parent.isDirectory) return

        val created = try {
            parent.mkdirs()
        } catch (e: SecurityException) {
            Log.w(TAG, "Unable to create the output directory $parent", e)
            false
        }
        if (!created) {
            throw PdfExportException.OutputFileFailure(targetFile)
        }
    }

    /**
     * Creates and probes the scratch directory. PDFBox silently falls back to
     * main-memory-only if its scratch file cannot be created, so a simple
     * `mkdirs()` is not enough: a temporary probe file proves that PDFBox will
     * be able to create its scratch file there.
     */
    private fun prepareScratchDirectory(scratchDir: File) {
        try {
            if (!scratchDir.isDirectory && !scratchDir.mkdirs()) {
                throw IOException("Unable to create scratch directory: $scratchDir")
            }
            if (!scratchDir.isDirectory) {
                throw IOException("Scratch path is not a directory: $scratchDir")
            }

            // A real write is stronger than File.canWrite(), which can be
            // unreliable under some Android storage configurations.
            val probe = File.createTempFile("probe-", ".tmp", scratchDir)
            if (!probe.delete() && probe.exists()) {
                throw IOException("Unable to delete scratch probe: $probe")
            }
        } catch (e: IOException) {
            throw PdfExportException.ScratchStorageFailure(e)
        } catch (e: SecurityException) {
            throw PdfExportException.ScratchStorageFailure(e)
        }
    }

    private fun createTemporaryOutputFile(targetFile: File): File {
        val parent = targetFile.parentFile
            ?: throw PdfExportException.OutputFileFailure(targetFile)
        return try {
            File.createTempFile("pdf-${targetFile.name}-", TEMP_FILE_SUFFIX, parent)
        } catch (e: IOException) {
            throw PdfExportException.OutputFileFailure(targetFile, e)
        } catch (e: SecurityException) {
            throw PdfExportException.OutputFileFailure(targetFile, e)
        }
    }

    /**
     * Moves the completed temporary PDF into place. The temporary file lives in
     * the same directory as the target, so Android/Linux can atomically replace
     * the target with a complete file. If the platform does not support an
     * atomic move, a same-directory rename is used; a failed rename leaves the
     * old target untouched and the exporter reports an output failure.
     */
    private fun commitTemporaryOutput(tempFile: File, targetFile: File) {
        try {
            Files.move(
                tempFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (e: AtomicMoveNotSupportedException) {
            renameTemporaryOutput(tempFile, targetFile, e)
        } catch (e: UnsupportedOperationException) {
            renameTemporaryOutput(tempFile, targetFile, e)
        } catch (e: IOException) {
            renameTemporaryOutput(tempFile, targetFile, e)
        } catch (e: SecurityException) {
            throw PdfExportException.OutputFileFailure(targetFile, e)
        }
    }

    private fun renameTemporaryOutput(tempFile: File, targetFile: File, cause: Throwable) {
        val renamed = try {
            tempFile.renameTo(targetFile)
        } catch (e: SecurityException) {
            throw PdfExportException.OutputFileFailure(targetFile, e)
        }
        if (!renamed) {
            throw PdfExportException.OutputFileFailure(targetFile, cause)
        }
    }

    private suspend fun writePage(
        document: PDDocument,
        preprocessor: ImagePreprocessor,
        source: PdfPageSource,
        pageIndex: Int,
        options: PdfExportOptions
    ) {
        // obtainBitmap either returns a bitmap owned by this function or
        // throws without a page bitmap. A Prepared renderer that allocates a
        // bitmap and then fails before returning must clean up that bitmap
        // itself; see PdfPageSource.Prepared.
        val bitmap = try {
            obtainBitmap(
                preprocessor = preprocessor,
                source = source,
                maxEdgePx = options.maxImageEdgePx
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: PdfExportException) {
            // A prepared renderer may throw a PageFailed carrying its own page
            // index or URI, or any other PdfExportException. The export loop is
            // the only authority for page identity, so the failure is always
            // re-mapped to the page that is actually being written.
            throw e.asCurrentPageFailure(pageIndex = pageIndex, uri = source.uri)
        } catch (e: ImageProcessingException) {
            throw PdfExportException.PageFailed(
                pageIndex = pageIndex,
                uri = source.uri,
                reason = e.reason,
                detail = e.message ?: "The image could not be processed.",
                cause = e
            )
        } catch (e: OutOfMemoryError) {
            throw PdfExportException.PageFailed(
                pageIndex = pageIndex,
                uri = source.uri,
                reason = PdfExportException.PageFailureReason.OUT_OF_MEMORY,
                detail = "Not enough memory to process the image.",
                cause = e
            )
        } catch (e: Exception) {
            throw PdfExportException.PageFailed(
                pageIndex = pageIndex,
                uri = source.uri,
                reason = PdfExportException.PageFailureReason.DECODE_FAILED,
                detail = "The page image could not be rendered.",
                cause = e
            )
        }

        try {
            // Protecting the gap between obtainBitmap() and the try block is
            // intentionally done inside the try: if cancellation arrives right
            // after rendering, the finally below must still recycle the bitmap.
            currentCoroutineContext().ensureActive()

            if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
                throw PdfExportException.PageFailed(
                    pageIndex = pageIndex,
                    uri = source.uri,
                    reason = PdfExportException.PageFailureReason.DECODE_FAILED,
                    detail = "The page renderer returned an unusable bitmap."
                )
            }

            // The renderer receives maxImageEdgePx, but the exporter cannot
            // rely on it having honoured that limit. Reject an oversized page
            // instead of silently embedding it; no extra scale/copy is done.
            val longEdgePx = max(bitmap.width, bitmap.height)
            if (longEdgePx > options.maxImageEdgePx) {
                throw PdfExportException.PageFailed(
                    pageIndex = pageIndex,
                    uri = source.uri,
                    reason = PdfExportException.PageFailureReason.INVALID_IMAGE_SIZE,
                    detail = "The page image is ${bitmap.width}x${bitmap.height} px, " +
                        "which exceeds the maximum long edge of " +
                        "${options.maxImageEdgePx} px."
                )
            }

            // JPEG cannot store alpha and prepared pages are not composited by
            // the exporter. A bitmap that advertises alpha may contain
            // transparent pixels, so it must not reach the JPEG/PDF encoder.
            // The check deliberately does not mutate the bitmap with
            // setHasAlpha(false): that would hide real transparency instead of
            // rejecting it.
            if (bitmap.hasAlpha()) {
                throw PdfExportException.PageFailed(
                    pageIndex = pageIndex,
                    uri = source.uri,
                    reason = PdfExportException.PageFailureReason.DECODE_FAILED,
                    detail = "The page image has an alpha channel; prepared pages " +
                        "must be fully opaque."
                )
            }

            val pageSize = try {
                PageGeometry.pageSizeFor(
                    imageWidthPx = bitmap.width,
                    imageHeightPx = bitmap.height,
                    referenceDpi = options.referenceDpi
                )
            } catch (e: IllegalArgumentException) {
                throw PdfExportException.PageFailed(
                    pageIndex = pageIndex,
                    uri = source.uri,
                    reason = PdfExportException.PageFailureReason.INVALID_IMAGE_SIZE,
                    detail = e.message ?: "The image size is not valid.",
                    cause = e
                )
            }

            val page = PDPage(PDRectangle(pageSize.widthPoints, pageSize.heightPoints))
            document.addPage(page)

            // JPEGFactory performs the JPEG encoding itself; the bitmap must not
            // be compressed beforehand or the image would be encoded twice.
            val pdfImage = JPEGFactory.createFromImage(
                document,
                bitmap,
                options.jpegQuality
            )

            PDPageContentStream(document, page).use { content ->
                // The image covers the full page: no margin, no crop.
                content.drawImage(
                    pdfImage,
                    0f,
                    0f,
                    pageSize.widthPoints,
                    pageSize.heightPoints
                )
            }
        } catch (e: PdfExportException) {
            throw e
        } catch (e: IOException) {
            throw PdfExportException.PageFailed(
                pageIndex = pageIndex,
                uri = source.uri,
                reason = PdfExportException.PageFailureReason.PDF_WRITE_FAILED,
                detail = "PDFBox failed to write the page.",
                cause = e
            )
        } catch (e: OutOfMemoryError) {
            throw PdfExportException.PageFailed(
                pageIndex = pageIndex,
                uri = source.uri,
                reason = PdfExportException.PageFailureReason.OUT_OF_MEMORY,
                detail = "Not enough memory to encode the page.",
                cause = e
            )
        } catch (e: IllegalArgumentException) {
            throw PdfExportException.PageFailed(
                pageIndex = pageIndex,
                uri = source.uri,
                reason = PdfExportException.PageFailureReason.PDF_WRITE_FAILED,
                detail = "PDFBox rejected the page data.",
                cause = e
            )
        } finally {
            // Every page bitmap, whether decoded by ImagePreprocessor or
            // returned by PdfPageSource.Prepared, is owned here and recycled
            // exactly once on success, failure and cancellation. A bitmap that
            // arrived already recycled (for example from a broken renderer) has
            // already had that single recycle, so it must not be recycled again.
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    /**
     * Re-labels a renderer failure with the page identity owned by the export
     * loop.
     *
     * A [PdfExportException.PageFailed] keeps its reason; [PdfExportException.OutOfMemory]
     * becomes [PdfExportException.PageFailureReason.OUT_OF_MEMORY]; any other
     * [PdfExportException] is treated as an unusable page image. The original
     * exception, including its message, is preserved as the cause.
     */
    private fun PdfExportException.asCurrentPageFailure(
        pageIndex: Int,
        uri: Uri
    ): PdfExportException.PageFailed {
        val reason = when (this) {
            is PdfExportException.PageFailed -> this.reason
            is PdfExportException.OutOfMemory ->
                PdfExportException.PageFailureReason.OUT_OF_MEMORY
            else -> PdfExportException.PageFailureReason.DECODE_FAILED
        }
        return PdfExportException.PageFailed(
            pageIndex = pageIndex,
            uri = uri,
            reason = reason,
            detail = message ?: "The page image could not be rendered.",
            cause = this
        )
    }

    private suspend fun obtainBitmap(
        preprocessor: ImagePreprocessor,
        source: PdfPageSource,
        maxEdgePx: Int
    ): Bitmap = when (source) {
        is PdfPageSource.FromUri -> preprocessor.process(source.uri).bitmap
        is PdfPageSource.Prepared -> source.render(maxEdgePx)
    }

    private fun closeDocumentQuietly(document: PDDocument?) {
        if (document == null) return
        try {
            document.close()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to close the PDF document", e)
        } catch (e: OutOfMemoryError) {
            // Cleanup must not replace the exception that is already leaving
            // the exporter.
            Log.w(TAG, "Out of memory while closing the PDF document", e)
        }
    }

    private fun deleteFileQuietly(file: File?) {
        if (file == null) return
        try {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Unable to delete the temporary PDF: $file")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to delete the temporary PDF: $file", e)
        }
    }

    private fun deleteRecursivelyQuietly(directory: File?) {
        if (directory == null) return
        try {
            if (directory.exists() && !directory.deleteRecursively()) {
                Log.w(TAG, "Unable to delete the PDFBox scratch directory: $directory")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to delete the PDFBox scratch directory: $directory", e)
        }
    }
}

/**
 * Initializes PDFBox-Android once per process. `PDFBoxResourceLoader` loads the
 * font and resource files shipped in the PdfBox-Android AAR and must run before
 * PDFBox is used.
 */
private object PdfBoxInitializer {

    @Volatile
    private var initialized = false

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (!initialized) {
                PDFBoxResourceLoader.init(context)
                initialized = true
            }
        }
    }
}
