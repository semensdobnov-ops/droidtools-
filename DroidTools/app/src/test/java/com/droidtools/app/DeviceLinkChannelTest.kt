package com.droidtools.app

import com.dd.plist.NSDictionary
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class DeviceLinkChannelTest {
    private class CloseProbe : Closeable {
        var closed = false
        override fun close() { closed = true }
    }

    @Test
    fun sendsAndReceivesProcessMessageAcrossFramedStreams() {
        val output = ByteArrayOutputStream()
        val incoming = ByteArrayOutputStream()
        DeviceLinkProtocol.writeProcessMessage(
            incoming, mapOf("MessageName" to "Response", "ErrorCode" to 0, "ProtocolVersion" to 2.0)
        )
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(incoming.toByteArray()), output, CloseProbe()
        )
        val message = channel.receiveProcessMessage()
        assertEquals("Response", message.objectForKey("MessageName").toString())
        channel.sendProcessMessage(mapOf("MessageName" to "Hello", "SupportedProtocolVersions" to listOf(2.0)))
        val sent = DeviceLinkProtocol.readProcessMessage(ByteArrayInputStream(output.toByteArray()))
        assertEquals("Hello", sent.objectForKey("MessageName").toString())
    }

    @Test
    fun sendsAndReceivesRawPlistFrames() {
        val input = ByteArrayOutputStream()
        val payload = ApplePropertyListCodec.encodeObject(
            listOf("DLMessageDeviceReady"), ApplePropertyListCodec.Format.BINARY
        )
        DeviceLinkFraming.writeFrame(input, payload)
        val output = ByteArrayOutputStream()
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(input.toByteArray()), output, CloseProbe()
        )
        assertEquals("DLMessageDeviceReady",
            (ApplePropertyListCodec.parseObject(channel.receiveRawPlist()) as com.dd.plist.NSArray)
                .objectAtIndex(0).toString())
        channel.sendRawPlist(payload)
        assertEquals(payload.size + 4, output.size())
    }

    @Test
    fun enforcesPayloadLimitOnSendAndReceive() {
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(byteArrayOf(0, 0, 0, 3, 1, 2, 3)),
            ByteArrayOutputStream(), CloseProbe(), maxPayloadBytes = 2
        )
        assertThrows(IllegalArgumentException::class.java) { channel.receiveRawPlist() }
        assertThrows(IllegalArgumentException::class.java) { channel.sendRawPlist(byteArrayOf(1, 2, 3)) }
    }

    @Test
    fun closeIsIdempotentAndClosesOwnedResource() {
        val probe = CloseProbe()
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(byteArrayOf()), ByteArrayOutputStream(), probe
        )
        assertFalse(channel.isClosed())
        channel.close()
        channel.close()
        assertTrue(channel.isClosed())
        assertTrue(probe.closed)
        assertThrows(IllegalStateException::class.java) { channel.receiveRawPlist() }
    }

    @Test
    fun propagatesTruncatedFrameFailure() {
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(byteArrayOf(0, 0, 0, 4, 1, 2)),
            ByteArrayOutputStream(), CloseProbe()
        )
        assertThrows(java.io.EOFException::class.java) { channel.receiveRawPlist() }
    }
}
