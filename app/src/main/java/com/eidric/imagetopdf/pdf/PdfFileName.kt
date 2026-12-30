package com.eidric.imagetopdf.pdf

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Builds the file name suggested to the system document picker.
 *
 * The timestamp uses the device's local time and second resolution, so two
 * exports started in different seconds get different suggested names. The
 * extension is appended exactly once here; the user can still change the whole
 * name in the system picker.
 */
internal object PdfFileName {

    const val EXTENSION = ".pdf"

    private const val PREFIX = "ImageToPDF_"

    private val TIMESTAMP_FORMAT =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)

    /**
     * @param localTime time on the device's local clock.
     * @return for example `ImageToPDF_20261118_130000.pdf`.
     */
    fun defaultName(localTime: LocalDateTime): String =
        "$PREFIX${TIMESTAMP_FORMAT.format(localTime)}$EXTENSION"
}
