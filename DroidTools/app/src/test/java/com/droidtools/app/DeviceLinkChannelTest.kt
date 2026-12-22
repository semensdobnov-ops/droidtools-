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
    fun sendsRawMobileBackup2BytesWithoutDeviceLinkFrameHeader() {
        val output = ByteArrayOutputStream()
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(byteArrayOf()), output, CloseProbe()
        )
        channel.sendRawData(byteArrayOf(9, 1, 2, 8), offset = 1, length = 2)
        assertTrue(output.toByteArray().contentEquals(byteArrayOf(1, 2)))
    }

    @Test
    fun receivesExactRawBytesAcrossPartialReads() {
        val source = object : java.io.InputStream() {
            private val bytes = byteArrayOf(4, 5, 6, 7, 8)
            private var position = 0
            override fun read(): Int =
                if (position >= bytes.size) -1 else bytes[position++].toInt() and 0xff
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= bytes.size) return -1
                val count = minOf(2, length, bytes.size - position)
                System.arraycopy(bytes, position, buffer, offset, count)
                position += count
                return count
            }
        }
        val channel = DeviceLinkChannel.fromStreams(source, ByteArrayOutputStream(), CloseProbe())
        assertTrue(channel.receiveRawData(5).contentEquals(byteArrayOf(4, 5, 6, 7, 8)))
    }

    @Test
    fun rejectsInvalidRawSegmentsAndOversizedTransfers() {
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(byteArrayOf(1, 2, 3)),
            ByteArrayOutputStream(), CloseProbe(), maxPayloadBytes = 2
        )
        assertThrows(IllegalArgumentException::class.java) {
            channel.sendRawData(byteArrayOf(1, 2, 3))
        }
        assertThrows(IllegalArgumentException::class.java) {
            channel.sendRawData(byteArrayOf(1, 2), offset = 1, length = 2)
        }
        assertThrows(IllegalArgumentException::class.java) { channel.receiveRawData(3) }
        assertThrows(IllegalArgumentException::class.java) { channel.receiveRawData(0) }
    }

    @Test
    fun reportsPrematureEofDuringRawTransfer() {
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(byteArrayOf(1, 2)),
            ByteArrayOutputStream(), CloseProbe()
        )
        assertThrows(java.io.EOFException::class.java) { channel.receiveRawData(3) }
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
