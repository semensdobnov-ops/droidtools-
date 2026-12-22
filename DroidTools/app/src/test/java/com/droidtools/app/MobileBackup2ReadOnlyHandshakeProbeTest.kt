package com.droidtools.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileBackup2ReadOnlyHandshakeProbeTest {
    private val service = LockdownServiceProtocol.ServiceDescriptor(
        LockdownServiceProtocol.MOBILE_BACKUP2_SERVICE,
        1234,
        true
    )

    private fun frame(output: ByteArrayOutputStream, value: Any) {
        DeviceLinkFraming.writeFrame(
            output,
            ApplePropertyListCodec.encodeObject(value, ApplePropertyListCodec.Format.BINARY)
        )
    }

    private fun deviceInput(): ByteArray {
        val input = ByteArrayOutputStream()
        frame(input, listOf("DLMessageVersionExchange", 400, 0))
        frame(input, listOf("DLMessageDeviceReady"))
        frame(
            input,
            listOf(
                "DLMessageProcessMessage",
                mapOf("MessageName" to "Response", "ErrorCode" to 0, "ProtocolVersion" to 2.1)
            )
        )
        return input.toByteArray()
    }

    @Test
    fun completesVersionExchangeAndHelloWithoutSendingRestore() {
        val output = ByteArrayOutputStream()
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(deviceInput()),
            output,
            Closeable {}
        )
        val result = MobileBackup2ReadOnlyHandshakeProbe.probe(
            channel,
            service,
            serviceTlsEstablished = true
        )
        assertEquals(2.1, result.negotiatedProtocolVersion, 0.0)
        assertEquals(LockdownServiceProtocol.MOBILE_BACKUP2_SERVICE, result.serviceIdentifier)
        assertTrue(result.tlsEstablished)
        assertFalse(result.restoreSent)
        assertEquals(0, result.filesSent)

        val wire = ByteArrayInputStream(output.toByteArray())
        val versionReply = ApplePropertyListCodec.parseObject(DeviceLinkFraming.readFrame(wire))
            as com.dd.plist.NSArray
        assertEquals("DLMessageVersionExchange", versionReply.objectAtIndex(0).toString())
        val hello = DeviceLinkProtocol.decodeProcessMessage(DeviceLinkFraming.readFrame(wire))
        assertEquals("Hello", hello.objectForKey("MessageName").toString())
        assertEquals(-1, wire.read())
    }

    @Test
    fun refusesToHandshakeWhenServiceTlsWasRequiredButNotEstablished() {
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(byteArrayOf()),
            ByteArrayOutputStream(),
            Closeable {}
        )
        try {
            MobileBackup2ReadOnlyHandshakeProbe.probe(channel, service, false)
            throw AssertionError("Expected service TLS blocker")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun refusesAServiceOtherThanMobileBackup2() {
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(byteArrayOf()),
            ByteArrayOutputStream(),
            Closeable {}
        )
        val other = LockdownServiceProtocol.ServiceDescriptor("com.apple.afc", 1234, false)
        try {
            MobileBackup2ReadOnlyHandshakeProbe.probe(channel, other, false)
            throw AssertionError("Expected service identifier blocker")
        } catch (_: IllegalArgumentException) {
        }
    }
}
