package com.eidric.imagetopdf.pdf

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class PdfStreamCopyTest {

    @Test
    fun zeroLengthReadFailsWithoutSpinning() {
        val broken = object : InputStream() {
            override fun read(): Int = error("Unexpected single-byte read")
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        val failure = org.junit.Assert.assertThrows(StreamCopyException::class.java) {
            PdfStreamCopy.copy(broken, ByteArrayOutputStream())
        }
        assertEquals(0L, failure.bytesWritten)
    }

    @Test
    fun copyTransfersEveryByteAndFlushesTheOutput() {
        val payload = ByteArray(PdfStreamCopy.BUFFER_SIZE * 2 + 17) { (it % 251).toByte() }
        val output = RecordingOutputStream()

        val written = PdfStreamCopy.copy(ByteArrayInputStream(payload), output)

        assertEquals(payload.size.toLong(), written)
        assertArrayEquals(payload, output.bytes.toByteArray())
        assertEquals("The copy must flush before reporting success", 1, output.flushes)
    }

    @Test
    fun emptyInputWritesNothing() {
        val output = RecordingOutputStream()

        val written = PdfStreamCopy.copy(ByteArrayInputStream(ByteArray(0)), output)

        assertEquals(0L, written)
        assertEquals(0, output.bytes.size())
        assertEquals(1, output.flushes)
    }

    @Test
    fun writeFailureReportsBytesThatReachedTheOutput() {
        val payload = ByteArray(PdfStreamCopy.BUFFER_SIZE + 100) { 0x2A }
        val output = FailingOutputStream(failAfter = PdfStreamCopy.BUFFER_SIZE.toLong())

        try {
            PdfStreamCopy.copy(ByteArrayInputStream(payload), output)
            fail("The copy must fail")
        } catch (e: StreamCopyException) {
            assertEquals(PdfStreamCopy.BUFFER_SIZE.toLong(), e.bytesWritten)
            assertTrue(e.cause is IOException)
        }
    }

    @Test
    fun readFailureIsReportedAsCopyFailure() {
        val payload = ByteArray(PdfStreamCopy.BUFFER_SIZE * 2) { 0x11 }
        val input = FailingInputStream(payload, failAfter = PdfStreamCopy.BUFFER_SIZE)

        try {
            PdfStreamCopy.copy(input, RecordingOutputStream())
            fail("The copy must fail")
        } catch (e: StreamCopyException) {
            assertEquals(PdfStreamCopy.BUFFER_SIZE.toLong(), e.bytesWritten)
        }
    }

    private class RecordingOutputStream : OutputStream() {
        val bytes = ByteArrayOutputStream()
        var flushes = 0

        override fun write(b: Int) {
            bytes.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            bytes.write(b, off, len)
        }

        override fun flush() {
            flushes++
        }
    }

    private class FailingOutputStream(private val failAfter: Long) : OutputStream() {
        private var accepted = 0L

        override fun write(b: Int) {
            throw IOException("Unexpected single-byte write")
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (accepted + len > failAfter) {
                throw IOException("No space left on device")
            }
            accepted += len
        }
    }

    private class FailingInputStream(
        private val data: ByteArray,
        private val failAfter: Int
    ) : InputStream() {
        private var position = 0

        override fun read(): Int {
            if (position >= failAfter) throw IOException("Read failure")
            return data[position++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= failAfter) throw IOException("Read failure")
            val count = minOf(len, failAfter - position)
            System.arraycopy(data, position, b, off, count)
            position += count
            return count
        }
    }
}
