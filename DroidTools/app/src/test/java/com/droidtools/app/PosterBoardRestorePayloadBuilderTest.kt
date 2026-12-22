package com.droidtools.app

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PosterBoardRestorePayloadBuilderTest {
    @Test
    fun preparesMappedFilesAndRewritesWallpaperIdentifier() {
        val root = Files.createTempDirectory("posterboard-payload-").toFile()
        try {
            val source = File(root, "descriptor/old/Wallpaper.plist")
            source.parentFile!!.mkdirs()
            val original = ApplePropertyListCodec.encodeDictionary(
                mapOf("identifier" to 11111, "name" to "Aurora"),
                ApplePropertyListCodec.Format.XML
            )
            source.writeBytes(original)
            val plan = makePlan("descriptor/old/Wallpaper.plist", original)
            val mapping = PosterBoardRestoreDestinationMapper.map(
                plan,
                "18.7.8",
                uuidFactory = { "00000000-0000-4000-8000-000000000001" },
                wallpaperIdFactory = { 12345 }
            )
            val result = PosterBoardRestorePayloadBuilder.prepare(root, plan, mapping)
            assertTrue(result.complete)
            assertEquals(1, result.files.size)
            val changed = ApplePropertyListCodec.parseDictionary(result.files.single().contents)
            assertEquals("12345", changed.objectForKey("identifier").toString())
            assertEquals("Aurora", changed.objectForKey("name").toString())
            assertEquals(MobileBackup2ManifestDb.POSTERBOARD_DOMAIN, result.files.single().domain)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun blocksChangedPackageBeforeReadingRestorePayloads() {
        val root = Files.createTempDirectory("posterboard-payload-").toFile()
        try {
            val source = File(root, "descriptor/old/file.bin")
            source.parentFile!!.mkdirs()
            val original = byteArrayOf(1, 2, 3)
            source.writeBytes(original)
            val plan = makePlan("descriptor/old/file.bin", original)
            source.writeBytes(byteArrayOf(3, 2, 1))
            val mapping = PosterBoardRestoreDestinationMapper.map(
                plan,
                "18.7.8",
                uuidFactory = { "00000000-0000-4000-8000-000000000001" },
                wallpaperIdFactory = { 12345 }
            )
            val result = PosterBoardRestorePayloadBuilder.prepare(root, plan, mapping)
            assertFalse(result.complete)
            assertTrue(result.blockers.any { it.contains("SHA-256") || it.contains("содержимое") })
        } finally {
            root.deleteRecursively()
        }
    }

    private fun makePlan(path: String, bytes: ByteArray): PosterBoardRestoreFilePlan.Plan {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        return PosterBoardRestoreFilePlan.Plan(
            packageId = "test",
            entries = listOf(
                PosterBoardRestoreFilePlan.Entry(
                    path, bytes.size.toLong(), hash,
                    PosterBoardRestoreFilePlan.Role.DESCRIPTOR,
                    PosterBoardRestoreFilePlan.Disposition.REQUIRES_DESTINATION_MAPPING
                )
            ),
            totalBytes = bytes.size.toLong(),
            canTransfer = false,
            blockers = listOf(
                "Для файлов ещё не подтверждены целевые пути на iOS; автоматическая передача запрещена."
            )
        )
    }
}
