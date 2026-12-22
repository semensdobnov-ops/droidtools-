package com.droidtools.app

/**
 * Performs only the MobileBackup2 DeviceLink version exchange and Hello.
 * It deliberately stops before sending any Restore operation or file data.
 */
internal object MobileBackup2ReadOnlyHandshakeProbe {
    data class Result(
        val negotiatedProtocolVersion: Double,
        val serviceIdentifier: String,
        val tlsEstablished: Boolean,
        val restoreSent: Boolean = false,
        val filesSent: Int = 0
    )

    fun probe(
        channel: DeviceLinkChannel,
        service: LockdownServiceProtocol.ServiceDescriptor,
        serviceTlsEstablished: Boolean
    ): Result {
        require(service.identifier == LockdownServiceProtocol.MOBILE_BACKUP2_SERVICE) {
            "Unexpected Lockdown service: ${service.identifier}"
        }
        require(service.port in 1..65535) { "MobileBackup2 service port is invalid." }
        require(!service.sslEnabled || serviceTlsEstablished) {
            "MobileBackup2 service TLS was required but not confirmed."
        }

        val handshake = MobileBackup2Handshake()
        handshake.acceptStartedService(service)

        val versionReply = handshake.createVersionExchangeReply(channel.receiveRawPlist())
        channel.sendRawPlist(versionReply)
        handshake.markVersionReplySent()

        handshake.acceptDeviceReady(channel.receiveRawPlist())
        channel.sendProcessMessage(handshake.createHello(listOf(2.0, 2.1)))
        val negotiated = handshake.acceptHelloResponse(channel.receiveProcessMessage())

        return Result(
            negotiatedProtocolVersion = negotiated,
            serviceIdentifier = service.identifier,
            tlsEstablished = serviceTlsEstablished
        )
    }
}
