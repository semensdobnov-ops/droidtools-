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
    private const val BACKUP_KEYBAG_BASE64 = "VkVSUwAAAAQAAAAFVFlQRQAAAAQAAAABVVVJRAAAABDud41d1b9NBICR1BH9JfVtSE1DSwAAACgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAV1JBUAAAAAQAAAAAU0FMVAAAABRY5Ne2bthGQ5rf4O3gikep1e6tZUlURVIAAAAEAAAnEFVVSUQAAAAQB7R8awiGR9aba1UuVahGPENMQVMAAAAEAAAAAVdSQVAAAAAEAAAAAktUWVAAAAAEAAAAAFdQS1kAAAAoN3kQAJloFg+ukEUY+v5P+dhc/Welw/oucsyS40UBh67ZHef5ZMk9UVVVSUQAAAAQgd0cg0hSTgaxR3PVUbcEkUNMQVMAAAAEAAAAAldSQVAAAAAEAAAAAktUWVAAAAAEAAAAAFdQS1kAAAAoMiQTXx0SJlyrGJzdKZQ+SfL124w+2Tf/3d1R2i9yNj9zZCHNJhnorVVVSUQAAAAQf7JFQiBOS12JDD7qwKNTSkNMQVMAAAAEAAAAA1dSQVAAAAAEAAAAAktUWVAAAAAEAAAAAFdQS1kAAAAoSEelorROJA46ZUdwDHhMKiRguQyqHukotrxhjIfqiZ5ESBXX9txi51VVSUQAAAAQfF0G/837QLq01xH9+66vx0NMQVMAAAAEAAAABFdSQVAAAAAEAAAAAktUWVAAAAAEAAAAAFdQS1kAAAAol0BvFhd5bu4Hr75XqzNf4g0fMqZAie6OxI+x/pgm6Y95XW17N+ZIDVVVSUQAAAAQimkT2dp1QeadMu1KhJKNTUNMQVMAAAAEAAAABVdSQVAAAAAEAAAAA0tUWVAAAAAEAAAAAFdQS1kAAAAo2N2DZarQ6GPoWRgTiy/tdjKArOqTaH0tPSG9KLbIjGTOcLodhx23xFVVSUQAAAAQQV37JVZHQFiKpoNiGmT6+ENMQVMAAAAEAAAABldSQVAAAAAEAAAAA0tUWVAAAAAEAAAAAFdQS1kAAAAofe2QSvDC2cV7Etk4fSBbgqDx5ne/z1VHwmJ6NdVrTyWi80Sy869DM1VVSUQAAAAQFzkdH+VgSOmTj3yEcfWmMUNMQVMAAAAEAAAAB1dSQVAAAAAEAAAAA0tUWVAAAAAEAAAAAFdQS1kAAAAo7kLYPQ/DnHBERGpaz37eyntIX/XzovsS0mpHW3SoHvrb9RBgOB+WblVVSUQAAAAQEBpgKOz9Tni8F9kmSXd0sENMQVMAAAAEAAAACFdSQVAAAAAEAAAAA0tUWVAAAAAEAAAAAFdQS1kAAAAo5mxVoyNFgPMzphYhm1VG8Fhsin/xX+r6mCd9gByF5SxeolAIT/ICF1VVSUQAAAAQrfKB2uPSQtWh82yx6w4BoUNMQVMAAAAEAAAACVdSQVAAAAAEAAAAA0tUWVAAAAAEAAAAAFdQS1kAAAAo5iayZBwcRa1c1MMx7vh6lOYux3oDI/bdxFCW1WHCQR/Ub1MOv+QaYFVVSUQAAAAQiLXvK3qvQza/mea5inss/0NMQVMAAAAEAAAACldSQVAAAAAEAAAAA0tUWVAAAAAEAAAAAFdQS1kAAAAoD2wHX7KriEe1E31z7SQ7/+AVymcpARMYnQgegtZD0Mq2U55uxwNr2FVVSUQAAAAQ/Q9feZxLS++qSe/a4emRRENMQVMAAAAEAAAAC1dSQVAAAAAEAAAAA0tUWVAAAAAEAAAAAFdQS1kAAAAocYda2jyYzzSKggRPw/qgh6QPESlkZedgDUKpTr4ZZ8FDgd7YoALY1g=="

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
