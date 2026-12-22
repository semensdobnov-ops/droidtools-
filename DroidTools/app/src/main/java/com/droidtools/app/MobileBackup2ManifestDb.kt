package com.droidtools.app

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Builds the unencrypted MobileBackup MBDB manifest used by Nugget's
 * MobileBackup2 restore path.
 *
 * The input is limited to already mapped files in the PosterBoard app domain.
 * No device connection or restore is performed by this class.
 */
internal object MobileBackup2ManifestDb {
    const val POSTERBOARD_DOMAIN = "AppDomain-com.apple.PosterBoard"
    private const val MAX_FILES = 20_000
    private const val MAX_RECORDS = 60_000
    private const val MAX_TOTAL_BYTES = 512L * 1024L * 1024L
    private const val DEFAULT_MODE = 0x1ED // 0755
    private const val FILE_TYPE = 0x8000
    private const val DIRECTORY_TYPE = 0x4000
    private const val DEFAULT_UID = 501
    private const val DEFAULT_GID = 501
    private val random = SecureRandom()

    data class FilePayload(
        val domain: String,
        val path: String,
        val contents: ByteArray,
        val owner: Long = DEFAULT_UID.toLong(),
        val group: Long = DEFAULT_GID.toLong()
    )

    private data class Record(
        val domain: String,
        val path: String,
        val link: ByteArray = byteArrayOf(),
        val hash: ByteArray = byteArrayOf(),
        val key: ByteArray = byteArrayOf(),
        val mode: Int,
        val inode: Long,
        val owner: Long,
        val group: Long,
        val mtime: Long,
        val atime: Long,
        val ctime: Long,
        val size: Long,
        val flags: Int = 4,
        val properties: List<Pair<String, String>> = emptyList()
    )

    fun payloadFileName(domain: String, path: String): String {
        validateDomain(domain)
        validateRelativePath(path)
        val digest = MessageDigest.getInstance("SHA-1")
            .digest("$domain-$path".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun build(
        files: List<FilePayload>,
        timestampSeconds: Long = System.currentTimeMillis() / 1000L
    ): ByteArray {
        require(files.isNotEmpty()) { "MobileBackup2 file list is empty." }
        require(files.size <= MAX_FILES) { "Too many files for a PosterBoard restore." }
        require(timestampSeconds in 0L..0xFFFF_FFFFL) { "Timestamp is outside MBDB range." }

        var totalBytes = 0L
        val fileKeys = mutableSetOf<String>()
        val parentDirectories = linkedSetOf<String>()
        for (file in files) {
            require(file.domain == POSTERBOARD_DOMAIN) {
                "Only the PosterBoard app domain may be added to this restore."
            }
            validateRelativePath(file.path)
            require(file.owner in 0L..0xFFFF_FFFFL && file.group in 0L..0xFFFF_FFFFL) {
                "File owner or group is outside MBDB range."
            }
            require(fileKeys.add(file.domain + ":" + file.path)) {
                "Duplicate restore file path: \${'$'}{file.path}"
            }
            totalBytes = Math.addExact(totalBytes, file.contents.size.toLong())
            require(totalBytes <= MAX_TOTAL_BYTES) {
                "PosterBoard restore exceeds the 512 MiB limit."
            }
            val parts = file.path.split('/')
            parentDirectories += ""
            for (index in 1 until parts.size) {
                parentDirectories += parts.take(index).joinToString("/")
            }
        }

        for (dir in parentDirectories) {
            require(!fileKeys.contains(POSTERBOARD_DOMAIN + ":" + dir)) {
                "A restore path is both a file and a directory: \${'$'}dir"
            }
        }

        val records = mutableListOf<Record>()
        for (dir in parentDirectories.sorted()) {
            records += Record(
                domain = POSTERBOARD_DOMAIN,
                path = dir,
                mode = DIRECTORY_TYPE or DEFAULT_MODE,
                inode = 0L,
                owner = DEFAULT_UID.toLong(),
                group = DEFAULT_GID.toLong(),
                mtime = timestampSeconds,
                atime = timestampSeconds,
                ctime = timestampSeconds,
                size = 0L
            )
        }

        for (file in files.sortedWith(compareBy<FilePayload> { it.domain }.thenBy { it.path })) {
            val inode = random.nextLong().ushr(1).coerceAtLeast(1L)
            val hash = MessageDigest.getInstance("SHA-1").digest(file.contents)
            records += Record(
                domain = file.domain,
                path = file.path,
                hash = hash,
                mode = FILE_TYPE or DEFAULT_MODE,
                inode = inode,
                owner = file.owner,
                group = file.group,
                mtime = timestampSeconds,
                atime = timestampSeconds,
                ctime = timestampSeconds,
                size = file.contents.size.toLong()
            )
        }
        require(records.size <= MAX_RECORDS) { "Too many MBDB records." }

        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        out.write(byteArrayOf(0x6d, 0x62, 0x64, 0x62, 0x05, 0x00))
        for (record in records) {
            writeString(out, record.domain)
            writeString(out, record.path)
            writeBytes(out, record.link)
            writeBytes(out, record.hash)
            writeBytes(out, record.key)
            writeU16(out, record.mode)
            writeU64(out, record.inode)
            writeU32(out, record.owner)
            writeU32(out, record.group)
            writeU32(out, record.mtime)
            writeU32(out, record.atime)
            writeU32(out, record.ctime)
            writeU64(out, record.size)
            writeU8(out, record.flags)
            writeU8(out, record.properties.size)
            for ((name, value) in record.properties) {
                writeString(out, name)
                writeString(out, value)
            }
        }
        out.flush()
        return bytes.toByteArray()
    }

    private fun validateDomain(domain: String) {
        require(domain == POSTERBOARD_DOMAIN) { "Unsupported restore domain: $domain" }
    }

    private fun validateRelativePath(path: String) {
        require(path.isNotBlank() && !path.startsWith('/') && !path.startsWith('\\')) {
            "Restore path must be relative."
        }
        require(!path.contains('\\') && !path.contains('\u0000')) {
            "Restore path contains an unsupported character."
        }
        val parts = path.split('/')
        require(parts.all { it.isNotBlank() && it != "." && it != ".." }) {
            "Restore path contains an unsafe component."
        }
        require(path.toByteArray(Charsets.UTF_8).size <= 4096) {
            "Restore path is too long."
        }
    }

    private fun writeString(out: DataOutputStream, value: String) =
        writeBytes(out, value.toByteArray(Charsets.UTF_8))

    private fun writeBytes(out: DataOutputStream, value: ByteArray) {
        require(value.size <= 0xFFFE) { "MBDB string is too long." }
        writeU16(out, value.size)
        out.write(value)
    }

    private fun writeU8(out: DataOutputStream, value: Int) {
        require(value in 0..0xFF)
        out.writeByte(value)
    }

    private fun writeU16(out: DataOutputStream, value: Int) {
        require(value in 0..0xFFFF)
        out.writeShort(value)
    }

    private fun writeU32(out: DataOutputStream, value: Long) {
        require(value in 0L..0xFFFF_FFFFL)
        out.writeInt(value.toInt())
    }

    private fun writeU64(out: DataOutputStream, value: Long) {
        require(value >= 0L)
        out.writeLong(value)
    }
}
