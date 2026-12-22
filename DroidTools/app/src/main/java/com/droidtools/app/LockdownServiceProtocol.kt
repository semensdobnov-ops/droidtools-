package com.droidtools.app

import com.dd.plist.NSDictionary
import com.dd.plist.NSNumber
import com.dd.plist.NSObject
import com.dd.plist.NSString

/**
 * Offline Lockdown StartService request/response codec.
 *
 * It prepares and validates the plist exchange only. It does not open a
 * Lockdown socket, start a service, or connect to an iPhone.
 */
internal object LockdownServiceProtocol {
    const val MOBILE_BACKUP2_SERVICE = "com.apple.mobilebackup2"

    data class ServiceDescriptor(
        val identifier: String,
        val port: Int,
        val sslEnabled: Boolean
    )

    fun createStartServiceRequest(
        serviceIdentifier: String = MOBILE_BACKUP2_SERVICE,
        label: String = "DroidTools"
    ): Map<String, Any> {
        require(serviceIdentifier.isNotBlank()) { "Lockdown service identifier must not be blank" }
        require(label.isNotBlank()) { "Lockdown request label must not be blank" }
        return mapOf(
            "Label" to label,
            "Request" to "StartService",
            "Service" to serviceIdentifier
        )
    }

    fun parseStartServiceResponse(
        response: NSDictionary,
        expectedIdentifier: String = MOBILE_BACKUP2_SERVICE
    ): ServiceDescriptor {
        require(expectedIdentifier.isNotBlank()) { "Expected service identifier must not be blank" }

        val resultNode = response.objectForKey("Result")
        require(resultNode is NSString && resultNode.toString() == "Success") {
            val error = response.objectForKey("Error")
            val detail = if (error is NSString) error.toString() else "missing or unsuccessful Result"
            "Lockdown StartService failed: " + detail
        }

        val portNode = response.objectForKey("Port")
        require(portNode is NSNumber) { "Lockdown StartService response is missing numeric Port" }
        val port = portNode.toString().toLongOrNull()
            ?: throw IllegalArgumentException("Lockdown service Port must be an integer")
        require(port in 1L..65535L) { "Lockdown service Port is outside the valid TCP range" }

        val sslNode = response.objectForKey("EnableServiceSSL")
        val sslEnabled = when {
            sslNode == null -> false
            sslNode is NSNumber && sslNode.toString() == "true" -> true
            sslNode is NSNumber && sslNode.toString() == "false" -> false
            else -> throw IllegalArgumentException("Lockdown EnableServiceSSL must be a boolean")
        }

        return ServiceDescriptor(expectedIdentifier, port.toInt(), sslEnabled)
    }

    fun parseStartServiceResponse(data: ByteArray): ServiceDescriptor {
        return parseStartServiceResponse(
            ApplePropertyListCodec.parseDictionary(data),
            MOBILE_BACKUP2_SERVICE
        )
    }
}
