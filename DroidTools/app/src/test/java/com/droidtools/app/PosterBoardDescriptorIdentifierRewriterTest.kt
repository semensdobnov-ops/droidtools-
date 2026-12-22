package com.droidtools.app

import com.dd.plist.NSDictionary
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PosterBoardDescriptorIdentifierRewriterTest {
    private fun mapping(name: String, rewrite: Boolean = true, id: Int? = 12345) =
        PosterBoardRestoreDestinationMapper.FileMapping(
            sourcePath = "descriptor/old/$name",
            domain = "AppDomain-com.apple.PosterBoard",
            destinationPath = "Library/Application Support/PRBPosterExtensionDataStore/61/Extensions/" +
                "com.apple.WallpaperKit.CollectionsPoster/descriptors/new/$name",
            role = PosterBoardRestoreFilePlan.Role.DESCRIPTOR,
            sourceDescriptorId = "old",
            destinationDescriptorUuid = "new",
            wallpaperId = id,
            requiresIdentifierRewrite = rewrite
        )

    @Test
    fun rewritesDescriptorIdentifierAsUtf8DecimalNumber() {
        val result = PosterBoardDescriptorIdentifierRewriter.rewrite(
            mapping("com.apple.posterkit.provider.descriptor.identifier"),
            "11111".toByteArray(Charsets.UTF_8)
        )
        assertTrue(result.changed)
        assertArrayEquals("12345".toByteArray(Charsets.UTF_8), result.bytes)
    }

    @Test
    fun rewritesNestedUserInfoKeyInXmlAndPreservesXmlFormat() {
        val source = """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>nested</key><dict><key>wallpaperRepresentingIdentifier</key><integer>11111</integer></dict></dict></plist>"""
            .toByteArray(Charsets.UTF_8)
        val result = PosterBoardDescriptorIdentifierRewriter.rewrite(
            mapping("com.apple.posterkit.provider.contents.userInfo"), source
        )
        assertTrue(result.changed)
        assertEquals(ApplePropertyListCodec.Format.XML, ApplePropertyListCodec.detectFormat(result.bytes))
        val root = ApplePropertyListCodec.parseDictionary(result.bytes)
        val nested = root.objectForKey("nested") as NSDictionary
        assertEquals("12345", nested.objectForKey("wallpaperRepresentingIdentifier").toString())
    }

    @Test
    fun rewritesUserInfoInBinaryPlistAndPreservesBinaryFormat() {
        val source = ApplePropertyListCodec.encodeDictionary(
            mapOf(
                "wallpaperRepresentingIdentifier" to 11111,
                "other" to "preserve"
            ),
            ApplePropertyListCodec.Format.BINARY
        )
        val result = PosterBoardDescriptorIdentifierRewriter.rewrite(
            mapping("com.apple.posterkit.provider.contents.userInfo"), source
        )
        assertTrue(result.changed)
        assertEquals(ApplePropertyListCodec.Format.BINARY, ApplePropertyListCodec.detectFormat(result.bytes))
        val root = ApplePropertyListCodec.parseDictionary(result.bytes)
        assertEquals("12345", root.objectForKey("wallpaperRepresentingIdentifier").toString())
        assertEquals("preserve", root.objectForKey("other").toString())
    }

    @Test
    fun rewritesWallpaperPlistRootIdentifierAndPreservesOtherValues() {
        val source = ApplePropertyListCodec.encodeDictionary(
            mapOf("identifier" to 11111, "name" to "Aurora"),
            ApplePropertyListCodec.Format.XML
        )
        val result = PosterBoardDescriptorIdentifierRewriter.rewrite(
            mapping("Wallpaper.plist"), source
        )
        val root = ApplePropertyListCodec.parseDictionary(result.bytes)
        assertEquals("12345", root.objectForKey("identifier").toString())
        assertEquals("Aurora", root.objectForKey("name").toString())
    }

    @Test
    fun leavesUnrelatedFileBytesUnchanged() {
        val source = byteArrayOf(1, 2, 3, 4)
        val result = PosterBoardDescriptorIdentifierRewriter.rewrite(
            mapping("ordinary.dat", rewrite = false, id = null), source
        )
        assertFalse(result.changed)
        assertArrayEquals(source, result.bytes)
    }

    @Test
    fun rejectsMissingWallpaperIdAndMalformedOrMissingUserInfoKey() {
        expectIllegalArgument {
            PosterBoardDescriptorIdentifierRewriter.rewrite(
                mapping("Wallpaper.plist", id = null),
                byteArrayOf(1)
            )
        }
        expectIllegalArgument {
            PosterBoardDescriptorIdentifierRewriter.rewrite(
                mapping("com.apple.posterkit.provider.contents.userInfo"),
                "not a plist".toByteArray(Charsets.UTF_8)
            )
        }
        val missingKey = ApplePropertyListCodec.encodeDictionary(
            mapOf("unrelated" to 1),
            ApplePropertyListCodec.Format.XML
        )
        expectIllegalArgument {
            PosterBoardDescriptorIdentifierRewriter.rewrite(
                mapping("com.apple.posterkit.provider.contents.userInfo"),
                missingKey
            )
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
