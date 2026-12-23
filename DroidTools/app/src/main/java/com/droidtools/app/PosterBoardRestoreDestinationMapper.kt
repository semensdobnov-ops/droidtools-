package com.droidtools.app

import java.security.SecureRandom
import java.util.Locale
import java.util.UUID

/**
 * Offline mapping from a checked .tendies inventory to Nugget-style
 * PosterBoard AppDomain paths. No device I/O or restore is performed here.
 */
internal object PosterBoardRestoreDestinationMapper {
    private const val DOMAIN = "AppDomain-com.apple.PosterBoard"
    private const val MAPPING_BLOCKER =
        "Для файлов ещё не подтверждены целевые пути на iOS; автоматическая передача запрещена."
    private const val ROOT = "Library/Application Support/PRBPosterExtensionDataStore"
    private val random = SecureRandom()

    data class DescriptorIdentity(
        val sourceId: String,
        val destinationUuid: String,
        val wallpaperId: Int,
        val extensionBundleId: String,
        val ordered: Boolean
    )

    data class FileMapping(
        val sourcePath: String,
        val domain: String,
        val destinationPath: String,
        val role: PosterBoardRestoreFilePlan.Role,
        val sourceDescriptorId: String? = null,
        val destinationDescriptorUuid: String? = null,
        val wallpaperId: Int? = null,
        val requiresIdentifierRewrite: Boolean = false
    )

    data class Result(
        val productVersion: String,
        val structureVersion: Int?,
        val files: List<FileMapping>,
        val descriptors: List<DescriptorIdentity>,
        val blockers: List<String>,
        val notes: List<String>
    ) {
        val mappingComplete: Boolean
            get() = blockers.isEmpty() && files.isNotEmpty()
    }

    private data class Prepared(
        val entry: PosterBoardRestoreFilePlan.Entry,
        val containerTarget: String? = null,
        val descriptorRoot: String? = null,
        val sourceId: String? = null,
        val suffix: String? = null,
        val marker: String? = null
    )

    fun map(
        plan: PosterBoardRestoreFilePlan.Plan,
        productVersion: String,
        uuidFactory: () -> String = {
            UUID.randomUUID().toString().uppercase(Locale.ROOT)
        },
        wallpaperIdFactory: () -> Int = {
            random.nextInt(9_999, 100_000)
        },
        orderedStartFactory: (Int) -> Int = { count ->
            random.nextInt(9_999, 100_000 - count + 1)
        }
    ): Result {
        val blockers = plan.blockers.filterNot { it == MAPPING_BLOCKER }.toMutableList()
        val notes = mutableListOf<String>()
        val version = parseVersion(productVersion)
        if (version != null &&
            version.first >= 18 && version.first < 26 &&
            (version.first > 18 ||
                version.second > 7 ||
                (version.second == 7 && version.third >= 5))
        ) {
            blockers += "iOS $productVersion находится в диапазоне, где известный Nugget restore-метод исправлен (18.7.5–25.x); передача на устройство заблокирована."
        }
        val structureVersion = when {
            version == null -> {
                blockers += "Не удалось разобрать версию iOS: $productVersion"
                null
            }
            version.first == 16 -> 59
            version.first == 17 || version.first == 18 -> 61
            else -> {
                blockers += "Для iOS ${version.first} ещё не подтверждён номер структуры PosterBoard."
                null
            }
        }
        if (structureVersion == null) {
            return Result(productVersion, null, emptyList(), emptyList(), blockers.distinct(), notes)
        }

        if (plan.entries.isEmpty()) blockers += "План передачи пуст."
        val duplicateSources = plan.entries.groupingBy { it.sourcePath }.eachCount()
            .filterValues { it > 1 }.keys
        duplicateSources.forEach { blockers += "В плане повторяется исходный путь: $it" }

        val prepared = mutableListOf<Prepared>()
        for (entry in plan.entries) {
            if (!safePath(entry.sourcePath)) {
                blockers += "Небезопасный путь в плане: ${entry.sourcePath}"
                continue
            }
            when (entry.disposition) {
                PosterBoardRestoreFilePlan.Disposition.BLOCKED_DATABASE -> {
                    blockers += "База данных PosterBoard не включается в автоматическое восстановление."
                    continue
                }
                PosterBoardRestoreFilePlan.Disposition.BLOCKED_UNKNOWN -> {
                    blockers += "Неизвестный тип файла нельзя сопоставить: ${entry.sourcePath}"
                    continue
                }
                PosterBoardRestoreFilePlan.Disposition.REQUIRES_DESTINATION_MAPPING -> Unit
            }

            val parts = entry.sourcePath.split('/')
            val containers = parts.indices.filter { parts[it].equals("container", true) }
            if (containers.isNotEmpty() && entry.role != PosterBoardRestoreFilePlan.Role.CONTAINER) {
                blockers += "Роль файла не совпадает с форматом container: ${entry.sourcePath}"
                continue
            }
            if (containers.isNotEmpty()) {
                if (containers.size != 1) {
                    blockers += "В пути несколько папок container: ${entry.sourcePath}"
                    continue
                }
                val suffix = parts.drop(containers.single() + 1)
                if (suffix.isEmpty()) {
                    blockers += "У файла container отсутствует путь назначения: ${entry.sourcePath}"
                    continue
                }
                prepared += Prepared(entry, containerTarget = suffix.joinToString("/"))
                continue
            }

            if (entry.role != PosterBoardRestoreFilePlan.Role.DESCRIPTOR) {
                blockers += "Роль файла не совпадает со структурой descriptor: ${entry.sourcePath}"
                continue
            }
            val markerIndex = parts.indexOfFirst { it.contains("descriptor", true) }
            if (markerIndex < 0 || markerIndex + 2 >= parts.size) {
                blockers += "Не найден полный путь descriptor/container: ${entry.sourcePath}"
                continue
            }
            val marker = parts[markerIndex]
            val sourceId = parts[markerIndex + 1]
            val suffix = parts.drop(markerIndex + 2)
            if (sourceId.isBlank() || suffix.isEmpty()) {
                blockers += "Неполный путь дескриптора: ${entry.sourcePath}"
                continue
            }
            prepared += Prepared(
                entry = entry,
                descriptorRoot = parts.take(markerIndex + 1).joinToString("/"),
                sourceId = sourceId,
                suffix = suffix.joinToString("/"),
                marker = marker
            )
        }

        val groups = prepared.filter { it.descriptorRoot != null }
            .groupBy { it.descriptorRoot!! + "/" + it.sourceId!! }
            .toSortedMap()
        if (groups.size > 10) blockers += "Количество дескрипторов превышает лимит 10."

        val usedUuids = mutableSetOf<String>()
        val usedIds = mutableSetOf<Int>()
        val identities = linkedMapOf<String, DescriptorIdentity>()

        val orderedRoots = prepared
            .filter { it.marker.orEmpty().contains("ordered", true) }
            .map { it.descriptorRoot!! }
            .toSet()

        for (root in orderedRoots.sorted()) {
            val keys = groups.keys.filter { it.substringBeforeLast('/') == root }
                .sortedBy { it.substringAfterLast('/') }
            if (keys.isEmpty()) continue
            val start = try { orderedStartFactory(keys.size) } catch (_: Exception) {
                blockers += "Не удалось создать упорядоченные wallpaper ID для $root."
                continue
            }
            if (start < 9_999 || start + keys.size - 1 > 99_999) {
                blockers += "Недопустимый диапазон wallpaper ID для $root."
                continue
            }
            keys.forEachIndexed { index, key ->
                val uuid = uniqueUuid(uuidFactory, usedUuids) ?: run {
                    blockers += "Не удалось создать уникальный UUID для $key."
                    return@forEachIndexed
                }
                val id = start + keys.size - 1 - index
                if (!usedIds.add(id)) {
                    blockers += "Повторяется wallpaper ID: $id"
                    return@forEachIndexed
                }
                val source = groups.getValue(key).first()
                identities[key] = DescriptorIdentity(
                    sourceId = source.sourceId!!,
                    destinationUuid = uuid,
                    wallpaperId = id,
                    extensionBundleId = extensionFor(source.marker!!),
                    ordered = true
                )
            }
        }

        for ((key, group) in groups) {
            if (identities.containsKey(key)) continue
            val uuid = uniqueUuid(uuidFactory, usedUuids)
            if (uuid == null) {
                blockers += "Не удалось создать уникальный UUID для $key."
                continue
            }
            val id = try { wallpaperIdFactory() } catch (_: Exception) {
                blockers += "Не удалось создать wallpaper ID для $key."
                continue
            }
            if (id !in 9_999..99_999 || !usedIds.add(id)) {
                blockers += "Недопустимый или повторный wallpaper ID для $key."
                continue
            }
            val source = group.first()
            identities[key] = DescriptorIdentity(
                sourceId = source.sourceId!!,
                destinationUuid = uuid,
                wallpaperId = id,
                extensionBundleId = extensionFor(source.marker!!),
                ordered = false
            )
        }

        val mappings = mutableListOf<FileMapping>()
        for (item in prepared) {
            if (item.containerTarget != null) {
                mappings += FileMapping(
                    sourcePath = item.entry.sourcePath,
                    domain = DOMAIN,
                    destinationPath = item.containerTarget,
                    role = PosterBoardRestoreFilePlan.Role.CONTAINER
                )
                continue
            }
            val key = item.descriptorRoot!! + "/" + item.sourceId!!
            val identity = identities[key] ?: continue
            val target = listOf(
                ROOT,
                structureVersion.toString(),
                "Extensions",
                identity.extensionBundleId,
                "descriptors",
                identity.destinationUuid,
                item.suffix!!
            ).joinToString("/")
            mappings += FileMapping(
                sourcePath = item.entry.sourcePath,
                domain = DOMAIN,
                destinationPath = target,
                role = PosterBoardRestoreFilePlan.Role.DESCRIPTOR,
                sourceDescriptorId = item.sourceId,
                destinationDescriptorUuid = identity.destinationUuid,
                wallpaperId = identity.wallpaperId,
                requiresIdentifierRewrite = requiresRewrite(target)
            )
        }

        val repeatedTargets = mappings.groupingBy { it.domain + ":" + it.destinationPath }
            .eachCount().filterValues { it > 1 }.keys
        repeatedTargets.forEach { blockers += "Несколько файлов назначены в один путь: $it" }
        if (mappings.size != plan.entries.size) {
            blockers += "Не все файлы плана получили целевые пути (${mappings.size}/${plan.entries.size})."
        }
        if (mappings.isNotEmpty()) {
            notes += "Используется структура PosterBoard $structureVersion для iOS $productVersion."
            notes += "UUID дескрипторов и wallpaper ID назначаются заново, чтобы снизить риск конфликтов."
            notes += "Это локальная карта назначения; фактическая запись на iPhone ещё не проверена."
        }

        return Result(
            productVersion = productVersion,
            structureVersion = structureVersion,
            files = mappings.sortedBy { it.destinationPath },
            descriptors = identities.values.toList(),
            blockers = blockers.distinct(),
            notes = notes
        )
    }

    private fun extensionFor(marker: String): String = when {
        marker.contains("video", true) || marker.contains("photos", true) ->
            "com.apple.PhotosUIPrivate.PhotosPosterProvider"
        marker.contains("mercury", true) -> "com.apple.MercuryPoster"
        else -> "com.apple.WallpaperKit.CollectionsPoster"
    }

    private fun uniqueUuid(factory: () -> String, used: MutableSet<String>): String? {
        repeat(10) {
            val candidate = try { factory() } catch (_: Exception) { "" }
            val parsed = try { UUID.fromString(candidate) } catch (_: Exception) { null }
            if (parsed != null && parsed.toString().equals(candidate, true)) {
                val canonical = parsed.toString().uppercase(Locale.ROOT)
                if (used.add(canonical)) return canonical
            }
        }
        return null
    }

    private fun requiresRewrite(path: String): Boolean {
        val name = path.substringAfterLast('/')
        return name == "com.apple.posterkit.provider.descriptor.identifier" ||
            name == "com.apple.posterkit.provider.contents.userInfo" ||
            name.endsWith("Wallpaper.plist")
    }

    private fun parseVersion(value: String): Triple<Int, Int, Int>? {
        val match = Regex("""^\s*(\d+)\.(\d+)(?:\.(\d+))?\s*$""").matchEntire(value)
            ?: return null
        return Triple(
            match.groupValues[1].toIntOrNull() ?: return null,
            match.groupValues[2].toIntOrNull() ?: return null,
            match.groupValues[3].takeIf { it.isNotBlank() }?.toIntOrNull() ?: 0
        )
    }

    private fun safePath(value: String): Boolean {
        if (value.isBlank() || value.startsWith('/') || value.startsWith('\\') ||
            value.contains('\\') || value.contains('\u0000')
        ) return false
        return value.split('/').all { it.isNotBlank() && it != "." && it != ".." } &&
            value.toByteArray(Charsets.UTF_8).size <= 4096
    }
}
