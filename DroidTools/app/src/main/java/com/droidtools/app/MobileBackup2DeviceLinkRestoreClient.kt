package com.droidtools.app

import com.dd.plist.NSArray
import com.dd.plist.NSDictionary
import com.dd.plist.NSObject
import com.dd.plist.NSString
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Date

/**
 * MobileBackup2 restore client over an already-connected DeviceLink channel.
 *
 * The caller must first start com.apple.mobilebackup2 with Lockdown, open the
 * returned port through USBMux, and complete service TLS when requested.
 * This class does not establish USBMux/Lockdown, alter the device, or reboot it.
 */
internal object MobileBackup2DeviceLinkRestoreClient {
    private const val CODE_ERROR_LOCAL = 0x06
    private const val BULK_OPERATION_ERROR = -13L
    private const val PURGE_DISK_SPACE_ERROR = -1L
    private const val PURGE_DISK_SPACE_ERROR_TEXT = "DLPurgeDiskSpace failed to purge"
    private const val EMPTY_STATUS_TEXT = "___EmptyParameterString___"
    private const val CHUNK_BYTES = 32 * 1024
    private const val DEFAULT_MAX_MESSAGES = 100_000

    enum class Outcome { SUCCESS, TRANSFER_ERRORS, DEVICE_REJECTED }

    data class Progress(
        val filesSent: Int,
        val totalFiles: Int,
        val bytesSent: Long
    )

    data class Result(
        val outcome: Outcome,
        val filesSent: Int,
        val fileErrors: Int,
        val bytesSent: Long,
        val operation: MobileBackup2OperationResult.Result,
        val negotiatedProtocolVersion: Double
    )

    /**
     * Executes the DeviceLink handshake and the MobileBackup2 Restore loop.
     * The channel must wrap a connected service socket; if Lockdown required
     * service SSL, [serviceTlsEstablished] must be true.
     */
    fun restore(
        channel: DeviceLinkChannel,
        service: LockdownServiceProtocol.ServiceDescriptor,
        serviceTlsEstablished: Boolean,
        targetIdentifier: String,
        sourceIdentifier: String,
        bundle: MobileBackup2BackupBundleBuilder.Bundle,
        hostAvailableBytes: Long,
        restoreSystemFiles: Boolean = false,
        preserveSettings: Boolean = true,
        restoreOptions: Map<String, *> = emptyMap<String, Any>(),
        maxMessages: Int = DEFAULT_MAX_MESSAGES,
        onProgress: (Progress) -> Unit = {}
    ): Result {
        require(service.identifier == LockdownServiceProtocol.MOBILE_BACKUP2_SERVICE) {
            "Unexpected Lockdown service: ${service.identifier}"
        }
        require(service.port in 1..65535) { "MobileBackup2 service port is invalid." }
        require(!service.sslEnabled || serviceTlsEstablished) {
            "Lockdown requested service TLS, but the caller has not confirmed the TLS handshake."
        }
        require(targetIdentifier.isNotBlank()) { "Target device identifier must not be blank." }
        require(sourceIdentifier == ".") {
            "Sparse PosterBoard restore must use SourceIdentifier='.' for the temporary backup directory."
        }
        require(bundle.entries.isNotEmpty()) { "MobileBackup2 backup bundle is empty." }
        require(hostAvailableBytes >= 0L) { "Available host space cannot be negative." }
        require(maxMessages > 0) { "DeviceLink message limit must be positive." }
        require(restoreOptions.keys.none {
            it in setOf(
                "MessageName", "TargetIdentifier", "SourceIdentifier", "Options",
                "RestoreShouldReboot", "RestoreSystemFiles",
                "RemoveItemsNotRestored", "RestoreDontCopyBackup"
            )
        }) {
            "Restore options cannot override protocol or safety-critical fields."
        }

        val handshake = MobileBackup2Handshake()
        handshake.acceptStartedService(service)

        val versionReply = handshake.createVersionExchangeReply(channel.receiveRawPlist())
        channel.sendRawPlist(versionReply)
        handshake.markVersionReplySent()

        handshake.acceptDeviceReady(channel.receiveRawPlist())
        val hello = handshake.createHello(listOf(2.0, 2.1))
        channel.sendProcessMessage(hello)
        val helloResponse = channel.receiveProcessMessage()
        val negotiatedVersion = handshake.acceptHelloResponse(helloResponse)

        val options = linkedMapOf<String, Any>(
            "RestoreShouldReboot" to false,
            "RestoreDontCopyBackup" to true,
            "RestorePreserveSettings" to preserveSettings,
            "RestoreSystemFiles" to false,
            "RemoveItemsNotRestored" to false
        )
        for ((key, value) in restoreOptions) {
            require(value != null) { "Restore option $key cannot be null." }
            options[key] = value
        }
        channel.sendProcessMessage(
            MobileBackup2RestoreProtocol.createRestoreRequest(
                targetIdentifier,
                sourceIdentifier,
                options
            )
        )

        val files = bundle.entries.mapValues { it.value.copyOf() }.toMutableMap()
        var filesSent = 0
        var fileErrors = 0
        var bytesSent = 0L
        var messagesRead = 0
        val directories = linkedSetOf<String>()

        while (true) {
            require(messagesRead < maxMessages) {
                "DeviceLink restore exceeded the $maxMessages message limit."
            }
            messagesRead++
            val message = parseDeviceLinkArray(channel.receiveRawPlist())
            val command = stringAt(message, 0)

            when (command) {
                "DLMessageDownloadFiles" -> {
                    val requested = arrayAt(message, 1)
                    val errors = linkedMapOf<String, Any>()
                    for (index in 0 until requested.count()) {
                        val fileName = stringValue(requested.objectAtIndex(index), "requested file name")
                        require(isSafeBundleName(fileName)) {
                            "Device requested an unsafe backup entry name."
                        }
                        // DeviceLink sends the requested name before either file data or
                        // a CODE_ERROR_LOCAL record, including for files that are missing.
                        channel.sendRawData(MobileBackup2FileTransferProtocol.encodePath(fileName))
                        val contents = files[fileName]
                        if (contents == null) {
                            val description = "No such file in prepared PosterBoard backup: $fileName"
                            sendLocalFileError(channel, description)
                            errors[fileName] = mapOf(
                                "DLFileErrorString" to description,
                                "DLFileErrorCode" to -6L
                            )
                            fileErrors++
                            continue
                        }

                        var offset = 0
                        while (offset < contents.size) {
                            val length = minOf(CHUNK_BYTES, contents.size - offset)
                            val chunk = MobileBackup2FileTransferProtocol.encodeFileDataChunk(
                                contents, offset, length
                            )
                            channel.sendRawData(chunk)
                            bytesSent = Math.addExact(bytesSent, length.toLong())
                            offset += length
                        }
                        channel.sendRawData(MobileBackup2FileTransferProtocol.encodeSuccessMarker())
                        filesSent++
                        onProgress(Progress(filesSent, bundle.entries.size, bytesSent))
                    }
                    channel.sendRawData(byteArrayOf(0, 0, 0, 0))
                    if (errors.isEmpty()) {
                        sendStatusResponse(channel, 0L, EMPTY_STATUS_TEXT, emptyMap<String, Any>())
                    } else {
                        sendStatusResponse(channel, BULK_OPERATION_ERROR, "Multi status", errors)
                    }
                }

                "DLContentsOfDirectory" -> {
                    val requestedPath = stringAt(message, 1)
                    val normalized = normalizeDirectory(requestedPath)
                    require(normalized != null) { "Device requested an unsafe directory listing path." }
                    val listing = buildDirectoryListing(files, directories, normalized, Date())
                    sendStatusResponse(channel, 0L, EMPTY_STATUS_TEXT, listing)
                }

                "DLMessageGetFreeDiskSpace" -> {
                    sendStatusResponse(channel, 0L, EMPTY_STATUS_TEXT, hostAvailableBytes)
                }

                "DLMessageCreateDirectory" -> {
                    val path = stringAt(message, 1)
                    require(isSafeRelativeDirectory(path)) {
                        "Device requested an unsafe backup directory."
                    }
                    addDirectoryAndParents(directories, path)
                    sendStatusResponse(channel, 0L, EMPTY_STATUS_TEXT, emptyMap<String, Any>())
                }

                "DLMessageMoveItems" -> {
                    val moves = dictionaryAt(message, 1)
                    for (source in moves.allKeys()) {
                        val sourceName = source.toString()
                        val destinationName = stringValue(
                            requireNotNull(moves.objectForKey(source)),
                            "move destination"
                        )
                        require(isSafeRelativePath(sourceName) && isSafeRelativePath(destinationName)) {
                            "Device requested an unsafe backup move."
                        }
                        moveEntry(files, directories, sourceName, destinationName)
                    }
                    sendStatusResponse(channel, 0L, EMPTY_STATUS_TEXT, emptyMap<String, Any>())
                }

                "DLMessageRemoveItems" -> {
                    val paths = arrayAt(message, 1)
                    for (index in 0 until paths.count()) {
                        val name = stringValue(paths.objectAtIndex(index), "remove path")
                        require(isSafeRelativePath(name)) {
                            "Device requested an unsafe backup removal."
                        }
                        removeEntry(files, directories, name)
                    }
                    sendStatusResponse(channel, 0L, EMPTY_STATUS_TEXT, emptyMap<String, Any>())
                }

                "DLMessageCopyItem" -> {
                    val sourceName = stringAt(message, 1)
                    val destinationName = stringAt(message, 2)
                    require(isSafeRelativePath(sourceName) && isSafeRelativePath(destinationName)) {
                        "Device requested an unsafe backup copy."
                    }
                    val copied = copyEntry(files, directories, sourceName, destinationName)
                    if (!copied) {
                        sendStatusResponse(
                            channel,
                            -13L,
                            "Copy source does not exist",
                            emptyMap<String, Any>()
                        )
                    } else {
                        sendStatusResponse(channel, 0L, EMPTY_STATUS_TEXT, emptyMap<String, Any>())
                    }
                }

                "DLMessagePurgeDiskSpace" -> {
                    sendStatusResponse(
                        channel,
                        PURGE_DISK_SPACE_ERROR,
                        PURGE_DISK_SPACE_ERROR_TEXT,
                        0L
                    )
                }

                "DLMessageProcessMessage" -> {
                    val resultDictionary = dictionaryAt(message, 1)
                    val operation = MobileBackup2OperationResult.parse(resultDictionary)
                    val outcome = when {
                        operation.outcome == MobileBackup2OperationResult.Outcome.FAILURE ->
                            Outcome.DEVICE_REJECTED
                        fileErrors > 0 -> Outcome.TRANSFER_ERRORS
                        else -> Outcome.SUCCESS
                    }
                    return Result(
                        outcome = outcome,
                        filesSent = filesSent,
                        fileErrors = fileErrors,
                        bytesSent = bytesSent,
                        operation = operation,
                        negotiatedProtocolVersion = negotiatedVersion
                    )
                }

                else -> throw IllegalStateException(
                    "Unsupported MobileBackup2 DeviceLink request: $command"
                )
            }
        }
    }

    private fun buildDirectoryListing(
        files: Map<String, ByteArray>,
        directories: Set<String>,
        requestedDirectory: String,
        modificationDate: Date
    ): Map<String, Any> {
        val listing = linkedMapOf<String, Any>()
        val prefix = if (requestedDirectory.isEmpty()) "" else "$requestedDirectory/"
        for ((path, contents) in files) {
            if (!path.startsWith(prefix)) continue
            val remainder = path.removePrefix(prefix)
            if (remainder.isEmpty()) continue
            val child = remainder.substringBefore('/')
            if (child.isEmpty()) continue
            if (remainder.contains('/')) {
                listing[child] = mapOf(
                    "DLFileType" to "DLFileTypeDirectory",
                    "DLFileSize" to 0L,
                    "DLFileModificationDate" to modificationDate
                )
            } else {
                listing[child] = mapOf(
                    "DLFileType" to "DLFileTypeRegular",
                    "DLFileSize" to contents.size.toLong(),
                    "DLFileModificationDate" to modificationDate
                )
            }
        }
        for (directory in directories) {
            if (directory.isEmpty() || !directory.startsWith(prefix)) continue
            val remainder = directory.removePrefix(prefix)
            if (remainder.isEmpty()) continue
            val child = remainder.substringBefore('/')
            if (child.isNotEmpty()) {
                listing[child] = mapOf(
                    "DLFileType" to "DLFileTypeDirectory",
                    "DLFileSize" to 0L,
                    "DLFileModificationDate" to modificationDate
                )
            }
        }
        return listing
    }

    private fun normalizeDirectory(value: String): String? {
        if (value.isEmpty() || value == "." || value == "/") return ""
        val normalized = value.removePrefix("/")
        return normalized.takeIf { isSafeRelativePath(it) }
    }

    private fun addDirectoryAndParents(directories: MutableSet<String>, value: String) {
        val normalized = normalizeDirectory(value) ?: return
        if (normalized.isEmpty()) return
        val parts = normalized.split('/')
        for (index in 1..parts.size) {
            directories += parts.take(index).joinToString("/")
        }
    }

    private fun moveEntry(
        files: MutableMap<String, ByteArray>,
        directories: MutableSet<String>,
        source: String,
        destination: String
    ) {
        val fileMoves = files.filterKeys { it == source || it.startsWith("$source/") }
        val directoryMoves = directories.filter { it == source || it.startsWith("$source/") }
        if (fileMoves.isEmpty() && directoryMoves.isEmpty()) return
        for (name in fileMoves.keys) files.remove(name)
        for (name in directoryMoves) directories.remove(name)
        for ((oldName, contents) in fileMoves) {
            val suffix = oldName.removePrefix(source)
            files[destination + suffix] = contents
        }
        for (oldName in directoryMoves) {
            val suffix = oldName.removePrefix(source)
            directories += destination + suffix
        }
        addDirectoryAndParents(directories, destination)
    }

    private fun removeEntry(
        files: MutableMap<String, ByteArray>,
        directories: MutableSet<String>,
        path: String
    ) {
        files.keys.filter { it == path || it.startsWith("$path/") }.forEach { files.remove(it) }
        directories.filter { it == path || it.startsWith("$path/") }.forEach { directories.remove(it) }
    }

    private fun copyEntry(
        files: MutableMap<String, ByteArray>,
        directories: MutableSet<String>,
        source: String,
        destination: String
    ): Boolean {
        val fileCopies = files.filterKeys { it == source || it.startsWith("$source/") }
        val directoryCopies = directories.filter { it == source || it.startsWith("$source/") }
        if (fileCopies.isEmpty() && directoryCopies.isEmpty()) return false
        for ((oldName, contents) in fileCopies) {
            val suffix = oldName.removePrefix(source)
            files[destination + suffix] = contents.copyOf()
        }
        for (oldName in directoryCopies) {
            val suffix = oldName.removePrefix(source)
            directories += destination + suffix
        }
        addDirectoryAndParents(directories, destination)
        return true
    }

    private fun sendStatusResponse(
        channel: DeviceLinkChannel,
        statusCode: Long,
        statusText: String,
        statusDictionary: Any
    ) {
        val response = listOf(
            "DLMessageStatusResponse",
            statusCode,
            statusText,
            statusDictionary
        )
        channel.sendRawPlist(
            ApplePropertyListCodec.encodeObject(
                response,
                ApplePropertyListCodec.Format.BINARY
            )
        )
    }

    private fun sendLocalFileError(channel: DeviceLinkChannel, description: String) {
        val errorBytes = description.toByteArray(Charsets.UTF_8)
        val payload = ByteBuffer.allocate(5 + errorBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(errorBytes.size + 1)
            .put(CODE_ERROR_LOCAL.toByte())
            .put(errorBytes)
            .array()
        channel.sendRawData(payload)
    }

    private fun parseDeviceLinkArray(bytes: ByteArray): NSArray {
        val root = ApplePropertyListCodec.parseObject(bytes)
        require(root is NSArray && root.count() > 0) {
            "DeviceLink message must be a non-empty plist array."
        }
        return root
    }

    private fun arrayAt(message: NSArray, index: Int): NSArray {
        require(index in 0 until message.count()) {
            "DeviceLink message is missing array field $index."
        }
        val value = message.objectAtIndex(index)
        require(value is NSArray) { "DeviceLink field $index must be an array." }
        return value
    }

    private fun dictionaryAt(message: NSArray, index: Int): NSDictionary {
        require(index in 0 until message.count()) {
            "DeviceLink message is missing dictionary field $index."
        }
        val value = message.objectAtIndex(index)
        require(value is NSDictionary) { "DeviceLink field $index must be a dictionary." }
        return value
    }

    private fun stringAt(message: NSArray, index: Int): String {
        require(index in 0 until message.count()) {
            "DeviceLink message is missing string field $index."
        }
        return stringValue(message.objectAtIndex(index), "DeviceLink field $index")
    }

    private fun stringValue(value: NSObject, label: String): String {
        require(value is NSString) { "$label must be a string." }
        return value.toString()
    }

    private fun isSafeBundleName(value: String): Boolean =
        isSafeRelativePath(value) && '/' !in value

    private fun isSafeRelativePath(value: String): Boolean {
        if (value.isBlank() || value.startsWith('/') || value.startsWith('\\') ||
            '\\' in value || '\u0000' in value
        ) return false
        return value.split('/').all { it.isNotBlank() && it != "." && it != ".." }
    }
    private fun isSafeRelativeDirectory(value: String): Boolean {
        if (value.isBlank() || value == "." || value == "/") return true
        if (value.startsWith('/') || value.startsWith('\\') || '\\' in value || '\u0000' in value) {
            return false
        }
        return value.split('/').all { it.isNotBlank() && it != "." && it != ".." }
    }
}
