package com.droidtools.app

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeoutException

/** First-stage usbmux device handshake over the Apple bulk endpoints. */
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

                // usbmuxd keeps an RX transfer queued before transmitting VERSION.
                // Read the whole USB packet into a roomy buffer: requesting only 8 bytes
                // can overflow when the iPhone returns the complete 20-byte VERSION packet.
                val request = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
                    .putInt(0).putInt(20).putInt(2).putInt(0).putInt(0)
                request.flip()

                val rxRequest = UsbRequest()
                if (!rxRequest.initialize(connection, input)) throw IllegalStateException("Не удалось подготовить USB IN-запрос")
                val rxBuffer = ByteBuffer.allocateDirect(1024)
                try {
                    if (!rxRequest.queue(rxBuffer)) throw IllegalStateException("Не удалось поставить USB IN-запрос в очередь")
                    writeExact(connection, output, request)
                    val completed = connection.requestWait(7000)
                        ?: throw IllegalStateException("USB IN-запрос завершился без результата")
                    if (completed !== rxRequest) throw IllegalStateException("Получен ответ от неожиданного USB-запроса")
                    rxBuffer.flip()
                    val received = ByteArray(rxBuffer.remaining())
                    rxBuffer.get(received)
                    if (received.size < 20) throw IllegalStateException(
                        "Короткий usbmux VERSION-ответ: получено ${received.size}/20 байт"
                    )
                    val packet = ByteBuffer.wrap(received).order(ByteOrder.BIG_ENDIAN)
                    val protocol = packet.int
                    val packetLength = packet.int
                    if (protocol != 0) throw IllegalStateException("Ожидался usbmux VERSION (0), получен protocol=$protocol")
                    if (packetLength < 20 || packetLength > received.size) throw IllegalStateException(
                        "Некорректная длина usbmux VERSION: header=$packetLength, USB-пакет=${received.size}"
                    )
                    val major = packet.int
                    val minor = packet.int
                    packet.int
                    if (major !in 1..2) throw IllegalStateException("iPhone сообщил неподдерживаемую версию usbmux $major.$minor")

                    if (major >= 2) {
                        val setup = ByteBuffer.allocate(17).order(ByteOrder.BIG_ENDIAN)
                            .putInt(2).putInt(17).putInt(0xfeedface.toInt())
                            .putShort(0).putShort(0xffff.toShort()).put(0x07).array()
                        writeExact(connection, output, setup)
                    }
                    return MuxHandshake(major, minor, intf.id)
                } finally {
                    try { rxRequest.cancel() } catch (_: Exception) { }
                    try { rxRequest.close() } catch (_: Exception) { }
                }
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

    private fun writeExact(connection: android.hardware.usb.UsbDeviceConnection, output: android.hardware.usb.UsbEndpoint, bytes: ByteBuffer) {
        val data = ByteArray(bytes.remaining())
        bytes.get(data)
        writeExact(connection, output, data)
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
