package com.droidtools.app

import java.io.File
import java.security.MessageDigest

/**
 * Read-only preflight for a future PosterBoard-only MobileBackup2 restore.
 *
 * This class deliberately does not connect to a device, create a backup,
 * modify an archive, or write a restore manifest. It inventories the imported
 * package and rejects layouts that cannot yet be mapped safely.
 */
internal object PosterBoardApplyPreflight {
    private const val MAX_FILES = 20_000
    private const val MAX_TOTAL_BYTES = 512L * 1024L * 1024L
    private const val POSTERBOARD_DATABASE =
        "PBFPosterExtensionDataStoreSQLiteDatabase.sqlite3"

    enum class Kind { DESCRIPTOR, CONTAINER, DATABASE, OTHER }

    data class FileEntry(
        val relativePath: String,
        val size: Long,
        val sha256: String,
        val kind: Kind
    )

    data class Result(
        val readyForMapping: Boolean,
        val packageId: String,
        val fileCount: Int,
        val totalBytes: Long,
        val descriptorIds: List<String>,
        val hasContainer: Boolean,
        val containsDatabase: Boolean,
        val entries: List<FileEntry>,
        val blockers: List<String>,
        val notes: List<String>
    )

    /**
     * Inventories app-private extracted files. "readyForMapping" means only
     * that every file has a recognized structural role; it does NOT mean
     * that the device restore operation is supported or safe to execute.
     */
    fun inspect(item: PocketPosterLibrary.Item): Result {
        val blockers = mutableListOf<String>()
        val notes = mutableListOf<String>()
        val root = File(item.directory, "content")
        if (!root.isDirectory) {
            return Result(
                false, item.id, 0, 0L, emptyList(), false, false,
                emptyList(), listOf("Не найдена распакованная папка content."), emptyList()
            )
        }

        val canonicalRoot = root.canonicalFile
        val files = root.walkTopDown().filter { file ->
            if (!file.isFile) return@filter false
            val relative = try { file.relativeTo(root).invariantSeparatorsPath } catch (_: Exception) { return@filter false }
            relative.split('/').none { segment -> segment.equals("__MACOSX", ignoreCase = true) || segment.startsWith(".") }
        }.toList()
        if (files.isEmpty()) blockers += "В пакете нет файлов."
        if (files.size > MAX_FILES) blockers += "Количество файлов превышает лимит $MAX_FILES."

        var totalBytes = 0L
        val entries = mutableListOf<FileEntry>()
        val descriptorIds = linkedSetOf<String>()
        var hasContainer = false
        var containsDatabase = false

        for (file in files.take(MAX_FILES + 1)) {
            val canonical = try { file.canonicalFile } catch (_: Exception) {
                blockers += "Не удалось проверить путь одного из файлов."
                continue
            }
            if (!canonical.path.startsWith(canonicalRoot.path + File.separator)) {
                blockers += "Обнаружен файл за пределами папки пакета."
                continue
            }
            if (file.length() < 0L) {
                blockers += "Некорректный размер файла: ${file.name}"
                continue
            }
            totalBytes += file.length()
            if (totalBytes > MAX_TOTAL_BYTES) {
                blockers += "Общий размер файлов превышает лимит 512 МБ."
                break
            }

            val relative = canonical.relativeTo(canonicalRoot).invariantSeparatorsPath
            val segments = relative.split('/').filter { it.isNotBlank() }
            val lowerSegments = segments.map { it.lowercase() }
            val database = segments.lastOrNull()?.equals(POSTERBOARD_DATABASE, true) == true
            val container = lowerSegments.any { it == "container" }
            val descriptorIndex = lowerSegments.indexOfFirst {
                it.contains("descriptor")
            }
            val descriptorId = if (descriptorIndex >= 0) {
                segments.getOrNull(descriptorIndex + 1)
            } else null

            val kind = when {
                database -> {
                    containsDatabase = true
                    Kind.DATABASE
                }
                container -> {
                    hasContainer = true
                    Kind.CONTAINER
                }
                descriptorId != null -> {
                    descriptorIds += descriptorId
                    Kind.DESCRIPTOR
                }
                else -> Kind.OTHER
            }

            val digest = try {
                sha256(file)
            } catch (_: Exception) {
                blockers += "Не удалось вычислить SHA-256 для $relative."
                continue
            }
            entries += FileEntry(relative, file.length(), digest, kind)
        }

        if (descriptorIds.isEmpty() && !hasContainer) {
            blockers += "Не найдены дескрипторы или container PosterBoard."
        }
        if (descriptorIds.size > PosterBoardPackageInfo.MAX_DESCRIPTORS) {
            blockers += "Слишком много дескрипторов: ${descriptorIds.size}."
        }
        if (containsDatabase) {
            blockers += "Пакет содержит базу PosterBoard. Автоматическая замена базы отключена, чтобы не перезаписывать данные устройства."
        }
        val unmappedCount = entries.count { it.kind == Kind.OTHER }
        if (unmappedCount > 0) {
            blockers += "$unmappedCount файл(ов) не сопоставлены с подтверждённым путём PosterBoard. До проверки назначения пакет нельзя считать готовым к следующему этапу."
        }
        if (hasContainer) {
            notes += "Найден container. Его точное назначение и путь назначения нужно подтвердить по формату пакета Nugget."
        }
        if (descriptorIds.isNotEmpty()) {
            notes += "Найдены дескрипторы: ${descriptorIds.size}. UUID и wallpaper IDs пока не изменяются."
        }

        return Result(
            readyForMapping = blockers.isEmpty(),
            packageId = item.id,
            fileCount = entries.size,
            totalBytes = totalBytes,
            descriptorIds = descriptorIds.toList(),
            hasContainer = hasContainer,
            containsDatabase = containsDatabase,
            entries = entries,
            blockers = blockers.distinct(),
            notes = notes
        )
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
