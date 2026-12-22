package com.droidtools.app

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PosterBoardRestorePipelineTest {
    @Test
    fun preparesDescriptorPackageAsMobileBackup2BundleOffline() {
        val root = Files.createTempDirectory("posterboard-pipeline-").toFile()
        try {
            val packageDir = File(root, "package").apply { mkdirs() }
            val content = File(packageDir, "content").apply { mkdirs() }
            val descriptor = File(content, "descriptors/old/Wallpaper.plist")
            descriptor.parentFile!!.mkdirs()
            descriptor.writeBytes(
                ApplePropertyListCodec.encodeDictionary(
                    mapOf("identifier" to 11111, "name" to "Aurora"),
                    ApplePropertyListCodec.Format.XML
                )
            )
            val item = PocketPosterLibrary.Item(
                id = "test-package",
                fileName = "test.tendies",
                descriptorCount = 1,
                fileCount = 1,
                hasContainer = false,
                containsDatabase = false,
                directory = packageDir
            )

            val result = PosterBoardRestorePipeline.prepare(
                item = item,
                productVersion = "18.7.8",
                timestampSeconds = 1L,
                uuidFactory = { "00000000-0000-4000-8000-000000000001" },
                wallpaperIdFactory = { 12345 }
            )

            assertTrue(result.complete)
            assertEquals(61, result.structureVersion)
            assertEquals(1, result.sourceFileCount)
            assertEquals(1, result.preparedFileCount)
            assertEquals(1, result.destinationCount)
            assertEquals(1, result.descriptorCount)
            val bundle = requireNotNull(result.bundle)
            assertTrue(bundle.entries.containsKey("Manifest.mbdb"))
            assertTrue(bundle.entries.containsKey("Manifest.plist"))
            assertTrue(bundle.entries.containsKey("Status.plist"))
            assertTrue(bundle.entries.containsKey("Info.plist"))
            assertEquals(
                1,
                bundle.entries.keys.count { it.matches(Regex("[0-9a-f]{40}")) }
            )
            assertTrue(result.notes.any { it.contains("ещё не выполнялись") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsUnsupportedIosVersionBeforeBuildingBundle() {
        val root = Files.createTempDirectory("posterboard-pipeline-").toFile()
        try {
            val packageDir = File(root, "package").apply { mkdirs() }
            val content = File(packageDir, "content").apply { mkdirs() }
            val descriptor = File(content, "descriptors/old/file.bin")
            descriptor.parentFile!!.mkdirs()
            descriptor.writeBytes(byteArrayOf(1, 2, 3))
            val item = PocketPosterLibrary.Item(
                "test-package", "test.tendies", 1, 1, false, false, packageDir
            )

            val result = PosterBoardRestorePipeline.prepare(item, "19.0", timestampSeconds = 1L)

            assertFalse(result.complete)
            assertNull(result.bundle)
            assertTrue(result.blockers.any { it.contains("не подтверждён") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsChangedOrExtraFilesBeforeBundleCreation() {
        val root = Files.createTempDirectory("posterboard-pipeline-").toFile()
        try {
            val packageDir = File(root, "package").apply { mkdirs() }
            val content = File(packageDir, "content").apply { mkdirs() }
            val descriptor = File(content, "descriptors/old/file.bin")
            descriptor.parentFile!!.mkdirs()
            descriptor.writeBytes(byteArrayOf(1, 2, 3))
            val item = PocketPosterLibrary.Item(
                "test-package", "test.tendies", 1, 1, false, false, packageDir
            )
            File(content, "extra.bin").writeBytes(byteArrayOf(4))

            val result = PosterBoardRestorePipeline.prepare(item, "18.7.8", timestampSeconds = 1L)

            assertFalse(result.complete)
            assertNull(result.bundle)
            assertTrue(result.blockers.isNotEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}
