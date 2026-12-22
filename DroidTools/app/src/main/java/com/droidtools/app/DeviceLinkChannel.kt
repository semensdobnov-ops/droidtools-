package com.droidtools.app

import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bounded DeviceLink stream channel.
 *
 * The channel owns the supplied closeable. Socket creation, USBMux routing,
 * Lockdown StartService, and service TLS negotiation remain the caller's job.
 * No MobileBackup2 Backup/Restore command is sent by this class.
 */
internal interface DeviceLinkMessageChannel {
    fun sendProcessMessage(message: Map<String, *>)
    fun receiveProcessMessage(): com.dd.plist.NSDictionary
}

/**
 * Raw MobileBackup2 payload bytes share the service stream with DeviceLink
 * plist messages, but are NOT wrapped in DeviceLink plist length framing.
 */
internal interface MobileBackup2RawDataChannel {
    fun sendRawData(data: ByteArray, offset: Int = 0, length: Int = data.size)
    fun receiveRawData(length: Int): ByteArray
}

internal class DeviceLinkChannel private constructor(
    private val input: InputStream,
    private val output: OutputStream,
    private val closeable: Closeable,
    private val maxPayloadBytes: Int
) : Closeable, DeviceLinkMessageChannel, MobileBackup2RawDataChannel {
    private val closed = AtomicBoolean(false)

    companion object {
        fun fromStreams(
            input: InputStream,
            output: OutputStream,
            closeable: Closeable,
            maxPayloadBytes: Int = DeviceLinkFraming.DEFAULT_MAX_PAYLOAD_BYTES
        ): DeviceLinkChannel {
            require(maxPayloadBytes > 0) { "DeviceLink payload limit must be positive" }
            return DeviceLinkChannel(input, output, closeable, maxPayloadBytes)
        }

        /**
         * Wraps an already-connected and, when required, already TLS-secured socket.
         * Applies a finite read timeout before exposing the channel.
         */
        fun fromConnectedSocket(
            socket: Socket,
            readTimeoutMillis: Int = 15_000,
            maxPayloadBytes: Int = DeviceLinkFraming.DEFAULT_MAX_PAYLOAD_BYTES
        ): DeviceLinkChannel {
            require(readTimeoutMillis > 0) { "DeviceLink read timeout must be positive" }
            require(maxPayloadBytes > 0) { "DeviceLink payload limit must be positive" }
            check(socket.isConnected && !socket.isClosed) {
                "DeviceLink socket must already be connected and open"
            }
            socket.soTimeout = readTimeoutMillis
            return DeviceLinkChannel(
                socket.getInputStream(),
                socket.getOutputStream(),
                socket,
                maxPayloadBytes
            )
        }
    }

    @Synchronized
    override fun sendProcessMessage(message: Map<String, *>) {
        checkOpen()
        DeviceLinkProtocol.writeProcessMessage(output, message, maxPayloadBytes)
    }

    @Synchronized
    override fun receiveProcessMessage(): com.dd.plist.NSDictionary {
        checkOpen()
        return DeviceLinkProtocol.readProcessMessage(input, maxPayloadBytes)
    }

    @Synchronized
    fun sendRawPlist(payload: ByteArray) {
        checkOpen()
        DeviceLinkFraming.writeFrame(output, payload, maxPayloadBytes)
    }

    @Synchronized
    fun receiveRawPlist(): ByteArray {
        checkOpen()
        return DeviceLinkFraming.readFrame(input, maxPayloadBytes)
    }

    /**
     * Writes an exact raw payload segment without a plist frame header.
     * The caller is responsible for sending this only when the negotiated
     * MobileBackup2 state expects raw bytes.
     */
    @Synchronized
    override fun sendRawData(data: ByteArray, offset: Int, length: Int) {
        checkOpen()
        require(offset >= 0 && length >= 0 && offset <= data.size - length) {
            "Raw data segment is outside the source buffer"
        }
        require(length in 1..maxPayloadBytes) {
            "Raw data length must be between 1 and $maxPayloadBytes bytes"
        }
        output.write(data, offset, length)
        output.flush()
    }

    /**
     * Reads exactly [length] raw bytes, without interpreting them as a plist
     * frame. Short reads are accumulated; premature EOF is reported.
     */
    @Synchronized
    override fun receiveRawData(length: Int): ByteArray {
        checkOpen()
        require(length in 1..maxPayloadBytes) {
            "Raw data length must be between 1 and $maxPayloadBytes bytes"
        }
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(result, offset, length - offset)
            if (count < 0) throw EOFException("Raw data ended after $offset of $length bytes")
            if (count == 0) {
                val single = input.read()
                if (single < 0) throw EOFException("Raw data ended after $offset of $length bytes")
                result[offset++] = single.toByte()
            } else {
                offset += count
            }
        }
        return result
    }

    fun isClosed(): Boolean = closed.get()

    private fun checkOpen() {
        check(!closed.get()) { "DeviceLink channel is closed" }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) closeable.close()
    }
}
