package com.droidtools.app

import com.dd.plist.NSDictionary
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Read-only IPA preflight. It inspects the archive directory and the main app
 * Info.plist without extracting files or communicating with an Apple device.
 */
internal object IpaPackageInspector {
    const val MAX_ARCHIVE_BYTES = 2L * 1024L * 1024L * 1024L
    private const val MAX_INFO_PLIST_BYTES = 4 * 1024 * 1024
    private const val MAX_ENTRIES = 50_000
    private const val MAX_UNCOMPRESSED_BYTES = 4L * 1024L * 1024L * 1024L
    private val MAIN_APP_INFO = Regex("^Payload/[^/]+\\.app/Info\\.plist$")

    data class AppInfo(
        val archiveName: String,
        val displayName: String,
        val bundleId: String,
        val version: String,
        val build: String,
        val minimumIosVersion: String,
        val platformName: String,
        val extensionCount: Int,
        val hasProvisioningProfile: Boolean,
        val hasCodeResources: Boolean
    ) {
        val appearsSigned: Boolean
            get() = hasProvisioningProfile && hasCodeResources
    }

    fun inspect(archive: File, archiveName: String): AppInfo {
        require(archive.isFile && archive.length() > 0L) {
            "Выбранный IPA-файл пуст или недоступен."
        }
        require(archive.length() <= MAX_ARCHIVE_BYTES) {
            "Размер IPA превышает безопасный лимит 2 ГБ."
        }

        ZipFile(archive).use { zip ->
            val names = HashSet<String>()
            val mainAppInfoEntries = mutableListOf<ZipEntry>()
            var entryCount = 0
            var expandedBytes = 0L
            val entries = zip.entries()

            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                entryCount++
                require(entryCount <= MAX_ENTRIES) {
                    "В IPA слишком много ZIP-элементов (лимит 50 000)."
                }
                validateEntryName(entry.name)
                require(names.add(entry.name)) {
                    "В IPA повторяется ZIP-путь: " + entry.name
                }

                val entrySize = entry.size
                if (entrySize > 0L) {
                    require(entrySize <= MAX_UNCOMPRESSED_BYTES &&
                        expandedBytes <= MAX_UNCOMPRESSED_BYTES - entrySize) {
                        "Суммарный распакованный размер IPA превышает безопасный лимит 4 ГБ."
                    }
                    expandedBytes += entrySize
                }

                if (!entry.isDirectory && MAIN_APP_INFO.matches(entry.name)) {
                    mainAppInfoEntries.add(entry)
                }
            }

            require(mainAppInfoEntries.size == 1) {
                if (mainAppInfoEntries.isEmpty()) {
                    "В архиве не найден основной Payload/*.app/Info.plist."
                } else {
                    "В архиве найдено несколько основных приложений. Выбери IPA одного приложения."
                }
            }

            val infoEntry = mainAppInfoEntries.single()
            val appRoot = infoEntry.name.removeSuffix("/Info.plist")
            val plist = ApplePropertyListCodec.parseDictionary(
                readBounded(zip, infoEntry),
                MAX_INFO_PLIST_BYTES
            )

            val bundleId = value(plist, "CFBundleIdentifier")
                ?: throw IllegalArgumentException("В Info.plist отсутствует CFBundleIdentifier.")
            require(bundleId.matches(Regex("[A-Za-z0-9][A-Za-z0-9.-]{0,254}"))) {
                "В Info.plist указан некорректный Bundle ID."
            }

            val displayName = value(plist, "CFBundleDisplayName")
                ?: value(plist, "CFBundleName")
                ?: archiveName
            val version = value(plist, "CFBundleShortVersionString")
                ?: value(plist, "CFBundleVersion")
                ?: "не указана"
            val build = value(plist, "CFBundleVersion") ?: "не указан"
            val minimumIos = value(plist, "MinimumOSVersion") ?: "не указана"
            val platform = value(plist, "DTPlatformName") ?: "не указана"
            val extensionPrefix = appRoot + "/PlugIns/"
            val extensionCount = names.count {
                it.startsWith(extensionPrefix) && it.endsWith(".appex/Info.plist")
            }
            val hasProfile = names.contains(appRoot + "/embedded.mobileprovision")
            val hasCodeResources = names.contains(appRoot + "/_CodeSignature/CodeResources")

            return AppInfo(
                archiveName = archiveName,
                displayName = displayName,
                bundleId = bundleId,
                version = version,
                build = build,
                minimumIosVersion = minimumIos,
                platformName = platform,
                extensionCount = extensionCount,
                hasProvisioningProfile = hasProfile,
                hasCodeResources = hasCodeResources
            )
        }
    }

    private fun value(dictionary: NSDictionary, key: String): String? =
        dictionary.objectForKey(key)?.toString()?.trim()?.takeIf { it.isNotEmpty() }

    private fun readBounded(zip: ZipFile, entry: ZipEntry): ByteArray {
        val output = ByteArrayOutputStream()
        zip.getInputStream(entry).use { input ->
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                total += count
                require(total <= MAX_INFO_PLIST_BYTES) {
                    "Info.plist превышает безопасный лимит 4 МБ."
                }
                output.write(buffer, 0, count)
            }
        }
        require(output.size() > 0) { "Info.plist пуст." }
        return output.toByteArray()
    }

    private fun validateEntryName(name: String) {
        require(name.isNotBlank() && !name.startsWith("/") && '\\' !in name &&
            !Regex("^[A-Za-z]:").containsMatchIn(name) &&
            name.split('/').none { it == "." || it == ".." } &&
            name.none { it.code < 0x20 }) {
            "В IPA найден небезопасный ZIP-путь."
        }
    }
}
