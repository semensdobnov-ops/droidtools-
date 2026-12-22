package com.droidtools.app

import com.dd.plist.NSDictionary
import com.dd.plist.NSNumber
import com.dd.plist.NSString

/**
 * Parses the final MobileBackup2 DLMessageProcessMessage result dictionary.
 *
 * The result is informational only: parsing it never sends a message,
 * transfers data, reboots, or modifies a device.
 */
internal object MobileBackup2OperationResult {
    enum class Outcome { SUCCESS, FAILURE }

    data class Result(
        val errorCode: Long,
        val errorDescription: String?,
        val content: String?
    ) {
        val outcome: Outcome
            get() = if (errorCode == 0L) Outcome.SUCCESS else Outcome.FAILURE
    }

    fun parse(dictionary: NSDictionary): Result {
        val errorNode = dictionary.objectForKey("ErrorCode")
        require(errorNode is NSNumber) {
            "MobileBackup2 operation result is missing numeric ErrorCode"
        }
        val errorCode = errorNode.toString().toLongOrNull()
            ?: throw IllegalArgumentException("MobileBackup2 ErrorCode must be an integer")
        require(errorCode >= 0L) { "MobileBackup2 ErrorCode cannot be negative" }

        val descriptionNode = dictionary.objectForKey("ErrorDescription")
        require(descriptionNode == null || descriptionNode is NSString) {
            "MobileBackup2 ErrorDescription must be a string when present"
        }
        val contentNode = dictionary.objectForKey("Content")
        require(contentNode == null || contentNode is NSString) {
            "MobileBackup2 Content must be a string when present"
        }

        return Result(
            errorCode = errorCode,
            errorDescription = (descriptionNode as? NSString)?.toString(),
            content = (contentNode as? NSString)?.toString()
        )
    }
}
