package com.droidtools.app

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PosterBoardRestoreFilePlanVerifierTest {
    private fun tempDir(): File = Files.createTempDirectory("posterboard-plan-").toFile()

    private fun plan(path: String, bytes: ByteArray): PosterBoardRestoreFilePlan.Plan {
        val entry = PosterBoardRestoreFilePlan.Entry(
            sourcePath = path,
            sizeBytes = bytes.size.toLong(),
            sha256 = sha256(bytes),
            role = PosterBoardRestoreFilePlan.Role.DESCRIPTOR,
            disposition = PosterBoardRestoreFilePlan.Disposition.REQUIRES_DESTINATION_MAPPING
        )
        return PosterBoardRestoreFilePlan.Plan("test", listOf(entry), bytes.size.toLong(), false, emptyList())
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    @Test
    fun acceptsUnchangedPackageAndReportsVerifiedTotals() {
        val root = tempDir()
        try {
            val bytes = "posterboard".toByteArray()
            val file = File(root, "descriptors/id/data")
            file.parentFile!!.mkdirs()
            file.writeBytes(bytes)

            val result = PosterBoardRestoreFilePlanVerifier.verify(root, plan("descriptors/id/data", bytes))
            assertTrue(result.valid)
            assertEquals(1, result.verifiedFiles)
            assertEquals(bytes.size.toLong(), result.verifiedBytes)
            assertTrue(result.blockers.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsChangedContentEvenWhenFileSizeIsUnchanged() {
        val root = tempDir()
        try {
            val original = "original".toByteArray()
            val file = File(root, "descriptor.bin")
            file.writeBytes("modified".toByteArray())

            val result = PosterBoardRestoreFilePlanVerifier.verify(root, plan("descriptor.bin", original))
            assertFalse(result.valid)
            assertTrue(result.blockers.any { it.contains("содержимое") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsMissingAndUnexpectedFiles() {
        val root = tempDir()
        try {
            val bytes = byteArrayOf(1, 2, 3)
            File(root, "extra.bin").writeBytes(bytes)
            val result = PosterBoardRestoreFilePlanVerifier.verify(root, plan("expected.bin", bytes))
            assertFalse(result.valid)
            assertTrue(result.blockers.any { it.contains("отсутствуют") })
            assertTrue(result.blockers.any { it.contains("лишние") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsTraversalAndDuplicatePlanPaths() {
        val root = tempDir()
        try {
            val bytes = byteArrayOf(1)
            val entry = PosterBoardRestoreFilePlan.Entry(
                "../outside", 1, sha256(bytes),
                PosterBoardRestoreFilePlan.Role.DESCRIPTOR,
                PosterBoardRestoreFilePlan.Disposition.REQUIRES_DESTINATION_MAPPING
            )
            val duplicate = entry.copy(sourcePath = "safe.bin")
            val result = PosterBoardRestoreFilePlanVerifier.verify(
                root,
                PosterBoardRestoreFilePlan.Plan("test", listOf(entry, duplicate, duplicate), 3, false, emptyList())
            )
            assertFalse(result.valid)
            assertTrue(result.blockers.any { it.contains("Небезопасный путь") })
            assertTrue(result.blockers.any { it.contains("повторяется") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsSymbolicLinksWhenSupported() {
        val root = tempDir()
        try {
            val target = File(root, "target.bin")
            target.writeBytes(byteArrayOf(4, 5))
            val link = File(root, "link.bin")
            try {
                Files.createSymbolicLink(link.toPath(), target.toPath())
            } catch (_: Exception) {
                return
            }
            val result = PosterBoardRestoreFilePlanVerifier.verify(root, plan("link.bin", byteArrayOf(4, 5)))
            assertFalse(result.valid)
            assertTrue(result.blockers.any { it.contains("символическая ссылка") })
        } finally {
            root.deleteRecursively()
        }
    }
}
