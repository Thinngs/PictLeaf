package com.eidric.imagetopdf.pdf

import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Owns the app-private staging area for generated PDFs.
 *
 * Every export is written to a unique file below `cacheDir/exports`. The app is
 * the only producer and consumer of those files, so they are always safe to
 * delete once the current export has finished with them.
 *
 * Cleanup is deliberately narrow: it only removes direct children of the
 * exports directory whose names match the app's own staging scheme. It never
 * recurses into `cacheDir`, never follows a symlink out of the exports
 * directory, and never touches unrelated files the user may have cached.
 */
internal object PdfExportCache {

    /** Name of the staging directory directly below the app cache directory. */
    const val EXPORTS_DIRECTORY_NAME = PdfStagingNames.EXPORTS_DIRECTORY_NAME

    /** Prefix of a unique PDF path reserved for one export. */
    const val EXPORT_FILE_PREFIX = PdfStagingNames.EXPORT_FILE_PREFIX

    /** Suffix of a unique PDF path reserved for one export. */
    const val EXPORT_FILE_SUFFIX = PdfStagingNames.EXPORT_FILE_SUFFIX

    /**
     * Prefix of the temporary file [PdfExporter] creates next to its target
     * (`pdf-<target name>-`), so leftovers from a killed process are
     * recognisable after a restart.
     */
    private const val EXPORTER_TEMP_PREFIX = "pdf-$EXPORT_FILE_PREFIX"

    private const val MAX_CREATE_ATTEMPTS = 5

    /**
     * Process-wide guard for [cleanupStaleExportsOnce]. Every ViewModel shares
     * this instance, so only the first one performs the startup cleanup and a
     * later ViewModel can never delete the staging file of a running export.
     */
    private val processCleanup = OneShotExportCleanup()

    /** The exports directory for [cacheDir]; it is not created by this call. */
    fun exportsDirectory(cacheDir: File): File =
        File(cacheDir.absoluteFile, EXPORTS_DIRECTORY_NAME)

    /**
     * Creates the exports directory when necessary and reserves a new, unique
     * empty PDF path. The file is created immediately (`createNewFile`) so two
     * concurrent callers can never choose the same name.
     *
     * [PdfExporter] replaces this empty file only after it has written the
     * complete PDF, so a failed or cancelled export is removed by the caller
     * without ever exposing a partial document.
     *
     * @throws IOException when the directory or a unique file cannot be created.
     * @throws SecurityException when the app cache directory is not accessible.
     */
    fun newExportFile(cacheDir: File): File {
        val directory = exportsDirectory(cacheDir)
        ensureDirectory(directory, cacheDir)

        repeat(MAX_CREATE_ATTEMPTS) {
            val candidate = File(
                directory,
                "$EXPORT_FILE_PREFIX${UUID.randomUUID()}$EXPORT_FILE_SUFFIX"
            )
            if (candidate.createNewFile()) {
                return candidate
            }
        }
        throw IOException("Unable to reserve a unique PDF export file.")
    }

    /**
     * Deletes staging files left behind by a process that was killed before it
     * could run its cleanup.
     *
     * Only direct regular-file children of `cacheDir/exports` whose names match
     * [isOwnedExportFile] are removed. This function never deletes directories
     * and never recurses into `cacheDir`.
     */
    fun cleanupStaleExports(cacheDir: File) {
        val directory = exportsDirectory(cacheDir)
        if (!directory.isDirectory) return
        if (!isDirectChildOf(directory, cacheDir)) return

        val files = directory.listFiles() ?: return
        for (file in files) {
            if (!file.isFile) continue
            if (!isOwnedExportFile(file.name)) continue
            if (!isDirectChildOf(file, directory)) continue
            file.delete()
        }
    }

    /**
     * Runs [cleanupStaleExports] at most once per process.
     *
     * A stale file from an earlier process and the staging file of the current
     * export have the same name pattern and live in the same directory, so a
     * second cleanup cannot distinguish them. Running it only once per process
     * is therefore the only safe way to keep a newly created ViewModel from
     * deleting a file another ViewModel is still exporting into.
     *
     * @return true when this call actually ran the cleanup.
     */
    fun cleanupStaleExportsOnce(cacheDir: File): Boolean =
        processCleanup.cleanupOnce(cacheDir)

    /**
     * Whether [name] is a file name produced by this app's PDF staging flow.
     * Both the reserved output name and the exporter's own `.part` file are
     * recognised.
     */
    internal fun isOwnedExportFile(name: String): Boolean {
        val isStagedPdf =
            name.startsWith(EXPORT_FILE_PREFIX) && name.endsWith(EXPORT_FILE_SUFFIX)
        val isExporterTemporary =
            name.startsWith(EXPORTER_TEMP_PREFIX) &&
                name.endsWith(PdfStagingNames.EXPORTER_TEMP_SUFFIX)
        return isStagedPdf || isExporterTemporary
    }

    private fun ensureDirectory(directory: File, cacheDir: File) {
        if (directory.isDirectory) {
            if (!isDirectChildOf(directory, cacheDir)) {
                throw IOException("The PDF export directory is outside the cache directory.")
            }
            return
        }

        if (!directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Unable to create the PDF export directory.")
        }
        if (!isDirectChildOf(directory, cacheDir)) {
            throw IOException("The PDF export directory is outside the cache directory.")
        }
    }

    /**
     * Resolves symbolic links and requires [child] to be an immediate child of
     * [parent]. This keeps cleanup from following a link out of the app cache.
     */
    private fun isDirectChildOf(child: File, parent: File): Boolean = try {
        val canonicalParent = parent.canonicalFile
        val canonicalChild = child.canonicalFile
        canonicalChild.parentFile == canonicalParent
    } catch (e: IOException) {
        false
    } catch (e: SecurityException) {
        false
    }
}

/**
 * Runs a cleanup action at most once for the lifetime of this instance.
 *
 * [cleanup] is injectable so the failure/retry behaviour can be verified on a
 * plain JVM. Production code always uses [PdfExportCache.cleanupStaleExports]
 * through the process-wide instance in [PdfExportCache].
 */
internal class OneShotExportCleanup(
    private val cleanup: (File) -> Unit = { cacheDir ->
        PdfExportCache.cleanupStaleExports(cacheDir)
    }
) {

    private var completed = false

    /**
     * @return true only for the caller that actually ran [cleanup]; false when
     *   another caller claimed it first.
     * @throws whatever [cleanup] throws. The claim is released before the throw,
     *   so a failed attempt does not leave the process permanently marked as
     *   "already cleaned" while the stale files are still present. A caller
     *   cancelled before it starts never claims the cleanup at all.
     */
    @Synchronized
    fun cleanupOnce(cacheDir: File): Boolean {
        // Other exporters must wait for directory enumeration to finish before
        // reserving a name. A claim alone would expose their files to cleanup.
        if (completed) return false
        cleanup(cacheDir)
        completed = true
        return true
    }
}
