package com.droidtools.app

import java.io.File

/**
 * End-to-end local preparation for a PosterBoard-only MobileBackup2 restore.
 *
 * It performs package inventory, destination mapping, descriptor identifier
 * rewriting, manifest construction, and bundle assembly entirely on Android.
 * It deliberately has no device, USB, Lockdown, reboot, or restore side effect.
 */
internal object PosterBoardRestorePipeline {
    data class Result(
        val complete: Boolean,
        val packageId: String,
        val productVersion: String,
        val structureVersion: Int?,
        val sourceFileCount: Int,
        val preparedFileCount: Int,
        val totalBytes: Long,
        val destinationCount: Int,
        val descriptorCount: Int,
        val bundle: MobileBackup2BackupBundleBuilder.Bundle?,
        val blockers: List<String>,
        val notes: List<String>
    )

    fun prepare(
        item: PocketPosterLibrary.Item,
        productVersion: String,
        timestampSeconds: Long = System.currentTimeMillis() / 1000L,
        uuidFactory: () -> String = { java.util.UUID.randomUUID().toString() },
        wallpaperIdFactory: () -> Int = { java.security.SecureRandom().nextInt(9_999, 100_000) },
        orderedStartFactory: (Int) -> Int = { count ->
            java.security.SecureRandom().nextInt(9_999, 100_000 - count + 1)
        }
    ): Result {
        val preflight = try {
            PosterBoardApplyPreflight.inspect(item)
        } catch (error: Exception) {
            return failed(
                item.id,
                productVersion,
                listOf("Не удалось проверить .tendies: ${error.message ?: "ошибка"}")
            )
        }
        val plan = try {
            PosterBoardRestoreFilePlan.create(preflight)
        } catch (error: Exception) {
            return failed(
                item.id,
                productVersion,
                preflight.blockers + "Не удалось создать план файлов: ${error.message ?: "ошибка"}"
            )
        }
        val mapping = PosterBoardRestoreDestinationMapper.map(
            plan = plan,
            productVersion = productVersion,
            uuidFactory = uuidFactory,
            wallpaperIdFactory = wallpaperIdFactory,
            orderedStartFactory = orderedStartFactory
        )
        if (!mapping.mappingComplete) {
            return Result(
                complete = false,
                packageId = item.id,
                productVersion = productVersion,
                structureVersion = mapping.structureVersion,
                sourceFileCount = plan.entries.size,
                preparedFileCount = 0,
                totalBytes = plan.totalBytes,
                destinationCount = mapping.files.size,
                descriptorCount = mapping.descriptors.size,
                bundle = null,
                blockers = mapping.blockers,
                notes = preflight.notes + mapping.notes
            )
        }

        val payload = PosterBoardRestorePayloadBuilder.prepare(
            root = File(item.directory, "content"),
            plan = plan,
            mapping = mapping
        )
        if (!payload.complete) {
            return Result(
                complete = false,
                packageId = item.id,
                productVersion = productVersion,
                structureVersion = mapping.structureVersion,
                sourceFileCount = plan.entries.size,
                preparedFileCount = payload.files.size,
                totalBytes = payload.totalBytes,
                destinationCount = mapping.files.size,
                descriptorCount = mapping.descriptors.size,
                bundle = null,
                blockers = payload.blockers,
                notes = preflight.notes + payload.notes
            )
        }

        val bundle = try {
            MobileBackup2BackupBundleBuilder.build(
                PosterBoardRestorePayloadBuilder.toManifestPayloads(payload.files),
                timestampSeconds
            )
        } catch (error: Exception) {
            return Result(
                complete = false,
                packageId = item.id,
                productVersion = productVersion,
                structureVersion = mapping.structureVersion,
                sourceFileCount = plan.entries.size,
                preparedFileCount = payload.files.size,
                totalBytes = payload.totalBytes,
                destinationCount = mapping.files.size,
                descriptorCount = mapping.descriptors.size,
                bundle = null,
                blockers = listOf("Не удалось собрать MobileBackup2-пакет: ${error.message ?: "ошибка"}"),
                notes = preflight.notes + payload.notes
            )
        }

        return Result(
            complete = true,
            packageId = item.id,
            productVersion = productVersion,
            structureVersion = mapping.structureVersion,
            sourceFileCount = plan.entries.size,
            preparedFileCount = payload.files.size,
            totalBytes = bundle.totalBytes,
            destinationCount = mapping.files.size,
            descriptorCount = mapping.descriptors.size,
            bundle = bundle,
            blockers = emptyList(),
            notes = preflight.notes + payload.notes +
                "Сформирован локальный пакет MobileBackup2; подключение и применение на iPhone ещё не выполнялись."
        )
    }

    private fun failed(
        packageId: String,
        productVersion: String,
        blockers: List<String>
    ) = Result(
        complete = false,
        packageId = packageId,
        productVersion = productVersion,
        structureVersion = null,
        sourceFileCount = 0,
        preparedFileCount = 0,
        totalBytes = 0L,
        destinationCount = 0,
        descriptorCount = 0,
        bundle = null,
        blockers = blockers.distinct(),
        notes = emptyList()
    )
}
