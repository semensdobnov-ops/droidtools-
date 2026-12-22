package com.droidtools.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileBackup2DeviceLinkRestoreClientTest {
    private val service = LockdownServiceProtocol.ServiceDescriptor(
        LockdownServiceProtocol.MOBILE_BACKUP2_SERVICE,
        1234,
        false
    )

    private fun bundle() = MobileBackup2BackupBundleBuilder.build(
        listOf(
            MobileBackup2ManifestDb.FilePayload(
                MobileBackup2ManifestDb.POSTERBOARD_DOMAIN,
                "Library/PosterBoard/test.bin",
                byteArrayOf(7, 8, 9, 10)
            )
        ),
        timestampSeconds = 1L
    )

    private fun frame(output: ByteArrayOutputStream, plist: Any) {
        DeviceLinkFraming.writeFrame(
            output,
            ApplePropertyListCodec.encodeObject(plist, ApplePropertyListCodec.Format.BINARY)
        )
    }

    private fun deviceInput(requestedFiles: List<String>, finalErrorCode: Int = 0): ByteArray {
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
        frame(input, listOf("DLMessageDownloadFiles", requestedFiles))
        frame(
            input,
            listOf(
                "DLMessageProcessMessage",
                mapOf(
                    "ErrorCode" to finalErrorCode,
                    "ErrorDescription" to if (finalErrorCode == 0) "" else "Rejected"
                )
            )
        )
        return input.toByteArray()
    }

    @Test
    fun completesHandshakeRestoreAndFileDownloadWithoutRebootOption() {
        val backup = bundle()
        val payloadFileName = MobileBackup2ManifestDb.payloadFileName(
            MobileBackup2ManifestDb.POSTERBOARD_DOMAIN,
            "Library/PosterBoard/test.bin"
        )
        val output = ByteArrayOutputStream()
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(deviceInput(listOf(payloadFileName))),
            output,
            Closeable {}
        )

        val result = MobileBackup2DeviceLinkRestoreClient.restore(
            channel = channel,
            service = service,
            serviceTlsEstablished = false,
            targetIdentifier = "device-udid",
            sourceIdentifier = ".",
            bundle = backup,
            hostAvailableBytes = 10_000_000L
        )

        assertEquals(MobileBackup2DeviceLinkRestoreClient.Outcome.SUCCESS, result.outcome)
        assertEquals(1, result.filesSent)
        assertEquals(0, result.fileErrors)
        assertEquals(4L, result.bytesSent)
        assertEquals(2.1, result.negotiatedProtocolVersion, 0.0)

        val wire = output.toByteArray()
        val input = ByteArrayInputStream(wire)
        val versionReply = ApplePropertyListCodec.parseObject(DeviceLinkFraming.readFrame(input)) 
        assertEquals("DLMessageVersionExchange", (versionReply as com.dd.plist.NSArray).objectAtIndex(0).toString())
        val hello = DeviceLinkProtocol.decodeProcessMessage(DeviceLinkFraming.readFrame(input))
        assertEquals("Hello", hello.objectForKey("MessageName").toString())
        val restore = DeviceLinkProtocol.decodeProcessMessage(DeviceLinkFraming.readFrame(input))
        assertEquals("Restore", restore.objectForKey("MessageName").toString())
        val options = restore.objectForKey("Options") as com.dd.plist.NSDictionary
        assertEquals("false", options.objectForKey("RestoreShouldReboot").toString())
        assertEquals("true", options.objectForKey("RestoreDontCopyBackup").toString())
        assertEquals("false", options.objectForKey("RestoreSystemFiles").toString())
        assertEquals("false", options.objectForKey("RemoveItemsNotRestored").toString())
        assertEquals("true", options.objectForKey("RestorePreserveSettings").toString())

        val remaining = input.readBytes()
        assertTrue(remaining.contains(7.toByte()))
        assertTrue(remaining.contains(10.toByte()))
        assertTrue(remaining.indexOfSubsequence(byteArrayOf(0, 0, 0, 0)) >= 0)
    }

    @Test
    fun sendsRequestedFilePathBeforeLocalErrorWhenPayloadIsMissing() {
        val backup = bundle()
        val missing = "0000000000000000000000000000000000000000"
        val output = ByteArrayOutputStream()
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(deviceInput(listOf(missing))),
            output,
            Closeable {}
        )
        val result = MobileBackup2DeviceLinkRestoreClient.restore(
            channel, service, false, "device", ".", backup, 10_000_000L
        )
        assertEquals(MobileBackup2DeviceLinkRestoreClient.Outcome.TRANSFER_ERRORS, result.outcome)
        assertEquals(1, result.fileErrors)
        val wire = output.toByteArray()
        val input = ByteArrayInputStream(wire)
        DeviceLinkFraming.readFrame(input) // VersionExchange reply
        DeviceLinkFraming.readFrame(input) // Hello
        DeviceLinkFraming.readFrame(input) // Restore
        val remaining = input.readBytes()
        val pathPrefix = MobileBackup2FileTransferProtocol.encodePath(missing)
        assertTrue(remaining.indexOfSubsequence(pathPrefix) >= 0)
        val pathPosition = remaining.indexOfSubsequence(pathPrefix)
        val errorOffset = pathPosition + pathPrefix.size
        assertTrue(errorOffset + 5 <= remaining.size)
        val recordLength = ByteBuffer.wrap(remaining, errorOffset, 4)
            .order(ByteOrder.BIG_ENDIAN).int
        assertTrue(recordLength > 1)
        assertEquals(0x06, remaining[errorOffset + 4].toInt() and 0xFF)
    }

    @Test
    fun listsOnlyDirectChildrenAndTracksCreatedDirectories() {
        val backup = bundle()
        val input = ByteArrayOutputStream()
        frame(input, listOf("DLMessageVersionExchange", 400, 0))
        frame(input, listOf("DLMessageDeviceReady"))
        frame(input, listOf(
            "DLMessageProcessMessage",
            mapOf("MessageName" to "Response", "ErrorCode" to 0, "ProtocolVersion" to 2.1)
        ))
        frame(input, listOf("DLMessageCreateDirectory", "custom-folder"))
        frame(input, listOf("DLContentsOfDirectory", "."))
        frame(input, listOf("DLContentsOfDirectory", "custom-folder"))
        frame(input, listOf("DLMessageProcessMessage", mapOf("ErrorCode" to 0, "ErrorDescription" to "")))
        val output = ByteArrayOutputStream()
        val channel = DeviceLinkChannel.fromStreams(ByteArrayInputStream(input.toByteArray()), output, Closeable {})
        MobileBackup2DeviceLinkRestoreClient.restore(channel, service, false, "device", ".", backup, 1_000_000L)

        val wire = ByteArrayInputStream(output.toByteArray())
        DeviceLinkFraming.readFrame(wire)
        DeviceLinkFraming.readFrame(wire)
        DeviceLinkFraming.readFrame(wire)
        DeviceLinkFraming.readFrame(wire) // create directory status
        val rootResponse = ApplePropertyListCodec.parseObject(DeviceLinkFraming.readFrame(wire)) as com.dd.plist.NSArray
        val rootContents = rootResponse.objectAtIndex(3) as com.dd.plist.NSDictionary
        assertTrue(rootContents.objectForKey("custom-folder") != null)
        val nestedResponse = ApplePropertyListCodec.parseObject(DeviceLinkFraming.readFrame(wire)) as com.dd.plist.NSArray
        val nestedContents = nestedResponse.objectAtIndex(3) as com.dd.plist.NSDictionary
        assertTrue(nestedContents.isEmpty())
    }

    @Test
    fun marksDeviceRejectedRestoreAsFailure() {
        val backup = bundle()
        val output = ByteArrayOutputStream()
        val channel = DeviceLinkChannel.fromStreams(
            ByteArrayInputStream(deviceInput(emptyList(), finalErrorCode = 205)),
            output,
            Closeable {}
        )

        val result = MobileBackup2DeviceLinkRestoreClient.restore(
            channel, service, false, "device", ".", backup, 10_000_000L
        )

        assertEquals(MobileBackup2DeviceLinkRestoreClient.Outcome.DEVICE_REJECTED, result.outcome)
        assertEquals(205L, result.operation.errorCode)
    }

    @Test
    fun rejectsDeviceUdidAsSparseBackupSourceIdentifier() {
        val backup = bundle()
        val input = ByteArrayInputStream(byteArrayOf())
        val channel = DeviceLinkChannel.fromStreams(input, ByteArrayOutputStream(), Closeable {})
        try {
            MobileBackup2DeviceLinkRestoreClient.restore(
                channel, service, false, "device-udid", "device-udid", backup, 10_000L
            )
            throw AssertionError("Expected sparse source identifier guard")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun blocksMissingServiceTlsAndUnknownDeviceLinkCommands() {
        val backup = bundle()
        val input = ByteArrayOutputStream().also {
            frame(it, listOf("DLMessageVersionExchange", 400, 0))
            frame(it, listOf("DLMessageDeviceReady"))
            frame(it, listOf(
                "DLMessageProcessMessage",
                mapOf("MessageName" to "Response", "ErrorCode" to 0, "ProtocolVersion" to 2.1)
            ))
            frame(it, listOf("DLMessageUnknown"))
        }.toByteArray()
        val channel = DeviceLinkChannel.fromStreams(ByteArrayInputStream(input), ByteArrayOutputStream(), Closeable {})
        try {
            MobileBackup2DeviceLinkRestoreClient.restore(
                channel,
                service.copy(sslEnabled = true),
                serviceTlsEstablished = false,
                "device",
                "device",
                backup,
                10_000L
            )
            throw AssertionError("Expected service TLS blocker")
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun ByteArray.indexOfSubsequence(pattern: ByteArray): Int {
        if (pattern.isEmpty()) return 0
        for (start in 0..size - pattern.size) {
            if (copyOfRange(start, start + pattern.size).contentEquals(pattern)) return start
        }
        return -1
    }
}
