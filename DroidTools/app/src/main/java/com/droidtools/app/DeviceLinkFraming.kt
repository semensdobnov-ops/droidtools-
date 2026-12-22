package com.droidtools.app

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * Length-prefixed framing used by Apple's DeviceLink service.
 * Payload bytes remain opaque; plist encoding and protocol semantics are separate layers.
 */
internal object DeviceLinkFraming {
    const val DEFAULT_MAX_PAYLOAD_BYTES: Int = 16 * 1024 * 1024

    fun writeFrame(output: OutputStream, payload: ByteArray,
                   maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES) {
        require(maxPayloadBytes > 0) { "DeviceLink frame limit must be positive" }
        require(payload.isNotEmpty()) { "DeviceLink payload must not be empty" }
        require(payload.size <= maxPayloadBytes) {
            "DeviceLink payload exceeds limit: " + payload.size + "/" + maxPayloadBytes + " bytes"
        }
        val size = payload.size
        output.write(byteArrayOf(
            (size ushr 24).toByte(), (size ushr 16).toByte(),
            (size ushr 8).toByte(), size.toByte()
        ))
        output.write(payload)
        output.flush()
    }

    fun readFrame(input: InputStream,
                  maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES): ByteArray {
        require(maxPayloadBytes > 0) { "DeviceLink frame limit must be positive" }
        val header = ByteArray(4)
        readFully(input, header, "DeviceLink length header")
        val size = ((header[0].toLong() and 0xffL) shl 24) or
            ((header[1].toLong() and 0xffL) shl 16) or
            ((header[2].toLong() and 0xffL) shl 8) or
            (header[3].toLong() and 0xffL)
        require(size in 1L..maxPayloadBytes.toLong()) {
            "Invalid DeviceLink payload length: " + size + " bytes (limit " + maxPayloadBytes + ")"
        }
        return ByteArray(size.toInt()).also { readFully(input, it, "DeviceLink payload") }
    }

    private fun readFully(input: InputStream, target: ByteArray, part: String) {
        var offset = 0
        while (offset < target.size) {
            val count = input.read(target, offset, target.size - offset)
            if (count < 0) {
                throw EOFException("Unexpected end of stream while reading " + part +
                    ": " + offset + "/" + target.size + " bytes")
            }
            if (count == 0) {
                val one = input.read()
                if (one < 0) {
                    throw EOFException("Unexpected end of stream while reading " + part +
                        ": " + offset + "/" + target.size + " bytes")
                }
                target[offset++] = one.toByte()
            } else {
                offset += count
            }
        }
    }
}
