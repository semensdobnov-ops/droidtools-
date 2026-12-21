package com.droidtools.app

import java.io.InputStream
import java.util.zip.ZipInputStream

/** Read-only validator for Nugget PosterBoard .tendies archives. */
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
                    val rawName = entry.name.replace('\\', '/')
                    val normalized = rawName.removePrefix("./")
                    require(!normalized.startsWith("/") &&
                        !normalized.split('/').any { it == ".." }) {
                        "Архив содержит небезопасный путь: $rawName"
                    }
                    val lower = normalized.lowercase()
                    if (lower.contains("container")) hasContainer = true
                    if (normalized.contains(DATABASE_NAME, ignoreCase = true)) hasDatabase = true

                    fun collectDescriptor(marker: String) {
                        val index = lower.indexOf(marker)
                        if (index < 0) return
                        val tail = normalized.substring(index + marker.length)
                        val parts = tail.split('/').filter { it.isNotBlank() }
                        if (parts.size == 1 && normalized.endsWith('/')) descriptors.add(parts.first())
                    }
                    collectDescriptor("descriptor/")
                    collectDescriptor("descriptors/")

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
                "Внутри найдена база PosterBoard. Такой архив может заменить данные обоев; " +
                    "не применяй его без отдельной резервной копии."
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
    }
}
