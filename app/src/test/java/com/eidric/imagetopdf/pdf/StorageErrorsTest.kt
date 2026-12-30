package com.eidric.imagetopdf.pdf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class StorageErrorsTest {

    @Test
    fun detectsTheEnospcErrnoName() {
        assertTrue(IOException("ENOSPC (No space left on device)").indicatesStorageFull())
    }

    @Test
    fun detectsThePlatformDescriptionCaseInsensitively() {
        assertTrue(IOException("No Space Left On Device").indicatesStorageFull())
    }

    @Test
    fun inspectsTheWholeCauseChain() {
        val error = RuntimeException(
            "outer",
            IllegalStateException("middle", IOException("write failed: ENOSPC"))
        )

        assertTrue(error.indicatesStorageFull())
    }

    @Test
    fun ordinaryIoFailureIsNotReportedAsStorageFull() {
        assertFalse(IOException("Permission denied").indicatesStorageFull())
        assertFalse(RuntimeException("no cause").indicatesStorageFull())
    }
}
