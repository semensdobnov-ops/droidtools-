package com.droidtools.app

import com.dd.plist.NSDictionary
import com.dd.plist.NSNumber
import com.dd.plist.NSString

/**
 * Offline MobileBackup2 Restore request builder and response validator.
 *
 * This class only creates/inspects plist dictionaries. It does not send a
 * Restore command, open a connection, transfer files, or change an iPhone.
 */
internal object MobileBackup2RestoreProtocol {
    data class RestoreRequest(
        val targetIdentifier: String,
        val sourceIdentifier: String,
        val options: Map<String, *>
    )

    data class Response(val errorCode: Long, val error: String?)

    fun createRestoreRequest(
        targetIdentifier: String,
        sourceIdentifier: String,
        options: Map<String, *>
    ): Map<String, Any> {
        require(targetIdentifier.isNotBlank()) { "TargetIdentifier must not be blank" }
        require(sourceIdentifier.isNotBlank()) { "SourceIdentifier must not be blank" }
        require(options.keys.none { it.isBlank() }) { "Restore option keys must not be blank" }
        require(options.values.none { it == null }) { "Restore options must not contain null values" }
        require(options.keys.none {
            it == "MessageName" || it == "TargetIdentifier" || it == "SourceIdentifier" || it == "Options"
        }) { "Restore options cannot override protocol fields" }

        return mapOf(
            "MessageName" to "Restore",
            "TargetIdentifier" to targetIdentifier,
            "SourceIdentifier" to sourceIdentifier,
            "Options" to options
        )
    }

    fun parseResponse(response: NSDictionary): Response {
        val name = response.objectForKey("MessageName")
        require(name is NSString && name.toString() == "Response") {
            "Expected MobileBackup2 Response message"
        }
        val errorNode = response.objectForKey("ErrorCode")
        require(errorNode is NSNumber) { "MobileBackup2 Response is missing numeric ErrorCode" }
        val errorCode = errorNode.toString().toLongOrNull()
            ?: throw IllegalArgumentException("MobileBackup2 ErrorCode must be an integer")
        val errorNodeText = response.objectForKey("Error")
        val error = if (errorNodeText is NSString) errorNodeText.toString() else null
        return Response(errorCode, error)
    }

    fun requireAccepted(response: NSDictionary) {
        val parsed = parseResponse(response)
        require(parsed.errorCode == 0L) {
            "iPhone rejected MobileBackup2 Restore request (ErrorCode ${parsed.errorCode})" +
                (parsed.error?.let { ": $it" } ?: "")
        }
    }
}
