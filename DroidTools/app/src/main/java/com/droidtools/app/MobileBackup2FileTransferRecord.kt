package com.droidtools.app

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Offline parser for MobileBackup2 raw file-transfer records.
 * It only validates/decodes already-buffered bytes; it performs no I/O.
 */
internal object MobileBackup2FileTransferRecord {
    const val HEADER_BYTES = 5
    const val TERMINATOR_BYTES = 4
    const val MAX_FILE_CHUNK_BYTES = 1024 * 1024

    enum class Code(val wireValue: Int) {
        SUCCESS(0x00),
        LOCAL_ERROR(0x06),
        REMOTE_ERROR(0x0b),
        FILE_DATA(0x0c);

        companion object {
            fun fromWireValue(value: Int): Code? = values().firstOrNull { it.wireValue == value }
        }
    }

    data class Header(val code: Code, val payloadLength: Int)

    /** Complete record. A null header denotes the four-byte zero terminator. */
    data class Record(val header: Header?, val payload: ByteArray) {
        val isTerminator: Boolean get() = header == null
    }

    /**
     * Parses BE32(record length) + one-byte code. The encoded record length
     * includes the code byte, so payloadLength is recordLength - 1.
     */
    fun decodeHeader(bytes: ByteArray): Header {
        require(bytes.size == HEADER_BYTES) { "A record header must contain exactly 5 bytes" }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val recordLength = buffer.int
        require(recordLength >= 1) { "Record length must include at least the code byte" }
        require(recordLength <= MAX_FILE_CHUNK_BYTES + 1) {
            "Record payload exceeds the $MAX_FILE_CHUNK_BYTES byte limit"
        }
        val codeValue = buffer.get().toInt() and 0xff
        val code = Code.fromWireValue(codeValue)
            ?: throw IllegalArgumentException("Unsupported MobileBackup2 record code: 0x%02x".format(codeValue))
        val payloadLength = recordLength - 1
        if (code == Code.FILE_DATA) {
            require(payloadLength in 1..MAX_FILE_CHUNK_BYTES) {
                "File-data payload must be between 1 and $MAX_FILE_CHUNK_BYTES bytes"
            }
        }
        return Header(code, payloadLength)
    }

    /**
     * Decodes exactly one complete raw record or the four-byte zero terminator.
     * Extra bytes are rejected so callers cannot accidentally desynchronize
     * the stream by treating a concatenated buffer as a single record.
     */
    fun decodeRecord(bytes: ByteArray): Record {
        if (bytes.size == TERMINATOR_BYTES && isZeroLengthTerminator(bytes)) {
            return Record(header = null, payload = ByteArray(0))
        }
        require(bytes.size >= HEADER_BYTES) { "A complete record requires at least 5 bytes" }
        val header = decodeHeader(bytes.copyOfRange(0, HEADER_BYTES))
        val expectedSize = HEADER_BYTES + header.payloadLength
        require(bytes.size == expectedSize) {
            "Record size mismatch: expected $expectedSize bytes, received ${bytes.size}"
        }
        return Record(
            header = header,
            payload = bytes.copyOfRange(HEADER_BYTES, expectedSize)
        )
    }

    /**
     * A four-byte big-endian zero is the file-list/transfer terminator used
     * by the MobileBackup2 raw stream. Non-zero lengths are not terminators.
     */
    fun isZeroLengthTerminator(bytes: ByteArray): Boolean {
        require(bytes.size == TERMINATOR_BYTES) {
            "A MobileBackup2 terminator must contain exactly 4 bytes"
        }
        return ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).int == 0
    }
}
