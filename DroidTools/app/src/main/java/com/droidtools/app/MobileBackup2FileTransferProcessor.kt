package com.droidtools.app

import java.io.InputStream

/**
 * Coordinates the raw MobileBackup2 reader and per-file state tracker.
 *
 * The processor consumes records until the protocol's zero-length stream
 * terminator, forwarding each typed event to the caller. It never closes the
 * caller-owned stream, writes files, or opens a device connection.
 */
internal class MobileBackup2FileTransferProcessor(
    input: InputStream,
    private val maxRecords: Int = DEFAULT_MAX_RECORDS
) {
    data class Summary(
        val recordsRead: Int,
        val filesCompleted: Long,
        val fileDataBytes: Long,
        val fileErrors: Int
    )

    private val reader = MobileBackup2FileTransferStreamReader(input)
    private val session = MobileBackup2FileTransferSession()

    init {
        require(maxRecords > 0) { "Maximum record count must be positive" }
    }

    /**
     * Processes at most [maxRecords] non-terminator records, then requires the
     * stream terminator. The callback runs synchronously on the calling thread.
     */
    fun processUntilTerminator(onEvent: (MobileBackup2FileTransferSession.Event) -> Unit): Summary {
        var recordsRead = 0
        var fileDataBytes = 0L
        var fileErrors = 0

        while (true) {
            val record = reader.readNext()
            if (!record.isTerminator) {
                require(recordsRead < maxRecords) {
                    "MobileBackup2 transfer exceeded the $maxRecords record limit"
                }
                recordsRead++
            }

            val event = session.accept(record)
            when (event.type) {
                MobileBackup2FileTransferSession.EventType.FILE_DATA -> {
                    fileDataBytes = Math.addExact(fileDataBytes, event.payload.size.toLong())
                }
                MobileBackup2FileTransferSession.EventType.FILE_ERROR -> fileErrors++
                MobileBackup2FileTransferSession.EventType.FILE_COMPLETED,
                MobileBackup2FileTransferSession.EventType.STREAM_COMPLETED -> Unit
            }
            onEvent(event)

            if (event.type == MobileBackup2FileTransferSession.EventType.STREAM_COMPLETED) {
                return Summary(
                    recordsRead = recordsRead,
                    filesCompleted = session.completedFileCount(),
                    fileDataBytes = fileDataBytes,
                    fileErrors = fileErrors
                )
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_RECORDS = 100_000
    }
}
