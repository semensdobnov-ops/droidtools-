package com.droidtools.app

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** First-stage usbmux wire-protocol handshake; this is not Lockdown/TCP yet. */
internal object UsbMuxClient {
    data class MuxHandshake(val protocolMajor: Int, val protocolMinor: Int, val interfaceId: Int)

    fun probeMux(manager: UsbManager, device: UsbDevice, activeConfigurationId: Int?): MuxHandshake {
        if (!manager.hasPermission(device)) throw IllegalStateException("Нет разрешения Android USB")
        val candidates = activeMuxInterfaces(device, activeConfigurationId)
        if (candidates.isEmpty()) throw IllegalStateException("В активной USB-конфигурации нет Apple usbmux-интерфейса (FF/FE/02)")
        var lastError: Exception? = null
        for (intf in candidates) {
            val connection = manager.openDevice(device) ?: throw IllegalStateException("Android не смог открыть USB-устройство")
            var claimed = false
            try {
                claimed = connection.claimInterface(intf, true)
                if (!claimed) {
                    lastError = IllegalStateException("Не удалось захватить usbmux-интерфейс ${intf.id}")
                    continue
                }
                val endpoints = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
                val input = endpoints.first { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
                val output = endpoints.first { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }

                // Initial MUX_PROTO_VERSION request: legacy 8-byte header + version structure.
                val request = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
                    .putInt(0).putInt(20).putInt(2).putInt(0).putInt(0).array()
                writeExact(connection, output, request)

                val header = ByteBuffer.wrap(readExact(connection, input, 8)).order(ByteOrder.BIG_ENDIAN)
                val protocol = header.int
                val packetLength = header.int
                if (protocol != 0) throw IllegalStateException("Ожидался usbmux VERSION (0), получен protocol=$protocol")
                if (packetLength != 20) throw IllegalStateException("Некорректная длина usbmux VERSION: $packetLength")
                val version = ByteBuffer.wrap(readExact(connection, input, 12)).order(ByteOrder.BIG_ENDIAN)
                val major = version.int
                val minor = version.int
                version.int
                if (major !in 1..2) throw IllegalStateException("iPhone сообщил неподдерживаемую версию usbmux $major.$minor")

                if (major >= 2) {
                    // Version 2 setup packet: 16-byte mux header + setup byte 0x07.
                    val setup = ByteBuffer.allocate(17).order(ByteOrder.BIG_ENDIAN)
                        .putInt(2).putInt(17).putInt(0xfeedface.toInt())
                        .putShort(0).putShort(0xffff.toShort()).put(0x07).array()
                    writeExact(connection, output, setup)
                }
                return MuxHandshake(major, minor, intf.id)
            } catch (e: Exception) {
                lastError = e
            } finally {
                if (claimed) try { connection.releaseInterface(intf) } catch (_: Exception) { }
                connection.close()
            }
        }
        throw lastError ?: IllegalStateException("Не удалось выполнить usbmux handshake")
    }

    private fun activeMuxInterfaces(device: UsbDevice, activeConfigurationId: Int?): List<UsbInterface> {
        val active = activeConfigurationId?.let { id ->
            (0 until device.configurationCount).map { device.getConfiguration(it) }.firstOrNull { it.id == id }
        }
        val interfaces = if (active != null) (0 until active.interfaceCount).map { active.getInterface(it) }
            else (0 until device.interfaceCount).map { device.getInterface(it) }
        return interfaces.filter { isAppleMuxInterface(it) }
    }

    private fun readExact(connection: android.hardware.usb.UsbDeviceConnection, input: android.hardware.usb.UsbEndpoint, length: Int): ByteArray {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = connection.bulkTransfer(input, result, offset, length - offset, 7000)
            if (count <= 0) throw IllegalStateException("Ответ usbmux не получен: прочитано $offset/$length байт (код $count)")
            offset += count
        }
        return result
    }

    private fun writeExact(connection: android.hardware.usb.UsbDeviceConnection, output: android.hardware.usb.UsbEndpoint, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = connection.bulkTransfer(output, bytes, offset, bytes.size - offset, 7000)
            if (count <= 0) throw IllegalStateException("Отправка usbmux остановилась на $offset/${bytes.size} байт (код $count)")
            offset += count
        }
    }

    private fun isAppleMuxInterface(intf: UsbInterface): Boolean {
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
