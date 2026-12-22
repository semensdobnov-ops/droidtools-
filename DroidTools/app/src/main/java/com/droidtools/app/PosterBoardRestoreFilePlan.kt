package com.droidtools.app

/**
 * Builds a deterministic, read-only inventory for a future PosterBoard restore.
 *
 * Source paths and hashes are preserved, but no destination path is guessed.
 * Every entry remains blocked from transfer until a separately verified
 * device-side mapping is supplied by a later implementation stage.
 */
internal object PosterBoardRestoreFilePlan {
    enum class Role { DESCRIPTOR, CONTAINER, DATABASE, UNKNOWN }
    enum class Disposition { REQUIRES_DESTINATION_MAPPING, BLOCKED_DATABASE, BLOCKED_UNKNOWN }

    data class Entry(
        val sourcePath: String,
        val sizeBytes: Long,
        val sha256: String,
        val role: Role,
        val disposition: Disposition
    )

    data class Plan(
        val packageId: String,
        val entries: List<Entry>,
        val totalBytes: Long,
        val canTransfer: Boolean,
        val blockers: List<String>
    )

    fun create(preflight: PosterBoardApplyPreflight.Result): Plan {
        val blockers = preflight.blockers.toMutableList()
        if (preflight.entries.isEmpty()) blockers += "В пакете нет файлов для плана передачи."

        val sorted = preflight.entries.sortedBy { it.relativePath }
        val entries = sorted.map { file ->
            val role = when (file.kind) {
                PosterBoardApplyPreflight.Kind.DESCRIPTOR -> Role.DESCRIPTOR
                PosterBoardApplyPreflight.Kind.CONTAINER -> Role.CONTAINER
                PosterBoardApplyPreflight.Kind.DATABASE -> Role.DATABASE
                PosterBoardApplyPreflight.Kind.OTHER -> Role.UNKNOWN
            }
            val disposition = when (role) {
                Role.DATABASE -> Disposition.BLOCKED_DATABASE
                Role.UNKNOWN -> Disposition.BLOCKED_UNKNOWN
                Role.DESCRIPTOR, Role.CONTAINER -> Disposition.REQUIRES_DESTINATION_MAPPING
            }
            if (role == Role.DATABASE) {
                blockers += "База данных PosterBoard исключена из передачи."
            }
            if (role == Role.UNKNOWN) {
                blockers += "Есть файлы без подтверждённой роли PosterBoard."
            }
            Entry(
                sourcePath = file.relativePath,
                sizeBytes = file.size,
                sha256 = file.sha256,
                role = role,
                disposition = disposition
            )
        }

        // Even a structurally clean package is not transferable until every
        // destination path has been confirmed against the target iOS version.
        if (entries.any {
                it.disposition == Disposition.REQUIRES_DESTINATION_MAPPING
            }) {
            blockers += "Для файлов ещё не подтверждены целевые пути на iOS; автоматическая передача запрещена."
        }

        val totalBytes = entries.fold(0L) { total, entry ->
            Math.addExact(total, entry.sizeBytes)
        }
        return Plan(
            packageId = preflight.packageId,
            entries = entries,
            totalBytes = totalBytes,
            canTransfer = blockers.isEmpty() && entries.isNotEmpty(),
            blockers = blockers.distinct()
        )
    }
}
