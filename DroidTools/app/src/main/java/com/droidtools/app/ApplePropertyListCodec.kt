package com.droidtools.app

import com.dd.plist.BinaryPropertyListWriter
import com.dd.plist.NSDictionary
import com.dd.plist.NSObject
import com.dd.plist.PropertyListParser
import java.io.ByteArrayOutputStream

/**
 * Bounded Apple property-list codec for DeviceLink messages.
 *
 * Supports Apple's XML and binary plist formats. This class only parses and
 * serializes values; it does not send protocol messages or touch a device.
 */
internal object ApplePropertyListCodec {
    const val DEFAULT_MAX_BYTES: Int = 16 * 1024 * 1024

    enum class Format { XML, BINARY }

    fun parseObject(data: ByteArray, maxBytes: Int = DEFAULT_MAX_BYTES): NSObject {
        require(maxBytes > 0) { "Property-list limit must be positive" }
        require(data.isNotEmpty()) { "Property-list data is empty" }
        require(data.size <= maxBytes) {
            "Property-list exceeds limit: " + data.size + "/" + maxBytes + " bytes"
        }
        return PropertyListParser.parse(data)
    }

    fun parseDictionary(data: ByteArray, maxBytes: Int = DEFAULT_MAX_BYTES): NSDictionary {
        val parsed = parseObject(data, maxBytes)
        require(parsed is NSDictionary) {
            "Expected a property-list dictionary as the root object"
        }
        return parsed
    }

    fun encodeObject(value: Any, format: Format, maxBytes: Int = DEFAULT_MAX_BYTES): ByteArray {
        return encodeParsedObject(NSObject.fromJavaObject(value), format, maxBytes)
    }

    /** Serializes an already parsed plist object without converting its value types. */
    fun encodeParsedObject(
        value: NSObject,
        format: Format,
        maxBytes: Int = DEFAULT_MAX_BYTES
    ): ByteArray {
        require(maxBytes > 0) { "Property-list limit must be positive" }
        val output = ByteArrayOutputStream()
        when (format) {
            Format.XML -> output.write(value.toXMLPropertyList().toByteArray(Charsets.UTF_8))
            Format.BINARY -> BinaryPropertyListWriter.write(value, output)
        }
        val result = output.toByteArray()
        require(result.isNotEmpty()) { "Encoded property-list is empty" }
        require(result.size <= maxBytes) {
            "Encoded property-list exceeds limit: " + result.size + "/" + maxBytes + " bytes"
        }
        return result
    }

    fun encodeDictionary(
        values: Map<String, *>,
        format: Format,
        maxBytes: Int = DEFAULT_MAX_BYTES
    ): ByteArray {
        require(maxBytes > 0) { "Property-list limit must be positive" }
        require(values.isNotEmpty()) { "Property-list dictionary must not be empty" }
        require(values.keys.all { it.isNotBlank() }) { "Property-list keys must not be blank" }

        val root = NSDictionary()
        values.forEach { (key, value) ->
            require(value != null) { "Null property-list value is not supported for key: " + key }
            root.put(key, NSObject.fromJavaObject(value))
        }

        val output = ByteArrayOutputStream()
        when (format) {
            Format.XML -> output.write(root.toXMLPropertyList().toByteArray(Charsets.UTF_8))
            Format.BINARY -> BinaryPropertyListWriter.write(root, output)
        }
        val result = output.toByteArray()
        require(result.isNotEmpty()) { "Encoded property-list is empty" }
        require(result.size <= maxBytes) {
            "Encoded property-list exceeds limit: " + result.size + "/" + maxBytes + " bytes"
        }
        return result
    }

    fun detectFormat(data: ByteArray): Format? {
        if (data.size >= 8 && data.copyOfRange(0, 8).contentEquals(
                byteArrayOf(0x62, 0x70, 0x6c, 0x69, 0x73, 0x74, 0x30, 0x30)
            )
        ) return Format.BINARY

        val prefix = data.take(256).toByteArray()
            .toString(Charsets.UTF_8)
            .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return if (prefix.startsWith("<?xml") || prefix.startsWith("<plist")) Format.XML else null
    }
}
