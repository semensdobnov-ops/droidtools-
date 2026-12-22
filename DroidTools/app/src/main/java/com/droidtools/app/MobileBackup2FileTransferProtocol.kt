package com.droidtools.app

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Offline encoder for MobileBackup2 raw file-transfer records.
 *
 * The wire format is a big-endian 32-bit record length followed by a one-byte
 * record code and, for file-data records, the payload bytes. This codec does
 * not access files, open a connection, or send data to a device.
 */
internal object MobileBackup2FileTransferProtocol {
    const val MAX_PATH_BYTES = 4096
    const val MAX_FILE_CHUNK_BYTES = 1024 * 1024

    private const val CODE_SUCCESS = 0x00
    private const val CODE_FILE_DATA = 0x0c

    /**
     * Encodes the initial path-length prefix and UTF-8 path bytes.
     * Paths must be relative and must not contain traversal components.
     */
    fun encodePath(path: String): ByteArray {
        require(path.isNotBlank()) { "File path must not be blank" }
        require('\u0000' !in path) { "File path must not contain NUL" }
        require(!path.startsWith("/") && !path.startsWith("\\")) {
            "File path must be relative"
        }
        require('\\' !in path) { "File path must use forward slashes" }
        val components = path.split('/')
        require(components.none { it.isBlank() || it == "." || it == ".." }) {
            "File path contains an unsafe component"
        }
        val bytes = path.toByteArray(Charsets.UTF_8)
        require(bytes.size in 1..MAX_PATH_BYTES) {
            "UTF-8 file path must be between 1 and $MAX_PATH_BYTES bytes"
        }
        return ByteBuffer.allocate(4 + bytes.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(bytes.size)
            .put(bytes)
            .array()
    }

    /**
     * Encodes one CODE_FILE_DATA record: BE32(payload size + 1), code, payload.
     */
    fun encodeFileDataChunk(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size
    ): ByteArray {
        require(offset >= 0 && length >= 0 && offset <= data.size - length) {
            "File-data segment is outside the source buffer"
        }
        require(length in 1..MAX_FILE_CHUNK_BYTES) {
            "File-data chunk must be between 1 and $MAX_FILE_CHUNK_BYTES bytes"
        }
        return ByteBuffer.allocate(5 + length)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(length + 1)
            .put(CODE_FILE_DATA.toByte())
            .put(data, offset, length)
            .array()
    }

    /** Encodes the one-byte CODE_SUCCESS end-of-file record. */
    fun encodeSuccessMarker(): ByteArray =
        ByteBuffer.allocate(5)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(1)
            .put(CODE_SUCCESS.toByte())
            .array()
}
