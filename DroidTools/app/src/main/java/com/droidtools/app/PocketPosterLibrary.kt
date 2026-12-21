package com.droidtools.app

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.Properties
import java.util.UUID

/**
 * Local Pocket Poster package library.
 *
 * Imported .tendies files are kept in app-private storage. This module does
 * not write to an attached Apple device or invoke a restore operation.
 */
internal object PocketPosterLibrary {
    data class Item(
        val id: String,
        val fileName: String,
        val descriptorCount: Int,
        val fileCount: Int,
        val hasContainer: Boolean,
        val containsDatabase: Boolean,
        val directory: File
    )

    fun importPackage(context: Context, input: InputStream, fileName: String): Item {
        val root = File(context.filesDir, "pocket-poster/packages")
        check(root.exists() || root.mkdirs()) { "Не удалось создать библиотеку Pocket Poster." }
        val id = UUID.randomUUID().toString()
        val packageDir = File(root, id)
        check(packageDir.mkdirs()) { "Не удалось создать папку пакета." }
        val archive = File(packageDir, "package.tendies")
        try {
            input.use { source ->
                archive.outputStream().buffered().use { sink -> source.copyTo(sink) }
            }
            val info = archive.inputStream().use { PosterBoardPackageInfo.inspect(it, fileName) }
            require(info.isImportable) {
                info.warnings.firstOrNull() ?: "Архив не содержит структуры PosterBoard."
            }
            val content = File(packageDir, "content")
            val extracted = archive.inputStream().use {
                PosterBoardPackageInfo.extractSafely(it, content)
            }
            val properties = Properties().apply {
                setProperty("fileName", fileName)
                setProperty("descriptorCount", info.descriptorCount.toString())
                setProperty("hasContainer", info.hasContainer.toString())
                setProperty("containsDatabase", info.containsPosterBoardDatabase.toString())
                setProperty("fileCount", extracted.size.toString())
            }
            File(packageDir, "package.properties").outputStream().use {
                properties.store(it, "Pocket Poster local package")
            }
            return Item(
                id, fileName, info.descriptorCount, extracted.size,
                info.hasContainer, info.containsPosterBoardDatabase, packageDir
            )
        } catch (error: Exception) {
            packageDir.deleteRecursively()
            throw error
        }
    }

    fun list(context: Context): List<Item> {
        val root = File(context.filesDir, "pocket-poster/packages")
        return root.listFiles()?.filter { it.isDirectory }?.mapNotNull { dir ->
            val manifest = File(dir, "package.properties")
            if (!manifest.isFile) return@mapNotNull null
            try {
                val properties = Properties().also { loaded -> manifest.inputStream().use { loaded.load(it) } }
                Item(
                    dir.name,
                    properties.getProperty("fileName") ?: "PosterBoard package",
                    properties.getProperty("descriptorCount", "0").toIntOrNull() ?: 0,
                    properties.getProperty("fileCount", "0").toIntOrNull() ?: 0,
                    properties.getProperty("hasContainer", "false").toBoolean(),
                    properties.getProperty("containsDatabase", "false").toBoolean(),
                    dir
                )
            } catch (_: Exception) {
                null
            }
        }?.sortedByDescending { it.directory.lastModified() } ?: emptyList()
    }

    fun remove(item: Item): Boolean = item.directory.deleteRecursively()
}
