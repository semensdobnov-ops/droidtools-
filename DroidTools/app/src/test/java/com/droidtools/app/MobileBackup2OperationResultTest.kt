package com.droidtools.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileBackup2OperationResultTest {
    private fun result(values: Map<String, Any>) =
        ApplePropertyListCodec.parseDictionary(
            ApplePropertyListCodec.encodeDictionary(values, ApplePropertyListCodec.Format.BINARY)
        )

    @Test
    fun parsesSuccessfulResult() {
        val parsed = MobileBackup2OperationResult.parse(
            result(mapOf("ErrorCode" to 0, "Content" to "finished"))
        )
        assertEquals(0L, parsed.errorCode)
        assertEquals(MobileBackup2OperationResult.Outcome.SUCCESS, parsed.outcome)
        assertNull(parsed.errorDescription)
        assertEquals("finished", parsed.content)
    }

    @Test
    fun parsesFailureAndPreservesDetails() {
        val parsed = MobileBackup2OperationResult.parse(
            result(mapOf("ErrorCode" to 12, "ErrorDescription" to "Rejected", "Content" to "details"))
        )
        assertEquals(12L, parsed.errorCode)
        assertEquals(MobileBackup2OperationResult.Outcome.FAILURE, parsed.outcome)
        assertEquals("Rejected", parsed.errorDescription)
        assertEquals("details", parsed.content)
    }

    @Test
    fun rejectsMissingErrorCode() {
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2OperationResult.parse(result(mapOf("Content" to "no code")))
        }
    }

    @Test
    fun rejectsNegativeErrorCode() {
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2OperationResult.parse(result(mapOf("ErrorCode" to -1)))
        }
    }

    @Test
    fun rejectsWrongOptionalFieldTypes() {
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2OperationResult.parse(result(mapOf("ErrorCode" to 0, "ErrorDescription" to 4)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MobileBackup2OperationResult.parse(result(mapOf("ErrorCode" to 0, "Content" to false)))
        }
    }
}
