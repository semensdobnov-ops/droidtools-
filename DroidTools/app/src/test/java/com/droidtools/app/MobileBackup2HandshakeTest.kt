package com.droidtools.app

import com.dd.plist.NSDictionary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileBackup2HandshakeTest {
    private fun service() = LockdownServiceProtocol.ServiceDescriptor(
        LockdownServiceProtocol.MOBILE_BACKUP2_SERVICE, 1234, true
    )

    private fun versionExchange(major: Long = 400, minor: Long = 0): ByteArray =
        ApplePropertyListCodec.encodeObject(
            listOf("DLMessageVersionExchange", major, minor),
            ApplePropertyListCodec.Format.BINARY
        )

    private fun deviceReady(): ByteArray =
        ApplePropertyListCodec.encodeObject(
            listOf("DLMessageDeviceReady"),
            ApplePropertyListCodec.Format.BINARY
        )

    private fun response(version: Double): NSDictionary =
        ApplePropertyListCodec.parseDictionary(
            ApplePropertyListCodec.encodeDictionary(
                mapOf("MessageName" to "Response", "ErrorCode" to 0, "ProtocolVersion" to version),
                ApplePropertyListCodec.Format.BINARY
            )
        )

    private fun readyForHello(handshake: MobileBackup2Handshake) {
        handshake.acceptStartedService(service())
        val reply = handshake.createVersionExchangeReply(versionExchange())
        check(reply.isNotEmpty())
        handshake.markVersionReplySent()
        handshake.acceptDeviceReady(deviceReady())
    }

    @Test
    fun followsExpectedHandshakeOrder() {
        val handshake = MobileBackup2Handshake()
        readyForHello(handshake)
        val hello = handshake.createHello(listOf(2.0, 2.1))
        assertEquals("Hello", hello["MessageName"])
        assertEquals(2.1, handshake.acceptHelloResponse(response(2.1)), 0.0)
        assertEquals(MobileBackup2Handshake.State.READY, handshake.snapshot().state)
    }

    @Test
    fun rejectsOutOfOrderTransitions() {
        val handshake = MobileBackup2Handshake()
        assertThrows(IllegalStateException::class.java) {
            handshake.createHello(listOf(2.0))
        }
        assertThrows(IllegalStateException::class.java) {
            handshake.markVersionReplySent()
        }
    }

    @Test
    fun rejectsUnexpectedStartedService() {
        val handshake = MobileBackup2Handshake()
        assertThrows(IllegalArgumentException::class.java) {
            handshake.acceptStartedService(
                LockdownServiceProtocol.ServiceDescriptor("com.apple.other", 1234, true)
            )
        }
    }

    @Test
    fun rejectsDeviceReadyBeforeReplyWasSent() {
        val handshake = MobileBackup2Handshake()
        handshake.acceptStartedService(service())
        handshake.createVersionExchangeReply(versionExchange())
        assertThrows(IllegalStateException::class.java) {
            handshake.acceptDeviceReady(deviceReady())
        }
    }

    @Test
    fun rejectsProtocolVersionNotOfferedByClient() {
        val handshake = MobileBackup2Handshake()
        readyForHello(handshake)
        handshake.createHello(listOf(2.0))
        assertThrows(IllegalArgumentException::class.java) {
            handshake.acceptHelloResponse(response(2.1))
        }
        assertEquals(MobileBackup2Handshake.State.HELLO_SENT, handshake.snapshot().state)
    }

    @Test
    fun rejectsHelloBeforeDeviceReady() {
        val handshake = MobileBackup2Handshake()
        handshake.acceptStartedService(service())
        assertThrows(IllegalStateException::class.java) {
            handshake.createHello(listOf(2.0))
        }
    }

    @Test
    fun recordsFailureState() {
        val handshake = MobileBackup2Handshake()
        handshake.markFailed()
        assertEquals(MobileBackup2Handshake.State.FAILED, handshake.snapshot().state)
    }
}
