package com.droidtools.app

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileBackup2FileTransferProcessorTest {
    private fun record(code: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        ByteBuffer.allocate(5 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(payload.size + 1).put(code.toByte()).put(payload).array()

    private fun stream(vararg records: ByteArray): ByteArray = records.fold(ByteArray(0)) { acc, item ->
        acc + item
    }

    @Test
    fun processesMultipleFilesThroughStreamTerminator() {
        val input = stream(
            record(0x0c, byteArrayOf(1, 2)),
            record(0x0c, byteArrayOf(3)),
            record(0x0b, "end".toByteArray()),
            record(0x0c, byteArrayOf(4, 5)),
            record(0x00),
            ByteArray(4)
        )
        val events = mutableListOf<MobileBackup2FileTransferSession.Event>()
        val summary = MobileBackup2FileTransferProcessor(ByteArrayInputStream(input))
            .processUntilTerminator { events += it }

        assertEquals(5, summary.recordsRead)
        assertEquals(2L, summary.filesCompleted)
        assertEquals(5L, summary.fileDataBytes)
        assertEquals(0, summary.fileErrors)
        assertEquals(
            listOf(
                MobileBackup2FileTransferSession.EventType.FILE_DATA,
                MobileBackup2FileTransferSession.EventType.FILE_DATA,
                MobileBackup2FileTransferSession.EventType.FILE_COMPLETED,
                MobileBackup2FileTransferSession.EventType.FILE_DATA,
                MobileBackup2FileTransferSession.EventType.FILE_COMPLETED,
                MobileBackup2FileTransferSession.EventType.STREAM_COMPLETED
            ),
            events.map { it.type }
        )
    }

    @Test
    fun reportsLocalAndRemoteErrorsSeparately() {
        val input = stream(
            record(0x06, "local".toByteArray()),
            record(0x0b, "remote".toByteArray()),
            ByteArray(4)
        )
        val events = mutableListOf<MobileBackup2FileTransferSession.Event>()
        val summary = MobileBackup2FileTransferProcessor(ByteArrayInputStream(input))
            .processUntilTerminator { events += it }

        assertEquals(2, summary.recordsRead)
        assertEquals(0L, summary.filesCompleted)
        assertEquals(2, summary.fileErrors)
        assertEquals(
            listOf(
                MobileBackup2FileTransferSession.EventType.FILE_ERROR,
                MobileBackup2FileTransferSession.EventType.FILE_ERROR,
                MobileBackup2FileTransferSession.EventType.STREAM_COMPLETED
            ),
            events.map { it.type }
        )
    }

    @Test
    fun rejectsMissingTerminator() {
        val input = stream(record(0x00))
        assertThrows(EOFException::class.java) {
            MobileBackup2FileTransferProcessor(ByteArrayInputStream(input))
                .processUntilTerminator { }
        }
    }

    @Test
    fun enforcesRecordLimitBeforeProcessingExtraRecord() {
        val input = stream(record(0x00), record(0x00), ByteArray(4))
        val seen = mutableListOf<MobileBackup2FileTransferSession.EventType>()
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferProcessor(ByteArrayInputStream(input), maxRecords = 1)
                .processUntilTerminator { seen += it.type }
        }
        assertEquals(listOf(MobileBackup2FileTransferSession.EventType.FILE_COMPLETED), seen)
    }

    @Test
    fun rejectsNonPositiveRecordLimit() {
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2FileTransferProcessor(ByteArrayInputStream(ByteArray(4)), maxRecords = 0)
        }
    }
}
