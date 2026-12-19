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
    private var infoAttemptedDeviceId: Int? = null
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
                    infoAttemptedDeviceId = null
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
        page.addView(actionButton("⌕    Получить сведения iPhone", true).apply { setOnClickListener { readIphoneInfo() } }, matchWrap())
        probeButton = actionButton("⌁    Проверить USB-интерфейс", false).apply {
            isEnabled = false
            alpha = 0.55f
            setOnClickListener { checkAppleMuxInterface() }
        }
        page.addView(probeButton, spacedButtonParams())
        page.addView(actionButton("◈    Проверить Root / KernelSU", false).apply { setOnClickListener { checkRootDiagnostics() } }, spacedButtonParams())
        page.addView(TextView(this).apply {
            text = "DROIDTOOLS 0.4.9  ·  DEVICE TOOLS\nЧтение сведений выполняется через usbmuxd и Lockdown с подтверждением доверия на iPhone."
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

        status.text = "Проверяю USB-интерфейсы iPhone…"
        setProbeEnabled(false)
        ioExecutor.execute {
            val result = try {
                performAppleMuxInterfaceCheck(device)
            } catch (e: Exception) {
                "Ошибка USB-проверки" to (
                    e.javaClass.simpleName + ": " + (e.message ?: "нет подробностей")
                )
            }
            runOnUiThread {
                if (!isFinishing && currentAppleDevice?.deviceId == device.deviceId) {
                    status.text = result.first
                    deviceInfo.text = result.second
                    setProbeEnabled(true)
                    if (result.first.contains("успешно захвачен") && infoAttemptedDeviceId != device.deviceId) {
                        infoAttemptedDeviceId = device.deviceId
                        readIphoneInfo()
                    }
                }
            }
        }
    }

    private fun readActiveConfigurationId(device: UsbDevice): Int? {
        val match = Regex("/dev/bus/usb/(\\d+)/(\\d+)").find(device.deviceName) ?: return null
        val bus = match.groupValues[1].toIntOrNull() ?: return null
        val address = match.groupValues[2].toIntOrNull() ?: return null
        val command = "for p in /sys/bus/usb/devices/*; do " +
            "[ -r \"\$p/busnum\" ] || continue; " +
            "[ \"\$(cat \"\$p/busnum\" 2>/dev/null)\" = \"$bus\" ] || continue; " +
            "[ \"\$(cat \"\$p/devnum\" 2>/dev/null)\" = \"$address\" ] || continue; " +
            "cat \"\$p/bConfigurationValue\" 2>/dev/null; exit 0; done"
        return try {
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                null
            } else {
                process.inputStream.bufferedReader().use { it.readText().trim().lineSequence().firstOrNull()?.toIntOrNull() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun performAppleMuxInterfaceCheck(device: UsbDevice): Pair<String, String> {
        if (!usbManager.hasPermission(device)) {
            return "Нет разрешения USB" to "Android не выдал приложению доступ к iPhone. Переподключи кабель и подтверди запрос USB."
        }

        val configurations = (0 until device.configurationCount).map { device.getConfiguration(it) }
        val activeConfigurationId = readActiveConfigurationId(device)
        val activeConfiguration = configurations.firstOrNull { it.id == activeConfigurationId }

        fun interfaceDescription(intf: UsbInterface): String {
            val endpoints = (0 until intf.endpointCount).joinToString(", ") { index ->
                val endpoint = intf.getEndpoint(index)
                val direction = if (endpoint.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
                "$direction/${if (endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK) "BULK" else "TYPE-${endpoint.type}"} 0x${endpoint.address.toString(16).uppercase()}"
            }
            return "ID ${intf.id}, alt ${intf.alternateSetting}, class 0x${intf.interfaceClass.toString(16).uppercase()}, subclass 0x${intf.interfaceSubclass.toString(16).uppercase()}, protocol 0x${intf.interfaceProtocol.toString(16).uppercase()}, endpoints [$endpoints]"
        }

        val configurationCandidates = configurations.sortedByDescending { it.id }.mapNotNull { config ->
            val matches = (0 until config.interfaceCount)
                .map { index -> index to config.getInterface(index) }
                .filter { (_, intf) -> isAppleMuxInterface(intf) }
            if (matches.isEmpty()) null else config to matches
        }

        val allCandidatesText = if (configurationCandidates.isEmpty()) {
            "Apple usbmux-интерфейс (FF/FE/02, два BULK endpoint) не найден ни в одной конфигурации."
        } else {
            configurationCandidates.joinToString("\n") { (config, matches) ->
                matches.joinToString("\n") { (index, intf) ->
                    "Конфигурация ${config.id}, интерфейс ${index + 1}: ${interfaceDescription(intf)}"
                }
            }
        }

        val configurationText = configurations.joinToString("\n\n") { config ->
            buildString {
                append("Configuration ID ${config.id}: interfaces ${config.interfaceCount}, max power ${config.maxPower} mA")
                for (i in 0 until config.interfaceCount) {
                    append("\n  Interface ${i + 1}: ${interfaceDescription(config.getInterface(i))}")
                }
            }
        }

        if (activeConfiguration == null) {
            return "Не удалось определить активную USB-конфигурацию" to
                (basicDescription(device) +
                    "\nUSB-путь Android: ${device.deviceName}" +
                    "\nАктивная конфигурация из sysfs не определена; переключение не выполнялось." +
                    "\n\nНайденные usbmux-кандидаты:\n$allCandidatesText" +
                    "\n\nВсе конфигурации:\n$configurationText")
        }

        val selected = configurationCandidates.firstOrNull()
            ?: return "Apple usbmux-интерфейс не найден" to
                (basicDescription(device) +
                    "\nАктивная конфигурация: ${activeConfiguration.id}" +
                    "\n\n$configurationText")

        val targetConfiguration = selected.first
        val targetInterfaces = selected.second
        val connection = usbManager.openDevice(device)
            ?: return "Не удалось открыть USB-устройство" to
                "Android разрешил обнаружение iPhone, но UsbManager.openDevice() не вернул соединение.\nUSB-путь: ${device.deviceName}"

        var configurationChanged = false
        var claimed: UsbInterface? = null
        val attempts = mutableListOf<String>()
        var configurationResult = "Конфигурация уже активна: ${activeConfiguration.id}"

        try {
            if (targetConfiguration.id != activeConfiguration.id) {
                val changed = try {
                    connection.setConfiguration(targetConfiguration)
                } catch (e: Exception) {
                    attempts += "setConfiguration(${targetConfiguration.id}): ${e.javaClass.simpleName}: ${e.message ?: "нет подробностей"}"
                    false
                }
                configurationChanged = changed
                configurationResult = "Переключение конфигурации ${activeConfiguration.id} → ${targetConfiguration.id}: $changed"
                if (!changed) {
                    return "Не удалось выбрать usbmux-конфигурацию ${targetConfiguration.id}" to
                        (basicDescription(device) +
                            "\n$configurationResult" +
                            "\n\nКандидаты:\n$allCandidatesText" +
                            "\n\nПроверка claimInterface не запускалась, потому что конфигурация не переключилась." +
                            "\n\nВсе конфигурации:\n$configurationText")
                }
            }

            for ((interfaceIndex, intf) in targetInterfaces) {
                val label = "interface ${interfaceIndex + 1} (${interfaceDescription(intf)})"
                val ok = try {
                    connection.claimInterface(intf, true)
                } catch (e: Exception) {
                    attempts += "$label: ${e.javaClass.simpleName}: ${e.message ?: "no details"}"
                    false
                }
                attempts += "$label: claimInterface=$ok"
                if (ok) {
                    claimed = intf
                    break
                }
            }

            if (claimed == null && configurationChanged) {
                val restored = try {
                    connection.setConfiguration(activeConfiguration)
                } catch (_: Exception) {
                    false
                }
                configurationResult += "\nВозврат исходной конфигурации ${activeConfiguration.id}: $restored"
            }
        } finally {
            claimed?.let {
                try { connection.releaseInterface(it) } catch (_: Exception) { }
            }
            connection.close()
        }

        val candidateLines = targetInterfaces.joinToString("\n") { (index, intf) ->
            "Interface ${index + 1}: ${interfaceDescription(intf)}"
        }
        val resultText = basicDescription(device) +
            "\nUSB-путь Android: ${device.deviceName}" +
            "\nИсходная активная конфигурация: ${activeConfiguration.id}" +
            "\n$configurationResult" +
            "\n\nВыбранные usbmux-интерфейсы:\n$candidateLines" +
            "\n\nРезультат попыток:\n${attempts.joinToString("\n")}" +
            "\n\nВсе конфигурации:\n$configurationText"

        return if (claimed != null) {
            "Apple USB-интерфейс успешно захвачен" to
                (resultText + "\n\nAndroid открыл нужную конфигурацию и захватил интерфейс. Следующий этап — обмен usbmuxd и Lockdown pairing.")
        } else {
            "Не удалось захватить Apple USB-интерфейс" to
                (resultText + "\n\nКонфигурация не оставлена изменённой, если захват интерфейса не удался.")
        }
    }

    private fun isAppleMuxInterface(intf: UsbInterface): Boolean {
        if (intf.interfaceClass != 0xFF ||
            intf.interfaceSubclass != 0xFE ||
            intf.interfaceProtocol != 0x02 ||
            intf.endpointCount != 2
        ) return false

        var hasBulkIn = false
        var hasBulkOut = false
        for (i in 0 until intf.endpointCount) {
            val endpoint = intf.getEndpoint(i)
            if (endpoint.type != UsbConstants.USB_ENDPOINT_XFER_BULK) return false
            if (endpoint.direction == UsbConstants.USB_DIR_IN) hasBulkIn = true
            if (endpoint.direction == UsbConstants.USB_DIR_OUT) hasBulkOut = true
        }
        return hasBulkIn && hasBulkOut
    }

    private fun readIphoneInfo() {
        val device = currentAppleDevice
        if (device == null || !usbManager.hasPermission(device)) {
            status.text = "Сначала подключи iPhone и разреши USB-доступ"
            scanUsb()
            return
        }

        status.text = "Запускаю usbmuxd и запрашиваю сведения iPhone…"
        deviceInfo.text = "Проверяю наличие компонентов связи и pairing с iPhone. Если на iPhone появится запрос доверия, подтверди его."
        setProbeEnabled(false)

        ioExecutor.execute {
            val command = """
                PREFIX=/data/data/com.termux/files/usr
                export PREFIX
                export PATH="${'$'}PREFIX/bin:${'$'}PATH"
                export LD_LIBRARY_PATH="${'$'}PREFIX/lib"
                mkdir -p "${'$'}PREFIX/var/run" "${'$'}PREFIX/var/lib/lockdown" "${'$'}PREFIX/var/log"
                if [ ! -x "${'$'}PREFIX/bin/usbmuxd" ] || [ ! -x "${'$'}PREFIX/bin/idevice_id" ] || [ ! -x "${'$'}PREFIX/bin/ideviceinfo" ] || [ ! -x "${'$'}PREFIX/bin/idevicepair" ]; then
                    echo "DROIDTOOLS_ERROR:TERMUX_PACKAGES_MISSING"
                    exit 10
                fi
                if [ ! -S "${'$'}PREFIX/var/run/usbmuxd" ]; then
                    nohup "${'$'}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/bin:${'$'}PATH"
                export LD_LIBRARY_PATH="${'$'}PREFIX/lib"
                mkdir -p "${'$'}PREFIX/var/run" "${'$'}PREFIX/var/lib/lockdown" "${'$'}PREFIX/var/log"
                if [ ! -x "${'$'}PREFIX/bin/usbmuxd" ] || [ ! -x "${'$'}PREFIX/bin/idevice_id" ] || [ ! -x "${'$'}PREFIX/bin/ideviceinfo" ] || [ ! -x "${'$'}PREFIX/bin/idevicepair" ]; then
                    echo "DROIDTOOLS_ERROR:TERMUX_PACKAGES_MISSING"
                    exit 10
                fi
                if [ ! -S "${'$'}PREFIX/var/run/usbmuxd" ]; then
                    nohup "${'$'}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PATH"
                export LD_LIBRARY_PATH="${'$'}PREFIX/lib"
                mkdir -p "${'$'}PREFIX/var/run" "${'$'}PREFIX/var/lib/lockdown" "${'$'}PREFIX/var/log"
                if [ ! -x "${'$'}PREFIX/bin/usbmuxd" ] || [ ! -x "${'$'}PREFIX/bin/idevice_id" ] || [ ! -x "${'$'}PREFIX/bin/ideviceinfo" ] || [ ! -x "${'$'}PREFIX/bin/idevicepair" ]; then
                    echo "DROIDTOOLS_ERROR:TERMUX_PACKAGES_MISSING"
                    exit 10
                fi
                if [ ! -S "${'$'}PREFIX/var/run/usbmuxd" ]; then
                    nohup "${'$'}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/lib"
                mkdir -p "${'$'}PREFIX/var/run" "${'$'}PREFIX/var/lib/lockdown" "${'$'}PREFIX/var/log"
                if [ ! -x "${'$'}PREFIX/bin/usbmuxd" ] || [ ! -x "${'$'}PREFIX/bin/idevice_id" ] || [ ! -x "${'$'}PREFIX/bin/ideviceinfo" ] || [ ! -x "${'$'}PREFIX/bin/idevicepair" ]; then
                    echo "DROIDTOOLS_ERROR:TERMUX_PACKAGES_MISSING"
                    exit 10
                fi
                if [ ! -S "${'$'}PREFIX/var/run/usbmuxd" ]; then
                    nohup "${'$'}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/var/run" "${'$'}PREFIX/var/lib/lockdown" "${'$'}PREFIX/var/log"
                if [ ! -x "${'$'}PREFIX/bin/usbmuxd" ] || [ ! -x "${'$'}PREFIX/bin/idevice_id" ] || [ ! -x "${'$'}PREFIX/bin/ideviceinfo" ] || [ ! -x "${'$'}PREFIX/bin/idevicepair" ]; then
                    echo "DROIDTOOLS_ERROR:TERMUX_PACKAGES_MISSING"
                    exit 10
                fi
                if [ ! -S "${'$'}PREFIX/var/run/usbmuxd" ]; then
                    nohup "${'$'}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/var/lib/lockdown" "${'$'}PREFIX/var/log"
                if [ ! -x "${'$'}PREFIX/bin/usbmuxd" ] || [ ! -x "${'$'}PREFIX/bin/idevice_id" ] || [ ! -x "${'$'}PREFIX/bin/ideviceinfo" ] || [ ! -x "${'$'}PREFIX/bin/idevicepair" ]; then
                    echo "DROIDTOOLS_ERROR:TERMUX_PACKAGES_MISSING"
                    exit 10
                fi
                if [ ! -S "${'$'}PREFIX/var/run/usbmuxd" ]; then
                    nohup "${'$'}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/var/log"
                if [ ! -x "${'$'}PREFIX/bin/usbmuxd" ] || [ ! -x "${'$'}PREFIX/bin/idevice_id" ] || [ ! -x "${'$'}PREFIX/bin/ideviceinfo" ] || [ ! -x "${'$'}PREFIX/bin/idevicepair" ]; then
                    echo "DROIDTOOLS_ERROR:TERMUX_PACKAGES_MISSING"
                    exit 10
                fi
                if [ ! -S "${'$'}PREFIX/var/run/usbmuxd" ]; then
                    nohup "${'$'}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/bin/usbmuxd" ] || [ ! -x "${'$'}PREFIX/bin/idevice_id" ] || [ ! -x "${'$'}PREFIX/bin/ideviceinfo" ] || [ ! -x "${'$'}PREFIX/bin/idevicepair" ]; then
                    echo "DROIDTOOLS_ERROR:TERMUX_PACKAGES_MISSING"
                    exit 10
                fi
                if [ ! -S "${'$'}PREFIX/var/run/usbmuxd" ]; then
                    nohup "${'$'}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/bin/idevice_id" ] || [ ! -x "${'$'}PREFIX/bin/ideviceinfo" ] || [ ! -x "${'$'}PREFIX/bin/idevicepair" ]; then
                    echo "DROIDTOOLS_ERROR:TERMUX_PACKAGES_MISSING"
                    exit 10
                fi
                if [ ! -S "${'$'}PREFIX/var/run/usbmuxd" ]; then
                    nohup "${'$'}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/bin/ideviceinfo" ] || [ ! -x "${'$'}PREFIX/bin/idevicepair" ]; then
                    echo "DROIDTOOLS_ERROR:TERMUX_PACKAGES_MISSING"
                    exit 10
                fi
                if [ ! -S "${'$'}PREFIX/var/run/usbmuxd" ]; then
                    nohup "${'$'}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/bin/idevicepair" ]; then
                    echo "DROIDTOOLS_ERROR:TERMUX_PACKAGES_MISSING"
                    exit 10
                fi
                if [ ! -S "${'$'}PREFIX/var/run/usbmuxd" ]; then
                    nohup "${'$'}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/var/run/usbmuxd" ]; then
                    nohup "${'$'}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/bin/usbmuxd" -f > "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/var/log/droidtools-usbmuxd.log" 2>&1 < /dev/null &
                    sleep 3
                fi
                export USBMUXD_SOCKET_ADDRESS="UNIX:${'$'}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/var/run/usbmuxd"
                UDID=${'$'}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}("${'$'}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/bin/idevice_id" -l 2>&1 | head -n 1)
                if [ -z "${'$'}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}UDID" ]; then
                    echo "DROIDTOOLS_ERROR:NO_DEVICE_IN_USBMUX"
                    cat "${'$'}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/var/log/droidtools-usbmuxd.log" 2>/dev/null
                    exit 11
                fi
                echo "__UDID__=${'$'}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}UDID"
                "${'$'}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/bin/idevicepair" -u "${'$'}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}UDID" pair
                PAIR_CODE=${'$'}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}?
                if [ "${'$'}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PAIR_CODE" -ne 0 ]; then
                    echo "DROIDTOOLS_ERROR:PAIRING_REQUIRED_OR_FAILED"
                    exit 12
                fi
                for KEY in DeviceName ProductType ProductVersion SerialNumber UniqueDeviceID; do
                    VALUE=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}UDID" -k "${'$'}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}KEY" 2>&1)
                    printf '__FIELD__%s=%s\n' "${'$'}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}KEY" "${'$'}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}VALUE"
                done
                BATTERY=${'$'}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}("${'$'}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}PREFIX/bin/ideviceinfo" -u "${'$'}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}UDID" -q com.apple.mobile.battery -k BatteryCurrentCapacity 2>&1)
                printf '__FIELD__BatteryCurrentCapacity=%s\n' "${'$'}BATTERY"
}BATTERY"
            """.trimIndent()

            val output = try {
                val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
                val outputFuture = java.util.concurrent.FutureTask<String> {
                    process.inputStream.bufferedReader().use { it.readText() }
                }
                Thread(outputFuture).apply { isDaemon = true; start() }
                if (!process.waitFor(65, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    "DROIDTOOLS_ERROR:TIMEOUT\nОперация превысила 65 секунд. Проверь, что iPhone разблокирован и на нём подтверждено доверие."
                } else {
                    val text = try { outputFuture.get(3, TimeUnit.SECONDS).trim() } catch (_: Exception) { "Не удалось прочитать вывод команды." }
                    "Exit code: ${process.exitValue()}\n$text"
                }
            } catch (e: Exception) {
                e.javaClass.simpleName + ": " + (e.message ?: "не удалось запустить KernelSU su")
            }

            val summary = when {
                output.contains("TERMUX_PACKAGES_MISSING") ->
                    "Не найдены компоненты usbmuxd / libimobiledevice.\n\nОдин раз открой Termux и выполни:\npkg update\npkg install usbmuxd libimobiledevice\n\nЗатем вернись сюда и нажми «Получить сведения iPhone»."
                output.contains("NO_DEVICE_IN_USBMUX") ->
                    "usbmuxd запущен, но iPhone не появился в его списке.\n\nПроверь, что кабель подключён, iPhone разблокирован, а USB-интерфейс не занят другим приложением.\n\nПодробности:\n$output"
                output.contains("PAIRING_REQUIRED_OR_FAILED") ->
                    "Не удалось завершить pairing.\n\nРазблокируй iPhone, подтверди запрос «Доверять этому компьютеру», затем повтори получение сведений.\n\nПодробности:\n$output"
                output.contains("DROIDTOOLS_ERROR:TIMEOUT") ->
                    "Истекло время ожидания связи с iPhone.\n\n$output"
                output.contains("__FIELD__DeviceName=") -> {
                    val fields = output.lineSequence().filter { it.startsWith("__FIELD__") }
                        .mapNotNull { line ->
                            val item = line.removePrefix("__FIELD__").split("=", limit = 2)
                            if (item.size == 2) item[0] to item[1].trim() else null
                        }.toMap()
                    buildString {
                        append("Информация получена через Lockdown.\n\n")
                        append("Имя: ${fields["DeviceName"].orEmpty()}\n")
                        append("Модель: ${fields["ProductType"].orEmpty()}\n")
                        append("Версия iOS: ${fields["ProductVersion"].orEmpty()}\n")
                        append("Серийный номер: ${fields["SerialNumber"].orEmpty()}\n")
                        append("UDID: ${fields["UniqueDeviceID"].orEmpty()}\n")
                        append("Батарея: ${fields["BatteryCurrentCapacity"]?.let { "$it%" } ?: "не удалось прочитать"}\n\n")
                        append("Технический вывод:\n$output")
                    }
                }
                else -> "Не удалось получить сведения об iPhone.\n\n$output"
            }

            runOnUiThread {
                if (!isFinishing && currentAppleDevice?.deviceId == device.deviceId) {
                    status.text = if (output.contains("__FIELD__DeviceName=")) "Информация iPhone получена" else "Не удалось прочитать данные iPhone"
                    deviceInfo.text = summary
                    setProbeEnabled(true)
                }
            }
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
        append("\n\nDroidTools 0.4.9 · iOS-inspired interface.")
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
