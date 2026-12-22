package com.droidtools.app

/**
 * Interprets already-decoded MobileBackup2 file-transfer records.
 *
 * The tracker mirrors the protocol's per-file markers: CODE_SUCCESS closes a
 * file; CODE_REMOTE_ERROR after one or more CODE_FILE_DATA records is also the
 * normal end marker for that file. A remote-error record without preceding
 * file data is an actual remote error. This class performs no I/O and writes
 * no files.
 */
internal class MobileBackup2FileTransferSession {
    enum class EventType {
        FILE_DATA,
        FILE_COMPLETED,
        FILE_ERROR,
        STREAM_COMPLETED
    }

    data class Event(
        val type: EventType,
        val payload: ByteArray = ByteArray(0),
        val fileBytes: Long = 0
    )

    private var previousCode: MobileBackup2FileTransferRecord.Code? = null
    private var currentFileBytes = 0L
    private var currentFileHasData = false
    private var terminated = false
    private var completedFiles = 0L

    @Synchronized
    fun accept(record: MobileBackup2FileTransferRecord.Record): Event {
        check(!terminated) { "MobileBackup2 file-transfer session is terminated" }

        if (record.isTerminator) {
            terminated = true
            return Event(EventType.STREAM_COMPLETED)
        }

        val code = requireNotNull(record.header).code
        return when (code) {
            MobileBackup2FileTransferRecord.Code.FILE_DATA -> {
                currentFileBytes = Math.addExact(currentFileBytes, record.payload.size.toLong())
                currentFileHasData = true
                previousCode = code
                Event(EventType.FILE_DATA, record.payload.copyOf(), currentFileBytes)
            }

            MobileBackup2FileTransferRecord.Code.SUCCESS -> {
                val bytes = finishCurrentFile()
                previousCode = code
                Event(EventType.FILE_COMPLETED, fileBytes = bytes)
            }

            MobileBackup2FileTransferRecord.Code.LOCAL_ERROR -> {
                val payload = record.payload.copyOf()
                resetCurrentFile()
                previousCode = code
                Event(EventType.FILE_ERROR, payload = payload)
            }

            MobileBackup2FileTransferRecord.Code.REMOTE_ERROR -> {
                val isNormalEndMarker = previousCode == MobileBackup2FileTransferRecord.Code.FILE_DATA
                val payload = record.payload.copyOf()
                previousCode = code
                if (isNormalEndMarker) {
                    val bytes = finishCurrentFile()
                    Event(EventType.FILE_COMPLETED, payload = payload, fileBytes = bytes)
                } else {
                    resetCurrentFile()
                    Event(EventType.FILE_ERROR, payload = payload)
                }
            }
        }
    }

    fun isTerminated(): Boolean = terminated

    fun completedFileCount(): Long = completedFiles

    private fun finishCurrentFile(): Long {
        val bytes = currentFileBytes
        completedFiles = Math.addExact(completedFiles, 1L)
        resetCurrentFile()
        return bytes
    }

    private fun resetCurrentFile() {
        currentFileBytes = 0L
        currentFileHasData = false
    }
}
