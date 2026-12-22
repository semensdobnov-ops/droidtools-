package com.droidtools.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileBackup2FileTransferSessionTest {
    private fun record(
        code: MobileBackup2FileTransferRecord.Code,
        payload: ByteArray = ByteArray(0)
    ) = MobileBackup2FileTransferRecord.Record(
        MobileBackup2FileTransferRecord.Header(code, payload.size),
        payload
    )

    private fun terminator() = MobileBackup2FileTransferRecord.Record(null, ByteArray(0))

    @Test
    fun streamsFileDataAndCompletesOnSuccess() {
        val session = MobileBackup2FileTransferSession()
        val first = session.accept(record(MobileBackup2FileTransferRecord.Code.FILE_DATA, byteArrayOf(1, 2)))
        val second = session.accept(record(MobileBackup2FileTransferRecord.Code.FILE_DATA, byteArrayOf(3)))
        val done = session.accept(record(MobileBackup2FileTransferRecord.Code.SUCCESS))

        assertEquals(MobileBackup2FileTransferSession.EventType.FILE_DATA, first.type)
        assertArrayEquals(byteArrayOf(1, 2), first.payload)
        assertEquals(2L, first.fileBytes)
        assertEquals(3L, second.fileBytes)
        assertEquals(MobileBackup2FileTransferSession.EventType.FILE_COMPLETED, done.type)
        assertEquals(3L, done.fileBytes)
        assertEquals(1L, session.completedFileCount())
    }

    @Test
    fun remoteErrorAfterFileDataIsNormalFileEndMarker() {
        val session = MobileBackup2FileTransferSession()
        session.accept(record(MobileBackup2FileTransferRecord.Code.FILE_DATA, byteArrayOf(8, 9)))
        val markerPayload = "end".toByteArray()
        val result = session.accept(record(MobileBackup2FileTransferRecord.Code.REMOTE_ERROR, markerPayload))

        assertEquals(MobileBackup2FileTransferSession.EventType.FILE_COMPLETED, result.type)
        assertArrayEquals(markerPayload, result.payload)
        assertEquals(2L, result.fileBytes)
        assertEquals(1L, session.completedFileCount())
    }

    @Test
    fun remoteErrorWithoutPriorFileDataIsAnError() {
        val session = MobileBackup2FileTransferSession()
        val message = "device rejected file".toByteArray()
        val result = session.accept(record(MobileBackup2FileTransferRecord.Code.REMOTE_ERROR, message))

        assertEquals(MobileBackup2FileTransferSession.EventType.FILE_ERROR, result.type)
        assertArrayEquals(message, result.payload)
        assertEquals(0L, session.completedFileCount())
    }

    @Test
    fun localErrorIsReportedAndNextFileCanProceed() {
        val session = MobileBackup2FileTransferSession()
        val message = "local read failure".toByteArray()
        val error = session.accept(record(MobileBackup2FileTransferRecord.Code.LOCAL_ERROR, message))
        val success = session.accept(record(MobileBackup2FileTransferRecord.Code.SUCCESS))

        assertEquals(MobileBackup2FileTransferSession.EventType.FILE_ERROR, error.type)
        assertArrayEquals(message, error.payload)
        assertEquals(MobileBackup2FileTransferSession.EventType.FILE_COMPLETED, success.type)
        assertEquals(1L, session.completedFileCount())
    }

    @Test
    fun successMarkerCompletesAnEmptyFile() {
        val session = MobileBackup2FileTransferSession()
        val result = session.accept(record(MobileBackup2FileTransferRecord.Code.SUCCESS))
        assertEquals(MobileBackup2FileTransferSession.EventType.FILE_COMPLETED, result.type)
        assertEquals(0L, result.fileBytes)
        assertEquals(1L, session.completedFileCount())
    }

    @Test
    fun zeroTerminatorCompletesStreamAndPreventsFurtherRecords() {
        val session = MobileBackup2FileTransferSession()
        val result = session.accept(terminator())
        assertEquals(MobileBackup2FileTransferSession.EventType.STREAM_COMPLETED, result.type)
        assertTrue(session.isTerminated())
        assertThrows(IllegalStateException::class.java) {
            session.accept(record(MobileBackup2FileTransferRecord.Code.SUCCESS))
        }
    }

    @Test
    fun sessionCanProcessMultipleFilesInSequence() {
        val session = MobileBackup2FileTransferSession()
        session.accept(record(MobileBackup2FileTransferRecord.Code.FILE_DATA, byteArrayOf(1)))
        session.accept(record(MobileBackup2FileTransferRecord.Code.REMOTE_ERROR))
        session.accept(record(MobileBackup2FileTransferRecord.Code.FILE_DATA, byteArrayOf(2, 3)))
        session.accept(record(MobileBackup2FileTransferRecord.Code.SUCCESS))

        assertEquals(2L, session.completedFileCount())
        assertFalse(session.isTerminated())
    }
}
