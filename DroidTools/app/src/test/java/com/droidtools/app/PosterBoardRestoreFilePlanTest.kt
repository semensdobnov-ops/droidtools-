package com.droidtools.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PosterBoardRestoreFilePlanTest {
    private fun preflight(
        entries: List<PosterBoardApplyPreflight.FileEntry>,
        blockers: List<String> = emptyList()
    ) = PosterBoardApplyPreflight.Result(
        readyForMapping = blockers.isEmpty(),
        packageId = "package-1",
        fileCount = entries.size,
        totalBytes = entries.sumOf { it.size },
        descriptorIds = emptyList(),
        hasContainer = entries.any { it.kind == PosterBoardApplyPreflight.Kind.CONTAINER },
        containsDatabase = entries.any { it.kind == PosterBoardApplyPreflight.Kind.DATABASE },
        entries = entries,
        blockers = blockers,
        notes = emptyList()
    )

    private fun entry(path: String, size: Long, kind: PosterBoardApplyPreflight.Kind) =
        PosterBoardApplyPreflight.FileEntry(path, size, "a".repeat(64), kind)

    @Test
    fun createsStableSortedPlanWithoutGuessingDestinationPaths() {
        val result = PosterBoardRestoreFilePlan.create(
            preflight(
                listOf(
                    entry("container/B", 20, PosterBoardApplyPreflight.Kind.CONTAINER),
                    entry("descriptors/ID/a", 10, PosterBoardApplyPreflight.Kind.DESCRIPTOR)
                )
            )
        )

        assertEquals(listOf("container/B", "descriptors/ID/a"), result.entries.map { it.sourcePath })
        assertEquals(30L, result.totalBytes)
        assertFalse(result.canTransfer)
        assertTrue(result.blockers.any { it.contains("целевые пути") })
        assertTrue(result.entries.all {
            it.disposition == PosterBoardRestoreFilePlan.Disposition.REQUIRES_DESTINATION_MAPPING
        })
    }

    @Test
    fun blocksDatabaseAndUnknownFiles() {
        val result = PosterBoardRestoreFilePlan.create(
            preflight(
                listOf(
                    entry("database.sqlite3", 5, PosterBoardApplyPreflight.Kind.DATABASE),
                    entry("misc.bin", 7, PosterBoardApplyPreflight.Kind.OTHER)
                )
            )
        )

        assertFalse(result.canTransfer)
        assertEquals(
            listOf(
                PosterBoardRestoreFilePlan.Disposition.BLOCKED_DATABASE,
                PosterBoardRestoreFilePlan.Disposition.BLOCKED_UNKNOWN
            ),
            result.entries.map { it.disposition }
        )
        assertEquals(12L, result.totalBytes)
    }

    @Test
    fun preservesExistingPreflightBlockers() {
        val result = PosterBoardRestoreFilePlan.create(
            preflight(
                listOf(entry("descriptors/ID/a", 1, PosterBoardApplyPreflight.Kind.DESCRIPTOR)),
                blockers = listOf("Исходная проверка не пройдена.")
            )
        )
        assertFalse(result.canTransfer)
        assertTrue(result.blockers.contains("Исходная проверка не пройдена."))
    }

    @Test
    fun emptyPackageCannotProduceTransferablePlan() {
        val result = PosterBoardRestoreFilePlan.create(preflight(emptyList()))
        assertFalse(result.canTransfer)
        assertTrue(result.entries.isEmpty())
        assertTrue(result.blockers.isNotEmpty())
    }
}
