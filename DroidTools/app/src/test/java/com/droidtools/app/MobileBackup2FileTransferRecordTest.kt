package com.droidtools.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileBackup2FileTransferRecordTest {
    private fun header(length: Int, code: Int): ByteArray =
        ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
            .putInt(length).put(code.toByte()).array()

    private fun record(code: Int, payload: ByteArray): ByteArray =
        header(payload.size + 1, code) + payload

    @Test
    fun decodesFileDataHeader() {
        val decoded = MobileBackup2FileTransferRecord.decodeHeader(header(513, 0x0c))
        assertEquals(MobileBackup2FileTransferRecord.Code.FILE_DATA, decoded.code)
        assertEquals(512, decoded.payloadLength)
    }

    @Test
    fun decodesSuccessAndErrorRecords() {
        assertEquals(MobileBackup2FileTransferRecord.Code.SUCCESS,
            MobileBackup2FileTransferRecord.decodeHeader(header(1, 0x00)).code)
        assertEquals(MobileBackup2FileTransferRecord.Code.LOCAL_ERROR,
            MobileBackup2FileTransferRecord.decodeHeader(header(7, 0x06)).code)
        assertEquals(MobileBackup2FileTransferRecord.Code.REMOTE_ERROR,
            MobileBackup2FileTransferRecord.decodeHeader(header(9, 0x0b)).code)
    }

    @Test
    fun detectsOnlyFourByteZeroTerminator() {
        assertTrue(MobileBackup2FileTransferRecord.isZeroLengthTerminator(ByteArray(4)))
        assertFalse(MobileBackup2FileTransferRecord.isZeroLengthTerminator(
            ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(1).array()))
    }

    @Test
    fun decodesCompleteFileDataRecordAndCopiesPayload() {
        val payload = byteArrayOf(1, 2, 3, 4)
        val encoded = record(0x0c, payload)
        val decoded = MobileBackup2FileTransferRecord.decodeRecord(encoded)
        assertEquals(MobileBackup2FileTransferRecord.Code.FILE_DATA, decoded.header?.code)
        assertEquals(4, decoded.header?.payloadLength)
        assertArrayEquals(payload, decoded.payload)
        encoded[5] = 99
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun decodesSuccessAndZeroLengthTerminatorRecords() {
        val success = MobileBackup2FileTransferRecord.decodeRecord(record(0x00, ByteArray(0)))
        assertEquals(MobileBackup2FileTransferRecord.Code.SUCCESS, success.header?.code)
        assertFalse(success.isTerminator)
        val terminator = MobileBackup2FileTransferRecord.decodeRecord(ByteArray(4))
        assertTrue(terminator.isTerminator)
        assertEquals(0, terminator.payload.size)
    }

    @Test
    fun rejectsTruncatedAndTrailingRecordBytes() {
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferRecord.decodeRecord(ByteArray(4) { 1 })
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferRecord.decodeRecord(record(0x0c, byteArrayOf(1, 2)).copyOf(6))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferRecord.decodeRecord(record(0x00, ByteArray(0)) + byteArrayOf(1))
        }
    }

    @Test
    fun rejectsMalformedHeadersAndUnknownCodes() {
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferRecord.decodeHeader(ByteArray(4))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferRecord.decodeHeader(header(0, 0x00))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferRecord.decodeHeader(header(1, 0x7f))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferRecord.decodeHeader(header(1024 * 1024 + 2, 0x0c))
        }
    }

    @Test
    fun rejectsEmptyFileDataAndWrongTerminatorLength() {
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferRecord.decodeHeader(header(1, 0x0c))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferRecord.isZeroLengthTerminator(ByteArray(5))
        }
    }
}
