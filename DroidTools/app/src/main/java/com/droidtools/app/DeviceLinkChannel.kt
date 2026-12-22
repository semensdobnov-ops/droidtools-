package com.droidtools.app

import java.io.Closeable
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

internal class DeviceLinkChannel private constructor(
    private val input: InputStream,
    private val output: OutputStream,
    private val closeable: Closeable,
    private val maxPayloadBytes: Int
) : Closeable, DeviceLinkMessageChannel {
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

    fun isClosed(): Boolean = closed.get()

    private fun checkOpen() {
        check(!closed.get()) { "DeviceLink channel is closed" }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) closeable.close()
    }
}
