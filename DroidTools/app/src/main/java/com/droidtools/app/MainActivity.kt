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
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var usbManager: UsbManager
    private lateinit var status: TextView
    private lateinit var deviceInfo: TextView
    private lateinit var probeButton: Button
    private lateinit var logToggle: Button
    private var logExpanded = false
    private var currentAppleDevice: UsbDevice? = null
    private var darkTheme = false
    private val ioExecutor = Executors.newSingleThreadExecutor()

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
        darkTheme = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("dark_theme", false)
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
        val ink = if (darkTheme) Color.rgb(244, 246, 255) else Color.rgb(27, 31, 49)
        val muted = if (darkTheme) Color.rgb(158, 168, 193) else Color.rgb(111, 119, 143)
        val pageColor = if (darkTheme) Color.rgb(12, 15, 27) else Color.rgb(242, 244, 251)
        window.statusBarColor = pageColor
        window.navigationBarColor = pageColor
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (darkTheme) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(34))
            setBackgroundColor(pageColor)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(26))
        }
        header.addView(TextView(this).apply {
            text = "D"
            textSize = 23f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.rgb(65, 105, 250), Color.rgb(137, 83, 232))).apply { cornerRadius = dp(17).toFloat() }
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(50))
        })
        val heading = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(13), 0, 0, 0)
        }
        heading.addView(TextView(this).apply {
            text = "DroidTools"
            textSize = 23f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(ink)
        })
        heading.addView(TextView(this).apply {
            text = "iPHONE DEVICE CENTER"
            textSize = 9f
            letterSpacing = 0.16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(muted)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(heading)
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(Button(this).apply {
            text = if (darkTheme) "☀" else "☾"
            contentDescription = if (darkTheme) "Включить светлую тему" else "Включить тёмную тему"
            textSize = 19f
            isAllCaps = false
            setTextColor(ink)
            background = rounded(if (darkTheme) Color.rgb(37, 42, 63) else Color.WHITE, 18)
            minWidth = dp(48)
            minHeight = dp(46)
            stateListAnimator = null
            setOnClickListener {
                darkTheme = !darkTheme
                getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("dark_theme", darkTheme).apply()
                buildUi()
                scanUsb()
            }
        })
        page.addView(header)
        page.addView(TextView(this).apply {
            text = "Устройство"
            textSize = 29f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(ink)
        })
        page.addView(TextView(this).apply {
            text = "Подключение и диагностика iPhone"
            textSize = 14f
            setTextColor(muted)
            setPadding(0, dp(5), 0, dp(19))
        })
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                if (darkTheme) intArrayOf(Color.rgb(48, 57, 116), Color.rgb(79, 58, 143), Color.rgb(48, 69, 119))
                else intArrayOf(Color.rgb(57, 83, 185), Color.rgb(105, 78, 190), Color.rgb(76, 105, 191))
            ).apply { cornerRadius = dp(26).toFloat() }
            elevation = dp(5).toFloat()
        }
        val heroTop = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        heroTop.addView(TextView(this).apply {
            text = ""
            textSize = 30f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(Color.argb(42, 255, 255, 255), 17)
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(58))
        })
        val heroText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0) }
        heroText.addView(TextView(this).apply {
            text = "APPLE DEVICE"
            textSize = 9f
            letterSpacing = 0.16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(213, 221, 255))
        })
        heroText.addView(TextView(this).apply {
            text = "iPhone"
            textSize = 25f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, dp(2), 0, 0)
        })
        heroTop.addView(heroText)
        hero.addView(heroTop)
        hero.addView(View(this).apply { setBackgroundColor(Color.argb(55, 255, 255, 255)) },
            LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(17); bottomMargin = dp(13) })
        status = TextView(this).apply {
            text = "Ожидание подключения…"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        hero.addView(status)
        page.addView(hero, matchWrap())
        page.addView(sectionTitle("Сведения об устройстве", "DEVICE DETAILS"))
        val infoCard = panel()
        val infoHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        infoHeader.addView(TextView(this).apply {
            text = "USB"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (darkTheme) Color.rgb(190, 200, 255) else Color.rgb(72, 91, 166))
            gravity = Gravity.CENTER
            background = rounded(if (darkTheme) Color.rgb(48, 54, 88) else Color.rgb(235, 239, 255), 10)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(34))
        })
        infoHeader.addView(TextView(this).apply {
            text = "Технический отчёт"
            textSize = 15f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(ink)
            setPadding(dp(12), 0, 0, 0)
        })
        infoCard.addView(infoHeader)
        infoCard.addView(View(this).apply {
            setBackgroundColor(if (darkTheme) Color.rgb(60, 65, 88) else Color.rgb(229, 232, 241))
        }, LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(15); bottomMargin = dp(14) })
        deviceInfo = TextView(this).apply {
            text = "Подключи iPhone кабелем USB-C — Lightning."
            textSize = 13f
            setTextColor(if (darkTheme) Color.rgb(211, 217, 235) else Color.rgb(65, 72, 94))
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextIsSelectable(true)
        }
        deviceInfo.maxLines = 8
        infoCard.addView(deviceInfo, matchWrap())
        logToggle = Button(this).apply {
            text = "Показать полный журнал  ↓"
            textSize = 12f
            isAllCaps = false
            gravity = Gravity.CENTER
            setTextColor(if (darkTheme) Color.rgb(190, 200, 255) else Color.rgb(67, 91, 190))
            background = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            stateListAnimator = null
            setPadding(0, dp(8), 0, 0)
            setOnClickListener {
                logExpanded = !logExpanded
                deviceInfo.maxLines = if (logExpanded) 2000 else 8
                text = if (logExpanded) "Свернуть журнал  ↑" else "Показать полный журнал  ↓"
            }
        }
        infoCard.addView(logToggle, matchWrap())
        page.addView(infoCard, matchWrap())
        page.addView(sectionTitle("Инструменты", "TOOLS"))
        page.addView(actionButton("⌕    Найти iPhone", true).apply { setOnClickListener { scanUsb() } }, matchWrap())
        probeButton = actionButton("⌁    Проверить USB-интерфейс", false).apply {
            isEnabled = false
            alpha = 0.55f
            setOnClickListener { checkAppleMuxInterface() }
        }
        page.addView(probeButton, spacedButtonParams())
        page.addView(actionButton("◈    Проверить Root / KernelSU", false).apply { setOnClickListener { checkRootDiagnostics() } }, spacedButtonParams())
        page.addView(TextView(this).apply {
            text = "DROIDTOOLS 0.4.7  ·  DEVICE TOOLS\nUSB-диагностика не читает содержимое iPhone. Поддержка usbmuxd и Lockdown pairing ещё разрабатывается."
            textSize = 10f
            letterSpacing = 0.025f
            setTextColor(muted)
            setPadding(dp(8), dp(25), dp(8), 0)
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(page)
        })
    }

    private fun sectionTitle(title: String, eyebrow: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(23), dp(2), dp(11))
            addView(TextView(this@MainActivity).apply {
                text = eyebrow
                textSize = 9f
                letterSpacing = 0.15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (darkTheme) Color.rgb(137, 147, 177) else Color.rgb(133, 139, 162))
            })
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 18f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(if (darkTheme) Color.rgb(240, 242, 255) else Color.rgb(31, 37, 57))
                setPadding(0, dp(3), 0, 0)
            })
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), if (darkTheme) Color.rgb(74, 79, 108) else Color.argb(120, 255, 255, 255))
        }

    private fun panel(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(17), dp(17), dp(17), dp(17))
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            if (darkTheme) intArrayOf(Color.rgb(38, 42, 63), Color.rgb(29, 33, 52)) else intArrayOf(Color.argb(247, 255, 255, 255), Color.argb(226, 248, 249, 255))
        ).apply {
            cornerRadius = dp(24).toFloat()
            setStroke(dp(1), if (darkTheme) Color.rgb(67, 73, 101) else Color.argb(190, 255, 255, 255))
        }
        elevation = dp(3).toFloat()
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun spacedButtonParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, dp(56)
    ).apply { topMargin = dp(10) }

    private fun actionButton(label: String, primary: Boolean): Button = Button(this).apply {
        text = label
        textSize = 14f
        isAllCaps = false
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(if (primary) Color.WHITE else if (darkTheme) Color.rgb(239, 242, 255) else Color.rgb(49, 57, 82))
        background = if (primary) {
            GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(67, 105, 247), Color.rgb(125, 91, 235))
            ).apply { cornerRadius = dp(18).toFloat() }
        } else {
            GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                if (darkTheme) intArrayOf(Color.rgb(43, 47, 69), Color.rgb(33, 37, 57)) else intArrayOf(Color.argb(250, 255, 255, 255), Color.argb(232, 244, 246, 253))
            ).apply {
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), if (darkTheme) Color.rgb(71, 76, 105) else Color.argb(210, 255, 255, 255))
            }
        }
        elevation = dp(2).toFloat()
        minHeight = dp(56)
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
        }.joinToString("\n\n")

        if (candidates.isEmpty()) {
            status.text = "Apple usbmux-интерфейс не найден в конфигурациях"
            deviceInfo.text = basicDescription(device) +
                "\nUSB configurations: ${device.configurationCount}\n\n$configurationText"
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
        ioExecutor.execute {
            val command = "id; echo USB_DEVICE_IDENTIFIERS; grep -H . /sys/bus/usb/devices/*/idVendor /sys/bus/usb/devices/*/idProduct /sys/bus/usb/devices/*/authorized /sys/bus/usb/devices/*/bConfigurationValue 2>&1; echo INTERFACE_DESCRIPTORS; grep -H . /sys/bus/usb/devices/*:*/bInterfaceNumber /sys/bus/usb/devices/*:*/bInterfaceClass /sys/bus/usb/devices/*:*/bInterfaceSubClass /sys/bus/usb/devices/*:*/bInterfaceProtocol 2>&1; echo INTERFACE_DRIVER_LINKS; ls -l /sys/bus/usb/devices/*:*/driver 2>&1; echo USBFS_PERMISSIONS; ls -ld /dev/bus/usb /dev/bus/usb/* 2>&1 | head -30"
            val output = try {
                val process = ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true).start()
                val outputFuture = java.util.concurrent.FutureTask<String> { process.inputStream.bufferedReader().use { it.readText() } }
                Thread(outputFuture).apply { isDaemon = true; start() }
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    "Root-команда превысила лимит 10 секунд."
                } else {
                    val result = try { outputFuture.get(2, TimeUnit.SECONDS).trim() } catch (_: Exception) { "Не удалось прочитать вывод команды." }
                    "Exit code: " + process.exitValue() + "\n" + result
                }
            } catch (e: Exception) {
                e.javaClass.simpleName + ": " + (e.message ?: "не удалось запустить su")
            }
            runOnUiThread {
                if (!isFinishing) {
                    status.text = if (output.contains("uid=0")) "Root доступен · USB sysfs проверен" else "Root не подтверждён"
                    deviceInfo.text = "KernelSU / USB sysfs — диагностика только для чтения:\n\n" + output + "\n\nНастройки USB и драйверы не изменялись."
                }
            }
        }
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
        append("\n\nDroidTools 0.4.6 · iOS-inspired interface.")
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
        ioExecutor.shutdownNow()
    }
}
