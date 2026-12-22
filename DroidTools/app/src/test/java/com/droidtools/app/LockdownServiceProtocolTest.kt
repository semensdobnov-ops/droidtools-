package com.droidtools.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LockdownServiceProtocolTest {
    @Test
    fun createsMobileBackup2StartServiceRequest() {
        val request = LockdownServiceProtocol.createStartServiceRequest()
        assertEquals("DroidTools", request["Label"])
        assertEquals("StartService", request["Request"])
        assertEquals("com.apple.mobilebackup2", request["Service"])
    }

    @Test
    fun rejectsBlankServiceAndLabel() {
        expectIllegalArgument { LockdownServiceProtocol.createStartServiceRequest("") }
        expectIllegalArgument { LockdownServiceProtocol.createStartServiceRequest(label = " ") }
    }

    @Test
    fun parsesSuccessfulServiceResponseWithSsl() {
        val bytes = ApplePropertyListCodec.encodeDictionary(
            mapOf(
                "Result" to "Success",
                "Port" to 12345,
                "EnableServiceSSL" to true
            ),
            ApplePropertyListCodec.Format.BINARY
        )
        val parsed = LockdownServiceProtocol.parseStartServiceResponse(bytes)
        assertEquals("com.apple.mobilebackup2", parsed.identifier)
        assertEquals(12345, parsed.port)
        assertTrue(parsed.sslEnabled)
    }

    @Test
    fun defaultsMissingSslFlagToFalse() {
        val bytes = ApplePropertyListCodec.encodeDictionary(
            mapOf("Result" to "Success", "Port" to 12345),
            ApplePropertyListCodec.Format.BINARY
        )
        assertFalse(LockdownServiceProtocol.parseStartServiceResponse(bytes).sslEnabled)
    }

    @Test
    fun rejectsFailedServiceResponse() {
        val bytes = ApplePropertyListCodec.encodeDictionary(
            mapOf("Result" to "Failure", "Error" to "InvalidService"),
            ApplePropertyListCodec.Format.BINARY
        )
        expectIllegalArgument { LockdownServiceProtocol.parseStartServiceResponse(bytes) }
    }

    @Test
    fun rejectsMissingOrInvalidPort() {
        val missing = ApplePropertyListCodec.encodeDictionary(
            mapOf("Result" to "Success"),
            ApplePropertyListCodec.Format.BINARY
        )
        val zero = ApplePropertyListCodec.encodeDictionary(
            mapOf("Result" to "Success", "Port" to 0),
            ApplePropertyListCodec.Format.BINARY
        )
        val tooLarge = ApplePropertyListCodec.encodeDictionary(
            mapOf("Result" to "Success", "Port" to 65536),
            ApplePropertyListCodec.Format.BINARY
        )
        expectIllegalArgument { LockdownServiceProtocol.parseStartServiceResponse(missing) }
        expectIllegalArgument { LockdownServiceProtocol.parseStartServiceResponse(zero) }
        expectIllegalArgument { LockdownServiceProtocol.parseStartServiceResponse(tooLarge) }
    }

    @Test
    fun rejectsNonBooleanSslFlag() {
        val bytes = ApplePropertyListCodec.encodeDictionary(
            mapOf("Result" to "Success", "Port" to 12345, "EnableServiceSSL" to "yes"),
            ApplePropertyListCodec.Format.BINARY
        )
        expectIllegalArgument { LockdownServiceProtocol.parseStartServiceResponse(bytes) }
    }

    private fun expectIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) { }
    }
}
