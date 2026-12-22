package com.droidtools.app

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/**
 * Revalidates a previously created restore file plan against the extracted
 * package immediately before any future transfer stage.
 *
 * This verifier is read-only. It rejects symlinks, path traversal, missing or
 * unexpected files, changed sizes, and changed SHA-256 digests.
 */
internal object PosterBoardRestoreFilePlanVerifier {
    data class Result(
        val valid: Boolean,
        val verifiedFiles: Int,
        val verifiedBytes: Long,
        val blockers: List<String>
    )

    fun verify(root: File, plan: PosterBoardRestoreFilePlan.Plan): Result {
        val blockers = mutableListOf<String>()
        if (!root.isDirectory) {
            return Result(false, 0, 0L, listOf("Папка пакета не найдена."))
        }

        val rootAbsolute = root.absoluteFile
        val rootCanonical = try {
            root.canonicalFile
        } catch (_: Exception) {
            return Result(false, 0, 0L, listOf("Не удалось проверить корневую папку пакета."))
        }
        if (rootAbsolute.path != rootCanonical.path) {
            blockers += "Корневая папка пакета проходит через символическую ссылку."
        }

        val expected = linkedMapOf<String, PosterBoardRestoreFilePlan.Entry>()
        for (entry in plan.entries) {
            if (!isSafeRelativePath(entry.sourcePath)) {
                blockers += "Небезопасный путь в плане: ${entry.sourcePath}"
                continue
            }
            if (expected.put(entry.sourcePath, entry) != null) {
                blockers += "В плане повторяется путь: ${entry.sourcePath}"
            }
        }

        val actual = linkedSetOf<String>()
        try {
            Files.walk(rootCanonical.toPath()).use { paths ->
                val iterator = paths.iterator()
                while (iterator.hasNext()) {
                    val path = iterator.next()
                    if (path == rootCanonical.toPath()) continue
                    if (Files.isSymbolicLink(path)) {
                        blockers += "В пакете обнаружена символическая ссылка."
                        continue
                    }
                    if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        val relative = rootCanonical.toPath().relativize(path)
                            .toString().replace(File.separatorChar, '/')
                        val segments = relative.split('/')
                        if (segments.any {
                                it.equals("__MACOSX", ignoreCase = true) || it.startsWith(".")
                            }) continue
                        actual += relative
                    }
                }
            }
        } catch (_: Exception) {
            blockers += "Не удалось полностью просканировать папку пакета."
        }

        val unexpected = actual - expected.keys
        if (unexpected.isNotEmpty()) {
            blockers += "После создания плана появились лишние файлы: ${unexpected.size}."
        }
        val missing = expected.keys - actual
        if (missing.isNotEmpty()) {
            blockers += "После создания плана отсутствуют файлы: ${missing.size}."
        }

        var verifiedFiles = 0
        var verifiedBytes = 0L
        for ((relative, entry) in expected) {
            if (relative !in actual) continue
            val file = File(rootCanonical, relative)
            val canonical = try {
                file.canonicalFile
            } catch (_: Exception) {
                blockers += "Не удалось проверить путь файла: $relative"
                continue
            }
            val expectedCanonical = File(rootCanonical, relative).absoluteFile
            if (canonical.path != expectedCanonical.path ||
                !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) {
                blockers += "Путь файла изменён или не является обычным файлом: $relative"
                continue
            }
            val size = try { Files.size(file.toPath()) } catch (_: Exception) {
                blockers += "Не удалось прочитать размер файла: $relative"
                continue
            }
            if (size != entry.sizeBytes) {
                blockers += "Изменился размер файла: $relative"
                continue
            }
            val digest = try {
                sha256(file)
            } catch (_: Exception) {
                blockers += "Не удалось повторно вычислить SHA-256: $relative"
                continue
            }
            if (!digest.equals(entry.sha256, ignoreCase = true)) {
                blockers += "Изменилось содержимое файла: $relative"
                continue
            }
            verifiedFiles++
            verifiedBytes = try {
                Math.addExact(verifiedBytes, size)
            } catch (_: ArithmeticException) {
                blockers += "Переполнение общего размера проверенных файлов."
                verifiedBytes
            }
        }

        return Result(
            valid = blockers.isEmpty() && verifiedFiles == plan.entries.size,
            verifiedFiles = verifiedFiles,
            verifiedBytes = verifiedBytes,
            blockers = blockers.distinct()
        )
    }

    private fun isSafeRelativePath(value: String): Boolean {
        if (value.isBlank() || value.startsWith('/') || value.startsWith('\\') ||
            value.contains('\\') || value.contains('\u0000')
        ) return false
        val parts = value.split('/')
        return parts.all { it.isNotBlank() && it != "." && it != ".." } &&
            !File(value).isAbsolute
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
