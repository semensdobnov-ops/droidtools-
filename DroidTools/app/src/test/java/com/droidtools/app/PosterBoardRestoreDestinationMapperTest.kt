package com.droidtools.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PosterBoardRestoreDestinationMapperTest {
    private val mappingBlocker =
        "Для файлов ещё не подтверждены целевые пути на iOS; автоматическая передача запрещена."

    private fun entry(
        path: String,
        role: PosterBoardRestoreFilePlan.Role,
        disposition: PosterBoardRestoreFilePlan.Disposition =
            PosterBoardRestoreFilePlan.Disposition.REQUIRES_DESTINATION_MAPPING
    ) = PosterBoardRestoreFilePlan.Entry(path, 1L, "00", role, disposition)

    private fun plan(vararg entries: PosterBoardRestoreFilePlan.Entry) =
        PosterBoardRestoreFilePlan.Plan("test", entries.toList(), entries.size.toLong(), false, listOf(mappingBlocker))

    private fun uuidFactory(): () -> String {
        var next = 1
        return {
            "00000000-0000-4000-8000-%012d".format(next++)
        }
    }

    @Test
    fun mapsCollectionsDescriptorForIos1878ToStructure61() {
        val result = PosterBoardRestoreDestinationMapper.map(
            plan(entry("descriptors/OLD-ID/Wallpaper.plist", PosterBoardRestoreFilePlan.Role.DESCRIPTOR)),
            "18.7.4",
            uuidFactory = uuidFactory(),
            wallpaperIdFactory = { 12345 }
        )
        assertTrue(result.mappingComplete)
        assertEquals(61, result.structureVersion)
        assertEquals("AppDomain-com.apple.PosterBoard", result.files.single().domain)
        assertTrue(result.files.single().destinationPath.contains(
            "PRBPosterExtensionDataStore/61/Extensions/com.apple.WallpaperKit.CollectionsPoster/descriptors/"
        ))
        assertTrue(result.files.single().destinationPath.endsWith("/Wallpaper.plist"))
        assertEquals(12345, result.files.single().wallpaperId)
        assertTrue(result.files.single().requiresIdentifierRewrite)
    }

    @Test
    fun routesVideoPhotosAndMercuryToTheirPosterExtensions() {
        var nextId = 12_345
        val result = PosterBoardRestoreDestinationMapper.map(
            plan(
                entry("video-descriptor/a/video.mov", PosterBoardRestoreFilePlan.Role.DESCRIPTOR),
                entry("photos-descriptors/b/photo.plist", PosterBoardRestoreFilePlan.Role.DESCRIPTOR),
                entry("mercury-descriptor/c/Wallpaper.plist", PosterBoardRestoreFilePlan.Role.DESCRIPTOR)
            ),
            "18.7.4",
            uuidFactory = uuidFactory(),
            wallpaperIdFactory = { nextId++ }
        )
        assertTrue(result.mappingComplete)
        assertEquals(3, result.files.size)
        assertTrue(result.files.count {
            it.destinationPath.contains("com.apple.PhotosUIPrivate.PhotosPosterProvider")
        } == 2)
        assertTrue(result.files.any { it.destinationPath.contains("com.apple.MercuryPoster") })
    }

    @Test
    fun containerFormatPreservesItsRelativePathWithoutIdRewrite() {
        val result = PosterBoardRestoreDestinationMapper.map(
            plan(entry(
                "container/Library/Application Support/PRBPosterExtensionDataStore/61/file.bin",
                PosterBoardRestoreFilePlan.Role.CONTAINER
            )),
            "18.7.4"
        )
        assertTrue(result.mappingComplete)
        assertEquals(
            "Library/Application Support/PRBPosterExtensionDataStore/61/file.bin",
            result.files.single().destinationPath
        )
        assertNull(result.files.single().wallpaperId)
        assertNull(result.files.single().destinationDescriptorUuid)
    }

    @Test
    fun orderedDescriptorsReceiveDescendingWallpaperIds() {
        val result = PosterBoardRestoreDestinationMapper.map(
            plan(
                entry("ordered-descriptors/A/one.plist", PosterBoardRestoreFilePlan.Role.DESCRIPTOR),
                entry("ordered-descriptors/B/two.plist", PosterBoardRestoreFilePlan.Role.DESCRIPTOR)
            ),
            "18.7.4",
            uuidFactory = uuidFactory(),
            orderedStartFactory = { 20_000 }
        )
        assertTrue(result.mappingComplete)
        val ids = result.descriptors.associate { it.sourceId to it.wallpaperId }
        assertEquals(20_001, ids["A"])
        assertEquals(20_000, ids["B"])
        assertTrue(result.descriptors.all { it.ordered })
    }

    @Test
    fun blocksKnownPatchedIos1878BeforePayloadPreparation() {
        val result = PosterBoardRestoreDestinationMapper.map(
            plan(entry("descriptors/A/Wallpaper.plist", PosterBoardRestoreFilePlan.Role.DESCRIPTOR)),
            "18.7.8",
            uuidFactory = uuidFactory(),
            wallpaperIdFactory = { 12345 }
        )
        assertFalse(result.mappingComplete)
        assertTrue(result.blockers.any { it.contains("18.7.5–25.x") })
    }

    @Test
    fun usesStructure59ForIos16AndRejectsUnverifiedMajorVersions() {
        val source = plan(entry("descriptors/A/file.bin", PosterBoardRestoreFilePlan.Role.DESCRIPTOR))
        val ios16 = PosterBoardRestoreDestinationMapper.map(
            source, "16.7.10", uuidFactory = uuidFactory(), wallpaperIdFactory = { 12345 }
        )
        assertTrue(ios16.mappingComplete)
        assertEquals(59, ios16.structureVersion)

        val ios19 = PosterBoardRestoreDestinationMapper.map(source, "19.0")
        assertFalse(ios19.mappingComplete)
        assertNull(ios19.structureVersion)
        assertTrue(ios19.blockers.any { it.contains("не подтверждён") })
    }

    @Test
    fun blocksDatabaseUnknownAndUnsafePaths() {
        val result = PosterBoardRestoreDestinationMapper.map(
            plan(
                entry("container/db.sqlite", PosterBoardRestoreFilePlan.Role.DATABASE,
                    PosterBoardRestoreFilePlan.Disposition.BLOCKED_DATABASE),
                entry("unknown/file.bin", PosterBoardRestoreFilePlan.Role.UNKNOWN,
                    PosterBoardRestoreFilePlan.Disposition.BLOCKED_UNKNOWN),
                entry("../outside.bin", PosterBoardRestoreFilePlan.Role.DESCRIPTOR)
            ),
            "18.7.4"
        )
        assertFalse(result.mappingComplete)
        assertTrue(result.blockers.any { it.contains("База данных") })
        assertTrue(result.blockers.any { it.contains("Неизвестный тип") })
        assertTrue(result.blockers.any { it.contains("Небезопасный путь") })
    }

    @Test
    fun blocksDuplicateSourcesAndInvalidGeneratedUuids() {
        val result = PosterBoardRestoreDestinationMapper.map(
            plan(
                entry("descriptors/A/file.bin", PosterBoardRestoreFilePlan.Role.DESCRIPTOR),
                entry("descriptors/A/file.bin", PosterBoardRestoreFilePlan.Role.DESCRIPTOR)
            ),
            "18.7.4",
            uuidFactory = { "not-a-uuid" },
            wallpaperIdFactory = { 12345 }
        )
        assertFalse(result.mappingComplete)
        assertTrue(result.blockers.any { it.contains("повторяется исходный путь") })
    }

    @Test
    fun marksOnlyKnownPosterBoardIdFilesForRewrite() {
        val result = PosterBoardRestoreDestinationMapper.map(
            plan(
                entry("descriptor/A/com.apple.posterkit.provider.descriptor.identifier",
                    PosterBoardRestoreFilePlan.Role.DESCRIPTOR),
                entry("descriptor/A/com.apple.posterkit.provider.contents.userInfo",
                    PosterBoardRestoreFilePlan.Role.DESCRIPTOR),
                entry("descriptor/A/ordinary.dat", PosterBoardRestoreFilePlan.Role.DESCRIPTOR)
            ),
            "18.7.4",
            uuidFactory = uuidFactory(),
            wallpaperIdFactory = { 12345 }
        )
        assertTrue(result.mappingComplete)
        val flags = result.files.associate {
            it.destinationPath.substringAfterLast('/') to it.requiresIdentifierRewrite
        }
        assertEquals(true, flags["com.apple.posterkit.provider.descriptor.identifier"])
        assertEquals(true, flags["com.apple.posterkit.provider.contents.userInfo"])
        assertEquals(false, flags["ordinary.dat"])
    }
}
