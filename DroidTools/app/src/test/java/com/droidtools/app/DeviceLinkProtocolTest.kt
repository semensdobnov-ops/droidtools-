package com.droidtools.app

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class DeviceLinkProtocolTest {
    @Test
    fun encodesAndDecodesProcessMessageEnvelope() {
        val message = DeviceLinkProtocol.createHello(listOf(2.0, 2.1))
        val encoded = DeviceLinkProtocol.encodeProcessMessage(message)
        val decoded = DeviceLinkProtocol.decodeProcessMessage(encoded)

        assertEquals("Hello", decoded.objectForKey("MessageName").toString())
        val versions = decoded.objectForKey("SupportedProtocolVersions") as com.dd.plist.NSArray
        assertEquals(2, versions.count())
        assertEquals("2.0", versions.objectAtIndex(0).toString())
        assertEquals("2.1", versions.objectAtIndex(1).toString())
    }

    @Test
    fun writesAndReadsFramedProcessMessage() {
        val output = ByteArrayOutputStream()
        DeviceLinkProtocol.writeProcessMessage(
            output,
            DeviceLinkProtocol.createHello(listOf(2.0))
        )
        val decoded = DeviceLinkProtocol.readProcessMessage(ByteArrayInputStream(output.toByteArray()))
        assertEquals("Hello", decoded.objectForKey("MessageName").toString())
    }

    @Test
    fun rejectsWrongEnvelopeCommand() {
        val payload = ApplePropertyListCodec.encodeObject(
            listOf("DLMessagePing", "hello"),
            ApplePropertyListCodec.Format.BINARY
        )
        expectIllegalArgument { DeviceLinkProtocol.decodeProcessMessage(payload) }
    }

    @Test
    fun rejectsWrongEnvelopeBody() {
        val payload = ApplePropertyListCodec.encodeObject(
            listOf("DLMessageProcessMessage", "not-a-dictionary"),
            ApplePropertyListCodec.Format.BINARY
        )
        expectIllegalArgument { DeviceLinkProtocol.decodeProcessMessage(payload) }
    }

    @Test
    fun createsHelloWithCallerSuppliedVersions() {
        val hello = DeviceLinkProtocol.createHello(listOf(2.0, 2.1))
        assertEquals("Hello", hello["MessageName"])
        assertEquals(listOf(2.0, 2.1), hello["SupportedProtocolVersions"])
    }

    @Test
    fun rejectsInvalidSupportedVersions() {
        expectIllegalArgument { DeviceLinkProtocol.createHello(emptyList()) }
        expectIllegalArgument { DeviceLinkProtocol.createHello(listOf(0.0)) }
        expectIllegalArgument { DeviceLinkProtocol.createHello(listOf(Double.NaN)) }
    }

    @Test
    fun parsesSuccessfulHelloResponse() {
        val bytes = ApplePropertyListCodec.encodeDictionary(
            mapOf("MessageName" to "Response", "ErrorCode" to 0, "ProtocolVersion" to 2.1),
            ApplePropertyListCodec.Format.BINARY
        )
        val response = ApplePropertyListCodec.parseDictionary(bytes)
        val parsed = DeviceLinkProtocol.parseHelloResponse(response)
        assertEquals(2.1, parsed.protocolVersion, 0.000001)
    }

    @Test
    fun rejectsNonzeroHelloErrorCode() {
        val bytes = ApplePropertyListCodec.encodeDictionary(
            mapOf("MessageName" to "Response", "ErrorCode" to 1),
            ApplePropertyListCodec.Format.BINARY
        )
        expectIllegalArgument {
            DeviceLinkProtocol.parseHelloResponse(ApplePropertyListCodec.parseDictionary(bytes))
        }
    }

    @Test
    fun rejectsWrongHelloResponseName() {
        val bytes = ApplePropertyListCodec.encodeDictionary(
            mapOf("MessageName" to "Hello", "ErrorCode" to 0, "ProtocolVersion" to 2.0),
            ApplePropertyListCodec.Format.BINARY
        )
        expectIllegalArgument {
            DeviceLinkProtocol.parseHelloResponse(ApplePropertyListCodec.parseDictionary(bytes))
        }
    }


    @Test
    fun parsesCompatibleDeviceLinkVersionExchange() {
        val payload = ApplePropertyListCodec.encodeObject(
            listOf("DLMessageVersionExchange", 400, 0),
            ApplePropertyListCodec.Format.BINARY
        )
        val version = DeviceLinkProtocol.parseVersionExchange(payload)
        assertEquals(400L, version.major)
        assertEquals(0L, version.minor)
    }

    @Test
    fun encodesDeviceLinkVersionExchangeReply() {
        val payload = DeviceLinkProtocol.encodeVersionExchangeReply(400L)
        val root = ApplePropertyListCodec.parseObject(payload) as com.dd.plist.NSArray
        assertEquals("DLMessageVersionExchange", root.objectAtIndex(0).toString())
        assertEquals("DLVersionsOk", root.objectAtIndex(1).toString())
        assertEquals("400", root.objectAtIndex(2).toString())
    }

    @Test
    fun rejectsNewerDeviceLinkVersion() {
        val payload = ApplePropertyListCodec.encodeObject(
            listOf("DLMessageVersionExchange", 401, 0),
            ApplePropertyListCodec.Format.BINARY
        )
        expectIllegalArgument { DeviceLinkProtocol.parseVersionExchange(payload) }
    }

    @Test
    fun validatesDeviceReadyMessage() {
        val payload = ApplePropertyListCodec.encodeObject(
            listOf("DLMessageDeviceReady"),
            ApplePropertyListCodec.Format.BINARY
        )
        DeviceLinkProtocol.validateDeviceReady(payload)
    }

    @Test
    fun rejectsUnexpectedDeviceReadyMessage() {
        val payload = ApplePropertyListCodec.encodeObject(
            listOf("DLMessagePing", "ready"),
            ApplePropertyListCodec.Format.BINARY
        )
        expectIllegalArgument { DeviceLinkProtocol.validateDeviceReady(payload) }
    }

    @Test
    fun decodesFinalOperationResultFromDeviceLinkEnvelope() {
        val payload = DeviceLinkProtocol.encodeProcessMessage(
            mapOf(
                "ErrorCode" to 0,
                "ErrorDescription" to "OK",
                "Content" to "PosterBoard package accepted"
            )
        )
        val result = DeviceLinkProtocol.decodeOperationResult(payload)
        assertEquals(0L, result.errorCode)
        assertEquals(MobileBackup2OperationResult.Outcome.SUCCESS, result.outcome)
        assertEquals("OK", result.errorDescription)
        assertEquals("PosterBoard package accepted", result.content)
    }

    @Test
    fun rejectsNonResultMessageInsideDeviceLinkEnvelope() {
        val payload = DeviceLinkProtocol.encodeProcessMessage(
            mapOf("MessageName" to "Status", "Content" to "not final result")
        )
        expectIllegalArgument { DeviceLinkProtocol.decodeOperationResult(payload) }
    }

    private fun expectIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) { }
    }
}
