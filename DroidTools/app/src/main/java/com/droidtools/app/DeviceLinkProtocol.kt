package com.droidtools.app

import com.dd.plist.NSArray
import com.dd.plist.NSDictionary
import com.dd.plist.NSNumber
import com.dd.plist.NSObject
import com.dd.plist.NSString
import java.io.InputStream
import java.io.OutputStream

/**
 * Typed, offline DeviceLink/MobileBackup2 message helpers.
 *
 * The codec only serializes and validates protocol messages. It does not open
 * USB connections, start services, issue backup/restore requests, or modify a device.
 */
internal object DeviceLinkProtocol {
    private const val PROCESS_MESSAGE = "DLMessageProcessMessage"
    private const val HELLO = "Hello"
    private const val RESPONSE = "Response"

    data class HelloResponse(val protocolVersion: Double)

    /** Wraps a MobileBackup2 dictionary in the DeviceLink process-message envelope. */
    fun encodeProcessMessage(
        message: Map<String, *>,
        format: ApplePropertyListCodec.Format = ApplePropertyListCodec.Format.BINARY,
        maxBytes: Int = DeviceLinkFraming.DEFAULT_MAX_PAYLOAD_BYTES
    ): ByteArray {
        require(message.isNotEmpty()) { "DeviceLink process message must not be empty" }
        val payload = listOf(PROCESS_MESSAGE, message)
        return ApplePropertyListCodec.encodeObject(payload, format, maxBytes)
    }

    /** Extracts the dictionary from a DLMessageProcessMessage plist envelope. */
    fun decodeProcessMessage(data: ByteArray, maxBytes: Int = DeviceLinkFraming.DEFAULT_MAX_PAYLOAD_BYTES): NSDictionary {
        val root = ApplePropertyListCodec.parseObject(data, maxBytes)
        require(root is NSArray) { "DeviceLink message root must be an array" }
        require(root.count() == 2) { "DeviceLink process-message envelope must contain exactly two items" }
        val command = root.objectAtIndex(0)
        require(command is NSString && command.toString() == PROCESS_MESSAGE) {
            "Expected DLMessageProcessMessage envelope"
        }
        val message = root.objectAtIndex(1)
        require(message is NSDictionary) { "DeviceLink process-message body must be a dictionary" }
        return message
    }

    /** Writes one binary-plist DeviceLink process message using the bounded frame codec. */
    fun writeProcessMessage(output: OutputStream, message: Map<String, *>, maxBytes: Int = DeviceLinkFraming.DEFAULT_MAX_PAYLOAD_BYTES) {
        DeviceLinkFraming.writeFrame(output, encodeProcessMessage(message, maxBytes = maxBytes), maxBytes)
    }

    /** Reads and validates one binary-plist DeviceLink process message. */
    fun readProcessMessage(input: InputStream, maxBytes: Int = DeviceLinkFraming.DEFAULT_MAX_PAYLOAD_BYTES): NSDictionary {
        return decodeProcessMessage(DeviceLinkFraming.readFrame(input, maxBytes), maxBytes)
    }

    /** Builds the MobileBackup2 Hello dictionary. Caller supplies versions supported by the client. */
    fun createHello(supportedProtocolVersions: List<Double>): Map<String, Any> {
        require(supportedProtocolVersions.isNotEmpty()) { "At least one MobileBackup2 protocol version is required" }
        require(supportedProtocolVersions.all { it.isFinite() && it > 0.0 }) {
            "MobileBackup2 protocol versions must be finite positive numbers"
        }
        return mapOf(
            "MessageName" to HELLO,
            "SupportedProtocolVersions" to supportedProtocolVersions
        )
    }

    /** Validates a MobileBackup2 Response and returns the negotiated protocol version. */
    fun parseHelloResponse(response: NSDictionary): HelloResponse {
        val name = response.objectForKey("MessageName")
        require(name is NSString && name.toString() == RESPONSE) {
            "Expected MobileBackup2 Response message"
        }

        val errorNode = response.objectForKey("ErrorCode")
        require(errorNode is NSNumber) { "MobileBackup2 Response is missing numeric ErrorCode" }
        val errorCode = errorNode.toString().toLongOrNull()
            ?: throw IllegalArgumentException("MobileBackup2 ErrorCode must be an integer")
        require(errorCode == 0L) {
            if (errorCode == 1L) "iPhone reports no common MobileBackup2 protocol version"
            else "iPhone rejected MobileBackup2 Hello with ErrorCode " + errorCode
        }

        val versionNode = response.objectForKey("ProtocolVersion")
        require(versionNode is NSNumber) { "MobileBackup2 Response is missing numeric ProtocolVersion" }
        val version = versionNode.toString().toDoubleOrNull()
            ?: throw IllegalArgumentException("MobileBackup2 ProtocolVersion must be numeric")
        require(version.isFinite() && version > 0.0) { "MobileBackup2 ProtocolVersion is invalid" }
        return HelloResponse(version)
    }
}
