package com.droidtools.app

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var usbManager: UsbManager
    private lateinit var status: TextView
    private lateinit var deviceInfo: TextView

    private val permissionAction = "com.droidtools.app.USB_PERMISSION"

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                permissionAction -> {
                    val device = usbDeviceFrom(intent)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (device != null && granted) {
                        showAppleDevice(device, "USB-доступ разрешён")
                    } else {
                        status.text = "Доступ к USB не предоставлен"
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanUsb()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    status.text = "iPhone отключён"
                    deviceInfo.text = "Подключи iPhone через USB-C — Lightning."
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        buildUi()
        val filter = IntentFilter().apply {
            addAction(permissionAction)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbReceiver, filter)
        }
        scanUsb()
    }

    private fun buildUi() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 48, 36, 32)
            setBackgroundColor(0xFF101318.toInt())
        }
        val title = TextView(this).apply {
            text = "DroidTools"
            textSize = 30f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER_VERTICAL
        }
        val subtitle = TextView(this).apply {
            text = "iPhone tools · Android host"
            textSize = 14f
            setTextColor(0xFFADB7C4.toInt())
            setPadding(0, 6, 0, 24)
        }
        status = TextView(this).apply {
            text = "Проверка USB…"
            textSize = 17f
            setTextColor(0xFF8FE3B0.toInt())
            setPadding(0, 12, 0, 16)
        }
        deviceInfo = TextView(this).apply {
            text = "Подключи iPhone кабелем USB-C — Lightning."
            textSize = 14f
            setTextColor(0xFFE7EAF0.toInt())
            setPadding(0, 8, 0, 24)
        }
        val scanButton = Button(this).apply {
            text = "Найти iPhone"
            setOnClickListener { scanUsb() }
        }
        val note = TextView(this).apply {
            text = "\nDroidTools 0.2.0 · USB diagnostics\n\nЭтот этап проверяет USB-интерфейсы и конечные точки устройства. Обмен по usbmuxd и сопряжение Lockdown будут следующим этапом; данные iOS пока не читаются."
            textSize = 13f
            setTextColor(0xFFADB7C4.toInt())
        }
        page.addView(title)
        page.addView(subtitle)
        page.addView(status)
        page.addView(deviceInfo)
        page.addView(scanButton)
        page.addView(note)
        setContentView(ScrollView(this).apply { addView(page) })
    }

    private fun scanUsb() {
        val devices = usbManager.deviceList.values.toList()
        val apple = devices.firstOrNull { it.vendorId == 0x05AC }
        if (apple == null) {
            status.text = "iPhone пока не обнаружен"
            deviceInfo.text = if (devices.isEmpty()) {
                "Android не видит USB-устройств. Проверь OTG/USB Host и кабель с передачей данных."
            } else {
                "Найдено USB-устройств: ${devices.size}\nApple iPhone среди них нет."
            }
            return
        }
        if (usbManager.hasPermission(apple)) {
            showAppleDevice(apple, "iPhone обнаружен · USB-доступ разрешён")
        } else {
            status.text = "iPhone обнаружен · ожидается разрешение"
            val intent = Intent(permissionAction).setPackage(packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            usbManager.requestPermission(apple, PendingIntent.getBroadcast(this, 0, intent, flags))
            deviceInfo.text = basicDescription(apple)
        }
    }

    private fun showAppleDevice(device: UsbDevice, message: String) {
        status.text = message
        deviceInfo.text = describe(device)
    }

    private fun describe(d: UsbDevice): String = buildString {
        append(basicDescription(d))
        append("\n\nUSB interfaces and endpoints:")
        for (i in 0 until d.interfaceCount) {
            val intf = d.getInterface(i)
            append("\n\nInterface ${i + 1}")
            append("\n  Class: 0x${intf.interfaceClass.toString(16).uppercase().padStart(2, '0')} (${className(intf.interfaceClass)})")
            append("\n  Subclass: 0x${intf.interfaceSubclass.toString(16).uppercase().padStart(2, '0')}")
            append("\n  Protocol: 0x${intf.interfaceProtocol.toString(16).uppercase().padStart(2, '0')}")
            append("\n  Endpoints: ${intf.endpointCount}")
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                val direction = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
                val type = when (ep.type) {
                    UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                    UsbConstants.USB_ENDPOINT_XFER_INT -> "INTERRUPT"
                    UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "CONTROL"
                    UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOCHRONOUS"
                    else -> "UNKNOWN"
                }
                append("\n    ${direction} · ${type} · address 0x${ep.address.toString(16).uppercase()} · max packet ${ep.maxPacketSize}")
            }
        }
        append("\n\nВажно: это описание USB-дескрипторов. Оно ещё не означает, что выполнено сопряжение или прочитаны сведения iOS.")
    }

    private fun basicDescription(d: UsbDevice): String =
        "Производитель USB: Apple\nVID: 0x${d.vendorId.toString(16).uppercase()}\nPID: 0x${d.productId.toString(16).uppercase()}\nUSB interfaces: ${d.interfaceCount}"

    private fun className(value: Int): String = when (value) {
        UsbConstants.USB_CLASS_PER_INTERFACE -> "Per-interface"
        UsbConstants.USB_CLASS_AUDIO -> "Audio"
        UsbConstants.USB_CLASS_COMM -> "Communications"
        UsbConstants.USB_CLASS_HID -> "HID"
        UsbConstants.USB_CLASS_PRINTER -> "Printer"
        UsbConstants.USB_CLASS_MASS_STORAGE -> "Mass storage"
        UsbConstants.USB_CLASS_HUB -> "Hub"
        UsbConstants.USB_CLASS_CDC_DATA -> "CDC data"
        UsbConstants.USB_CLASS_VENDOR_SPEC -> "Vendor specific"
        else -> "Other"
    }

    private fun usbDeviceFrom(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) { }
    }
}
