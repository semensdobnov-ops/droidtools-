package com.droidtools.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class DeviceLinkFramingTest {
    @Test
    fun writesBigEndianLengthAndPayload() {
        val output = ByteArrayOutputStream()
        val payload = byteArrayOf(0x62, 0x70, 0x6c, 0x69, 0x73)
        DeviceLinkFraming.writeFrame(output, payload)
        assertArrayEquals(byteArrayOf(0, 0, 0, 5, 0x62, 0x70, 0x6c, 0x69, 0x73), output.toByteArray())
    }

    @Test
    fun readsFrameAndLeavesFollowingFrameUntouched() {
        val input = ByteArrayInputStream(byteArrayOf(0, 0, 0, 2, 7, 8, 0, 0, 0, 1, 9))
        assertArrayEquals(byteArrayOf(7, 8), DeviceLinkFraming.readFrame(input))
        assertArrayEquals(byteArrayOf(9), DeviceLinkFraming.readFrame(input))
    }

    @Test
    fun rejectsZeroLength() {
        expectIllegalArgument { DeviceLinkFraming.readFrame(ByteArrayInputStream(byteArrayOf(0, 0, 0, 0))) }
    }

    @Test
    fun rejectsOversizedLengthBeforeAllocatingPayload() {
        expectIllegalArgument {
            DeviceLinkFraming.readFrame(ByteArrayInputStream(byteArrayOf(0, 0, 0, 5)), 4)
        }
    }

    @Test
    fun rejectsTruncatedHeader() {
        try {
            DeviceLinkFraming.readFrame(ByteArrayInputStream(byteArrayOf(0, 0)))
            fail("Expected EOFException")
        } catch (_: EOFException) { }
    }

    @Test
    fun rejectsTruncatedPayload() {
        try {
            DeviceLinkFraming.readFrame(ByteArrayInputStream(byteArrayOf(0, 0, 0, 3, 1, 2)))
            fail("Expected EOFException")
        } catch (_: EOFException) { }
    }

    @Test
    fun enforcesWriteLimit() {
        expectIllegalArgument {
            DeviceLinkFraming.writeFrame(ByteArrayOutputStream(), byteArrayOf(1, 2), 1)
        }
    }

    private fun expectIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) { }
    }
}
