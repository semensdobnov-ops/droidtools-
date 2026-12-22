package com.droidtools.app

import com.dd.plist.NSDictionary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class ApplePropertyListCodecTest {
    @Test
    fun roundTripsXmlDictionary() {
        val encoded = ApplePropertyListCodec.encodeDictionary(
            mapOf("MessageName" to "Hello", "ProtocolVersion" to 2),
            ApplePropertyListCodec.Format.XML
        )
        assertEquals(ApplePropertyListCodec.Format.XML, ApplePropertyListCodec.detectFormat(encoded))
        val decoded = ApplePropertyListCodec.parseDictionary(encoded)
        assertEquals("Hello", decoded.objectForKey("MessageName").toString())
        assertEquals("2", decoded.objectForKey("ProtocolVersion").toString())
    }

    @Test
    fun roundTripsBinaryDictionary() {
        val encoded = ApplePropertyListCodec.encodeDictionary(
            mapOf("MessageName" to "Response", "ErrorCode" to 0),
            ApplePropertyListCodec.Format.BINARY
        )
        assertEquals(ApplePropertyListCodec.Format.BINARY, ApplePropertyListCodec.detectFormat(encoded))
        val decoded = ApplePropertyListCodec.parseDictionary(encoded)
        assertEquals("Response", decoded.objectForKey("MessageName").toString())
        assertEquals("0", decoded.objectForKey("ErrorCode").toString())
    }

    @Test
    fun rejectsNonDictionaryRoot() {
        val arrayPlist = """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><array><string>one</string><string>two</string></array></plist>""".toByteArray(Charsets.UTF_8)
        expectIllegalArgument { ApplePropertyListCodec.parseDictionary(arrayPlist) }
    }

    @Test
    fun rejectsEmptyAndOversizedInput() {
        expectIllegalArgument { ApplePropertyListCodec.parseDictionary(byteArrayOf()) }
        expectIllegalArgument {
            ApplePropertyListCodec.parseDictionary(byteArrayOf(1, 2, 3), maxBytes = 2)
        }
    }

    @Test
    fun rejectsNullValuesAndBlankKeys() {
        expectIllegalArgument {
            ApplePropertyListCodec.encodeDictionary(mapOf("x" to null), ApplePropertyListCodec.Format.XML)
        }
        expectIllegalArgument {
            ApplePropertyListCodec.encodeDictionary(mapOf(" " to "x"), ApplePropertyListCodec.Format.XML)
        }
    }

    @Test
    fun formatDetectionRejectsUnknownData() {
        assertNull(ApplePropertyListCodec.detectFormat(byteArrayOf(1, 2, 3)))
    }

    private fun expectIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) { }
    }
}
