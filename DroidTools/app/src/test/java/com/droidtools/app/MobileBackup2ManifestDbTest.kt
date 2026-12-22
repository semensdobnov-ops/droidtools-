package com.droidtools.app

import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileBackup2ManifestDbTest {
    @Test
    fun writesMbdbHeaderAndContainsPosterBoardPaths() {
        val payload = MobileBackup2ManifestDb.FilePayload(
            MobileBackup2ManifestDb.POSTERBOARD_DOMAIN,
            "Library/PosterBoard/test.bin",
            byteArrayOf(1, 2, 3)
        )
        val bytes = MobileBackup2ManifestDb.build(listOf(payload), timestampSeconds = 1L)
        assertArrayEquals(byteArrayOf(0x6d, 0x62, 0x64, 0x62, 0x05, 0x00), bytes.copyOfRange(0, 6))
        val encoded = bytes.toString(Charsets.ISO_8859_1)
        assertTrue(encoded.contains("AppDomain-com.apple.PosterBoard"))
        assertTrue(encoded.contains("Library/PosterBoard"))
        assertTrue(encoded.contains("test.bin"))
    }

    @Test
    fun payloadFilenameUsesSha1OfDomainDashPath() {
        val domain = MobileBackup2ManifestDb.POSTERBOARD_DOMAIN
        val path = "Library/test.bin"
        val expected = MessageDigest.getInstance("SHA-1")
            .digest("$domain-$path".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertEquals(expected, MobileBackup2ManifestDb.payloadFileName(domain, path))
    }

    @Test
    fun rejectsUnsupportedDomainUnsafePathDuplicatesAndEmptyInput() {
        expectIllegalArgument { MobileBackup2ManifestDb.build(emptyList()) }
        expectIllegalArgument {
            MobileBackup2ManifestDb.build(
                listOf(MobileBackup2ManifestDb.FilePayload("HomeDomain", "Library/file", byteArrayOf(1)))
            )
        }
        expectIllegalArgument {
            MobileBackup2ManifestDb.build(
                listOf(MobileBackup2ManifestDb.FilePayload(
                    MobileBackup2ManifestDb.POSTERBOARD_DOMAIN, "../escape", byteArrayOf(1)
                ))
            )
        }
        val duplicate = MobileBackup2ManifestDb.FilePayload(
            MobileBackup2ManifestDb.POSTERBOARD_DOMAIN, "Library/file", byteArrayOf(1)
        )
        expectIllegalArgument { MobileBackup2ManifestDb.build(listOf(duplicate, duplicate)) }
    }

    @Test
    fun rejectsTimestampOutsideMbdbField() {
        val file = MobileBackup2ManifestDb.FilePayload(
            MobileBackup2ManifestDb.POSTERBOARD_DOMAIN, "Library/file", byteArrayOf(1)
        )
        expectIllegalArgument {
            MobileBackup2ManifestDb.build(listOf(file), timestampSeconds = 0x1_0000_0000L)
        }
    }

    private fun expectIllegalArgument(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }
}
