package com.eidric.imagetopdf.pdf

/** Why a generated PDF could not be copied to the user-selected destination. */
internal enum class PdfSaveFailure {
    /** The staging PDF disappeared before the copy started. */
    TEMP_FILE_MISSING,

    /** The provider returned no output stream or refused write access. */
    DESTINATION_UNAVAILABLE,

    /** The provider failed while the bytes were being written. */
    COPY_FAILED,

    /** The provider or the file system ran out of space. */
    STORAGE_FULL,

    /** The process ran out of memory while copying. */
    OUT_OF_MEMORY
}

/** Result of [PdfDestinationWriter.write]. */
internal sealed interface PdfSaveResult {

    data object Success : PdfSaveResult

    /**
     * @property bytesWritten bytes that reached the destination before the
     * failure. A non-zero value means an incomplete target document may exist.
     * @property outputOpened whether the destination stream was obtained. Only
     * then may the caller consider cleaning the target document.
     */
    data class Failure(
        val failure: PdfSaveFailure,
        val bytesWritten: Long,
        val outputOpened: Boolean,
        val cause: Throwable? = null
    ) : PdfSaveResult
}
