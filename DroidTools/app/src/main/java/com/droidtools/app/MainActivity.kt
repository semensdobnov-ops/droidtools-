package com.droidtools.app

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {
    private lateinit var usbManager: UsbManager
    private lateinit var status: TextView
    private lateinit var deviceInfo: TextView
    private lateinit var probeButton: Button
    private var currentAppleDevice: UsbDevice? = null

    private val permissionAction = "com.droidtools.app.USB_PERMISSION"

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                permissionAction -> {
                    val device = usbDeviceFrom(intent)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (device != null && granted) {
                        currentAppleDevice = device
                        showAppleDevice(device, "iPhone обнаружен · запускаю автоматическую USB-проверку…")
                        checkAppleMuxInterface()
                    } else {
                        currentAppleDevice = null
                        status.text = "Доступ к USB не предоставлен"
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanUsb()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    currentAppleDevice = null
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
        window.statusBarColor = Color.rgb(244, 246, 250)
        window.navigationBarColor = Color.rgb(244, 246, 250)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(22), dp(22), dp(28))
            setBackgroundColor(Color.rgb(244, 246, 250))
        }

        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logo = TextView(this).apply {
            text = "D"
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(Color.rgb(22, 112, 245), 18)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        val brandText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(13), 0, 0, 0)
        }
        brandText.addView(TextView(this).apply {
            text = "DroidTools"
            textSize = 25f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(Color.rgb(25, 31, 43))
        })
        brandText.addView(TextView(this).apply {
            text = "iPhone management"
            textSize = 13f
            setTextColor(Color.rgb(120, 130, 145))
        })
        brandRow.addView(logo)
        brandRow.addView(brandText)
        page.addView(brandRow)

        page.addView(TextView(this).apply {
            text = "Устройство"
            textSize = 21f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(27, 34, 47))
            setPadding(0, dp(30), 0, dp(12))
        })

        val statusCard = panel()
        status = TextView(this).apply {
            text = "Проверка USB…"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(30, 105, 75))
            setPadding(dp(15), dp(14), dp(15), dp(14))
            background = rounded(Color.rgb(231, 247, 239), 16)
        }
        statusCard.addView(status, LinearLayout.LayoutParams(-1, -2))
        page.addView(statusCard, matchWrap())

        page.addView(TextView(this).apply {
            text = "Информация"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(27, 34, 47))
            setPadding(0, dp(22), 0, dp(10))
        })
        val infoCard = panel()
        deviceInfo = TextView(this).apply {
            text = "Подключи iPhone кабелем USB-C — Lightning."
            textSize = 14f
            setTextColor(Color.rgb(67, 77, 93))
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        infoCard.addView(deviceInfo, matchWrap())
        page.addView(infoCard, matchWrap())

        page.addView(TextView(this).apply {
            text = "Инструменты"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(27, 34, 47))
            setPadding(0, dp(22), 0, dp(10))
        })

        val scanButton = actionButton("Найти iPhone", true).apply {
            setOnClickListener { scanUsb() }
        }
        page.addView(scanButton, matchWrap())

        probeButton = actionButton("Проверить Apple USB-интерфейс", false).apply {
            isEnabled = false
            alpha = 0.55f
            tag = "probe"
            setOnClickListener { checkAppleMuxInterface() }
        }
        page.addView(probeButton, spacedButtonParams())

        val rootButton = actionButton("Проверить Root / KernelSU", false).apply {
            setOnClickListener { checkRootDiagnostics() }
        }
        page.addView(rootButton, spacedButtonParams())

        page.addView(TextView(this).apply {
            text = "DroidTools 0.4.1  ·  USB diagnostics\nПроверка USB не читает содержимое iPhone. Поддержка usbmuxd и Lockdown pairing будет добавлена отдельно."
            textSize = 12f
            setTextColor(Color.rgb(133, 142, 155))
            setPadding(dp(4), dp(22), dp(4), 0)
            gravity = Gravity.CENTER
        })
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(page)
        })
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }

    private fun panel(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(17), dp(17), dp(17), dp(17))
        background = rounded(Color.WHITE, 22)
        elevation = dp(2).toFloat()
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun spacedButtonParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, dp(54)
    ).apply { topMargin = dp(10) }

    private fun actionButton(label: String, primary: Boolean): Button = Button(this).apply {
        text = label
        textSize = 14f
        isAllCaps = false
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (primary) Color.WHITE else Color.rgb(35, 49, 70))
        background = rounded(
            if (primary) Color.rgb(24, 112, 245) else Color.WHITE, 17
        )
        elevation = dp(2).toFloat()
        minHeight = dp(54)
        stateListAnimator = null
    }

    private fun setProbeEnabled(enabled: Boolean) {
        if (::probeButton.isInitialized) {
            probeButton.isEnabled = enabled
            probeButton.alpha = if (enabled) 1f else 0.55f
        }
    }

    private fun scanUsb() {
        val devices = usbManager.deviceList.values.toList()
        val apple = devices.firstOrNull { it.vendorId == 0x05AC }
        if (apple == null) {
            currentAppleDevice = null
            setProbeEnabled(false)
            status.text = "iPhone пока не обнаружен"
            deviceInfo.text = if (devices.isEmpty()) {
                "Android не видит USB-устройств. Проверь OTG/USB Host и кабель с передачей данных."
            } else {
                "Найдено USB-устройств: ${devices.size}\nApple iPhone среди них нет."
            }
            return
        }
        if (usbManager.hasPermission(apple)) {
            currentAppleDevice = apple
            setProbeEnabled(true)
            showAppleDevice(apple, "iPhone обнаружен · запускаю автоматическую USB-проверку…")
            checkAppleMuxInterface()
        } else {
            currentAppleDevice = null
            setProbeEnabled(false)
            status.text = "iPhone обнаружен · ожидается разрешение"
            val intent = Intent(permissionAction).setPackage(packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            usbManager.requestPermission(apple, PendingIntent.getBroadcast(this, 0, intent, flags))
            deviceInfo.text = basicDescription(apple)
        }
    }

    private fun checkAppleMuxInterface() {
        val device = currentAppleDevice
        if (device == null || !usbManager.hasPermission(device)) {
            status.text = "Сначала подключи iPhone и разреши USB-доступ"
            scanUsb()
            return
        }

        val configurations = (0 until device.configurationCount).map { device.getConfiguration(it) }
        val candidates = (0 until device.interfaceCount).map { interfaceIndex ->
            interfaceIndex to device.getInterface(interfaceIndex)
        }.filter { (_, intf) ->
            intf.interfaceClass == 0xFF &&
                intf.interfaceSubclass == 0xFE &&
                intf.interfaceProtocol == 0x02 &&
                hasBulkInAndOut(intf)
        }

        val configurationText = configurations.mapIndexed { index, config ->
            buildString {
                append("Configuration ${index + 1}: ID ${config.id}, interfaces ${config.interfaceCount}, max power ${config.maxPower} mA")
                append(", self-powered=${config.isSelfPowered}, remote-wakeup=${config.isRemoteWakeup}")
                for (i in 0 until config.interfaceCount) {
                    val intf = config.getInterface(i)
                    append("\n  Interface ${i + 1}: ID ${intf.id}, alt ${intf.alternateSetting}, class 0x${intf.interfaceClass.toString(16).uppercase()}, subclass 0x${intf.interfaceSubclass.toString(16).uppercase()}, protocol 0x${intf.interfaceProtocol.toString(16).uppercase()}, endpoints ${intf.endpointCount}")
                    for (e in 0 until intf.endpointCount) {
                        val ep = intf.getEndpoint(e)
                        val direction = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
                        val type = if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) "BULK" else "type ${ep.type}"
                        append("\n    ${direction} ${type}, address 0x${ep.address.toString(16).uppercase()}, packet ${ep.maxPacketSize}")
                    }
                }
            }
        }.joinToString("\n\\n")

        if (candidates.isEmpty()) {
            status.text = "Apple usbmux-интерфейс не найден в конфигурациях"
            deviceInfo.text = basicDescription(device) +
                "\nUSB configurations: ${device.configurationCount}\\n\\n$configurationText"
            return
        }

        val connection: UsbDeviceConnection? = usbManager.openDevice(device)
        if (connection == null) {
            status.text = "Не удалось открыть USB-устройство"
            deviceInfo.text = "Android разрешил обнаружение, но openDevice() не вернул USB-соединение."
            return
        }

        val attempts = mutableListOf<String>()
        val candidateText = candidates.joinToString("\n") { (interfaceIndex, intf) ->
            "Active interface ${interfaceIndex + 1} (ID ${intf.id}), alternate ${intf.alternateSetting}, endpoints ${intf.endpointCount}"
        }
        val rawDescriptorDump = try {
            connection.getRawDescriptors().take(256).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        } catch (e: Exception) {
            "Не удалось прочитать raw descriptors: ${e.javaClass.simpleName}: ${e.message ?: "no details"}"
        }
        var claimed: UsbInterface? = null
        try {
            for ((interfaceIndex, intf) in candidates) {
                val label = "active interface ${interfaceIndex + 1} (ID ${intf.id}), alternate ${intf.alternateSetting}"
                val ok = try {
                    connection.claimInterface(intf, true)
                } catch (e: Exception) {
                    attempts += "$label: exception ${e.javaClass.simpleName}: ${e.message ?: "no details"}"
                    false
                }
                attempts += "$label: claimInterface=$ok"
                if (ok) {
                    claimed = intf
                    break
                }
            }
        } finally {
            claimed?.let {
                try { connection.releaseInterface(it) } catch (_: Exception) { }
            }
            connection.close()
        }

        val descriptorText = "Raw USB descriptors (first 256 bytes):\n" +
            if (rawDescriptorDump.isBlank()) "(empty)" else rawDescriptorDump
        if (claimed != null) {
            status.text = "Apple USB-интерфейс захвачен"
            deviceInfo.text = basicDescription(device) +
                "\n\nУспешно: interface ID ${claimed.id}, alternate ${claimed.alternateSetting}." +
                "\n\nКандидаты:\n$candidateText" +
                "\n\n$descriptorText" +
                "\n\nAndroid открыл устройство и захватил интерфейс. usbmuxd-пакеты, Lockdown pairing и чтение iOS ещё не реализованы."
        } else {
            status.text = "Не удалось захватить Apple USB-интерфейс"
            deviceInfo.text = basicDescription(device) +
                "\n\nКандидаты (включая alternate setting):\n$candidateText" +
                "\n\nРезультат попыток:\n${attempts.joinToString("\n")}" +
                "\n\n$descriptorText" +
                "\n\nЭто диагностический результат Android USB Host API; он не означает, что iPhone не доверяет этому телефону."
        }
    }

    private fun checkRootDiagnostics() {
        status.text = "Проверка Root / KernelSU и USB sysfs…"
        val command = """
            id
            echo "--- Apple USB sysfs identifiers ---"
            grep -H . /sys/bus/usb/devices/*/idVendor /sys/bus/usb/devices/*/idProduct /sys/bus/usb/devices/*/busnum /sys/bus/usb/devices/*/devnum /sys/bus/usb/devices/*/authorized /sys/bus/usb/devices/*/bConfigurationValue 2>&1
            echo "--- USB interface descriptors and drivers ---"
            grep -H . /sys/bus/usb/devices/*:*/* 2>/dev/null | head -100
            echo "--- usbfs permissions ---"
            ls -ld /dev/bus/usb /dev/bus/usb/* 2>&1 | head -30
        """.trimIndent()
        val output = try {
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            if (!process.waitFor(8, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                "Root-команда не ответила за 8 секунд."
            } else {
                val result = process.inputStream.bufferedReader().use { it.readText() }.trim()
                "Exit code: " + process.exitValue() + "\\n" + result
            }
        } catch (e: Exception) {
            e.javaClass.simpleName + ": " + (e.message ?: "не удалось запустить su")
        }
        status.text = if (output.contains("uid=0")) "Root доступен · USB sysfs проверен" else "Root не подтверждён"
        deviceInfo.text = "KernelSU / USB sysfs — диагностика только для чтения:\\n\\n" + output +
            "\\n\\nНичего не изменялось: конфигурации, разрешения и драйверы USB не переключались."
    }

    private fun hasBulkInAndOut(intf: UsbInterface): Boolean {
        var hasIn = false
        var hasOut = false
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) hasIn = true
                if (ep.direction == UsbConstants.USB_DIR_OUT) hasOut = true
            }
        }
        return hasIn && hasOut
    }

    private fun showAppleDevice(device: UsbDevice, message: String) {
        status.text = message
        deviceInfo.text = describe(device)
    }

    private fun describe(d: UsbDevice): String = buildString {
        append(basicDescription(d))
        append("\n\nUSB interfaces and endpoints (Android active view):")
        for (i in 0 until d.interfaceCount) {
            val intf = d.getInterface(i)
            append("\n\nInterface ${i + 1} (ID ${intf.id})")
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
        append("\n\nDroidTools 0.4.1 · iOS-inspired interface.")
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
