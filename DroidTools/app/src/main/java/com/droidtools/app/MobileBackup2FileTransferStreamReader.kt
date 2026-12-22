package com.droidtools.app

import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reads exactly one MobileBackup2 raw file-transfer record from an existing
 * stream. It does not own or close the stream and does not initiate I/O beyond
 * the caller-provided InputStream.
 */
internal class MobileBackup2FileTransferStreamReader(
    private val input: InputStream
) {
    private var terminated = false

    @Synchronized
    fun readNext(): MobileBackup2FileTransferRecord.Record {
        check(!terminated) { "MobileBackup2 file-transfer stream is already terminated" }

        val lengthBytes = readExactlyOrEof(4, allowCleanEof = true)
            ?: throw EOFException("MobileBackup2 stream ended before its terminator")
        val recordLength = ByteBuffer.wrap(lengthBytes).order(ByteOrder.BIG_ENDIAN).int

        if (recordLength == 0) {
            terminated = true
            return MobileBackup2FileTransferRecord.Record(null, ByteArray(0))
        }

        require(recordLength in 1..(MobileBackup2FileTransferRecord.MAX_FILE_CHUNK_BYTES + 1)) {
            "MobileBackup2 record length is outside the permitted range"
        }

        val codeByte = readExactlyOrEof(1, allowCleanEof = false)!!
        val payloadLength = recordLength - 1
        val complete = ByteArray(5 + payloadLength)
        System.arraycopy(lengthBytes, 0, complete, 0, 4)
        complete[4] = codeByte[0]

        if (payloadLength > 0) {
            val payload = readExactlyOrEof(payloadLength, allowCleanEof = false)!!
            System.arraycopy(payload, 0, complete, 5, payloadLength)
        }

        return MobileBackup2FileTransferRecord.decodeRecord(complete)
    }

    fun isTerminated(): Boolean = terminated

    private fun readExactlyOrEof(length: Int, allowCleanEof: Boolean): ByteArray? {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(result, offset, length - offset)
            if (count < 0) {
                if (allowCleanEof && offset == 0) return null
                throw EOFException("MobileBackup2 stream ended after $offset of $length bytes")
            }
            if (count == 0) {
                val value = input.read()
                if (value < 0) {
                    if (allowCleanEof && offset == 0) return null
                    throw EOFException("MobileBackup2 stream ended after $offset of $length bytes")
                }
                result[offset++] = value.toByte()
            } else {
                offset += count
            }
        }
        return result
    }
}
