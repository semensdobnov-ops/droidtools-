package com.droidtools.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileBackup2BackupBundleBuilderTest {
    @Test
    fun createsManifestStatusInfoAndContentFiles() {
        val file = MobileBackup2ManifestDb.FilePayload(
            MobileBackup2ManifestDb.POSTERBOARD_DOMAIN,
            "Library/PosterBoard/wallpaper.bin",
            byteArrayOf(7, 8, 9)
        )
        val bundle = MobileBackup2BackupBundleBuilder.build(listOf(file), timestampSeconds = 1L)
        assertEquals(1, bundle.fileCount)
        assertTrue(bundle.entries.containsKey("Manifest.mbdb"))
        assertTrue(bundle.entries.containsKey("Manifest.plist"))
        assertTrue(bundle.entries.containsKey("Status.plist"))
        assertTrue(bundle.entries.containsKey("Info.plist"))
        val contentName = MobileBackup2ManifestDb.payloadFileName(file.domain, file.path)
        assertTrue(bundle.entries.containsKey(contentName))
        assertEquals(3, bundle.entries[contentName]!!.size)

        val manifest = ApplePropertyListCodec.parseDictionary(bundle.entries["Manifest.plist"]!!)
        assertTrue(manifest.objectForKey("BackupKeyBag") != null)
        assertEquals("9.1", manifest.objectForKey("Version").toString())
        assertEquals("20.0", manifest.objectForKey("SystemDomainsVersion").toString())

        val status = ApplePropertyListCodec.parseDictionary(bundle.entries["Status.plist"]!!)
        assertEquals("new", status.objectForKey("BackupState").toString())
        assertEquals("false", status.objectForKey("IsFullBackup").toString())
        assertEquals("finished", status.objectForKey("SnapshotState").toString())
        assertTrue(ApplePropertyListCodec.parseDictionary(bundle.entries["Info.plist"]!!).isEmpty())
    }

    @Test
    fun safelyWritesFlatMobileBackupDirectory() {
        val file = MobileBackup2ManifestDb.FilePayload(
            MobileBackup2ManifestDb.POSTERBOARD_DOMAIN, "Library/file.bin", byteArrayOf(1, 2)
        )
        val bundle = MobileBackup2BackupBundleBuilder.build(listOf(file), timestampSeconds = 1L)
        val destination = Files.createTempDirectory("droidtools-mb2-").toFile()
        destination.delete()
        try {
            bundle.writeToDirectory(destination)
            assertTrue(File(destination, "Manifest.mbdb").isFile)
            assertTrue(File(destination, "Status.plist").isFile)
            assertTrue(File(destination, MobileBackup2ManifestDb.payloadFileName(file.domain, file.path)).isFile)
        } finally {
            destination.deleteRecursively()
        }
    }
}
