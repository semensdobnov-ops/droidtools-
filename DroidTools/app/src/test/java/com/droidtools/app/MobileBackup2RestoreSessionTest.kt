package com.droidtools.app

import com.dd.plist.NSDictionary
import org.junit.Assert.*
import org.junit.Test

class MobileBackup2RestoreSessionTest {
    private class FakeChannel(
        private val response: NSDictionary,
        private val sendFailure: RuntimeException? = null
    ) : DeviceLinkMessageChannel {
        var sent: Map<String, *>? = null
        var receiveCount = 0

        override fun sendProcessMessage(message: Map<String, *>) {
            sendFailure?.let { throw it }
            sent = message
        }

        override fun receiveProcessMessage(): NSDictionary {
            receiveCount++
            return response
        }
    }

    private fun response(code: Int, error: String? = null): NSDictionary {
        val values = mutableMapOf<String, Any>(
            "MessageName" to "Response",
            "ErrorCode" to code
        )
        if (error != null) values["Error"] = error
        return ApplePropertyListCodec.parseDictionary(
            ApplePropertyListCodec.encodeDictionary(values, ApplePropertyListCodec.Format.BINARY)
        )
    }

    @Test
    fun sendsRestoreAndRecordsAcceptedResponse() {
        val channel = FakeChannel(response(0))
        val session = MobileBackup2RestoreSession(
            channel, "target-id", "source-id", mapOf<String, Any>("isEncrypted" to false)
        )

        val result = session.exchange()

        assertTrue(result.accepted)
        assertEquals(0L, result.response.errorCode)
        assertEquals(MobileBackup2RestoreSession.State.ACCEPTED, session.state)
        assertEquals("Restore", channel.sent?.get("MessageName"))
        assertEquals("target-id", channel.sent?.get("TargetIdentifier"))
        assertEquals("source-id", channel.sent?.get("SourceIdentifier"))
        assertEquals(1, channel.receiveCount)
    }

    @Test
    fun recordsDeviceRejectionWithoutTreatingItAsTransportFailure() {
        val channel = FakeChannel(response(14, "Rejected"))
        val session = MobileBackup2RestoreSession(channel, "target", "source", emptyMap<String, Any>())

        val result = session.exchange()

        assertFalse(result.accepted)
        assertEquals("Rejected", result.response.error)
        assertEquals(MobileBackup2RestoreSession.State.REJECTED, session.state)
    }

    @Test
    fun sessionCanOnlyExchangeOnce() {
        val session = MobileBackup2RestoreSession(
            FakeChannel(response(0)), "target", "source", emptyMap<String, Any>()
        )
        session.exchange()

        try {
            session.exchange()
            fail("Expected one-shot session check")
        } catch (_: IllegalStateException) {
            assertEquals(MobileBackup2RestoreSession.State.ACCEPTED, session.state)
        }
    }

    @Test
    fun recordsFailureWhenSendingFails() {
        val channel = FakeChannel(response(0), IllegalStateException("send failed"))
        val session = MobileBackup2RestoreSession(channel, "target", "source", emptyMap<String, Any>())

        try {
            session.exchange()
            fail("Expected send failure")
        } catch (expected: IllegalStateException) {
            assertEquals("send failed", expected.message)
            assertEquals(MobileBackup2RestoreSession.State.FAILED, session.state)
            assertEquals(0, channel.receiveCount)
        }
    }

    @Test
    fun rejectsInvalidIdentifiersBeforeSending() {
        val channel = FakeChannel(response(0))
        val session = MobileBackup2RestoreSession(channel, " ", "source", emptyMap<String, Any>())

        try {
            session.exchange()
            fail("Expected identifier validation")
        } catch (_: IllegalArgumentException) {
            assertEquals(MobileBackup2RestoreSession.State.FAILED, session.state)
            assertNull(channel.sent)
        }
    }
}
