package com.droidtools.app

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Direct USB Host transport for the first usbmux protocol stage (ListDevices). */
internal object UsbMuxClient {
    data class Device(val deviceId: Int, val udid: String)

    fun listDevices(manager: UsbManager, device: UsbDevice, activeConfigurationId: Int?): List<Device> {
        if (!manager.hasPermission(device)) throw IllegalStateException("Нет разрешения Android USB")
        val configurations = (0 until device.configurationCount).map { device.getConfiguration(it) }
        val ordered = configurations.sortedByDescending { it.id == activeConfigurationId }
        var lastError: Exception? = null
        for (configuration in ordered) {
            val candidates = (0 until configuration.interfaceCount).map { configuration.getInterface(it) }
                .filter { isMuxInterface(it) }
            for (intf in candidates) {
                val connection = manager.openDevice(device)
                    ?: throw IllegalStateException("Android не смог открыть USB-устройство")
                try {
                    if (activeConfigurationId != configuration.id && !connection.setConfiguration(configuration)) {
                        lastError = IllegalStateException("Не удалось выбрать USB-конфигурацию " + configuration.id)
                        continue
                    }
                    if (!connection.claimInterface(intf, true)) {
                        lastError = IllegalStateException("Android не смог захватить usbmux-интерфейс")
                        continue
                    }
                    val input = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
                        .first { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
                    val output = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
                        .first { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
                    return try {
                        parseDevices(transact(connection, input, output, listDevicesRequest()))
                    } finally {
                        try { connection.releaseInterface(intf) } catch (_: Exception) { }
                    }
                } catch (e: Exception) {
                    lastError = e
                } finally {
                    connection.close()
                }
            }
        }
        throw lastError ?: IllegalStateException("Apple usbmux-интерфейс не найден")
    }


    data class LockdownProbe(val serviceType: String, val deviceId: Int)

    /**
     * Opens the iPhone's Lockdown service through usbmux and sends the non-mutating
     * QueryType request. This verifies the usbmux Connect tunnel independently
     * from Android's USB interface-claim test. Pairing/TLS is a later protocol stage.
     */
    fun probeLockdown(
        manager: UsbManager,
        device: UsbDevice,
        activeConfigurationId: Int?,
        deviceId: Int
    ): LockdownProbe {
        if (!manager.hasPermission(device)) throw IllegalStateException("Нет разрешения Android USB")
        val configurations = (0 until device.configurationCount).map { device.getConfiguration(it) }
        val ordered = configurations.sortedByDescending { it.id == activeConfigurationId }
        var lastError: Exception? = null

        for (configuration in ordered) {
            val candidates = (0 until configuration.interfaceCount)
                .map { configuration.getInterface(it) }
                .filter { isMuxInterface(it) }
            for (intf in candidates) {
                val connection = manager.openDevice(device)
                    ?: throw IllegalStateException("Android не смог открыть USB-устройство")
                var claimed = false
                try {
                    if (activeConfigurationId != configuration.id && !connection.setConfiguration(configuration)) {
                        lastError = IllegalStateException("Не удалось выбрать USB-конфигурацию ${configuration.id}")
                        continue
                    }
                    claimed = connection.claimInterface(intf, true)
                    if (!claimed) {
                        lastError = IllegalStateException("Не удалось захватить usbmux-интерфейс для Lockdown")
                        continue
                    }
                    val endpoints = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
                    val input = endpoints.first { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
                    val output = endpoints.first { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }

                    val connectReply = exchangeMuxPacket(
                        connection, input, output,
                        muxPlistPacket("Connect", 2, """
                            <key>DeviceID</key><integer>$deviceId</integer>
                            <key>PortNumber</key><integer>32498</integer>
                        """.trimIndent())
                    )
                    val resultCode = Regex("<key>Number</key>\\s*<integer>(\\d+)</integer>")
                        .find(connectReply)?.groupValues?.get(1)?.toIntOrNull()
                    if (resultCode != 0) {
                        throw IllegalStateException("usbmux Connect отклонён: Result=${resultCode ?: "не указан"}; ${connectReply.take(240)}")
                    }

                    val query = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>Label</key><string>DroidTools</string>
<key>Request</key><string>QueryType</string>
</dict></plist>""".toByteArray(Charsets.UTF_8)
                    val frame = ByteBuffer.allocate(4 + query.size).order(ByteOrder.BIG_ENDIAN)
                        .putInt(query.size).put(query).array()
                    writeBulk(connection, output, frame)
                    val lockdownReply = readLengthPrefixed(connection, input, 1024 * 1024)
                    val serviceType = Regex("<key>Type</key>\\s*<string>([^<]+)</string>")
                        .find(lockdownReply)?.groupValues?.get(1)
                        ?: throw IllegalStateException("Lockdown ответил, но поле Type отсутствует: ${lockdownReply.take(300)}")
                    val result = Regex("<key>Result</key>\\s*<string>([^<]+)</string>")
                        .find(lockdownReply)?.groupValues?.get(1)
                    if (result != null && result != "Success") {
                        throw IllegalStateException("Lockdown QueryType: $result")
                    }
                    return LockdownProbe(serviceType, deviceId)
                } catch (e: Exception) {
                    lastError = e
                } finally {
                    if (claimed) {
                        try { connection.releaseInterface(intf) } catch (_: Exception) { }
                    }
                    connection.close()
                }
            }
        }
        throw lastError ?: IllegalStateException("Не найден usbmux-интерфейс для Lockdown")
    }

    private fun muxPlistPacket(messageType: String, tag: Int, fields: String): ByteArray {
        val plist = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>MessageType</key><string>$messageType</string>
<key>ClientVersionString</key><string>DroidTools</string>
<key>ProgName</key><string>DroidTools</string>
<key>kLibUSBMuxVersion</key><integer>3</integer>
$fields
</dict></plist>"""
        val body = plist.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(16 + body.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(16 + body.size).putInt(1).putInt(8).putInt(tag).put(body).array()
    }

    private fun exchangeMuxPacket(
        connection: UsbDeviceConnection,
        input: android.hardware.usb.UsbEndpoint,
        output: android.hardware.usb.UsbEndpoint,
        request: ByteArray
    ): String {
        writeBulk(connection, output, request)
        val header = readExact(connection, input, 16)
        val parsed = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val total = parsed.int
        val version = parsed.int
        val message = parsed.int
        parsed.int
        if (total < 16 || total > 1024 * 1024 || version != 1 || message != 8) {
            throw IllegalStateException("Некорректный ответ usbmux Connect (length=$total, version=$version, message=$message)")
        }
        return readExact(connection, input, total - 16).toString(Charsets.UTF_8)
    }

    private fun readLengthPrefixed(
        connection: UsbDeviceConnection,
        input: android.hardware.usb.UsbEndpoint,
        maxLength: Int
    ): String {
        val length = ByteBuffer.wrap(readExact(connection, input, 4)).order(ByteOrder.BIG_ENDIAN).int
        if (length <= 0 || length > maxLength) throw IllegalStateException("Некорректная длина Lockdown-ответа: $length")
        return readExact(connection, input, length).toString(Charsets.UTF_8)
    }

    private fun readExact(
        connection: UsbDeviceConnection,
        input: android.hardware.usb.UsbEndpoint,
        length: Int
    ): ByteArray {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = connection.bulkTransfer(input, result, offset, length - offset, 8000)
            if (count <= 0) throw IllegalStateException("USB-ответ оборвался на $offset/$length байт (код $count)")
            offset += count
        }
        return result
    }

    private fun writeBulk(
        connection: UsbDeviceConnection,
        output: android.hardware.usb.UsbEndpoint,
        bytes: ByteArray
    ) {
        var offset = 0
        while (offset < bytes.size) {
            val count = connection.bulkTransfer(output, bytes, offset, bytes.size - offset, 8000)
            if (count <= 0) throw IllegalStateException("USB-отправка остановилась на $offset/${bytes.size} байт (код $count)")
            offset += count
        }
    }

    private fun isMuxInterface(intf: UsbInterface): Boolean {
        if (intf.interfaceClass != 0xFF || intf.interfaceSubclass != 0xFE ||
            intf.interfaceProtocol != 0x02 || intf.endpointCount != 2) return false
        var hasIn = false
        var hasOut = false
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) return false
            if (ep.direction == UsbConstants.USB_DIR_IN) hasIn = true
            if (ep.direction == UsbConstants.USB_DIR_OUT) hasOut = true
        }
        return hasIn && hasOut
    }

    private fun listDevicesRequest(): ByteArray {
        val plist = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>MessageType</key><string>ListDevices</string>
<key>ClientVersionString</key><string>DroidTools</string>
<key>ProgName</key><string>DroidTools</string>
<key>kLibUSBMuxVersion</key><integer>3</integer>
</dict></plist>"""
        val body = plist.toByteArray(Charsets.UTF_8)
        val packet = ByteBuffer.allocate(16 + body.size).order(ByteOrder.LITTLE_ENDIAN)
        packet.putInt(16 + body.size)
        packet.putInt(1)
        packet.putInt(8)
        packet.putInt(1)
        packet.put(body)
        return packet.array()
    }

    private fun transact(
        connection: UsbDeviceConnection,
        input: android.hardware.usb.UsbEndpoint,
        output: android.hardware.usb.UsbEndpoint,
        request: ByteArray
    ): String {
        val written = connection.bulkTransfer(output, request, request.size, 5000)
        if (written != request.size) throw IllegalStateException("usbmux: отправлено " + written + " из " + request.size + " байт")
        val header = ByteArray(16)
        val headerRead = connection.bulkTransfer(input, header, header.size, 8000)
        if (headerRead != 16) throw IllegalStateException("usbmux: не получен заголовок ответа (код " + headerRead + ")")
        val parsed = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val totalLength = parsed.int
        val version = parsed.int
        val message = parsed.int
        parsed.int
        if (totalLength < 16 || totalLength > 1024 * 1024) throw IllegalStateException("usbmux: неверная длина ответа " + totalLength)
        if (version != 1 || message != 8) throw IllegalStateException("usbmux: неожиданный тип ответа (version=" + version + ", message=" + message + ")")
        val remaining = totalLength - 16
        val body = ByteArray(remaining)
        var offset = 0
        while (offset < remaining) {
            val count = connection.bulkTransfer(input, body, offset, remaining - offset, 8000)
            if (count <= 0) throw IllegalStateException("usbmux: ответ оборвался на " + offset + "/" + remaining + " байт")
            offset += count
        }
        return body.toString(Charsets.UTF_8)
    }

    private fun parseDevices(plist: String): List<Device> {
        if (!plist.contains("<plist")) throw IllegalStateException("usbmux вернул ответ не в формате plist: " + plist.take(240))
        val result = mutableListOf<Device>()
        for (match in Regex("<dict>(.*?)</dict>", setOf(RegexOption.DOT_MATCHES_ALL)).findAll(plist)) {
            val block = match.groupValues[1]
            val id = Regex("<key>DeviceID</key>\\s*<integer>(\\d+)</integer>").find(block)
                ?.groupValues?.get(1)?.toIntOrNull()
            val udid = Regex("<key>SerialNumber</key>\\s*<string>([^<]+)</string>").find(block)
                ?.groupValues?.get(1)?.trim()
            if (id != null && !udid.isNullOrBlank()) result += Device(id, udid)
        }
        if (result.isEmpty()) {
            val number = Regex("<key>Number</key>\\s*<integer>(\\d+)</integer>").find(plist)?.groupValues?.get(1) ?: "не указан"
            throw IllegalStateException("usbmux ответил, но не перечислил iPhone (Number=" + number + "). Ответ: " + plist.take(500))
        }
        return result
    }
}
