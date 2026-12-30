package com.eidric.imagetopdf.pdf

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A copy failure that remembers how many bytes already reached the output. */
internal class StreamCopyException(
    val bytesWritten: Long,
    cause: Throwable
) : IOException(cause)

/**
 * Buffered, streaming copy helper. Kept free of Android types so the copy
 * semantics (complete data, byte counting, flush) can be verified on the JVM.
 */
internal object PdfStreamCopy {

    /** 64 KiB keeps the copy cheap without loading the whole PDF into memory. */
    const val BUFFER_SIZE = 64 * 1024

    /**
     * Copies [input] to [output] using a fixed-size buffer and flushes the
     * output. The streams are not closed here; the caller owns them.
     *
     * @throws StreamCopyException when reading or writing fails. Its
     * [StreamCopyException.bytesWritten] is the count reached before the error.
     */
    fun copy(input: InputStream, output: OutputStream): Long {
        val buffer = ByteArray(BUFFER_SIZE)
        var written = 0L
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) throw IOException("PDF input made no progress")
                output.write(buffer, 0, read)
                written += read
            }
            output.flush()
            return written
        } catch (e: Exception) {
            throw StreamCopyException(written, e)
        }
    }
}
