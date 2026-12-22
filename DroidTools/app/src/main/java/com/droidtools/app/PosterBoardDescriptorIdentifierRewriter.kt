package com.droidtools.app

import com.dd.plist.NSDictionary
import com.dd.plist.NSObject

/**
 * Applies the same three PosterBoard identifier updates that Nugget performs
 * when randomizing descriptor UUIDs and wallpaper IDs.
 *
 * The transformer operates only on in-memory bytes. It never writes files,
 * creates a restore manifest, or communicates with a device.
 */
internal object PosterBoardDescriptorIdentifierRewriter {
    private const val DESCRIPTOR_IDENTIFIER =
        "com.apple.posterkit.provider.descriptor.identifier"
    private const val USER_INFO =
        "com.apple.posterkit.provider.contents.userInfo"
    private const val WALLPAPER_REPRESENTING_IDENTIFIER =
        "wallpaperRepresentingIdentifier"
    private const val WALLPAPER_PLIST = "Wallpaper.plist"

    data class Result(
        val bytes: ByteArray,
        val changed: Boolean,
        val reason: String
    )

    fun rewrite(
        mapping: PosterBoardRestoreDestinationMapper.FileMapping,
        sourceBytes: ByteArray,
        maxBytes: Int = ApplePropertyListCodec.DEFAULT_MAX_BYTES
    ): Result {
        if (!mapping.requiresIdentifierRewrite) {
            return Result(sourceBytes.copyOf(), false, "Файл не требует изменения идентификаторов.")
        }
        val wallpaperId = requireNotNull(mapping.wallpaperId) {
            "Для изменения идентификатора не назначен wallpaper ID."
        }
        require(wallpaperId in 9_999..99_999) { "Wallpaper ID вне допустимого диапазона." }
        require(sourceBytes.isNotEmpty()) { "Исходный файл пуст." }
        require(sourceBytes.size <= maxBytes) { "Исходный файл превышает лимит plist." }

        val fileName = mapping.destinationPath.substringAfterLast('/')
        return when {
            fileName == DESCRIPTOR_IDENTIFIER -> Result(
                wallpaperId.toString().toByteArray(Charsets.UTF_8),
                true,
                "Обновлён descriptor identifier."
            )
            fileName == USER_INFO -> rewriteUserInfo(sourceBytes, wallpaperId, maxBytes)
            fileName.endsWith(WALLPAPER_PLIST) -> rewriteWallpaperPlist(sourceBytes, wallpaperId, maxBytes)
            else -> throw IllegalArgumentException("Неизвестный тип файла для изменения идентификатора.")
        }
    }

    private fun rewriteUserInfo(
        sourceBytes: ByteArray,
        wallpaperId: Int,
        maxBytes: Int
    ): Result {
        val format = requireNotNull(ApplePropertyListCodec.detectFormat(sourceBytes)) {
            "Не удалось определить формат userInfo plist."
        }
        val root = ApplePropertyListCodec.parseObject(sourceBytes, maxBytes)
        require(root is NSDictionary) { "Корень userInfo plist должен быть словарём." }

        val changed = replaceExistingKeyRecursively(
            root,
            WALLPAPER_REPRESENTING_IDENTIFIER,
            NSObject.fromJavaObject(wallpaperId)
        )
        require(changed > 0) {
            "В userInfo не найден ключ $WALLPAPER_REPRESENTING_IDENTIFIER."
        }
        val encoded = ApplePropertyListCodec.encodeParsedObject(root, format, maxBytes)
        return Result(encoded, true, "Обновлён wallpaperRepresentingIdentifier ($changed).")
    }

    private fun rewriteWallpaperPlist(
        sourceBytes: ByteArray,
        wallpaperId: Int,
        maxBytes: Int
    ): Result {
        val format = requireNotNull(ApplePropertyListCodec.detectFormat(sourceBytes)) {
            "Не удалось определить формат Wallpaper.plist."
        }
        val root = ApplePropertyListCodec.parseDictionary(sourceBytes, maxBytes)
        root.put("identifier", NSObject.fromJavaObject(wallpaperId))
        val encoded = ApplePropertyListCodec.encodeParsedObject(root, format, maxBytes)
        return Result(encoded, true, "Обновлён корневой identifier в Wallpaper.plist.")
    }

    private fun replaceExistingKeyRecursively(
        dictionary: NSDictionary,
        key: String,
        value: NSObject
    ): Int {
        var replacements = 0
        for (entryKey in dictionary.allKeys()) {
            val child = dictionary.objectForKey(entryKey)
            if (entryKey == key) {
                dictionary.put(entryKey, value)
                replacements++
            } else if (child is NSDictionary) {
                replacements += replaceExistingKeyRecursively(child, key, value)
            }
        }
        return replacements
    }
}
