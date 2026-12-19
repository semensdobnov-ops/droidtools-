package com.droidtools.app

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Direct Lockdown framing over the iPhone's active Apple USB interface. */
internal object UsbMuxClient {
    data class LockdownProbe(val serviceType: String)

    fun probeLockdown(manager: UsbManager, device: UsbDevice, activeConfigurationId: Int?): LockdownProbe {
        if (!manager.hasPermission(device)) throw IllegalStateException("Нет разрешения Android USB")
        val candidates = activeMuxInterfaces(device, activeConfigurationId)
        if (candidates.isEmpty()) throw IllegalStateException("В активной USB-конфигурации нет Apple USB-интерфейса (FF/FE/02)")
        var lastError: Exception? = null
        for (intf in candidates) {
            val connection = manager.openDevice(device)
                ?: throw IllegalStateException("Android не смог открыть USB-устройство")
            var claimed = false
            try {
                claimed = connection.claimInterface(intf, true)
                if (!claimed) {
                    lastError = IllegalStateException("Не удалось захватить Apple USB-интерфейс ${intf.id}")
                    continue
                }
                val endpoints = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
                val input = endpoints.first { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
                val output = endpoints.first { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
                val query = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>Label</key><string>DroidTools</string>
<key>Request</key><string>QueryType</string>
</dict></plist>""".toByteArray(Charsets.UTF_8)
                val frame = ByteBuffer.allocate(4 + query.size).order(ByteOrder.BIG_ENDIAN).putInt(query.size).put(query).array()
                writeBulk(connection, output, frame)
                val reply = readLengthPrefixed(connection, input, 1024 * 1024)
                val serviceType = Regex("<key>Type</key>\\s*<string>([^<]+)</string>")
                    .find(reply)?.groupValues?.get(1)
                    ?: throw IllegalStateException("Lockdown ответил, но поле Type отсутствует: ${reply.take(300)}")
                val result = Regex("<key>Result</key>\\s*<string>([^<]+)</string>").find(reply)?.groupValues?.get(1)
                if (result != null && result != "Success") throw IllegalStateException("Lockdown QueryType: $result")
                return LockdownProbe(serviceType)
            } catch (e: Exception) {
                lastError = e
            } finally {
                if (claimed) try { connection.releaseInterface(intf) } catch (_: Exception) { }
                connection.close()
            }
        }
        throw lastError ?: IllegalStateException("Не удалось открыть Lockdown через активный USB-интерфейс")
    }

    private fun activeMuxInterfaces(device: UsbDevice, activeConfigurationId: Int?): List<UsbInterface> {
        val active = activeConfigurationId?.let { id ->
            (0 until device.configurationCount).map { device.getConfiguration(it) }.firstOrNull { it.id == id }
        }
        val interfaces = if (active != null) (0 until active.interfaceCount).map { active.getInterface(it) }
            else (0 until device.interfaceCount).map { device.getInterface(it) }
        return interfaces.filter { isAppleUsbInterface(it) }
    }

    private fun readLengthPrefixed(connection: android.hardware.usb.UsbDeviceConnection, input: android.hardware.usb.UsbEndpoint, maxLength: Int): String {
        val length = ByteBuffer.wrap(readExact(connection, input, 4)).order(ByteOrder.BIG_ENDIAN).int
        if (length <= 0 || length > maxLength) throw IllegalStateException("Некорректная длина Lockdown-ответа: $length")
        return readExact(connection, input, length).toString(Charsets.UTF_8)
    }

    private fun readExact(connection: android.hardware.usb.UsbDeviceConnection, input: android.hardware.usb.UsbEndpoint, length: Int): ByteArray {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = connection.bulkTransfer(input, result, offset, length - offset, 8000)
            if (count <= 0) throw IllegalStateException("Lockdown USB-ответ не получен: прочитано $offset/$length байт (код $count)")
            offset += count
        }
        return result
    }

    private fun writeBulk(connection: android.hardware.usb.UsbDeviceConnection, output: android.hardware.usb.UsbEndpoint, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = connection.bulkTransfer(output, bytes, offset, bytes.size - offset, 8000)
            if (count <= 0) throw IllegalStateException("Lockdown USB-отправка остановилась на $offset/${bytes.size} байт (код $count)")
            offset += count
        }
    }

    private fun isAppleUsbInterface(intf: UsbInterface): Boolean {
        if (intf.interfaceClass != 0xFF || intf.interfaceSubclass != 0xFE || intf.interfaceProtocol != 0x02 || intf.endpointCount != 2) return false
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
}
