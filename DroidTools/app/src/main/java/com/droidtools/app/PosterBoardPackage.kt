package com.droidtools.app

import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

/** Read-only validator and safe local extractor for Nugget PosterBoard .tendies archives. */
data class PosterBoardPackageInfo(
    val fileName: String,
    val entryCount: Int,
    val descriptorCount: Int,
    val hasContainer: Boolean,
    val containsPosterBoardDatabase: Boolean,
    val descriptorFolders: List<String>,
    val warnings: List<String>
) {
    val isImportable: Boolean
        get() = (descriptorCount > 0 || hasContainer) && descriptorCount <= MAX_DESCRIPTORS

    companion object {
        const val MAX_DESCRIPTORS = 10
        private const val MAX_ENTRIES = 20_000
        private const val MAX_UNCOMPRESSED_BYTES = 512L * 1024L * 1024L
        private const val DATABASE_NAME = "PBFPosterExtensionDataStoreSQLiteDatabase.sqlite3"
        private val DESCRIPTOR_FOLDER = Regex("(?:^|/)(?:descriptor|descriptors)/([^/]+)/$", RegexOption.IGNORE_CASE)

        private fun safeEntryName(rawName: String): String {
            val name = rawName.replace('\\', '/')
            require(name.isNotBlank() && !name.startsWith("/") &&
                !Regex("^[A-Za-z]:").containsMatchIn(name) &&
                name.split('/').none { it == ".." || it == "." }) {
                "Архив содержит небезопасный путь: $rawName"
            }
            val segments = name.split('/').filter { it.isNotEmpty() }
            require(segments.isNotEmpty() && segments.none { it == ".." || it == "." } &&
                segments.none { segment -> segment.any { it.code < 0x20 || it == ':' } }) {
                "Архив содержит недопустимое имя элемента: $rawName"
            }
            return segments.joinToString("/")
        }

        fun inspect(input: InputStream, fileName: String): PosterBoardPackageInfo {
            var entryCount = 0
            var expandedBytes = 0L
            var hasContainer = false
            var hasDatabase = false
            val descriptors = linkedSetOf<String>()
            val warnings = mutableListOf<String>()
            val buffer = ByteArray(16 * 1024)

            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entryCount++
                    require(entryCount <= MAX_ENTRIES) {
                        "В архиве слишком много элементов (лимит $MAX_ENTRIES)."
                    }
                    val normalized = safeEntryName(entry.name)
                    val lower = normalized.lowercase()
                    if (lower.split('/').any { it == "__macosx" || it.startsWith(".") }) {
                        zip.closeEntry()
                        continue
                    }
                    if (lower.split('/').any { it == "container" }) hasContainer = true
                    if (lower.substringAfterLast('/') == DATABASE_NAME.lowercase()) hasDatabase = true
                    // ZIP archives often omit explicit directory entries. Count
                    // descriptor IDs from file paths as well as directory records.
                    val segments = normalized.trimEnd('/').split('/')
                    segments.forEachIndexed { index, segment ->
                        if (segment.contains("descriptor", ignoreCase = true)) {
                            segments.getOrNull(index + 1)
                                ?.takeIf { it.isNotBlank() }
                                ?.let { descriptors.add(it) }
                        }
                    }

                    var read = zip.read(buffer)
                    while (read >= 0) {
                        if (read > 0) {
                            expandedBytes += read
                            require(expandedBytes <= MAX_UNCOMPRESSED_BYTES) {
                                "Распакованный размер архива превышает безопасный лимит 512 МБ."
                            }
                        }
                        read = zip.read(buffer)
                    }
                    zip.closeEntry()
                }
            }

            if (hasDatabase) warnings.add(
                "Внутри найдена база PosterBoard. Её нельзя автоматически заменять без резервной копии базы устройства."
            )
            if (descriptors.size > MAX_DESCRIPTORS) warnings.add(
                "Найдено ${descriptors.size} дескрипторов. Nugget ограничивает импорт десятью."
            )
            if (descriptors.isEmpty() && !hasContainer) warnings.add(
                "Не найдена структура descriptor/descriptors или container, характерная для PosterBoard."
            )

            return PosterBoardPackageInfo(
                fileName, entryCount, descriptors.size, hasContainer, hasDatabase,
                descriptors.toList(), warnings
            )
        }

        /**
         * Extracts an already-inspected archive into app-private storage.
         * ZIP paths are canonicalized and checked before any file is written.
         */
        fun extractSafely(input: InputStream, destination: File): List<String> {
            require(!destination.exists() || destination.listFiles().isNullOrEmpty()) {
                "Папка импорта уже содержит данные."
            }
            require(destination.mkdirs() || destination.isDirectory) {
                "Не удалось создать папку локального импорта."
            }
            val root = destination.canonicalFile
            val rootPrefix = root.path + File.separator
            val extracted = mutableListOf<String>()
            val seen = hashSetOf<String>()
            var entries = 0
            var expandedBytes = 0L
            val buffer = ByteArray(16 * 1024)

            try {
                ZipInputStream(input.buffered()).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        entries++
                        require(entries <= MAX_ENTRIES) { "В архиве слишком много элементов." }
                        val relative = safeEntryName(entry.name)
                        require(seen.add(relative)) { "В архиве повторяется путь: $relative" }
                        val output = File(root, relative).canonicalFile
                        require(output.path.startsWith(rootPrefix)) {
                            "Элемент архива выходит за пределы папки импорта: ${entry.name}"
                        }
                        if (entry.isDirectory) {
                            require(output.mkdirs() || output.isDirectory) {
                                "Не удалось создать папку: $relative"
                            }
                        } else {
                            output.parentFile?.let {
                                require(it.mkdirs() || it.isDirectory) { "Не удалось создать папку для $relative" }
                            }
                            output.outputStream().buffered().use { sink ->
                                while (true) {
                                    val count = zip.read(buffer)
                                    if (count < 0) break
                                    if (count == 0) continue
                                    expandedBytes += count
                                    require(expandedBytes <= MAX_UNCOMPRESSED_BYTES) {
                                        "Распакованный размер архива превышает безопасный лимит 512 МБ."
                                    }
                                    sink.write(buffer, 0, count)
                                }
                            }
                            extracted.add(relative)
                        }
                        zip.closeEntry()
                    }
                }
                require(extracted.isNotEmpty()) { "В архиве нет файлов для импорта." }
                return extracted
            } catch (error: Exception) {
                destination.deleteRecursively()
                throw error
            }
        }
    }
}
