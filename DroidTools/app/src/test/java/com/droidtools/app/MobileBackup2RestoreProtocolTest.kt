package com.droidtools.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileBackup2RestoreProtocolTest {
    private fun response(errorCode: Int = 0, error: String? = null) =
        ApplePropertyListCodec.parseDictionary(
            ApplePropertyListCodec.encodeDictionary(
                buildMap<String, Any> {
                    put("MessageName", "Response")
                    put("ErrorCode", errorCode)
                    if (error != null) put("Error", error)
                },
                ApplePropertyListCodec.Format.BINARY
            )
        )

    @Test
    fun createsRestoreRequestWithRequiredFields() {
        val request = MobileBackup2RestoreProtocol.createRestoreRequest(
            "device-udid", "backup-source", mapOf("RestoreShouldReboot" to false)
        )
        assertEquals("Restore", request["MessageName"])
        assertEquals("device-udid", request["TargetIdentifier"])
        assertEquals("backup-source", request["SourceIdentifier"])
        assertEquals(mapOf("RestoreShouldReboot" to false), request["Options"])
    }

    @Test
    fun rejectsBlankIdentifiers() {
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2RestoreProtocol.createRestoreRequest("", "source", emptyMap<String, Any>())
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2RestoreProtocol.createRestoreRequest("target", " ", emptyMap<String, Any>())
        }
    }

    @Test
    fun rejectsInvalidOrReservedOptions() {
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2RestoreProtocol.createRestoreRequest("target", "source", mapOf("" to true))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2RestoreProtocol.createRestoreRequest(
                "target", "source", mapOf("MessageName" to "Backup")
            )
        }
    }

    @Test
    fun parsesSuccessfulResponse() {
        val parsed = MobileBackup2RestoreProtocol.parseResponse(response())
        assertEquals(0L, parsed.errorCode)
        assertNull(parsed.error)
        MobileBackup2RestoreProtocol.requireAccepted(response())
    }

    @Test
    fun preservesRejectedResponseDetails() {
        val parsed = MobileBackup2RestoreProtocol.parseResponse(response(17, "Rejected"))
        assertEquals(17L, parsed.errorCode)
        assertEquals("Rejected", parsed.error)
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2RestoreProtocol.requireAccepted(response(17, "Rejected"))
        }
    }

    @Test
    fun rejectsWrongResponseType() {
        val wrong = ApplePropertyListCodec.parseDictionary(
            ApplePropertyListCodec.encodeDictionary(
                mapOf("MessageName" to "Status", "ErrorCode" to 0),
                ApplePropertyListCodec.Format.BINARY
            )
        )
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2RestoreProtocol.parseResponse(wrong)
        }
    }
}
