package com.droidtools.app

import com.dd.plist.NSDictionary

/**
 * Strict, in-memory state machine for the MobileBackup2 connection handshake.
 *
 * This class does not open USB/TCP/TLS sockets or send data. The transport layer
 * must perform each exchange and call the matching transition only after the
 * corresponding frame has actually been sent or received.
 */
internal class MobileBackup2Handshake(
    private val serviceIdentifier: String = LockdownServiceProtocol.MOBILE_BACKUP2_SERVICE
) {
    enum class State {
        NEW,
        SERVICE_STARTED,
        VERSION_REPLY_READY,
        VERSION_REPLY_SENT,
        DEVICE_READY,
        HELLO_SENT,
        READY,
        FAILED
    }

    data class Snapshot(
        val state: State,
        val service: LockdownServiceProtocol.ServiceDescriptor?,
        val deviceLinkVersion: DeviceLinkProtocol.DeviceLinkVersion?,
        val negotiatedProtocolVersion: Double?
    )

    private var state = State.NEW
    private var service: LockdownServiceProtocol.ServiceDescriptor? = null
    private var deviceLinkVersion: DeviceLinkProtocol.DeviceLinkVersion? = null
    private var offeredVersions: List<Double> = emptyList()
    private var negotiatedProtocolVersion: Double? = null

    @Synchronized
    fun acceptStartedService(descriptor: LockdownServiceProtocol.ServiceDescriptor) {
        check(state == State.NEW) { "MobileBackup2 service can only be accepted from NEW state" }
        require(descriptor.identifier == serviceIdentifier) {
            "Lockdown started an unexpected service: ${descriptor.identifier}"
        }
        require(descriptor.port in 1..65535) { "MobileBackup2 service port is invalid" }
        service = descriptor
        state = State.SERVICE_STARTED
    }

    /**
     * Validates the device's DeviceLink version exchange and returns the reply
     * plist bytes. Caller must write these bytes before markVersionReplySent().
     */
    @Synchronized
    fun createVersionExchangeReply(
        deviceMessage: ByteArray,
        clientMajor: Long = 400L,
        clientMinor: Long = 0L,
        maxBytes: Int = DeviceLinkFraming.DEFAULT_MAX_PAYLOAD_BYTES
    ): ByteArray {
        check(state == State.SERVICE_STARTED) { "DeviceLink version exchange is out of sequence" }
        val version = DeviceLinkProtocol.parseVersionExchange(
            deviceMessage, clientMajor, clientMinor, maxBytes
        )
        deviceLinkVersion = version
        val reply = DeviceLinkProtocol.encodeVersionExchangeReply(clientMajor, maxBytes = maxBytes)
        state = State.VERSION_REPLY_READY
        return reply
    }

    @Synchronized
    fun markVersionReplySent() {
        check(state == State.VERSION_REPLY_READY) { "No DeviceLink version reply is ready to send" }
        state = State.VERSION_REPLY_SENT
    }

    @Synchronized
    fun acceptDeviceReady(deviceMessage: ByteArray, maxBytes: Int = DeviceLinkFraming.DEFAULT_MAX_PAYLOAD_BYTES) {
        check(state == State.VERSION_REPLY_SENT) { "DeviceReady arrived before the version reply was sent" }
        DeviceLinkProtocol.validateDeviceReady(deviceMessage, maxBytes)
        state = State.DEVICE_READY
    }

    @Synchronized
    fun createHello(supportedProtocolVersions: List<Double>): Map<String, Any> {
        check(state == State.DEVICE_READY) { "MobileBackup2 Hello is only valid after DeviceReady" }
        val hello = DeviceLinkProtocol.createHello(supportedProtocolVersions)
        offeredVersions = supportedProtocolVersions.toList()
        state = State.HELLO_SENT
        return hello
    }

    @Synchronized
    fun acceptHelloResponse(response: NSDictionary): Double {
        check(state == State.HELLO_SENT) { "MobileBackup2 Response arrived before Hello was sent" }
        val parsed = DeviceLinkProtocol.parseHelloResponse(response)
        require(offeredVersions.any { it == parsed.protocolVersion }) {
            "iPhone selected a MobileBackup2 protocol version that was not offered"
        }
        negotiatedProtocolVersion = parsed.protocolVersion
        state = State.READY
        return parsed.protocolVersion
    }

    @Synchronized
    fun markFailed() {
        check(state != State.READY) { "A ready MobileBackup2 session cannot be marked failed" }
        state = State.FAILED
    }

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(state, service, deviceLinkVersion, negotiatedProtocolVersion)
}
