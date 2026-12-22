package com.droidtools.app

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileBackup2FileTransferStreamReaderTest {
    private fun record(code: Int, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(5 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(payload.size + 1).put(code.toByte()).put(payload).array()

    private fun fragmented(bytes: ByteArray): InputStream = object : InputStream() {
        private val delegate = ByteArrayInputStream(bytes)
        override fun read(): Int = delegate.read()
        override fun read(target: ByteArray, offset: Int, length: Int): Int =
            delegate.read(target, offset, minOf(length, 2))
    }

    @Test
    fun readsRecordAcrossPartialReads() {
        val payload = byteArrayOf(4, 5, 6, 7, 8)
        val reader = MobileBackup2FileTransferStreamReader(fragmented(record(0x0c, payload)))
        val decoded = reader.readNext()
        assertEquals(MobileBackup2FileTransferRecord.Code.FILE_DATA, decoded.header?.code)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun readsSuccessAndZeroLengthTerminator() {
        val stream = record(0x00, ByteArray(0)) + ByteArray(4)
        val reader = MobileBackup2FileTransferStreamReader(ByteArrayInputStream(stream))
        val success = reader.readNext()
        assertEquals(MobileBackup2FileTransferRecord.Code.SUCCESS, success.header?.code)
        val terminator = reader.readNext()
        assertTrue(terminator.isTerminator)
        assertTrue(reader.isTerminated())
        assertThrows(IllegalStateException::class.java) { reader.readNext() }
    }

    @Test
    fun rejectsCleanEofBeforeTerminator() {
        val reader = MobileBackup2FileTransferStreamReader(ByteArrayInputStream(ByteArray(0)))
        assertThrows(EOFException::class.java) { reader.readNext() }
    }

    @Test
    fun rejectsTruncatedLengthCodeAndPayload() {
        assertThrows(EOFException::class.java) {
            MobileBackup2FileTransferStreamReader(ByteArrayInputStream(byteArrayOf(0, 0))).readNext()
        }
        assertThrows(EOFException::class.java) {
            MobileBackup2FileTransferStreamReader(ByteArrayInputStream(byteArrayOf(0, 0, 0, 1))).readNext()
        }
        assertThrows(EOFException::class.java) {
            MobileBackup2FileTransferStreamReader(ByteArrayInputStream(record(0x0c, byteArrayOf(1, 2)).copyOf(6))).readNext()
        }
    }

    @Test
    fun rejectsOversizedRecordBeforeAllocatingPayload() {
        val oversized = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
            .putInt(MobileBackup2FileTransferRecord.MAX_FILE_CHUNK_BYTES + 2).array()
        val reader = MobileBackup2FileTransferStreamReader(ByteArrayInputStream(oversized))
        assertThrows(IllegalArgumentException::class.java) { reader.readNext() }
    }

    @Test
    fun doesNotCloseCallerOwnedStream() {
        var closed = false
        val input = object : ByteArrayInputStream(ByteArray(4)) {
            override fun close() { closed = true }
        }
        val reader = MobileBackup2FileTransferStreamReader(input)
        assertTrue(reader.readNext().isTerminator)
        assertFalse(closed)
    }
}
