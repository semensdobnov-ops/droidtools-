package com.droidtools.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class IpaPackageInspectorTest {
    @Test
    fun readsMainAppMetadataAndSignatureMarkers() {
        val file = createIpa(
            mapOf(
                "Payload/Demo.app/Info.plist" to infoPlist(),
                "Payload/Demo.app/embedded.mobileprovision" to byteArrayOf(1, 2, 3),
                "Payload/Demo.app/_CodeSignature/CodeResources" to byteArrayOf(4, 5),
                "Payload/Demo.app/PlugIns/DemoExtension.appex/Info.plist" to infoPlist("com.example.demo.extension")
            )
        )

        try {
            val result = IpaPackageInspector.inspect(file, "demo.ipa")
            assertEquals("Demo", result.displayName)
            assertEquals("com.example.demo", result.bundleId)
            assertEquals("1.2.3", result.version)
            assertEquals("18.0", result.minimumIosVersion)
            assertEquals(1, result.extensionCount)
            assertTrue(result.hasProvisioningProfile)
            assertTrue(result.hasCodeResources)
            assertTrue(result.appearsSigned)
        } finally {
            file.delete()
        }
    }

    @Test
    fun reportsUnsignedArchiveWithoutTreatingItAsSigned() {
        val file = createIpa(
            mapOf("Payload/Demo.app/Info.plist" to infoPlist())
        )
        try {
            val result = IpaPackageInspector.inspect(file, "unsigned.ipa")
            assertFalse(result.hasProvisioningProfile)
            assertFalse(result.hasCodeResources)
            assertFalse(result.appearsSigned)
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsArchiveWithoutMainApp() {
        val file = createIpa(mapOf("readme.txt" to "not an app".toByteArray()))
        try {
            expectIllegalArgument { IpaPackageInspector.inspect(file, "bad.ipa") }
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsUnsafeZipPaths() {
        val file = createIpa(
            mapOf(
                "Payload/Demo.app/Info.plist" to infoPlist(),
                "../outside.txt" to byteArrayOf(1)
            )
        )
        try {
            expectIllegalArgument { IpaPackageInspector.inspect(file, "unsafe.ipa") }
        } finally {
            file.delete()
        }
    }

    private fun infoPlist(bundleId: String = "com.example.demo"): ByteArray =
        ApplePropertyListCodec.encodeDictionary(
            mapOf(
                "CFBundleIdentifier" to bundleId,
                "CFBundleDisplayName" to "Demo",
                "CFBundleShortVersionString" to "1.2.3",
                "CFBundleVersion" to "45",
                "MinimumOSVersion" to "18.0",
                "DTPlatformName" to "iphoneos"
            ),
            ApplePropertyListCodec.Format.XML
        )

    private fun createIpa(entries: Map<String, ByteArray>): File {
        val file = File.createTempFile("droidtools-ipa-test-", ".ipa")
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun expectIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }
}
