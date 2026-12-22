package com.droidtools.app

import java.io.File
import java.security.MessageDigest

/**
 * Loads the checked local .tendies files and applies Nugget-compatible
 * descriptor ID rewrites before any MobileBackup2 manifest is created.
 */
internal object PosterBoardRestorePayloadBuilder {
    data class PreparedFile(
        val sourcePath: String,
        val domain: String,
        val destinationPath: String,
        val contents: ByteArray,
        val sourceSha256: String
    )

    data class Result(
        val complete: Boolean,
        val files: List<PreparedFile>,
        val totalBytes: Long,
        val blockers: List<String>,
        val notes: List<String>
    )

    fun prepare(
        root: File,
        plan: PosterBoardRestoreFilePlan.Plan,
        mapping: PosterBoardRestoreDestinationMapper.Result
    ): Result {
        val blockers = mapping.blockers.toMutableList()
        val notes = mapping.notes.toMutableList()
        if (!mapping.mappingComplete) {
            return Result(false, emptyList(), 0L, blockers.distinct(), notes)
        }

        val validation = PosterBoardRestoreFilePlanVerifier.verify(root, plan)
        if (!validation.valid) {
            blockers += validation.blockers
            return Result(false, emptyList(), 0L, blockers.distinct(), notes)
        }

        val bySource = plan.entries.associateBy { it.sourcePath }
        if (bySource.size != plan.entries.size) {
            blockers += "В плане есть повторяющиеся исходные пути."
        }
        val seen = mutableSetOf<String>()
        val prepared = mutableListOf<PreparedFile>()
        var totalBytes = 0L

        for (target in mapping.files) {
            if (!seen.add(target.sourcePath)) {
                blockers += "Путь назначения повторяется для исходного файла: ${target.sourcePath}"
                continue
            }
            val entry = bySource[target.sourcePath]
            if (entry == null) {
                blockers += "В плане отсутствует исходный файл: ${target.sourcePath}"
                continue
            }
            if (target.domain != MobileBackup2ManifestDb.POSTERBOARD_DOMAIN ||
                target.destinationPath.isBlank() ||
                target.destinationPath.startsWith('/') ||
                target.destinationPath.split('/').any { it.isBlank() || it == "." || it == ".." }
            ) {
                blockers += "Небезопасный путь назначения для ${target.sourcePath}"
                continue
            }

            val file = File(root, target.sourcePath)
            val bytes = try { file.readBytes() } catch (_: Exception) {
                blockers += "Не удалось прочитать файл пакета: ${target.sourcePath}"
                continue
            }
            if (bytes.size.toLong() != entry.sizeBytes) {
                blockers += "Размер файла изменился во время подготовки: ${target.sourcePath}"
                continue
            }
            val digest = sha256(bytes)
            if (!digest.equals(entry.sha256, ignoreCase = true)) {
                blockers += "SHA-256 файла не совпадает с планом: ${target.sourcePath}"
                continue
            }

            val output = try {
                if (target.requiresIdentifierRewrite) {
                    PosterBoardDescriptorIdentifierRewriter.rewrite(target, bytes).bytes
                } else {
                    bytes
                }
            } catch (error: Exception) {
                blockers += "Не удалось обновить метаданные ${target.sourcePath}: ${error.message ?: "ошибка"}"
                continue
            }

            try {
                totalBytes = Math.addExact(totalBytes, output.size.toLong())
            } catch (_: ArithmeticException) {
                blockers += "Переполнение размера подготовленных файлов."
                continue
            }
            if (totalBytes > 512L * 1024L * 1024L) {
                blockers += "Подготовленные файлы превышают лимит 512 МБ."
                continue
            }
            prepared += PreparedFile(
                sourcePath = target.sourcePath,
                domain = target.domain,
                destinationPath = target.destinationPath,
                contents = output,
                sourceSha256 = digest
            )
        }

        if (seen.size != plan.entries.size) {
            blockers += "Не все файлы пакета были сопоставлены (${seen.size}/${plan.entries.size})."
        }
        return Result(
            complete = blockers.isEmpty() && prepared.size == plan.entries.size,
            files = prepared,
            totalBytes = totalBytes,
            blockers = blockers.distinct(),
            notes = notes
        )
    }

    fun toManifestPayloads(files: List<PreparedFile>): List<MobileBackup2ManifestDb.FilePayload> =
        files.map {
            MobileBackup2ManifestDb.FilePayload(
                domain = it.domain,
                path = it.destinationPath,
                contents = it.contents
            )
        }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
