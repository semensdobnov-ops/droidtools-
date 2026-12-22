package com.droidtools.app

import com.dd.plist.NSDictionary
import java.io.File
import java.util.Base64
import java.util.Date

/**
 * Generates the MobileBackup2 backup directory layout expected by Nugget.
 * Contents are produced in memory and can later be written to a private
 * temporary directory for the protocol transport layer.
 */
internal object MobileBackup2BackupBundleBuilder {
    private const val ZERO_UUID = "00000000-0000-0000-0000-000000000000"
    private const val INFO_PLIST = "Info.plist"
    private const val MANIFEST_PLIST = "Manifest.plist"
    private const val MANIFEST_MBDB = "Manifest.mbdb"
    private const val STATUS_PLIST = "Status.plist"

    // Fixed public keybag template used by Nugget's unencrypted sparse restore.
    private const val BACKUP_KEYBAG_BASE64 = "$keybag"

    data class Bundle(
        val entries: Map<String, ByteArray>,
        val fileCount: Int,
        val totalBytes: Long
    ) {
        fun writeToDirectory(destination: File) {
            require(!destination.exists() || destination.listFiles().isNullOrEmpty()) {
                "Backup staging directory is not empty."
            }
            require(destination.mkdirs() || destination.isDirectory) {
                "Could not create backup staging directory."
            }
            val root = destination.canonicalFile
            for ((name, contents) in entries) {
                require(name.isNotBlank() && !name.contains('/') && !name.contains('\\') &&
                    name != "." && name != "..") {
                    "Unsafe backup entry name: $name"
                }
                val output = File(root, name)
                require(output.canonicalFile.parentFile == root) {
                    "Backup entry escapes staging directory."
                }
                output.outputStream().buffered().use { it.write(contents) }
            }
        }
    }

    fun build(
        files: List<MobileBackup2ManifestDb.FilePayload>,
        timestampSeconds: Long = System.currentTimeMillis() / 1000L
    ): Bundle {
        require(files.isNotEmpty()) { "No restore files were supplied." }
        val entries = linkedMapOf<String, ByteArray>()
        var payloadBytes = 0L
        for (file in files) {
            val name = MobileBackup2ManifestDb.payloadFileName(file.domain, file.path)
            require(!entries.containsKey(name)) { "Duplicate MobileBackup2 payload hash: $name" }
            entries[name] = file.contents.copyOf()
            payloadBytes = Math.addExact(payloadBytes, file.contents.size.toLong())
        }

        val manifestDb = MobileBackup2ManifestDb.build(files, timestampSeconds)
        val manifest = ApplePropertyListCodec.encodeDictionary(
            mapOf(
                "BackupKeyBag" to Base64.getDecoder().decode(BACKUP_KEYBAG_BASE64),
                "Lockdown" to emptyMap<String, Any>(),
                "SystemDomainsVersion" to "20.0",
                "Version" to "9.1"
            ),
            ApplePropertyListCodec.Format.XML
        )
        val status = ApplePropertyListCodec.encodeDictionary(
            mapOf(
                "BackupState" to "new",
                "Date" to Date(0L),
                "IsFullBackup" to false,
                "SnapshotState" to "finished",
                "UUID" to ZERO_UUID,
                "Version" to "2.4"
            ),
            ApplePropertyListCodec.Format.XML
        )
        val info = ApplePropertyListCodec.encodeParsedObject(
            NSDictionary(),
            ApplePropertyListCodec.Format.XML
        )

        entries[MANIFEST_MBDB] = manifestDb
        entries[MANIFEST_PLIST] = manifest
        entries[STATUS_PLIST] = status
        entries[INFO_PLIST] = info

        var total = 0L
        for (value in entries.values) {
            total = Math.addExact(total, value.size.toLong())
        }
        return Bundle(
            entries = entries.mapValues { it.value.copyOf() },
            fileCount = files.size,
            totalBytes = total
        )
    }
}
