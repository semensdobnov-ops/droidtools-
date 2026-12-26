package com.droidtools.app

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.graphics.Color
import android.graphics.BitmapFactory
import android.widget.ImageView
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.text.InputFilter
import android.text.InputType
import android.widget.LinearLayout
import org.json.JSONObject
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity() {
    companion object { private const val REQUEST_POSTERBOARD_PACKAGE = 4107; private const val REQUEST_BACKUP_MANIFEST = 4108; private const val REQUEST_IPA_SIGNING = 4109; private const val REQUEST_EXPORT_SIGNED_IPA = 4110; private const val REQUEST_EXPORT_LOG = 4112 }
    private lateinit var usbManager: UsbManager
    private lateinit var status: TextView
    private lateinit var deviceInfo: TextView
    private lateinit var deviceSummary: TextView
    private lateinit var deviceFactsContainer: LinearLayout
    private lateinit var deviceTitle: TextView
    private lateinit var deviceSubtitle: TextView
    private lateinit var heroDeviceLabel: TextView
    private lateinit var probeButton: Button
    private lateinit var logToggle: Button
    private var upstreamMuxdButton: Button? = null
    @Volatile private var upstreamMuxdStarting = false
    @Volatile private var upstreamMuxdActive = false
    private val upstreamMuxdController by lazy { UpstreamUsbMuxdController(this) }
    private var logExpanded = false
    private var currentAppleDevice: UsbDevice? = null
    private var infoAttemptedDeviceId: Int? = null
    private var permissionRequestDeviceId: Int? = null
    private val usbPollHandler = Handler(Looper.getMainLooper())
    private var usbPollingActive = false
    private val usbPollTask = object : Runnable {
        override fun run() {
            if (!usbPollingActive || isFinishing) return
            scanUsb()
            usbPollHandler.postDelayed(this, 1500L)
        }
    }
    // Prevent lifecycle/broadcast/manual scan events from queuing duplicate probes.
    // Accessed only from the Android main thread.
    private var infoProbeInProgress = false
    private var darkTheme = false
    private val devicePhotoTargets = mutableListOf<ImageView>()
    private val devicePhotoCaptionTargets = mutableListOf<TextView>()
    private val devicePhotoCache = mutableMapOf<String, android.graphics.Bitmap>()
    private val devicePhotoLoadingTypes = mutableSetOf<String>()
    private var activePhotoProductType: String? = null
    @Volatile private var secureSessionReady = false
    private var lastProductType: String? = null
    private var lastProductVersion: String? = null
    private var posterBoardPackageStatus: TextView? = null
    private var ipaSigningStatusView: TextView? = null
    private var lastImportedIpaFile: File? = null
    private var lastIpaStatusText: String = "IPA-файл ещё не выбран."
    private var appleIdInput: EditText? = null
    private var applePasswordInput: EditText? = null
    private var appleLoginStatusView: TextView? = null
    private var twoFactorPanel: LinearLayout? = null
    private var twoFactorCodeInput: EditText? = null
    private var twoFactorMessageView: TextView? = null
    private var twoFactorSmsOptions: LinearLayout? = null
    private var signIpaButton: Button? = null
    private var exportSignedIpaButton: Button? = null
    private var appleSigningBridge: AppleSigningBridge? = null
    private var appleSigningSessionReady = false
    private var appleSigningBusy = false
    @Volatile private var lastDeviceUdid: String? = null
    private var lastDeviceName: String = "iPhone"
    private var lastSignedIpaFile: File? = null
    private var operationDialog: AlertDialog? = null
    private var operationMessage: TextView? = null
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
                        infoAttemptedDeviceId = device.deviceId
                        showAppleDevice(device, "Устройство Apple обнаружено · запускаю USB-проверку…")
                        checkAppleMuxInterface()
                    } else {
                        permissionRequestDeviceId = null
                        currentAppleDevice = null
                        status.text = "Доступ к USB не предоставлен"
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanUsb()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (upstreamMuxdStarting || upstreamMuxdActive) {
                        upstreamMuxdStarting = true
                        upstreamMuxdActive = false
                        Thread({
                            try { upstreamMuxdController.stop() } catch (_: Exception) { }
                            runOnUiThread {
                                upstreamMuxdStarting = false
                                upstreamMuxdButton?.apply {
                                    text = "Проверить upstream Lockdown"
                                    isEnabled = true
                                    alpha = 1f
                                }
                                resumeUsbPollingAfterMuxd()
                            }
                        }, "DroidTools-upstream-usbmuxd-detach").apply { isDaemon = true; start() }
                    }
                    dismissOperationProgress()
                    currentAppleDevice = null
                    infoAttemptedDeviceId = null
                    permissionRequestDeviceId = null
                    lastProductType = null
                    lastProductVersion = null
                    lastDeviceUdid = null
                    lastDeviceName = "iPhone"
                    secureSessionReady = false
                    updateIpaSignButton()
                    clearDevicePhotoTargets()
                    status.text = "Устройство Apple отключено"
                    deviceInfo.text = "Подключи iPhone или iPad по USB."
                    deviceTitle.text = "Устройство Apple не подключено"
                    deviceSubtitle.text = "Подключи iPhone или iPad для чтения характеристик"
                    deviceSummary.text = "Модель: —\nВерсия iOS: —\nИмя устройства: —\nСерийный номер: —\nIMEI: —\nАккумулятор: не получен\nЦвет: не получен\nFMI / Activation Lock: не проверено"
                    renderDeviceFactsFromReport(deviceSummary.text.toString())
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
        // USB enumeration is refreshed from onResume.
    }

    override fun onResume() {
        super.onResume()
        if (::usbManager.isInitialized && !upstreamMuxdActive && !upstreamMuxdStarting) {
            usbPollingActive = true
            usbPollHandler.removeCallbacks(usbPollTask)
            scanUsb()
            usbPollHandler.postDelayed(usbPollTask, 1500L)
        }
    }

    override fun onPause() {
        usbPollingActive = false
        usbPollHandler.removeCallbacks(usbPollTask)
        super.onPause()
    }

    private fun buildUi() {
        devicePhotoTargets.clear()
        devicePhotoCaptionTargets.clear()
        val ink = if (darkTheme) Color.rgb(244, 246, 255) else Color.rgb(27, 31, 49)
        val muted = if (darkTheme) Color.rgb(158, 168, 193) else Color.rgb(111, 119, 143)
        val pageColor = if (darkTheme) Color.rgb(12, 15, 27) else Color.rgb(242, 244, 251)
        window.statusBarColor = if (darkTheme) Color.rgb(17, 20, 35) else Color.rgb(235, 239, 251)
        window.navigationBarColor = if (darkTheme) Color.rgb(17, 20, 35) else Color.rgb(235, 239, 251)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (darkTheme) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        lateinit var scrollContainer: ScrollView
        var overviewTarget: View? = null
        var deviceTarget: View? = null
        var toolsTarget: View? = null
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(34))
            background = glassBackdrop()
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
            text = "APPLE DEVICE LAB  ·  USB DIAGNOSTICS"
            textSize = 9f
            letterSpacing = 0.16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(muted)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(heading, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(Button(this).apply {
            text = if (darkTheme) "☀" else "☾"
            contentDescription = if (darkTheme) "Включить светлую тему" else "Включить тёмную тему"
            textSize = 19f
            isAllCaps = false
            setTextColor(ink)
            background = RippleDrawable(
                ColorStateList.valueOf(if (darkTheme) Color.argb(55, 190, 205, 255) else Color.argb(45, 75, 105, 210)),
                rounded(if (darkTheme) Color.rgb(37, 42, 63) else Color.WHITE, 18),
                null
            )
            minWidth = 0
            minHeight = 0
            stateListAnimator = null
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                marginStart = dp(8)
                width = dp(44)
                height = dp(44)
            }
            elevation = dp(2).toFloat()
            setOnClickListener { button ->
                button.animate().rotationBy(180f).setDuration(260).start()
                darkTheme = !darkTheme
                getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("dark_theme", darkTheme).apply()
                buildUi()
                scanUsb()
            }
        })
        header.background = glassSurface(24, if (darkTheme) Color.rgb(49, 58, 91) else Color.rgb(255, 255, 255))
        header.setPadding(dp(13), dp(10), dp(10), dp(10))
        page.addView(header, matchWrap().apply { bottomMargin = dp(15) })
        val navigation = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = glassSurface(18, if (darkTheme) Color.rgb(48, 56, 88) else Color.rgb(255, 255, 255))
        }
        fun navigationItem(label: String, target: () -> View?): TextView =
            TextView(this).apply {
                text = label
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                setTextColor(if (darkTheme) Color.rgb(226, 231, 255) else Color.rgb(54, 65, 103))
                background = RippleDrawable(
                    ColorStateList.valueOf(Color.argb(35, 105, 125, 230)),
                    rounded(if (label == "Обзор") Color.argb(45, 93, 113, 226) else Color.TRANSPARENT, 12),
                    null
                )
                setOnClickListener {
                    target()?.let { anchor ->
                        scrollContainer.post {
                            val targetRect = android.graphics.Rect(0, 0, anchor.width, anchor.height)
                            page.offsetDescendantRectToMyCoords(anchor, targetRect)
                            scrollContainer.smoothScrollTo(0, (targetRect.top - dp(14)).coerceAtLeast(0))
                        }
                    }
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
            }
        navigation.addView(navigationItem("Обзор") { overviewTarget })
        navigation.addView(navigationItem("Устройство") { deviceTarget })
        navigation.addView(navigationItem("Инструменты") { toolsTarget })
        page.addView(navigation, matchWrap().apply { bottomMargin = dp(8) })
        page.addView(TextView(this).apply {
            text = "Устройство"
            textSize = 29f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(ink)
        })
        page.addView(TextView(this).apply {
            text = "Подключение и диагностика iPhone и iPad"
            textSize = 14f
            setTextColor(muted)
            setPadding(0, dp(5), 0, dp(19))
        })
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            background = GradientDrawable().apply {
                setColor(if (darkTheme) Color.rgb(47, 52, 72) else Color.rgb(221, 228, 250))
                cornerRadius = dp(30).toFloat()
                setStroke(dp(1), if (darkTheme) Color.rgb(79, 87, 115) else Color.rgb(205, 214, 240))
            }
            elevation = dp(2).toFloat()
        }
        val heroTop = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val heroDevicePhoto = ImageView(this).apply {
            contentDescription = "Фотография подключённого устройства Apple"
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(Color.WHITE, 18)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(dp(86), dp(104)).apply {
                marginEnd = dp(14)
            }
        }
        loadDevicePhoto(heroDevicePhoto)
        heroTop.addView(heroDevicePhoto)
        val heroText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0) }
        heroText.addView(TextView(this).apply {
            text = "APPLE DEVICE"
            textSize = 9f
            letterSpacing = 0.16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(213, 221, 255))
        })
        heroDeviceLabel = TextView(this).apply {
            text = "iPhone / iPad"
            textSize = 25f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, dp(2), 0, 0)
        }
        heroText.addView(heroDeviceLabel)
        heroTop.addView(heroText)
        hero.addView(heroTop)
        val heroPhotoCaption = TextView(this).apply {
            text = "Изображение модели появится после определения устройства"
            textSize = 9f
            setTextColor(if (darkTheme) Color.rgb(214, 221, 240) else Color.rgb(72, 81, 113))
            setPadding(0, dp(7), 0, 0)
            visibility = View.GONE
        }
        devicePhotoCaptionTargets.add(heroPhotoCaption)
        hero.addView(heroPhotoCaption)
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
        overviewTarget = hero
        page.addView(sectionTitle("Сведения об устройстве", "DEVICE DETAILS"))
        val summaryCard = panel()
        val summaryHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val summaryDevicePhoto = ImageView(this).apply {
            contentDescription = "Фотография подключаемого iPhone"
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(Color.WHITE, 15)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(dp(66), dp(88))
        }
        loadDevicePhoto(summaryDevicePhoto)
        summaryHeader.addView(summaryDevicePhoto)
        val summaryHeading = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        summaryHeading.addView(TextView(this).apply {
            text = "APPLE DEVICE"
            textSize = 9f
            letterSpacing = 0.15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (darkTheme) Color.rgb(151, 164, 207) else Color.rgb(126, 135, 164))
        })
        deviceTitle = TextView(this).apply {
            text = "Устройство Apple не подключено"
            textSize = 19f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(ink)
            setPadding(0, dp(3), 0, 0)
        }
        summaryHeading.addView(deviceTitle)
        deviceSubtitle = TextView(this).apply {
            text = "Подключи iPhone или iPad для чтения характеристик"
            textSize = 11f
            setTextColor(muted)
            setPadding(0, dp(3), 0, 0)
        }
        summaryHeading.addView(deviceSubtitle)
        summaryCard.addView(summaryHeader.apply { addView(summaryHeading, LinearLayout.LayoutParams(0, -2, 1f)) })
        summaryCard.addView(View(this).apply {
            setBackgroundColor(if (darkTheme) Color.rgb(60, 65, 88) else Color.rgb(229, 232, 241))
        }, LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(15); bottomMargin = dp(12) })
        deviceSummary = TextView(this).apply {
            text = "Модель: —\nВерсия iOS: —\nИмя устройства: —\nСерийный номер: —\nIMEI: —\nАккумулятор: не получен"
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        deviceFactsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        summaryCard.addView(deviceFactsContainer, matchWrap())
        renderDeviceFactsFromReport(deviceSummary.text.toString())
        summaryCard.addView(actionButton("Обновить характеристики", true).apply {
            setOnClickListener {
                val connected = currentAppleDevice
                if (connected != null && usbManager.hasPermission(connected)) readIphoneInfo()
                else scanUsb()
            }
        }, spacedButtonParams())
        summaryCard.addView(actionButton("Скопировать сведения об устройстве", false).apply {
            setOnClickListener {
                val dashboardText = DeviceInfoDashboard.parse(deviceSummary.text.toString()).toPlainText()
                val report = buildString {
                    append(deviceTitle.text).append('\n')
                    append(deviceSubtitle.text).append("\n\n")
                    append(dashboardText)
                }
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText("DroidTools — сведения об устройстве", report)
                )
                status.text = "Сведения об устройстве скопированы"
            }
        }, spacedButtonParams())
        page.addView(summaryCard, matchWrap())
        deviceTarget = summaryCard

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
            text = "Подключи iPhone или iPad по USB."
            textSize = 13f
            setTextColor(if (darkTheme) Color.rgb(211, 217, 235) else Color.rgb(65, 72, 94))
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextIsSelectable(false)
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
        }
        deviceInfo.maxLines = if (logExpanded) Int.MAX_VALUE else 5
        infoCard.addView(deviceInfo, matchWrap())
        logToggle = Button(this).apply {
            text = if (logExpanded) "Скрыть журнал  ↑" else "Показать технические детали  ↓"
            textSize = 12f
            isAllCaps = false
            gravity = Gravity.CENTER
            setTextColor(if (darkTheme) Color.rgb(190, 200, 255) else Color.rgb(67, 91, 190))
            background = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            stateListAnimator = null
            setPadding(0, dp(8), 0, 0)
            setOnClickListener {
                logExpanded = !logExpanded
                deviceInfo.maxLines = if (logExpanded) Int.MAX_VALUE else 5
                text = if (logExpanded) "Скрыть журнал  ↑" else "Показать технические детали  ↓"
            }
        }
        infoCard.addView(logToggle, matchWrap())
        infoCard.addView(actionButton("Скачать журнал (.txt)", true).apply {
            setOnClickListener {
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TITLE, "DroidTools-diagnostic-log.txt")
                }
                startActivityForResult(intent, REQUEST_EXPORT_LOG)
            }
        }, spacedButtonParams())
        infoCard.addView(actionButton("Скопировать технический журнал", false).apply {
            setOnClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText("DroidTools — технический журнал", deviceInfo.text)
                )
                status.text = "Технический журнал скопирован"
            }
        }, spacedButtonParams())
        val toolsHeading = sectionTitle("Инструменты", "TOOLS")
        page.addView(toolsHeading)
        toolsTarget = toolsHeading
        val primaryAction = actionButton("Найти устройство Apple через USB", true).apply { setOnClickListener { scanUsb() } }
        page.addView(primaryAction, matchWrap())
        probeButton = actionButton("Проверить USB-интерфейс", false).apply {
            isEnabled = false
            alpha = 0.55f
            setOnClickListener { checkAppleMuxInterface() }
        }
        page.addView(probeButton, spacedButtonParams())
        upstreamMuxdButton = actionButton("Проверить upstream Lockdown", false).apply {
            setOnClickListener { toggleUpstreamUsbMuxd() }
        }
        page.addView(upstreamMuxdButton, spacedButtonParams())
        page.addView(TextView(this).apply {
            text = "Тест запускает upstream usbmuxd и iproxy, затем отправляет безопасный Lockdown QueryType через локальный TCP-порт Android. На время теста обычный USB-пробник DroidTools приостанавливается, чтобы два транспорта не захватывали USB-интерфейс одновременно."
            textSize = 11f
            setTextColor(muted)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(6), dp(4), dp(6), dp(10))
        }, matchWrap())

        page.addView(sectionTitle("Подпись iOS-приложений", "FREE APPLE ID SIGNING"))
        val signingCard = panel()
        signingCard.addView(TextView(this).apply {
            text = "Бесплатная подпись IPA · Personal Team"
            textSize = 17f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(ink)
        })
        signingCard.addView(TextView(this).apply {
            text = "DroidTools выполняет вход Apple ID, подтверждение 2FA, регистрацию этого iPhone и выпуск сертификата/профиля. Бесплатный профиль обычно действует 7 дней. Пароль не сохраняется."
            textSize = 12f
            setTextColor(muted)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(7), 0, dp(12))
        })

        val emailField = EditText(this).apply {
            hint = "Apple ID (электронная почта)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setSingleLine(true)
            textSize = 14f
            setTextColor(ink)
            setHintTextColor(muted)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(if (darkTheme) Color.rgb(48, 51, 66) else Color.rgb(245, 245, 250), 14)
            setText(getSharedPreferences("settings", MODE_PRIVATE).getString("apple_id", ""))
        }
        appleIdInput = emailField
        signingCard.addView(emailField, matchWrap())

        val passwordField = EditText(this).apply {
            hint = "Пароль Apple ID"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            textSize = 14f
            setTextColor(ink)
            setHintTextColor(muted)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(if (darkTheme) Color.rgb(48, 51, 66) else Color.rgb(245, 245, 250), 14)
        }
        applePasswordInput = passwordField
        signingCard.addView(passwordField, spacedFieldParams())

        val loginStatus = TextView(this).apply {
            text = if (appleSigningSessionReady) "Apple ID: сессия активна до закрытия DroidTools." else "Вход не выполнен. Пароль и код 2FA не записываются в журнал или настройки."
            textSize = 12f
            setTextColor(muted)
            setPadding(dp(4), dp(8), dp(4), dp(7))
        }
        appleLoginStatusView = loginStatus
        signingCard.addView(loginStatus, matchWrap())

        signingCard.addView(actionButton("Войти в Apple ID", false).apply {
            setOnClickListener { beginAppleIdLogin() }
        }, spacedButtonParams())

        val twoFactor = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(13), dp(13), dp(13), dp(13))
            background = rounded(if (darkTheme) Color.rgb(47, 49, 64) else Color.rgb(240, 243, 252), 17)
            visibility = View.GONE
        }
        twoFactorPanel = twoFactor
        val twoFactorMessage = TextView(this).apply {
            text = "Apple запросила подтверждение входа."
            textSize = 12f
            setTextColor(ink)
        }
        twoFactorMessageView = twoFactorMessage
        twoFactor.addView(twoFactorMessage)
        val codeField = EditText(this).apply {
            hint = "Код подтверждения · 6 цифр"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(6))
            textSize = 18f
            setTextColor(ink)
            setHintTextColor(muted)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = rounded(if (darkTheme) Color.rgb(35, 38, 51) else Color.WHITE, 13)
        }
        twoFactorCodeInput = codeField
        twoFactor.addView(codeField, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })
        twoFactor.addView(actionButton("Подтвердить код", true).apply {
            setOnClickListener { submitAppleTwoFactorCode() }
        }, spacedButtonParams())
        twoFactor.addView(actionButton("Отправить код на доверенные устройства", false).apply {
            setOnClickListener { appleSigningBridge?.sendToTrustedDevices() }
        }, spacedButtonParams())
        twoFactor.addView(actionButton("Повторить отправку кода", false).apply {
            setOnClickListener { appleSigningBridge?.resendTwoFactorCode() }
        }, spacedButtonParams())
        val smsOptions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        twoFactorSmsOptions = smsOptions
        twoFactor.addView(smsOptions, matchWrap())
        signingCard.addView(twoFactor, matchWrap().apply { topMargin = dp(9) })

        val ipaStatus = TextView(this).apply {
            text = lastIpaStatusText
            textSize = 12f
            setTextColor(if (darkTheme) Color.rgb(195, 205, 235) else Color.rgb(69, 76, 105))
            setPadding(dp(13), dp(12), dp(13), dp(12))
            background = rounded(if (darkTheme) Color.rgb(48, 51, 66) else Color.rgb(241, 242, 249), 15)
        }
        ipaSigningStatusView = ipaStatus
        signingCard.addView(ipaStatus, matchWrap().apply { topMargin = dp(12) })

        signingCard.addView(actionButton("Выбрать IPA для анализа", true).apply {
            setOnClickListener {
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                        "application/octet-stream",
                        "application/zip",
                        "application/x-zip-compressed"
                    ))
                }
                startActivityForResult(picker, REQUEST_IPA_SIGNING)
            }
        }, spacedButtonParams())

        signIpaButton = actionButton("Подписать выбранный IPA", true).apply {
            isEnabled = false
            alpha = 0.45f
            setOnClickListener { beginIpaSigning() }
        }
        signingCard.addView(signIpaButton, spacedButtonParams())

        exportSignedIpaButton = actionButton("Сохранить подписанный IPA", false).apply {
            visibility = View.GONE
            setOnClickListener {
                val signed = lastSignedIpaFile
                if (signed == null || !signed.isFile) {
                    ipaSigningStatusView?.text = "Подписанный файл не найден. Повтори подписание."
                } else {
                    val picker = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/octet-stream"
                        putExtra(Intent.EXTRA_TITLE, signed.name)
                    }
                    startActivityForResult(picker, REQUEST_EXPORT_SIGNED_IPA)
                }
            }
        }
        signingCard.addView(exportSignedIpaButton, spacedButtonParams())

        signingCard.addView(TextView(this).apply {
            text = "Для Apple ID-входа используется HTTPS Anisette-сервис ani.jkcoxson.com: ему отправляются только служебные Anisette-запросы, не пароль Apple ID. Пароль и 2FA-код не сохраняются в приложении или журнале. Сертификат и профиль сохраняются в приватном хранилище без резервного копирования. Подписанный IPA экспортируется отдельно; установка на iPhone будет добавлена после проверки защищённого USB/TLS-канала."
            textSize = 11f
            setTextColor(muted)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(4), dp(10), dp(4), 0)
        })
        page.addView(signingCard, matchWrap())

        val powerHeading = sectionTitle("Питание и режимы", "DEVICE CONTROL")
        page.addView(powerHeading)
        val controlRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun controlButton(label: String, action: String): Button =
            actionButton(label, false).apply {
                setOnClickListener {
                    when (action) {
                        "restart" -> confirmDeviceAction(
                            "Перезагрузить iPhone?",
                            "iPhone будет перезапущен. USB-соединение временно прервётся.",
                            "restart"
                        )
                        "shutdown" -> confirmDeviceAction(
                            "Выключить iPhone?",
                            "iPhone полностью выключится. Для включения понадобится боковая кнопка.",
                            "shutdown"
                        )
                        "recovery" -> confirmDeviceAction(
                            "Перевести iPhone в Recovery?",
                            "iPhone перезапустится в режим восстановления. Сам переход не стирает данные. Не выбирай Restore/Восстановить в Finder или iTunes.",
                            "recovery"
                        )
                        "dfu" -> showDfuInstructions()
                    }
                }
            }
        fun addControlRow(first: Pair<String, String>, second: Pair<String, String>) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(controlButton(first.first, first.second),
                LinearLayout.LayoutParams(0, dp(62), 1f).apply { marginEnd = dp(6) })
            row.addView(controlButton(second.first, second.second),
                LinearLayout.LayoutParams(0, dp(62), 1f).apply { marginStart = dp(6) })
            controlRows.addView(row, matchWrap().apply { topMargin = dp(9) })
        }
        addControlRow("Перезагрузить" to "restart", "Выключить" to "shutdown")
        addControlRow("Recovery" to "recovery", "DFU" to "dfu")
        page.addView(controlRows, matchWrap())
        page.addView(TextView(this).apply {
            text = "Перезагрузка и выключение выполняются через Apple diagnostics relay после подтверждения доверия. DFU включается только физическими кнопками."
            textSize = 11f
            setTextColor(muted)
            setPadding(dp(7), dp(8), dp(7), 0)
            setLineSpacing(dp(3).toFloat(), 1f)
        }, matchWrap())
        page.addView(actionButton("Проверить Root / KernelSU", false).apply { setOnClickListener { checkRootDiagnostics() } }, spacedButtonParams())
        page.addView(TextView(this).apply {
            text = "DROIDTOOLS " + packageManager.getPackageInfo(packageName, 0).versionName + "  ·  APPLE DEVICE LAB\nИнформация получена напрямую от iOS через USB / Lockdown."
            textSize = 10f
            letterSpacing = 0.025f
            setTextColor(muted)
            setPadding(dp(8), dp(25), dp(8), 0)
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        page.addView(sectionTitle("Технический журнал", "ADVANCED"))
        page.addView(infoCard, matchWrap())
        scrollContainer = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(page)
            isVerticalScrollBarEnabled = false
        }
        val nuggetScroll = buildNuggetScreen()
        val appRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassBackdrop()
        }
        val sectionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = glassSurface(22, if (darkTheme) Color.rgb(48, 56, 88) else Color.rgb(255, 255, 255))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(16), dp(10), dp(16), dp(8))
            }
        }
        fun sectionTab(label: String): TextView = TextView(this).apply {
            text = label
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            }
        }
        val threeToolsTab = sectionTab("3uTools")
        val nuggetTab = sectionTab("Pocket Poster")
        fun showAppSection(showNugget: Boolean) {
            scrollContainer.visibility = if (showNugget) View.GONE else View.VISIBLE
            nuggetScroll.visibility = if (showNugget) View.VISIBLE else View.GONE
            threeToolsTab.setTextColor(
                if (!showNugget) Color.WHITE else if (darkTheme) Color.rgb(205, 213, 239) else Color.rgb(65, 73, 105)
            )
            nuggetTab.setTextColor(
                if (showNugget) Color.WHITE else if (darkTheme) Color.rgb(205, 213, 239) else Color.rgb(65, 73, 105)
            )
            threeToolsTab.background = rounded(
                if (!showNugget) Color.rgb(73, 91, 196) else Color.TRANSPARENT, 13
            )
            nuggetTab.background = rounded(
                if (showNugget) Color.rgb(119, 78, 205) else Color.TRANSPARENT, 13
            )
        }
        threeToolsTab.setOnClickListener { showAppSection(false) }
        nuggetTab.setOnClickListener { showAppSection(true) }
        sectionBar.addView(threeToolsTab)
        sectionBar.addView(nuggetTab)
        appRoot.addView(sectionBar)
        appRoot.addView(scrollContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        appRoot.addView(nuggetScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(appRoot)
        showAppSection(false)
        updateIpaSignButton()
        animateEntrance(page)
    }

    private fun buildNuggetScreen(): ScrollView {
        val pageColor = if (darkTheme) Color.rgb(12, 15, 27) else Color.rgb(242, 244, 251)
        val ink = if (darkTheme) Color.rgb(244, 246, 255) else Color.rgb(27, 31, 49)
        val muted = if (darkTheme) Color.rgb(158, 168, 193) else Color.rgb(111, 119, 143)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(34))
            background = glassBackdrop()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "N"
            textSize = 23f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(102, 76, 211), Color.rgb(170, 79, 211))
            ).apply { cornerRadius = dp(17).toFloat() }
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(50))
        })
        header.addView(TextView(this).apply {
            text = "Pocket Poster"
            textSize = 23f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(ink)
            setPadding(dp(13), 0, 0, 0)
        })
        page.addView(header)
        page.addView(TextView(this).apply {
            text = "Библиотека обоев PosterBoard для iPhone и iPad"
            textSize = 14f
            setTextColor(muted)
            setPadding(0, dp(7), 0, dp(20))
        })

        val intro = panel()
        intro.addView(TextView(this).apply {
            text = "Pocket Poster Studio"
            textSize = 19f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(ink)
        })
        intro.addView(TextView(this).apply {
            text = "Импортируй пакеты .tendies, храни их в собственной библиотеке и проверяй содержимое перед подготовкой установки. Подключение к iPhone и применение обоев добавим отдельным безопасным этапом."
            textSize = 13f
            setTextColor(muted)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(8), 0, 0)
        })
        page.addView(intro, matchWrap())

        page.addView(sectionTitle("Apple Watch SE 2 · Совместимость", "WATCH PAIRING COMPATIBILITY"))
        val watchPairingCard = panel()
        watchPairingCard.addView(TextView(this).apply {
            text = "Первоначальное сопряжение с watchOS 26"
            textSize = 17f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(ink)
        })
        watchPairingCard.addView(TextView(this).apply {
            text = "Проверяем несколько путей: PairBack, Nugget/BookRestore и альтернативный tweak watched. У каждого отдельные ограничения; эта диагностика не запускает эксплойты и не меняет настройки iPhone."
            textSize = 12f
            setTextColor(muted)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(7), 0, dp(11))
        })
        val watchPairingResult = TextView(this).apply {
            text = "Ожидается проверка iPhone SE (2020) · iOS 18.7.8.\nИзменения на iPhone не выполняются."
            textSize = 13f
            setTextColor(ink)
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        watchPairingCard.addView(watchPairingResult)
        watchPairingCard.addView(actionButton("Проверить все способы сопряжения", true).apply {
            setOnClickListener {
                val assessment = WatchPairingCompatibility.assess(lastProductType, lastProductVersion)
                watchPairingResult.text = assessment.summary +
                    "\n\nApple Watch: SE 2 · предполагаемая watchOS 26\n" +
                    "Режим: только чтение · применение отключено."
                watchPairingResult.setTextColor(
                    if (assessment.status == WatchPairingCompatibility.Status.READY_FOR_EXPERIMENTAL_REVIEW)
                        Color.rgb(39, 151, 103)
                    else if (assessment.status == WatchPairingCompatibility.Status.IOS_VERSION_UNKNOWN)
                        ink
                    else Color.rgb(205, 75, 75)
                )
            }
        })
        watchPairingCard.addView(TextView(this).apply {
            text = "Защита: DroidTools не запускает DarkSword, не меняет MobileGestalt/NanoRegistry и не сбрасывает сопряжения. Для iOS 18.7.8 применение останется заблокированным, пока не появится проверенный совместимый метод."
            textSize = 11f
            setTextColor(muted)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(10), 0, 0)
        })
        page.addView(watchPairingCard, matchWrap())

        page.addView(sectionTitle("Совместимость устройства", "DEVICE COMPATIBILITY"))
        val compatibilityCard = panel()
        val detectedDevice = TextView(this).apply {
            text = "Устройство: ещё не определено"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(ink)
        }
        compatibilityCard.addView(detectedDevice)
        val compatibilityResult = TextView(this).apply {
            text = "Подключи iPhone или iPad в разделе 3uTools, затем проверь совместимость здесь."
            textSize = 13f
            setTextColor(muted)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(9), 0, dp(12))
        }
        compatibilityCard.addView(compatibilityResult)
        compatibilityCard.addView(actionButton("Проверить совместимость", true).apply {
            setOnClickListener {
                val product = lastProductType
                val version = lastProductVersion
                detectedDevice.text = if (product == null || version == null) {
                    "Устройство: сведения пока не получены"
                } else {
                    "Устройство: " + (AppleModelDatabase.marketingName(product) ?: product) +
                        " · " + (if (product.startsWith("iPad")) "iPadOS " else "iOS ") + version
                }
                compatibilityResult.text = nuggetCompatibilitySummary(product, version)
            }
        })
        page.addView(compatibilityCard, matchWrap())

        page.addView(sectionTitle("Защита версии iOS", "FIRMWARE SAFETY LOCK"))
        val firmwareLockCard = panel()
        val firmwareLockStatus = TextView(this).apply {
            text = "Целевая версия: iOS 18.7.8\nПроверка ещё не выполнялась."
            textSize = 13f
            setTextColor(ink)
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        firmwareLockCard.addView(firmwareLockStatus)
        firmwareLockCard.addView(actionButton("Проверить блокировку обновления", true).apply {
            setOnClickListener {
                val product = lastProductType
                val version = lastProductVersion
                val isTargetModel = product == "iPhone12,8"
                val isTargetVersion = version == "18.7.8"
                firmwareLockStatus.text = when {
                    product == null || version == null ->
                        "НЕ ПРОВЕРЕНО\nСначала подключи iPhone и получи сведения через USB. Никакие действия не выполняются."
                    !isTargetModel ->
                        "ОПЕРАЦИЯ ЗАБЛОКИРОВАНА\nОбнаружен идентификатор $product, ожидался iPhone SE (2020) · iPhone12,8. Прошивка и данные не затрагиваются."
                    !isTargetVersion ->
                        "ОПЕРАЦИЯ ЗАБЛОКИРОВАНА\nОбнаружена iOS $version, ожидалась строго 18.7.8. Обновление, прошивка и восстановление запрещены."
                    else ->
                        "ЦЕЛЕВОЕ УСТРОЙСТВО ПОДТВЕРЖДЕНО\niPhone SE (2020) · iOS 18.7.8.\nЗащита: обновление iOS и прошивка не допускаются.\nЛокальная подготовка пакета MobileBackup2 реализована. Передача и применение на iPhone остаются заблокированы до проверки совместимости конкретной сборки iOS и безопасного сценария отката. Стирание, обновление iOS и прошивка запрещены."
                }
                firmwareLockStatus.setTextColor(
                    if (isTargetModel && isTargetVersion) Color.rgb(39, 151, 103)
                    else if (product == null || version == null) ink
                    else Color.rgb(205, 75, 75)
                )
            }
        })
        firmwareLockCard.addView(TextView(this).apply {
            text = "Эта проверка только читает модель и версию из уже полученных сведений. Она не запускает обновление, прошивку, стирание, резервное копирование или восстановление."
            textSize = 11f
            setTextColor(muted)
            setPadding(0, dp(9), 0, 0)
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        page.addView(firmwareLockCard, matchWrap())

        page.addView(sectionTitle("Проверка резервной копии", "BACKUP INSPECTOR"))
        val backupCard = panel()
        backupCard.addView(TextView(this).apply {
            text = "Безопасная проверка Manifest.db"
            textSize = 16f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(ink)
        })
        backupCard.addView(TextView(this).apply {
            text = "Выбери Manifest.db из уже существующей незашифрованной резервной копии Apple. DroidTools откроет базу только для чтения и проверит целостность, не изменяя файл и не отправляя команды iPhone."
            textSize = 12f
            setTextColor(muted)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(12))
        })
        backupCard.addView(actionButton("Выбрать Manifest.db для проверки", true).apply {
            setOnClickListener {
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/octet-stream"
                }
                startActivityForResult(picker, REQUEST_BACKUP_MANIFEST)
            }
        })
        page.addView(backupCard, matchWrap())

        page.addView(sectionTitle("PosterBoard", "WALLPAPER STUDIO"))
        val posterBoardCard = panel()
        posterBoardCard.addView(TextView(this).apply {
            text = "Импорт обоев и конфигураций"
            textSize = 17f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(ink)
        })
        posterBoardCard.addView(TextView(this).apply {
            text = "Выбери архив .tendies от Nugget. DroidTools проверит структуру, число дескрипторов и наличие базы PosterBoard, не изменяя содержимое устройства."
            textSize = 12f
            setTextColor(muted)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(12))
        })
        posterBoardCard.addView(actionButton("Импортировать .tendies", true).apply {
            setOnClickListener {
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                        "application/zip",
                        "application/x-zip-compressed",
                        "application/octet-stream"
                    ))
                }
                startActivityForResult(picker, REQUEST_POSTERBOARD_PACKAGE)
            }
        })
        posterBoardCard.addView(actionButton("Моя библиотека Pocket Poster", false).apply {
            setOnClickListener { showPocketPosterLibrary() }
        }, spacedButtonParams())
        posterBoardCard.addView(actionButton("Скачать обои", true).apply {
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://cowabun.ga/wallpapers")))
                } catch (_: Exception) {
                    posterBoardPackageStatus?.text = "Не удалось открыть сайт. Проверь подключение к интернету и наличие браузера."
                }
            }
        }, spacedButtonParams())
        posterBoardPackageStatus = TextView(this).apply {
            text = "Библиотека пуста. Импортируй .tendies — пакет будет сохранён между запусками приложения. Пока доступна локальная подготовка; запись на iPhone ещё не включена."
            textSize = 12f
            setTextColor(muted)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(11), 0, 0)
            setTextIsSelectable(true)
        }
        posterBoardCard.addView(posterBoardPackageStatus, matchWrap())
        page.addView(posterBoardCard, matchWrap())

        page.addView(sectionTitle("Модули Nugget", "RESTORE AND CUSTOMIZATION"))
        fun addModuleCard(title: String, description: String, status: String) {
            val card = panel()
            card.addView(TextView(this).apply {
                text = title
                textSize = 16f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(ink)
            })
            card.addView(TextView(this).apply {
                text = description
                textSize = 12f
                setTextColor(muted)
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(0, dp(5), 0, dp(7))
            })
            card.addView(TextView(this).apply {
                text = status
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (darkTheme) Color.rgb(208, 197, 255) else Color.rgb(91, 73, 171))
            })
            page.addView(card, matchWrap().apply { topMargin = dp(10) })
        }
        addModuleCard(
            "SparseRestore",
            "Механизм применения части настроек через restore. Доступность зависит от точной версии iOS и реализации Nugget.",
            "Запуск заблокирован до подтверждения совместимости"
        )
        addModuleCard(
            "BookRestore",
            "Метод кастомизации, используемый Nugget на поддерживаемых версиях системы.",
            "Запуск заблокирован до подтверждения совместимости"
        )
        addModuleCard(
            "MobileGestalt / AI Enabler",
            "Проверка доступности системных feature flags и параметров устройства.",
            "Только проверка совместимости · без применения изменений"
        )

        page.addView(sectionTitle("Правила безопасности", "SAFE OPERATION"))
        val safetyCard = panel()
        safetyCard.addView(TextView(this).apply {
            text = "• Никаких restore-команд без подтверждённой поддержки.\n• Перед модификациями потребуется резервная копия.\n• Если версия iOS/iPadOS не поддерживается, операция останется недоступной.\n• Результаты и ошибки будут отображаться в общем журнале DroidTools."
            textSize = 13f
            setTextColor(muted)
            setLineSpacing(dp(5).toFloat(), 1f)
        })
        page.addView(safetyCard, matchWrap())
        page.addView(TextView(this).apply {
            text = "DROIDTOOLS · POCKET POSTER"
            textSize = 10f
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
            setTextColor(muted)
            setPadding(0, dp(24), 0, 0)
        })
        return ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            addView(page)
        }
    }

    @Deprecated("Use the document picker result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        if (requestCode == REQUEST_EXPORT_LOG) {
            val report = buildSafeLogExport(deviceInfo.text.toString())
            ioExecutor.execute {
                val result = try {
                    contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { writer ->
                        writer.write(report)
                    } ?: throw IllegalStateException("Не удалось открыть выбранное место сохранения.")
                    "Журнал сохранён в TXT."
                } catch (error: Exception) {
                    "Не удалось сохранить журнал: " + (error.message ?: error.javaClass.simpleName)
                }
                runOnUiThread { status.text = result }
            }
            return
        }
        if (requestCode == REQUEST_EXPORT_SIGNED_IPA) {
            val signed = lastSignedIpaFile
            if (signed == null || !signed.isFile) {
                ipaSigningStatusView?.text = "Подписанный IPA не найден."
                return
            }
            ioExecutor.execute {
                val result = try {
                    contentResolver.openOutputStream(uri)?.use { output ->
                        signed.inputStream().use { input -> input.copyTo(output) }
                    } ?: throw IllegalStateException("Не удалось открыть выбранное место сохранения.")
                    "Подписанный IPA сохранён: " + signed.name
                } catch (error: Exception) {
                    "Не удалось сохранить IPA: " + (error.message ?: error.javaClass.simpleName)
                }
                runOnUiThread { ipaSigningStatusView?.text = result }
            }
            return
        }
        if (requestCode == REQUEST_IPA_SIGNING) {
            val displayName = try {
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && cursor.moveToFirst()) cursor.getString(nameIndex) else null
                }
            } catch (_: Exception) {
                null
            } ?: "imported.ipa"
            lastImportedIpaFile = null
            updateIpaSignButton()
            lastIpaStatusText = "Импортирую и проверяю " + displayName + "…"
            ipaSigningStatusView?.text = lastIpaStatusText
            ioExecutor.execute {
                var importedFile: File? = null
                try {
                    val savedFile = copyIpaToPrivateStorage(uri, displayName)
                    importedFile = savedFile
                    val info = IpaPackageInspector.inspect(savedFile, displayName)
                    runOnUiThread {
                        lastImportedIpaFile = savedFile
                        lastIpaStatusText = "Файл проверен: " + info.displayName +
                            "\nBundle ID: " + info.bundleId +
                            "\nВерсия: " + info.version +
                            "\nПрофиль: " + (if (info.hasProvisioningProfile) "найден" else "не найден") +
                            "\nПодпись: " + (if (info.appearsSigned) "файлы подписи обнаружены" else "не подтверждена")
                        ipaSigningStatusView?.text = lastIpaStatusText
                        updateIpaSignButton()
                        showIpaInspection(info)
                    }
                } catch (error: Exception) {
                    importedFile?.delete()
                    runOnUiThread {
                        lastImportedIpaFile = null
                        lastIpaStatusText = "Не удалось импортировать IPA: " +
                            (error.message ?: error.javaClass.simpleName)
                        ipaSigningStatusView?.text = lastIpaStatusText
                        updateIpaSignButton()
                    }
                }
            }
            return
        }
        if (requestCode == REQUEST_BACKUP_MANIFEST) {
            ioExecutor.execute {
                val result = try {
                    val temp = File(cacheDir, "backup-manifest-" + System.currentTimeMillis() + ".db")
                    contentResolver.openInputStream(uri)?.use { input ->
                        temp.outputStream().use { output -> input.copyTo(output) }
                    } ?: throw IllegalStateException("Не удалось открыть выбранный файл.")
                    try { BackupManifestInspector.inspect(temp) } finally { temp.delete() }
                } catch (error: Exception) {
                    "Проверка не выполнена: " + (error.message ?: error.javaClass.simpleName)
                }
                runOnUiThread {
                    AlertDialog.Builder(this).setTitle("Результат проверки backup").setMessage(result)
                        .setPositiveButton("ОК", null).show()
                }
            }
            return
        }
        if (requestCode != REQUEST_POSTERBOARD_PACKAGE) return
        val displayName = contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && cursor.moveToFirst()) cursor.getString(nameIndex) else null
        } ?: "PosterBoard archive"
        posterBoardPackageStatus?.text = "Проверяю и сохраняю пакет в библиотеку…"
        ioExecutor.execute {
            try {
                val item = contentResolver.openInputStream(uri)?.use { stream ->
                    PocketPosterLibrary.importPackage(this, stream, displayName)
                } ?: throw IllegalStateException("Не удалось открыть выбранный файл.")
                runOnUiThread {
                    val warning = if (item.containsDatabase) "\nВНИМАНИЕ: архив содержит базу PosterBoard. Её нельзя автоматически заменять." else ""
                    posterBoardPackageStatus?.text = "Добавлено в Pocket Poster\nФайл: " + item.fileName +
                        "\nДескрипторов: " + item.descriptorCount + "\nФайлов: " + item.fileCount +
                        "\nКонтейнер: " + (if (item.hasContainer) "есть" else "нет") +
                        "\nПостоянное хранение: включено\nПапка: files/pocket-poster/packages/" + item.id + warning +
                        "\n\nПакет сохранён локально. Устройство Apple не изменялось."
                    posterBoardPackageStatus?.setTextColor(Color.rgb(39, 151, 103))
                }
            } catch (error: Exception) {
                runOnUiThread {
                    posterBoardPackageStatus?.text = "Ошибка импорта: " + (error.message ?: error.javaClass.simpleName)
                    posterBoardPackageStatus?.setTextColor(Color.rgb(205, 75, 75))
                }
            }
        }
    }


    private fun ensureAppleSigningBridge(): AppleSigningBridge {
        appleSigningBridge?.let { return it }
        val bridge = AppleSigningBridge(this) { event ->
            runOnUiThread { handleAppleSigningEvent(event) }
        }
        bridge.start()
        appleSigningBridge = bridge
        return bridge
    }

    private fun beginAppleIdLogin() {
        val appleId = appleIdInput?.text?.toString()?.trim().orEmpty()
        val password = applePasswordInput?.text?.toString().orEmpty()
        if (appleId.isBlank() || password.isBlank()) {
            appleLoginStatusView?.text = "Введи Apple ID и пароль для входа."
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Внешний Anisette-сервис")
            .setMessage(
                "Для авторизации DroidTools обращается по HTTPS к ani.jkcoxson.com, чтобы получить служебные Anisette-заголовки. Этот сторонний сервис получает только запросы Anisette — пароль и код 2FA ему не отправляются. Пароль Apple ID передаётся Apple для входа и не сохраняется в приложении.\n\nПродолжить вход?"
            )
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Продолжить") { _, _ ->
                performAppleIdLogin(appleId, password)
            }
            .show()
    }

    private fun performAppleIdLogin(appleId: String, password: String) {
        appleLoginStatusView?.text = "Подключаюсь к Apple Developer Services…"
        applePasswordInput?.text?.clear()
        ioExecutor.execute {
            try {
                ensureAppleSigningBridge().login(appleId, password)
                getSharedPreferences("settings", MODE_PRIVATE).edit()
                    .putString("apple_id", appleId)
                    .apply()
            } catch (error: Exception) {
                runOnUiThread {
                    appleLoginStatusView?.text = "Не удалось запустить Apple Signing: " +
                        (error.message ?: error.javaClass.simpleName)
                }
            }
        }
    }

    private fun submitAppleTwoFactorCode() {
        val code = twoFactorCodeInput?.text?.toString()?.trim().orEmpty()
        if (code.length != 6 || !code.all { it.isDigit() }) {
            twoFactorMessageView?.text = "Введи код из 6 цифр."
            return
        }
        twoFactorCodeInput?.text?.clear()
        try {
            appleSigningBridge?.submitTwoFactorCode(code)
        } catch (error: Exception) {
            twoFactorMessageView?.text = "Не удалось передать код: " +
                (error.message ?: error.javaClass.simpleName)
        }
    }

    private fun beginIpaSigning() {
        val ipa = lastImportedIpaFile
        val udid = lastDeviceUdid
        if (lastProductType?.startsWith("iPhone") != true) {
            ipaSigningStatusView?.text = "Подписание разрешено только для подключённого iPhone. iPad и другие устройства DroidTools не использует."
            return
        }
        if (!appleSigningSessionReady) {
            ipaSigningStatusView?.text = "Сначала войди в Apple ID и подтверди 2FA."
            return
        }
        if (ipa == null || !ipa.isFile) {
            ipaSigningStatusView?.text = "Сначала выбери IPA-файл."
            return
        }
        if (udid.isNullOrBlank()) {
            ipaSigningStatusView?.text = "UDID iPhone не получен. Подключи iPhone по USB, разблокируй его и запусти диагностику."
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Подписать IPA через бесплатную Personal Team?")
            .setMessage(
                "DroidTools может зарегистрировать iPhone в бесплатной Personal Team и создать App ID, сертификат и provisioning profile.\n\n" +
                    "Лимиты Apple: до 3 устройств, до 10 App ID за 7 дней, до 3 активных приложений; профиль действует 7 дней.\n\n" +
                    "Это меняет настройки Apple Developer Personal Team, но не устанавливает приложение и не изменяет iOS на iPhone. Подписанный IPA будет сохранён для экспорта. DroidTools не отзывает существующие сертификаты автоматически."
            )
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Продолжить") { _, _ -> performIpaSigning(ipa, udid) }
            .show()
    }

    private fun performIpaSigning(ipa: File, udid: String) {
        appleSigningBusy = true
        updateIpaSignButton()
        ipaSigningStatusView?.text = "Запрашиваю Personal Team, регистрацию iPhone и профиль подписи…"
        ioExecutor.execute {
            try {
                ensureAppleSigningBridge().signIpa(ipa, udid, lastDeviceName)
            } catch (error: Exception) {
                appleSigningBusy = false
                runOnUiThread {
                    ipaSigningStatusView?.text = "Не удалось начать подписание: " +
                        (error.message ?: error.javaClass.simpleName)
                    updateIpaSignButton()
                }
            }
        }
    }

    private fun updateIpaSignButton() {
        val ready = lastProductType?.startsWith("iPhone") == true &&
            appleSigningSessionReady &&
            !appleSigningBusy &&
            lastImportedIpaFile?.isFile == true &&
            !lastDeviceUdid.isNullOrBlank()
        signIpaButton?.isEnabled = ready
        signIpaButton?.alpha = if (ready) 1f else 0.45f
    }

    private fun handleAppleSigningEvent(event: JSONObject) {
        val type = event.optString("event")
        when (type) {
            "bridge_ready" -> {
                appleLoginStatusView?.text = "Компонент Apple Signing готов."
            }
            "login_started" -> {
                appleSigningSessionReady = false
                appleLoginStatusView?.text = "Выполняю вход Apple ID… Пароль не сохраняется."
                updateIpaSignButton()
            }
            "two_factor_required" -> {
                twoFactorPanel?.visibility = View.VISIBLE
                val lastError = event.optString("lastError").takeIf { it.isNotBlank() && it != "null" }
                twoFactorMessageView?.text = buildString {
                    append(if (event.optBoolean("sms")) "Apple отправила SMS-код." else "Подтверди вход кодом с доверенного устройства.")
                    if (lastError != null) append("\n").append(lastError)
                }
                twoFactorSmsOptions?.removeAllViews()
                val numbers = event.optJSONArray("numbers")
                if (numbers != null) {
                    for (index in 0 until numbers.length()) {
                        val number = numbers.optJSONObject(index) ?: continue
                        val id = number.optInt("id", -1)
                        if (id < 0) continue
                        val suffix = number.optString("lastTwoDigits").takeIf { it.isNotBlank() } ?: "••"
                        twoFactorSmsOptions?.addView(actionButton("Отправить SMS на номер **$suffix", false).apply {
                            setOnClickListener { appleSigningBridge?.sendSms(id) }
                        }, spacedButtonParams())
                    }
                }
                appleLoginStatusView?.text = "Apple запросила двухфакторное подтверждение."
            }
            "login_success" -> {
                appleSigningSessionReady = true
                twoFactorPanel?.visibility = View.GONE
                appleLoginStatusView?.text =
                    "Вход выполнен · " + event.optString("teamName", "Personal Team") +
                    ". Сессия действует, пока DroidTools открыт. Пароль не сохранён."
                applePasswordInput?.text?.clear()
                updateIpaSignButton()
            }
            "login_failed" -> {
                appleSigningSessionReady = false
                twoFactorPanel?.visibility = View.GONE
                appleLoginStatusView?.text = "Ошибка входа: " + event.optString("message", "неизвестная ошибка")
                updateIpaSignButton()
            }
            "two_factor_error" -> {
                twoFactorMessageView?.text = event.optString("message", "Ошибка 2FA.")
            }
            "sign_started" -> {
                appleSigningBusy = true
                updateIpaSignButton()
                ipaSigningStatusView?.text = "Подписание IPA запущено…"
            }
            "sign_progress" -> {
                ipaSigningStatusView?.text = event.optString("message", "Выполняю подписание IPA…")
            }
            "signed_ipa_ready" -> {
                appleSigningBusy = false
                val path = event.optString("path")
                lastSignedIpaFile = File(path).takeIf { it.isFile }
                val signed = lastSignedIpaFile
                ipaSigningStatusView?.text = if (signed != null) {
                    "IPA успешно подписан для " + event.optString("teamName", "Personal Team") +
                        "\nРазмер: " + event.optLong("size") + " байт" +
                        "\nСрок профиля Personal Team: обычно 7 дней." +
                        "\nФайл готов к экспорту: " + signed.name +
                        "\nУстановка на iPhone пока не запускалась."
                } else {
                    "Подписание завершилось, но готовый файл не найден во внутреннем хранилище."
                }
                exportSignedIpaButton?.visibility = if (signed != null) View.VISIBLE else View.GONE
                updateIpaSignButton()
            }
            "sign_failed" -> {
                appleSigningBusy = false
                ipaSigningStatusView?.text = "Ошибка подписи: " + event.optString("message", "неизвестная ошибка")
                updateIpaSignButton()
            }
            "bridge_error" -> {
                appleLoginStatusView?.text = event.optString("message", "Ошибка локального компонента Apple Signing.")
                if (appleSigningBusy) {
                    appleSigningBusy = false
                    updateIpaSignButton()
                }
            }
            "logged_out" -> {
                appleSigningSessionReady = false
                appleLoginStatusView?.text = "Сессия Apple ID закрыта."
                updateIpaSignButton()
            }
        }
    }

    private fun spacedFieldParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, dp(54)
    ).apply { topMargin = dp(9) }

    private fun buildSafeLogExport(raw: String): String {
        val maxChars = 512 * 1024
        val bounded = raw.takeLast(maxChars)
        val sensitiveLine = Regex(
            "(?i)(UDID|UniqueDeviceID|HostID|SystemBUID|SERIALNUMBER|SERIAL_NUMBER|ECID|PRIVATE_KEY|PAIR_RECORD|DEVICE_PUBLIC_KEY_BASE64)"
        )
        val cleaned = bounded.lineSequence().map { line ->
            when {
                sensitiveLine.containsMatchIn(line) -> line.substringBefore("=")
                    .substringBefore(" value=") + "=<redacted>"
                Regex("(?i)(-----BEGIN .*PRIVATE KEY-----|-----BEGIN CERTIFICATE-----)").containsMatchIn(line) ->
                    "<cryptographic material redacted>"
                else -> line
            }
        }.toList()
        return buildString {
            append("DroidTools diagnostic journal\n")
            append("Exported: ").append(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())).append('\n')
            append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
            append("App version: ").append(packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown").append('\n')
            append("Privacy: device identifiers and key material are redacted.\n\n")
            cleaned.forEach { append(it).append('\n') }
            if (raw.length > maxChars) append("\n[Earlier log content omitted to keep the export manageable.]\n")
        }
    }

    private fun safeNativeProbeLine(line: String): String {
        return when {
            line.startsWith("DROIDTOOLS_PRIVATE_UDID=") -> "DROIDTOOLS_PRIVATE_UDID=hidden"
            line.startsWith("LOCKDOWN_GETVALUE key=UniqueDeviceID") ->
                "LOCKDOWN_GETVALUE key=UniqueDeviceID value=hidden"
            else -> line
        }
    }

    private fun redactPrivateProbeOutput(output: String): String {
        return output.lineSequence()
            .map { safeNativeProbeLine(it) }
            .joinToString("\n")
    }

    private fun copyIpaToPrivateStorage(uri: Uri, displayName: String): File {
        val root = File(filesDir, "apple-signing/imports")
        check(root.exists() || root.mkdirs()) {
            "Не удалось создать локальную папку импорта IPA."
        }
        val cleanName = displayName.substringAfterLast('/')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(80)
            .ifBlank { "imported.ipa" }
        val ipaName = if (cleanName.endsWith(".ipa", ignoreCase = true)) cleanName else cleanName + ".ipa"
        val destination = File(root, System.currentTimeMillis().toString() + "-" + ipaName)
        val temporary = File(root, destination.name + ".part")
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                temporary.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        total += count.toLong()
                        require(total <= IpaPackageInspector.MAX_ARCHIVE_BYTES) {
                            "Размер IPA превышает безопасный лимит 2 ГБ."
                        }
                        output.write(buffer, 0, count)
                    }
                }
            } ?: throw IllegalStateException("Не удалось открыть выбранный IPA-файл.")
            check(temporary.renameTo(destination)) {
                "Не удалось сохранить IPA во внутреннем хранилище."
            }
            return destination
        } catch (error: Exception) {
            temporary.delete()
            destination.delete()
            throw error
        }
    }

    private fun showIpaInspection(info: IpaPackageInspector.AppInfo) {
        val message = buildString {
            append("Приложение: ").append(info.displayName)
            append("\nBundle ID: ").append(info.bundleId)
            append("\nВерсия: ").append(info.version)
            append("\nBuild: ").append(info.build)
            append("\nМинимальная iOS: ").append(info.minimumIosVersion)
            append("\nПлатформа: ").append(info.platformName)
            append("\nРасширений: ").append(info.extensionCount)
            append("\nProvisioning profile: ")
                .append(if (info.hasProvisioningProfile) "найден" else "не найден")
            append("\nCodeResources: ")
                .append(if (info.hasCodeResources) "найден" else "не найден")
            append("\n\n")
            append(if (info.appearsSigned) {
                "В архиве обнаружены основные файлы подписи. Это предварительная проверка структуры, не криптографическая проверка сертификата."
            } else {
                "Архив не содержит полного набора ожидаемых файлов подписи. Его можно подготовить к переподписи после подключения Apple ID."
            })
            append("\n\nФайл сохранён только во внутренней папке DroidTools. На Apple-серверы отправляются только запросы авторизации и выпуска профиля; сам IPA подписывается локально.")
            append("\n\nПосле входа в Apple ID и подключения iPhone по USB можно будет запустить переподпись.")
        }
        AlertDialog.Builder(this)
            .setTitle("Проверка IPA завершена")
            .setMessage(message)
            .setPositiveButton("Понятно", null)
            .show()
    }

    private data class RemotePosterWallpaper(
        val name: String,
        val description: String,
        val author: String,
        val downloadUrl: String,
        val previewUrl: String
    )

    private fun showCowabungaWallpaperCatalog() {
        posterBoardPackageStatus?.text = "Загружаю каталог Cowabunga…"
        ioExecutor.execute {
            try {
                val entries = listOf(
                    "Custom" to "https://raw.githubusercontent.com/SerStars/Nugget-Wallpapers/main/wallpapers-custom.json",
                    "Apple" to "https://raw.githubusercontent.com/SerStars/Nugget-Wallpapers/main/wallpapers-apple.json"
                )
                val wallpapers = entries.flatMap { (category, url) ->
                    val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    connection.connectTimeout = 15000
                    connection.readTimeout = 20000
                    connection.setRequestProperty("User-Agent", "DroidTools/PosterBoard")
                    try {
                        require(connection.responseCode in 200..299) { "Каталог $category недоступен: HTTP ${connection.responseCode}" }
                        val json = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        val array = org.json.JSONArray(json)
                        (0 until array.length()).mapNotNull { index ->
                            val item = array.optJSONObject(index) ?: return@mapNotNull null
                            val relative = item.optString("url")
                            val preview = item.optString("preview")
                            if (relative.isBlank() || relative == "null") return@mapNotNull null
                            val base = "https://raw.githubusercontent.com/SerStars/Nugget-Wallpapers/main/"
                            RemotePosterWallpaper(
                                name = item.optString("name", "Wallpaper"),
                                description = item.optString("description", ""),
                                author = item.optString("authors", ""),
                                downloadUrl = if (relative.startsWith("https://")) relative else base + relative,
                                previewUrl = if (preview.startsWith("https://")) preview else base + preview
                            )
                        }
                    } finally { connection.disconnect() }
                }
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    if (wallpapers.isEmpty()) {
                        posterBoardPackageStatus?.text = "Каталог пуст."
                        return@runOnUiThread
                    }
                    val labels = wallpapers.map { item ->
                        item.name + if (item.author.isNotBlank()) " · ${item.author}" else ""
                    }.toTypedArray()
                    AlertDialog.Builder(this)
                        .setTitle("Cowabunga Wallpapers · ${wallpapers.size}")
                        .setItems(labels) { _, which -> confirmCowabungaDownload(wallpapers[which]) }
                        .setNegativeButton("Закрыть", null)
                        .show()
                    posterBoardPackageStatus?.text = "Каталог загружен: ${wallpapers.size} обоев. Выбери понравившееся."
                }
            } catch (error: Exception) {
                runOnUiThread {
                    posterBoardPackageStatus?.text = "Не удалось загрузить каталог: ${error.message ?: error.javaClass.simpleName}"
                }
            }
        }
    }

    private fun confirmCowabungaDownload(item: RemotePosterWallpaper) {
        val details = buildString {
            append(item.description)
            if (item.author.isNotBlank()) append("\n\nАвтор: ").append(item.author)
            append("\n\nФайл будет загружен и проверен как .tendies, затем сохранён в локальную библиотеку. На iPhone ничего не устанавливается.")
        }
        AlertDialog.Builder(this)
            .setTitle(item.name)
            .setMessage(details)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Скачать") { _, _ ->
                posterBoardPackageStatus?.text = "Скачиваю ${item.name}…"
                ioExecutor.execute {
                    try {
                        val uri = java.net.URL(item.downloadUrl)
                        require(uri.protocol == "https" && (uri.host == "raw.githubusercontent.com" || uri.host == "atums.world")) {
                            "Недоверенный адрес загрузки."
                        }
                        val connection = uri.openConnection() as java.net.HttpURLConnection
                        connection.connectTimeout = 15000
                        connection.readTimeout = 60000
                        connection.setRequestProperty("User-Agent", "DroidTools/PosterBoard")
                        try {
                            require(connection.responseCode in 200..299) { "Ошибка загрузки: HTTP ${connection.responseCode}" }
                            val length = connection.contentLengthLong
                            require(length <= 150L * 1024L * 1024L) { "Файл слишком большой." }
                            val itemSaved = connection.inputStream.use { stream ->
                                PocketPosterLibrary.importPackage(
                                    this,
                                    stream,
                                    item.name.replace(Regex("[^A-Za-z0-9._ -]"), "_") + ".tendies"
                                )
                            }
                            runOnUiThread {
                                posterBoardPackageStatus?.text =
                                    "Загружено из Cowabunga: ${item.name}\nФайлов: ${itemSaved.fileCount}\nДескрипторов: ${itemSaved.descriptorCount}\nСохранено в библиотеку. Устройство пока не изменялось."
                                posterBoardPackageStatus?.setTextColor(Color.rgb(39, 151, 103))
                            }
                        } finally { connection.disconnect() }
                    } catch (error: Exception) {
                        runOnUiThread {
                            posterBoardPackageStatus?.text = "Ошибка загрузки: ${error.message ?: error.javaClass.simpleName}"
                            posterBoardPackageStatus?.setTextColor(Color.rgb(205, 75, 75))
                        }
                    }
                }
            }
            .show()
    }

    private fun showPocketPosterLibrary() {
        val items = PocketPosterLibrary.list(this)
        if (items.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Pocket Poster")
                .setMessage("Библиотека пока пуста. Импортируй файл .tendies.")
                .setPositiveButton("Понятно", null)
                .show()
            return
        }
        val labels = items.map {
            "${it.fileName} · ${it.descriptorCount} дескрипторов · ${it.fileCount} файлов"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Библиотека Pocket Poster · ${items.size}")
            .setItems(labels) { _, which ->
                val item = items[which]
                val details = buildString {
                    append("Пакет: ").append(item.fileName)
                    append("\nДескрипторов: ").append(item.descriptorCount)
                    append("\nФайлов: ").append(item.fileCount)
                    append("\nКонтейнер: ").append(if (item.hasContainer) "есть" else "нет")
                    append("\nБаза PosterBoard: ").append(if (item.containsDatabase) "есть" else "нет")
                    append("\n\nПакет хранится локально в приложении. Отправка на iPhone пока не выполняется.")
                }
                AlertDialog.Builder(this)
                    .setTitle("Пакет PosterBoard")
                    .setMessage(details)
                    .setItems(
                        arrayOf(
                            "Посмотреть файлы",
                            "Проверить подготовку",
                            "Собрать локальный MobileBackup2-пакет",
                            "Удалить пакет"
                        )
                    ) { _, selected ->
                        when (selected) {
                            0 -> showPocketPosterContents(item)
                            1 -> showPosterBoardPreflight(item)
                            2 -> preparePosterBoardRestorePackage(item)
                            3 -> {
                                if (PocketPosterLibrary.remove(item)) {
                                    posterBoardPackageStatus?.text = "Пакет удалён из библиотеки."
                                } else {
                                    posterBoardPackageStatus?.text = "Не удалось удалить пакет."
                                }
                            }
                        }
                    }
                    .setNegativeButton("Закрыть", null)
                    .show()
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    /** Read-only preview of the already extracted local .tendies payload. */
    private fun showPocketPosterContents(item: PocketPosterLibrary.Item) {
        val root = File(item.directory, "content")
        if (!root.isDirectory) {
            AlertDialog.Builder(this)
                .setTitle("Содержимое пакета")
                .setMessage("Локальная папка содержимого не найдена. Пакет нужно импортировать заново.")
                .setPositiveButton("ОК", null)
                .show()
            return
        }
        val files = root.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(root).invariantSeparatorsPath to it.length() }
            .sortedBy { it.first.lowercase() }
            .toList()
        val descriptors = files.map { it.first }
            .filter { it.contains("/descriptor/", true) || it.startsWith("descriptor/", true) ||
                it.contains("/descriptors/", true) || it.startsWith("descriptors/", true) }
        val databaseFiles = files.filter { it.first.substringAfterLast('/').equals(
            "PBFPosterExtensionDataStoreSQLiteDatabase.sqlite3", true
        ) }
        val preview = buildString {
            append("Файлов в пакете: ").append(files.size)
            append("\nДескрипторных файлов: ").append(descriptors.size)
            append("\nБаза PosterBoard в архиве: ").append(if (databaseFiles.isEmpty()) "нет" else "есть")
            append("\n\nПЕРВЫЕ ФАЙЛЫ")
            files.take(100).forEach { (name, size) ->
                append("\n• ").append(name).append(" · ").append(size).append(" Б")
            }
            if (files.size > 100) append("\n… и ещё ").append(files.size - 100).append(" файлов")
            if (databaseFiles.isNotEmpty()) {
                append("\n\nВНИМАНИЕ: архив содержит базу PosterBoard. Автоматически заменять её нельзя.")
            }
            append("\n\nЭто только просмотр локального пакета. iPhone не изменялся.")
        }
        AlertDialog.Builder(this)
            .setTitle("Файлы · " + item.fileName)
            .setMessage(preview)
            .setPositiveButton("Готово", null)
            .show()
    }

    /** Read-only integrity and mapping preflight for an imported .tendies package. */
    private fun showPosterBoardPreflight(item: PocketPosterLibrary.Item) {
        val result = try {
            PosterBoardApplyPreflight.inspect(item)
        } catch (error: Exception) {
            AlertDialog.Builder(this)
                .setTitle("Проверка подготовки")
                .setMessage("Не удалось проверить пакет: ${error.message ?: "неизвестная ошибка"}")
                .setPositiveButton("ОК", null)
                .show()
            return
        }
        val report = buildString {
            append("Пакет: ").append(item.fileName)
            append("\nФайлов проверено: ").append(result.fileCount)
            append("\nОбщий размер: ").append(result.totalBytes).append(" байт")
            append("\nSHA-256: вычислен для каждого распознанного файла")
            append("\nДескрипторов: ").append(result.descriptorIds.size)
            append("\nContainer: ").append(if (result.hasContainer) "найден" else "не найден")
            append("\nБаза PosterBoard: ").append(if (result.containsDatabase) "найдена — заблокирована" else "не найдена")
            append("\n\n")
            if (result.blockers.isEmpty()) {
                append("Структурная проверка пройдена. Это ещё не означает, что пакет совместим с iOS или готов к отправке на устройство.")
            } else {
                append("ПОДГОТОВКА ЗАБЛОКИРОВАНА")
                result.blockers.forEach { append("\n• ").append(it) }
            }
            if (result.notes.isNotEmpty()) {
                append("\n\nПРИМЕЧАНИЯ")
                result.notes.forEach { append("\n• ").append(it) }
            }
            append("\n\niPhone не подключался и не изменялся.")
        }
        AlertDialog.Builder(this)
            .setTitle("Проверка подготовки")
            .setMessage(report)
            .setPositiveButton("Готово", null)
            .show()
    }

    /**
     * Builds a PosterBoard-only sparse MobileBackup2 package locally.
     * This method never opens the iPhone restore service or sends files.
     */
    private fun preparePosterBoardRestorePackage(item: PocketPosterLibrary.Item) {
        val productType = lastProductType
        val productVersion = lastProductVersion?.let {
            Regex("\\d+(?:\\.\\d+){1,2}").find(it)?.value
        }
        if (productType != "iPhone12,8" || productVersion != "18.7.8") {
            AlertDialog.Builder(this)
                .setTitle("Подготовка заблокирована")
                .setMessage(
                    "Для локальной подготовки задан целевой iPhone SE 2020 (iPhone12,8) с iOS 18.7.8. " +
                        "Сейчас определено: ${productType ?: "модель не определена"} / " +
                        "${productVersion ?: "версия не определена"}. " +
                        "Устройство не изменялось."
                )
                .setPositiveButton("ОК", null)
                .show()
            return
        }

        val progress = AlertDialog.Builder(this)
            .setTitle("Подготовка MobileBackup2")
            .setMessage("Проверяю .tendies, сопоставляю PosterBoard-файлы и создаю локальный пакет…")
            .setCancelable(false)
            .create()
        progress.show()

        Thread({
            var report: String
            try {
                val result = PosterBoardRestorePipeline.prepare(
                    item = item,
                    productVersion = productVersion
                )
                if (!result.complete || result.bundle == null) {
                    report = buildString {
                        append("Подготовка заблокирована.\n\n")
                        result.blockers.forEach { append("• ").append(it).append('\n') }
                        if (result.notes.isNotEmpty()) {
                            append("\nПримечания:\n")
                            result.notes.forEach { append("• ").append(it).append('\n') }
                        }
                        append("\niPhone не подключался и не изменялся.")
                    }
                } else {
                    val root = File(cacheDir, "posterboard-prepared").apply {
                        if (!exists() && !mkdirs()) {
                            throw IllegalStateException("Не удалось создать локальную папку пакетов.")
                        }
                    }.canonicalFile
                    val safeId = item.id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
                        .take(64).ifBlank { "posterboard-package" }
                    val destination = File(root, safeId)
                    require(destination.canonicalFile.parentFile == root) {
                        "Путь локального пакета вышел за пределы cache."
                    }
                    if (destination.exists() && !destination.deleteRecursively()) {
                        throw IllegalStateException("Не удалось заменить предыдущий локальный пакет.")
                    }
                    result.bundle.writeToDirectory(destination)
                    report = buildString {
                        append("Локальный пакет MobileBackup2 подготовлен.\n\n")
                        append("Файлов из .tendies: ").append(result.sourceFileCount).append('\n')
                        append("Файлов в пакете: ").append(result.preparedFileCount).append('\n')
                        append("Дескрипторов: ").append(result.descriptorCount).append('\n')
                        append("Структура PosterBoard: ").append(result.structureVersion).append('\n')
                        append("Размер пакета: ").append(result.totalBytes).append(" байт\n")
                        append("Manifest.mbdb, Manifest.plist, Status.plist и Info.plist созданы.\n\n")
                        append("Папка приложения: ").append(destination.absolutePath).append("\n\n")
                        append("ПАКЕТ НЕ ОТПРАВЛЯЛСЯ НА IPHONE. Команда Restore не запускалась, перезагрузки не было.")
                    }
                }
            } catch (error: Exception) {
                report = "Не удалось подготовить локальный пакет: ${error.javaClass.simpleName}: " +
                    "${error.message ?: "ошибка"}\n\niPhone не подключался и не изменялся."
            }
            runOnUiThread {
                if (!isFinishing) {
                    progress.dismiss()
                    AlertDialog.Builder(this)
                        .setTitle("Подготовка PosterBoard")
                        .setMessage(report)
                        .setPositiveButton("Готово", null)
                        .show()
                } else {
                    progress.dismiss()
                }
            }
        }, "DroidTools-posterboard-prepare").start()
    }

    private data class NativeMobileBackup2Proxy(
        val process: Process,
        val channel: DeviceLinkChannel,
        val stderrLines: MutableList<String>,
        private val pairRecordFile: File,
        private val tlsCredentialsFile: File,
        private val rootDir: String
    ) : java.io.Closeable {
        override fun close() {
            try { channel.close() } catch (_: Exception) {}
            try { process.destroy() } catch (_: Exception) {}
            try {
                if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
            } catch (_: Exception) {}
            try {
                val cleanup = ProcessBuilder(
                    "su", "-c",
                    "rm -f '$rootDir/pair-record-request.xml' '$rootDir/lockdown-tls-credentials.pem'"
                ).redirectErrorStream(true).start()
                if (!cleanup.waitFor(3, TimeUnit.SECONDS)) cleanup.destroyForcibly()
            } catch (_: Exception) {}
            pairRecordFile.delete()
            tlsCredentialsFile.delete()
        }
    }

    /**
     * Opens a bidirectional DeviceLink byte channel over native USBMux + TLS.
     * Starting the proxy alone never sends a MobileBackup2 Restore request.
     */
    private fun startNativeMobileBackup2Proxy(
        device: UsbDevice,
        targetProductType: String,
        targetProductVersion: String,
        pairRecordXml: String,
        tlsCredentialsPem: String,
        onLogLine: ((String) -> Unit)? = null
    ): NativeMobileBackup2Proxy {
        check(!upstreamMuxdStarting && !upstreamMuxdActive) { "Сначала останови экспериментальный USBMuxd." }
        require(targetProductType == "iPhone12,8" &&
            Regex("\\d+(?:\\.\\d+){1,2}").find(targetProductVersion)?.value == "18.7.8"
        ) {
            "MobileBackup2 proxy is restricted to iPhone SE 2020 running iOS 18.7.8."
        }
        require(pairRecordXml.isNotBlank()) { "PairRecord обязателен для MobileBackup2." }
        require(tlsCredentialsPem.isNotBlank()) { "TLS credentials обязательны для MobileBackup2." }

        val match = Regex("/dev/bus/usb/(\\d+)/(\\d+)").find(device.deviceName)
            ?: throw IllegalStateException("Не удалось определить USB bus/device")
        val bus = match.groupValues[1].toIntOrNull() ?: error("Некорректный USB bus")
        val address = match.groupValues[2].toIntOrNull() ?: error("Некорректный USB address")

        val nativeDir = File(filesDir, "native/arm64-v8a")
        if (!nativeDir.exists() && !nativeDir.mkdirs()) error("Не удалось создать каталог нативного транспорта")
        val binary = File(nativeDir, "droidmux_probe")
        val library = File(nativeDir, "libusb1.0.so")
        assets.open("native/arm64-v8a/droidmux_probe").use { input ->
            binary.outputStream().use { output -> input.copyTo(output) }
        }
        assets.open("native/arm64-v8a/libusb1.0.so").use { input ->
            library.outputStream().use { output -> input.copyTo(output) }
        }

        val rootDir = "/data/local/tmp/droidtools"
        val pairRecordFile = File(filesDir, "mobilebackup2-pair-record.xml").apply {
            writeText(pairRecordXml, Charsets.UTF_8)
            setReadable(false, false)
            setReadable(true, true)
            setWritable(false, false)
            setWritable(true, true)
        }
        val tlsCredentialsFile = File(filesDir, "mobilebackup2-tls-credentials.pem").apply {
            writeText(tlsCredentialsPem, Charsets.US_ASCII)
            setReadable(false, false)
            setReadable(true, true)
            setWritable(false, false)
            setWritable(true, true)
        }
        val command =
            "mkdir -p '$rootDir' && " +
                "cp '${binary.absolutePath}' '$rootDir/droidmux_probe' && " +
                "cp '${library.absolutePath}' '$rootDir/libusb1.0.so' && " +
                "cp '${pairRecordFile.absolutePath}' '$rootDir/pair-record-request.xml' && chmod 600 '$rootDir/pair-record-request.xml' && " +
                "cp '${tlsCredentialsFile.absolutePath}' '$rootDir/lockdown-tls-credentials.pem' && chmod 600 '$rootDir/lockdown-tls-credentials.pem' && " +
                "chmod 755 '$rootDir/droidmux_probe' && chmod 644 '$rootDir/libusb1.0.so' && " +
                "export LD_LIBRARY_PATH='$rootDir' && exec '$rootDir/droidmux_probe' $bus $address '$rootDir/pair-record-request.xml' '$rootDir/lockdown-tls-credentials.pem' mobilebackup2_proxy"
        val process = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(false).start()
        } catch (error: Exception) {
            pairRecordFile.delete()
            tlsCredentialsFile.delete()
            throw error
        }

        val stderrLines = java.util.Collections.synchronizedList(mutableListOf<String>())
        val stderrQueue = java.util.concurrent.LinkedBlockingQueue<String>()
        Thread({
            try {
                process.errorStream.bufferedReader().useLines { sequence ->
                    sequence.forEach { line ->
                        stderrLines.add(line)
                        stderrQueue.offer(line)
                        try { onLogLine?.invoke(line) } catch (_: Exception) {}
                    }
                }
            } catch (error: Exception) {
                stderrQueue.offer("MOBILEBACKUP2_PROXY_STDERR_FAILED ${error.message ?: "ошибка"}")
            }
        }, "DroidTools-mobilebackup2-stderr").apply {
            isDaemon = true
            start()
        }

        var ready = false
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
        try {
            while (System.nanoTime() < deadline) {
                if (!process.isAlive) {
                    throw IllegalStateException(
                        "Нативный MobileBackup2 proxy завершился до готовности: " +
                            stderrLines.joinToString("\n")
                    )
                }
                val remaining = deadline - System.nanoTime()
                val line = stderrQueue.poll(
                    minOf(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L), 1000L),
                    TimeUnit.MILLISECONDS
                ) ?: continue
                if (line.contains("MOBILEBACKUP2_PROXY_READY")) {
                    ready = true
                    break
                }
                if (line.contains("MOBILEBACKUP2_PROXY_FAILED")) {
                    throw IllegalStateException(line)
                }
            }
            if (!ready) throw IllegalStateException("MobileBackup2 proxy не сообщил о готовности за 45 секунд.")
            val closeHandle = java.io.Closeable {
                try { process.outputStream.close() } catch (_: Exception) {}
                try { process.destroy() } catch (_: Exception) {}
            }
            val deviceLink = DeviceLinkChannel.fromStreams(
                process.inputStream,
                process.outputStream,
                closeHandle
            )
            return NativeMobileBackup2Proxy(
                process = process,
                channel = deviceLink,
                stderrLines = stderrLines,
                pairRecordFile = pairRecordFile,
                tlsCredentialsFile = tlsCredentialsFile,
                rootDir = rootDir
            )
        } catch (error: Exception) {
            process.destroy()
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            } catch (_: Exception) {}
            try {
                val cleanup = ProcessBuilder(
                    "su", "-c",
                    "rm -f '$rootDir/pair-record-request.xml' '$rootDir/lockdown-tls-credentials.pem'"
                ).redirectErrorStream(true).start()
                if (!cleanup.waitFor(3, TimeUnit.SECONDS)) cleanup.destroyForcibly()
            } catch (_: Exception) {}
            pairRecordFile.delete()
            tlsCredentialsFile.delete()
            throw error
        }
    }

    private fun compareOsVersions(first: String, second: String): Int {
        val left = Regex("\\d+").findAll(first).mapNotNull { it.value.toIntOrNull() }.toList()
        val right = Regex("\\d+").findAll(second).mapNotNull { it.value.toIntOrNull() }.toList()
        val length = maxOf(left.size, right.size)
        for (index in 0 until length) {
            val a = left.getOrElse(index) { 0 }
            val b = right.getOrElse(index) { 0 }
            if (a != b) return a.compareTo(b)
        }
        return 0
    }

    private fun nuggetCompatibilitySummary(productType: String?, productVersion: String?): String {
        if (productType.isNullOrBlank() || productVersion.isNullOrBlank()) {
            return "Совместимость не определена: сначала получи ProductType и ProductVersion через раздел 3uTools. До этого все модификации отключены."
        }
        val version = Regex("\\d+(?:\\.\\d+){1,2}").find(productVersion)?.value
            ?: return "Не удалось разобрать версию системы. Все модификации отключены."
        val isIpad = productType.startsWith("iPad")
        val platform = if (isIpad) "iPadOS" else "iOS"
        val sparse = compareOsVersions(version, "17.0") >= 0 &&
            compareOsVersions(version, "18.1.1") <= 0
        val bookInRange = compareOsVersions(version, "18.2") >= 0 &&
            compareOsVersions(version, "26.1") <= 0
        val featureFlagsBlocked = compareOsVersions(version, "26.2") >= 0
        val nuggetIos27Unsupported = compareOsVersions(version, "27.0") >= 0
        val mobileGestaltBlockedOn18 = compareOsVersions(version, "18.7.5") >= 0 &&
            compareOsVersions(version, "19.0") < 0

        if (nuggetIos27Unsupported) {
            return platform + " " + version +
                "\n\nNugget: эта версия системы не поддерживается официальным проектом. Не запускай restore и не применяй модификации — существует риск потери данных." +
                "\n\nSparseRestore: недоступен для этой версии." +
                "\nBookRestore: недоступен для этой версии." +
                "\nMobileGestalt / AI Enabler: недоступны." +
                "\n\nВсе операции изменения системы заблокированы."
        }

        return buildString {
            append(platform).append(' ').append(version).append(" · ")
                .append(if (isIpad) "планшет" else "телефон")
            append("\n\n")
            append("SparseRestore: ").append(
                if (sparse) "версия попадает в известный диапазон 17.0–18.1.1; перед запуском нужна дополнительная проверка модели и метода."
                else "эта версия вне известного диапазона 17.0–18.1.1."
            )
            append("\n\nBookRestore: ").append(
                when {
                    bookInRange -> "версия попадает в официальный диапазон Nugget 18.2–26.1; это предварительная совместимость, не гарантия применения."
                    else -> "эта версия вне известного диапазона 18.2–26.1."
                }
            )
            append("\n\nMobileGestalt / AI Enabler: ").append(
                when {
                    featureFlagsBlocked -> "не поддерживается на версиях 26.2 и новее; модуль отключён."
                    mobileGestaltBlockedOn18 -> "MobileGestalt-твики пропатчены в iOS 18.7.5 и новее; это ограничение не блокирует BookRestore или PosterBoard автоматически."
                    bookInRange -> "общий диапазон BookRestore 18.2–26.1, но для конкретной сборки всё равно нужна отдельная проверка."
                    else -> "совместимость конкретного метода не подтверждена; модуль пока только информационный."
                }
            )
            append("\n\nPosterBoard: ").append(
                when {
                    compareOsVersions(version, "17.0") >= 0 && compareOsVersions(version, "26.9") <= 0 ->
                        "у Nugget есть отдельный путь через MobileBackup2 в AppDomain-com.apple.PosterBoard. В DroidTools уже реализована локальная подготовка пакета и протокольные компоненты; реальная передача и применение на iOS 18.7.8 пока не подтверждены и остаются заблокированными."
                    else -> "версия вне проверенного диапазона Nugget; применение отключено до отдельного исследования."
                }
            )
            append("\n\nВажно: импорт .tendies, проверка целостности и локальная сборка MobileBackup2-пакета реализованы. Передача и запись на iPhone отключены до отдельной проверки совместимости iOS 18.7.8, полного тестирования транспорта и безопасного отката.")
        }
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

    // Google Pixel-inspired Material You surfaces: calm tonal background and clear contrast.
    private fun glassBackdrop(): GradientDrawable =
        GradientDrawable().apply {
            setColor(if (darkTheme) Color.rgb(19, 20, 26) else Color.rgb(247, 245, 250))
        }

    private fun glassSurface(radius: Int, tint: Int): GradientDrawable {
        val surface = if (darkTheme) Color.rgb(38, 40, 49) else Color.rgb(255, 251, 254)
        return GradientDrawable().apply {
            setColor(surface)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), if (darkTheme) Color.rgb(70, 72, 82) else Color.rgb(226, 222, 235))
        }
    }

    private fun rounded(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), if (darkTheme) Color.rgb(74, 79, 108) else Color.argb(120, 255, 255, 255))
        }

    private fun panel(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(19), dp(19), dp(19), dp(19))
        background = GradientDrawable().apply {
            setColor(if (darkTheme) Color.rgb(38, 40, 49) else Color.rgb(255, 251, 254))
            cornerRadius = dp(26).toFloat()
            setStroke(dp(1), if (darkTheme) Color.rgb(67, 69, 78) else Color.rgb(230, 226, 235))
        }
        elevation = dp(2).toFloat()
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun spacedButtonParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, dp(62)
    ).apply { topMargin = dp(10) }

    private fun actionButton(label: String, primary: Boolean): Button = Button(this).apply {
        text = label
        val iconRes = when {
            label.contains("Найти") -> R.drawable.ic_tool_search
            label.contains("USB") -> R.drawable.ic_tool_usb
            else -> R.drawable.ic_tool_shield
        }
        setCompoundDrawablesRelativeWithIntrinsicBounds(iconRes, 0, 0, 0)
        compoundDrawablePadding = dp(12)
        compoundDrawableTintList = ColorStateList.valueOf(if (primary) Color.WHITE else if (darkTheme) Color.rgb(205, 214, 255) else Color.rgb(73, 91, 157))
        contentDescription = label
        textSize = 14f
        isAllCaps = false
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(if (primary && !darkTheme) Color.WHITE else if (primary) Color.rgb(25, 30, 48) else if (darkTheme) Color.rgb(235, 232, 241) else Color.rgb(44, 43, 52))
        val shape = if (primary) {
            GradientDrawable().apply {
                setColor(if (darkTheme) Color.rgb(173, 190, 255) else Color.rgb(75, 91, 165))
                cornerRadius = dp(24).toFloat()
            }
        } else {
            GradientDrawable().apply {
                setColor(if (darkTheme) Color.rgb(48, 50, 60) else Color.rgb(242, 239, 247))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), if (darkTheme) Color.rgb(80, 83, 94) else Color.rgb(225, 221, 232))
            }
        }
        background = RippleDrawable(
            ColorStateList.valueOf(if (primary) Color.argb(65, 255, 255, 255) else Color.argb(35, 104, 125, 220)),
            shape,
            null
        )
        elevation = dp(3).toFloat()
        minHeight = dp(62)
        stateListAnimator = null
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.975f).scaleY(0.975f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.animate().scaleX(1f).scaleY(1f).setDuration(170).start()
            }
            false
        }
    }

    private data class CommonsDeviceImage(
        val url: String,
        val credit: String
    )

    private fun loadDevicePhoto(target: ImageView) {
        devicePhotoTargets.add(target)
        target.visibility = View.GONE
        target.setImageDrawable(null)
        target.contentDescription = "Фотография подключённой модели Apple"
    }

    private fun clearDevicePhotoTargets() {
        activePhotoProductType = null
        devicePhotoTargets.forEach { target ->
            target.setImageDrawable(null)
            target.visibility = View.GONE
            target.contentDescription = "Устройство Apple не подключено"
        }
        devicePhotoCaptionTargets.forEach { caption ->
            caption.text = "Подключи iPhone или iPad, чтобы увидеть его фотографию"
            caption.visibility = View.GONE
        }
    }

    private fun updateDevicePhotoTargets(productType: String?) {
        val normalized = productType?.substringBefore('-')?.trim()
        val modelName = AppleModelDatabase.marketingName(normalized)
        if (normalized.isNullOrBlank() || modelName.isNullOrBlank()) {
            clearDevicePhotoTargets()
            return
        }
        if (activePhotoProductType == normalized && devicePhotoTargets.any { it.drawable != null }) return
        activePhotoProductType = normalized
        devicePhotoTargets.forEach { target ->
            target.setImageDrawable(null)
            target.visibility = View.VISIBLE
            target.contentDescription = "Загружается фотография $modelName"
        }
        devicePhotoCaptionTargets.forEach {
            it.text = "Загружается фотография $modelName…"
            it.visibility = View.VISIBLE
        }
        synchronized(devicePhotoCache) {
            devicePhotoCache[normalized]?.let { cached ->
                devicePhotoTargets.forEach { it.setImageBitmap(cached); it.visibility = View.VISIBLE }
                devicePhotoCaptionTargets.forEach { it.text = "Модель: $modelName · Wikimedia Commons" }
                return
            }
            if (!devicePhotoLoadingTypes.add(normalized)) return
        }

        Thread({
            var loaded: android.graphics.Bitmap? = null
            var credit = "Источник: Wikimedia Commons"
            try {
                val image = findCommonsDeviceImage(normalized, modelName)
                credit = image.credit
                val connection = java.net.URL(image.url).openConnection() as java.net.HttpURLConnection
                connection.connectTimeout = 9000
                connection.readTimeout = 12000
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", "DroidTools/0.11.47 (Apple device model image; Android)")
                try {
                    if (connection.responseCode in 200..299) {
                        connection.inputStream.use { loaded = BitmapFactory.decodeStream(it) }
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (_: Exception) {
                // Leave the photo area empty rather than showing the wrong device.
            }
            val bitmap = loaded
            synchronized(devicePhotoCache) {
                devicePhotoLoadingTypes.remove(normalized)
                if (bitmap != null) devicePhotoCache[normalized] = bitmap
            }
            runOnUiThread {
                if (isFinishing || activePhotoProductType != normalized) return@runOnUiThread
                if (bitmap != null) {
                    devicePhotoTargets.forEach { target ->
                        target.setImageBitmap(bitmap)
                        target.visibility = View.VISIBLE
                        target.contentDescription = "Фотография $modelName"
                    }
                    devicePhotoCaptionTargets.forEach { caption ->
                        caption.text = "$modelName · $credit"
                        caption.visibility = View.VISIBLE
                    }
                } else {
                    devicePhotoTargets.forEach { it.setImageDrawable(null); it.visibility = View.GONE }
                    devicePhotoCaptionTargets.forEach {
                        it.text = "Фото для $modelName пока не найдено · модель определена верно"
                        it.visibility = View.VISIBLE
                    }
                }
            }
        }, "DroidTools-Model-Photo").apply { isDaemon = true }.start()
    }

    private fun findCommonsDeviceImage(productType: String, modelName: String): CommonsDeviceImage {
        val knownFiles = mapOf(
            "iPhone14,2" to "IPhone_13_Pro.jpg",
            "iPhone14,3" to "Apple_iPhone_13_Pro_and_13_Pro_Max.jpg",
            "iPad13,18" to "Ipadtenthgen.jpg",
            "iPad13,19" to "Ipadtenthgen.jpg"
        )
        val known = knownFiles[productType]
        if (known != null) {
            val url = "https://commons.wikimedia.org/wiki/Special:FilePath/" +
                java.net.URLEncoder.encode(known, "UTF-8").replace("+", "%20") + "?width=900"
            return CommonsDeviceImage(url, "Wikimedia Commons · CC BY-SA 4.0")
        }

        val searchName = when (modelName) {
            "iPad 10" -> "iPad 10th generation"
            "iPhone SE 2" -> "iPhone SE 2020"
            "iPhone SE 3" -> "iPhone SE 2022"
            else -> modelName
        }
        val query = java.net.URLEncoder.encode("filetype:bitmap \"$searchName\"", "UTF-8")
        val api = "https://commons.wikimedia.org/w/api.php?action=query&generator=search&gsrsearch=$query&gsrnamespace=6&gsrlimit=12&prop=imageinfo&iiprop=url%7Cextmetadata&iiurlwidth=900&format=json"
        val connection = java.net.URL(api).openConnection() as java.net.HttpURLConnection
        connection.connectTimeout = 9000
        connection.readTimeout = 12000
        connection.setRequestProperty("User-Agent", "DroidTools/0.11.47 (Apple device model image; Android)")
        try {
            if (connection.responseCode !in 200..299) error("Wikimedia Commons HTTP ${connection.responseCode}")
            val json = connection.inputStream.bufferedReader().use { it.readText() }
            val pages = org.json.JSONObject(json).optJSONObject("query")?.optJSONObject("pages")
                ?: error("Wikimedia Commons не вернула список файлов")
            val candidates = mutableListOf<org.json.JSONObject>()
            val iterator = pages.keys()
            while (iterator.hasNext()) {
                val page = pages.optJSONObject(iterator.next()) ?: continue
                val title = page.optString("title", "").removePrefix("File:")
                val lower = title.lowercase()
                if (!lower.contains(searchName.lowercase()) &&
                    !(modelName == "iPad 10" && lower.contains("ipad") && lower.contains("10"))
                ) continue
                if (listOf("case", "cover", "box", "repair", "teardown", "motherboard", "wallpaper").any { lower.contains(it) }) continue
                candidates.add(page)
            }
            val chosen = candidates.firstOrNull() ?: error("Для точной модели $modelName файл не найден")
            val info = chosen.optJSONArray("imageinfo")?.optJSONObject(0) ?: error("У файла нет imageinfo")
            val imageUrl = info.optString("thumburl").takeIf { it.isNotBlank() }
                ?: info.optString("url").takeIf { it.isNotBlank() }
                ?: error("У файла нет URL изображения")
            val meta = info.optJSONObject("extmetadata")
            fun metaValue(key: String): String? = meta?.optJSONObject(key)?.optString("value")
                ?.replace(Regex("<[^>]*>"), "")?.replace("&amp;", "&")?.replace("&#39;", "'")
                ?.trim()?.takeIf { it.isNotBlank() }
            val artist = metaValue("Artist")?.take(90)
            val license = metaValue("LicenseShortName")?.take(40)
            val credit = listOfNotNull(artist, license).joinToString(" · ")
                .ifBlank { "Wikimedia Commons · см. лицензию файла" }
            return CommonsDeviceImage(imageUrl, credit)
        } finally {
            connection.disconnect()
        }
    }


    private fun animateEntrance(container: LinearLayout) {
        for (index in 0 until container.childCount) {
            val child = container.getChildAt(index)
            child.alpha = 0f
            child.translationY = dp(12).toFloat()
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay((index * 34L).coerceAtMost(340L))
                .setDuration(360)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.7f))
                .start()
        }
    }

    private fun setProbeEnabled(enabled: Boolean) {
        if (::probeButton.isInitialized) {
            probeButton.isEnabled = enabled
            probeButton.alpha = if (enabled) 1f else 0.55f
        }
    }


    private fun toggleUpstreamUsbMuxd() {
        if (upstreamMuxdStarting) return
        if (upstreamMuxdActive) {
            upstreamMuxdStarting = true
            upstreamMuxdButton?.isEnabled = false
            Thread({
                val result = try { upstreamMuxdController.stop() } catch (error: Exception) {
                    "Не удалось штатно остановить USBMuxd: ${error.message ?: error.javaClass.simpleName}"
                }
                runOnUiThread {
                    upstreamMuxdActive = false
                    upstreamMuxdStarting = false
                    upstreamMuxdButton?.apply {
                        text = "Проверить upstream Lockdown"
                        isEnabled = true
                        alpha = 1f
                    }
                    status.text = result
                    deviceInfo.text = result
                    resumeUsbPollingAfterMuxd()
                }
            }, "DroidTools-upstream-usbmuxd-stop").apply { isDaemon = true; start() }
            return
        }

        if (infoProbeInProgress) {
            status.text = "Сначала дождись завершения текущей проверки iPhone."
            return
        }
        if (currentAppleDevice == null) {
            scanUsb()
            status.text = "Подключи iPhone по USB перед запуском экспериментального USBMuxd."
            return
        }

        upstreamMuxdStarting = true
        usbPollingActive = false
        usbPollHandler.removeCallbacks(usbPollTask)
        setProbeEnabled(false)
        upstreamMuxdButton?.apply {
            isEnabled = false
            text = "Запуск USBMuxd + iproxy…"
        }
        status.text = "Запускаю upstream USBMuxd через KernelSU…"
        Thread({
            try {
                val result = upstreamMuxdController.start()
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        Thread({ try { upstreamMuxdController.stop() } catch (_: Exception) { } }, "DroidTools-upstream-usbmuxd-late-cleanup").apply { isDaemon = true; start() }
                        return@runOnUiThread
                    }
                    upstreamMuxdStarting = false
                    upstreamMuxdActive = true
                    upstreamMuxdButton?.apply {
                        text = "Остановить upstream-тест"
                        isEnabled = true
                        alpha = 1f
                    }
                    status.text = "Upstream USBMuxd + iproxy: Lockdown QueryType успешно проверен."
                    deviceInfo.text = result.details
                }
            } catch (error: Exception) {
                try { upstreamMuxdController.stop() } catch (_: Exception) { }
                val message = "Ошибка запуска upstream USBMuxd: ${error.message ?: error.javaClass.simpleName}"
                runOnUiThread {
                    upstreamMuxdStarting = false
                    upstreamMuxdActive = false
                    upstreamMuxdButton?.apply {
                        text = "Проверить upstream Lockdown"
                        isEnabled = true
                        alpha = 1f
                    }
                    status.text = message
                    deviceInfo.text = message
                    resumeUsbPollingAfterMuxd()
                }
            }
        }, "DroidTools-upstream-usbmuxd-start").apply { isDaemon = true; start() }
    }

    private fun resumeUsbPollingAfterMuxd() {
        if (isFinishing || isDestroyed || upstreamMuxdActive || upstreamMuxdStarting) return
        usbPollingActive = true
        usbPollHandler.removeCallbacks(usbPollTask)
        scanUsb()
        usbPollHandler.postDelayed(usbPollTask, 1500L)
    }

    private fun scanUsb() {
        if (upstreamMuxdStarting || upstreamMuxdActive) return
        val devices = usbManager.deviceList.values.toList()
        val apple = devices.firstOrNull { it.vendorId == 0x05AC }
        if (apple == null) {
            secureSessionReady = false
            clearDevicePhotoTargets()
            currentAppleDevice = null
            infoAttemptedDeviceId = null
            lastProductType = null
            lastProductVersion = null
            setProbeEnabled(false)
            status.text = "Устройство Apple пока не обнаружено"
            deviceTitle.text = "Устройство Apple не подключено"
            deviceSubtitle.text = "Подключи iPhone или iPad для чтения характеристик"
            deviceSummary.text = "Модель: —\nВерсия iOS: —\nИмя устройства: —\nСерийный номер: —\nIMEI: —\nАккумулятор: не получен\nЦвет: не получен\nFMI / Activation Lock: не проверено"
                    renderDeviceFactsFromReport(deviceSummary.text.toString())
            deviceInfo.text = if (devices.isEmpty()) {
                "Android не видит USB-устройств. Проверь OTG/USB Host и кабель с передачей данных."
            } else {
                "Найдено USB-устройств: ${devices.size}\nУстройство Apple среди них не обнаружено."
            }
            return
        }
        val deviceChanged = currentAppleDevice?.deviceId != apple.deviceId
        if (deviceChanged) {
            secureSessionReady = false
            clearDevicePhotoTargets()
        }
        currentAppleDevice = apple
        if (apple.productId == 0x1227) {
            setProbeEnabled(false)
            status.text = "Устройство Apple в режиме DFU"
            deviceTitle.text = "Устройство Apple · DFU"
            deviceSubtitle.text = "Обнаружен USB DFU-интерфейс"
            deviceSummary.text = "Режим: DFU\nUSB VID: 05AC\nUSB PID: 1227\nДанные через Lockdown в этом режиме недоступны."
            renderDeviceFactsFromReport(deviceSummary.text.toString())
            deviceInfo.text = "DFU обнаружен. Для выхода из DFU используй принудительную перезагрузку кнопками устройства."
            return
        }
        if (apple.productId in setOf(0x1280, 0x1281, 0x1282, 0x1283)) {
            setProbeEnabled(false)
            status.text = "Устройство Apple в Recovery"
            deviceTitle.text = "Устройство Apple · Recovery"
            deviceSubtitle.text = "Обнаружен режим восстановления"
            deviceSummary.text = "Режим: Recovery\nUSB VID: 05AC\nUSB PID: " + apple.productId.toString(16).uppercase()
            renderDeviceFactsFromReport(deviceSummary.text.toString())
            deviceInfo.text = "Устройство находится в режиме восстановления. Для выхода используй перезагрузку устройства."
            return
        }
        if (usbManager.hasPermission(apple)) {
            setProbeEnabled(true)
            // scanUsb() runs every 1.5 seconds. Re-rendering USB descriptors on
            // every poll used to overwrite the live Lockdown technical journal.
            if (deviceChanged) showAppleDevice(apple, "Устройство Apple обнаружено")
            if (infoAttemptedDeviceId != apple.deviceId && !infoProbeInProgress) {
                infoAttemptedDeviceId = apple.deviceId
                showAppleDevice(apple, "Устройство Apple обнаружено · автоматически проверяю…")
                checkAppleMuxInterface()
            }
        } else {
            currentAppleDevice = null
            setProbeEnabled(false)
            status.text = "Устройство Apple обнаружено · ожидается разрешение"
            deviceTitle.text = "Устройство Apple обнаружено"
            deviceSubtitle.text = "Ожидается разрешение Android на USB-доступ"
            if (permissionRequestDeviceId != apple.deviceId) {
                permissionRequestDeviceId = apple.deviceId
                val intent = Intent(permissionAction).setPackage(packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                usbManager.requestPermission(apple, PendingIntent.getBroadcast(this, 0, intent, flags))
            }
            deviceInfo.text = basicDescription(apple)
        }
    }

    private fun checkAppleMuxInterface() {
        // Native libusb/KernelSU owns configuration selection and driver detach.
        readIphoneInfo()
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

    private fun runNativeUsbMuxProbe(
        device: UsbDevice,
        pairRecordXml: String? = null,
        tlsCredentialsPem: String? = null,
        action: String? = null,
        onOutputLine: ((String) -> Unit)? = null
    ): String {
        check(!upstreamMuxdStarting && !upstreamMuxdActive) { "Сначала останови экспериментальный USBMuxd." }
        require(action == null || action in setOf("prepare", "restart", "shutdown", "recovery", "mobilebackup2_probe")) {
            "Недопустимая команда управления устройством"
        }
        val match = Regex("/dev/bus/usb/(\\d+)/(\\d+)").find(device.deviceName)
            ?: throw IllegalStateException("Не удалось определить USB bus/device из ${device.deviceName}")
        val bus = match.groupValues[1].toIntOrNull()
            ?: throw IllegalStateException("Некорректный номер USB bus")
        val address = match.groupValues[2].toIntOrNull()
            ?: throw IllegalStateException("Некорректный номер USB device")

        val nativeDir = File(filesDir, "native/arm64-v8a")
        if (!nativeDir.exists() && !nativeDir.mkdirs()) {
            throw IllegalStateException("Не удалось создать каталог нативного транспорта")
        }
        val binary = File(nativeDir, "droidmux_probe")
        val library = File(nativeDir, "libusb1.0.so")
        assets.open("native/arm64-v8a/droidmux_probe").use { input ->
            binary.outputStream().use { output -> input.copyTo(output) }
        }
        assets.open("native/arm64-v8a/libusb1.0.so").use { input ->
            library.outputStream().use { output -> input.copyTo(output) }
        }

        val dir = nativeDir.absolutePath
        val binPath = binary.absolutePath
        val rootDir = "/data/local/tmp/droidtools"
        if (pairRecordXml != null && tlsCredentialsPem.isNullOrBlank()) {
            throw IllegalArgumentException("Для Lockdown Pair требуется временный TLS-набор PairRecord")
        }
        val pairRecordFile = if (pairRecordXml != null) {
            File(filesDir, "pair-record-request.xml").apply {
                writeText(pairRecordXml, Charsets.UTF_8)
                setReadable(false, false)
                setReadable(true, true)
            }
        } else null
        val tlsCredentialsFile = if (tlsCredentialsPem != null) {
            File(filesDir, "lockdown-tls-credentials.pem").apply {
                writeText(tlsCredentialsPem, Charsets.US_ASCII)
                setReadable(false, false)
                setReadable(true, true)
                setWritable(false, false)
                setWritable(true, true)
            }
        } else null
        val pairCopyCommand = pairRecordFile?.let {
            "cp '${it.absolutePath}' '$rootDir/pair-record-request.xml' && chmod 600 '$rootDir/pair-record-request.xml' && "
        } ?: ""
        val tlsCopyCommand = tlsCredentialsFile?.let {
            "cp '${it.absolutePath}' '$rootDir/lockdown-tls-credentials.pem' && chmod 600 '$rootDir/lockdown-tls-credentials.pem' && "
        } ?: ""
        val pairPathArgument = if (pairRecordFile != null) "$rootDir/pair-record-request.xml" else "-"
        val tlsPathArgument = if (tlsCredentialsFile != null) "$rootDir/lockdown-tls-credentials.pem" else "-"
        val pairArgument = if (action != null || tlsCredentialsFile != null) " '$pairPathArgument'"
            else if (pairRecordFile != null) " '$pairPathArgument'" else ""
        val tlsArgument = if (action != null) " '$tlsPathArgument'"
            else if (tlsCredentialsFile != null) " '$tlsPathArgument'" else ""
        val actionArgument = action?.let { " '$it'" } ?: ""
        val command = "mkdir -p '$rootDir' && " +
            "cp '$binPath' '$rootDir/droidmux_probe' && " +
            "cp '$dir/libusb1.0.so' '$rootDir/libusb1.0.so' && " +
            pairCopyCommand + tlsCopyCommand +
            "chmod 755 '$rootDir/droidmux_probe' && chmod 644 '$rootDir/libusb1.0.so' && " +
            "export LD_LIBRARY_PATH='$rootDir' && '$rootDir/droidmux_probe' $bus $address$pairArgument$tlsArgument$actionArgument; " +
            "probe_exit=\$?; rm -f '$rootDir/pair-record-request.xml' '$rootDir/lockdown-tls-credentials.pem'; exit \$probe_exit"
        val process = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } finally {
            // The helper has already received its own copy before it starts.
        }
        val outputTask = FutureTask<String> {
            val collected = StringBuilder()
            process.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (collected.isNotEmpty()) collected.append('\n')
                    collected.append(line)
                    try {
                        onOutputLine?.invoke(line)
                    } catch (_: Exception) {
                        // A UI observer must never interrupt native pipe draining.
                    }
                }
            }
            collected.toString().trim()
        }
        Thread(outputTask, "DroidTools-native-usbmux-output").apply {
            isDaemon = true
            start()
        }
        val timeoutSeconds = if (pairRecordFile != null || (action != null && action != "prepare")) 150L else 30L
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IllegalStateException(
                    if (pairRecordFile != null) "Сканирование iPhone и Pair/ValidatePair превысили лимит 150 секунд"
                    else "Ответ USBMux/Lockdown не получен за 30 секунд. Проверь кабель, разблокировку iPad и повтори подключение."
                )
            }
            val output = try {
                outputTask.get(2, TimeUnit.SECONDS)
            } catch (error: Exception) {
                "Не удалось прочитать вывод нативного транспорта: ${error.javaClass.simpleName}: ${error.message ?: "без подробностей"}"
            }
            return "NATIVE_PROBE_START bus=$bus address=$address action=${action ?: "info"}\n" +
                "NATIVE_PROBE_EXIT_CODE=${process.exitValue()}\n$output"
        } finally {
            // Retry root-side cleanup even when the probe times out or is interrupted.
            if (tlsCredentialsFile != null || pairRecordFile != null) {
                try {
                    val cleanup = ProcessBuilder(
                        "su", "-c",
                        "rm -f '$rootDir/pair-record-request.xml' '$rootDir/lockdown-tls-credentials.pem'"
                    ).redirectErrorStream(true).start()
                    if (!cleanup.waitFor(3, TimeUnit.SECONDS)) cleanup.destroyForcibly()
                } catch (_: Exception) {
                    // The main shell command also removes both temporary files on normal exit.
                }
            }
            pairRecordFile?.delete()
            tlsCredentialsFile?.delete()
        }
    }


    /**
     * Android may briefly keep the Apple USB interface busy immediately after
     * the user accepts the Trust prompt. Retry only failures that occur before
     * usbmux VERSION/SETUP completes; never retry a TLS/service failure after
     * the transport handshake has already succeeded.
     */
    private fun runNativeUsbMuxProbeWithRetry(
        device: UsbDevice,
        pairRecordXml: String? = null,
        tlsCredentialsPem: String? = null,
        action: String? = null,
        onOutputLine: ((String) -> Unit)? = null
    ): String {
        val combined = StringBuilder()
        val maxAttempts = 3
        for (attempt in 1..maxAttempts) {
            val stillConnected = usbManager.deviceList.values.any {
                it.vendorId == 0x05AC && it.deviceId == device.deviceId
            }
            if (!stillConnected || !usbManager.hasPermission(device)) {
                val message = "USBMUX_RETRY_STOP reason=DEVICE_DISCONNECTED_OR_PERMISSION_LOST attempt=$attempt"
                onOutputLine?.invoke(message)
                combined.append(message)
                break
            }

            val start = "USBMUX_RETRY_ATTEMPT attempt=$attempt/$maxAttempts"
            onOutputLine?.invoke(start)
            if (combined.isNotEmpty()) combined.append('\n')
            combined.append(start)
            val output = try {
                runNativeUsbMuxProbe(
                    device = device,
                    pairRecordXml = pairRecordXml,
                    tlsCredentialsPem = tlsCredentialsPem,
                    action = action,
                    onOutputLine = onOutputLine
                )
            } catch (error: Exception) {
                "NATIVE_PROBE_ATTEMPT_EXCEPTION " + error.javaClass.simpleName + ": " +
                    (error.message ?: "no details")
            }
            combined.append('\n').append(output)

            if (output.contains("USBMUX_HANDSHAKE_OK")) {
                val done = "USBMUX_RETRY_RESULT success=true attempt=$attempt"
                onOutputLine?.invoke(done)
                combined.append('\n').append(done)
                return combined.toString()
            }
            if (attempt < maxAttempts) {
                val retry = "USBMUX_RETRY_WAIT reason=HANDSHAKE_NOT_COMPLETED next_attempt=" + (attempt + 1)
                onOutputLine?.invoke(retry)
                combined.append('\n').append(retry)
                try {
                    Thread.sleep(450L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        val failed = "USBMUX_RETRY_RESULT success=false attempts=$maxAttempts"
        onOutputLine?.invoke(failed)
        combined.append('\n').append(failed)
        return combined.toString()
    }

    private fun confirmDeviceAction(title: String, message: String, action: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Продолжить") { _, _ -> performDeviceAction(action) }
            .show()
    }

    private fun showDfuInstructions() {
        AlertDialog.Builder(this)
            .setTitle("Вход в DFU")
            .setMessage(
                "DFU — аппаратный режим загрузчика. Из работающей iOS его нельзя включить обычной USB-командой: здесь показана последовательность физических нажатий. Подключи кабель к Samsung и оставь экран устройства чёрным.\n\n" +
                "iPhone SE 2020:\n" +
                "1. Быстро нажми и отпусти «Громкость +».\n" +
                "2. Быстро нажми и отпусти «Громкость −».\n" +
                "3. Удерживай боковую кнопку до чёрного экрана.\n" +
                "4. Не отпуская боковую, зажми «Громкость −» на 5 секунд.\n" +
                "5. Отпусти боковую кнопку, но продолжай держать «Громкость −» ещё около 10 секунд.\n\n" +
                "iPad 10-го поколения:\n" +
                "1. Быстро нажми и отпусти кнопку громкости, ближайшую к верхней кнопке.\n" +
                "2. Быстро нажми и отпусти кнопку громкости, расположенную дальше от верхней кнопки.\n" +
                "3. Удерживай верхнюю кнопку до чёрного экрана.\n" +
                "4. Не отпуская верхнюю, зажми «Громкость −» на 5 секунд.\n" +
                "5. Отпусти верхнюю кнопку, продолжая держать «Громкость −» ещё около 10 секунд.\n\n" +
                "Если появился логотип Apple — последовательность не сработала, повтори. В DFU экран остаётся чёрным. DroidTools распознает подключение по USB."
            )
            .setPositiveButton("Понятно", null)
            .show()
    }

    private fun showOperationProgress(title: String, message: String) {
        dismissOperationProgress()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(18))
        }
        content.addView(ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(
                if (darkTheme) Color.rgb(157, 181, 255) else Color.rgb(77, 104, 221)
            )
        }, LinearLayout.LayoutParams(dp(32), dp(32)))
        operationMessage = TextView(this).apply {
            text = message
            textSize = 14f
            setTextColor(if (darkTheme) Color.rgb(235, 239, 255) else Color.rgb(48, 56, 83))
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(16), 0, 0, 0)
        }
        content.addView(operationMessage, LinearLayout.LayoutParams(0, -2, 1f))
        operationDialog = AlertDialog.Builder(this).setTitle(title).setView(content)
            .setCancelable(false).create()
        operationDialog?.show()
    }

    private fun updateOperationProgress(message: String) {
        runOnUiThread { if (!isFinishing) operationMessage?.text = message }
    }

    private fun dismissOperationProgress() {
        operationDialog?.dismiss()
        operationDialog = null
        operationMessage = null
    }

    private fun performDeviceAction(action: String) {
        val device = currentAppleDevice
        if (device == null || !usbManager.hasPermission(device)) {
            status.text = "Сначала подключи устройство Apple и разреши USB-доступ"
            scanUsb()
            return
        }
        if (!secureSessionReady) {
            status.text = "Управление заблокировано: защищённый Lockdown/TLS-сеанс не подтверждён"
            deviceInfo.text = "Перезагрузка, выключение и переход в Recovery не запускаются, пока DroidTools не подтвердит сопряжение и TLS для текущего подключения. Сначала выполни «Обновить характеристики» и проверь технический журнал."
            return
        }
        if (device.productId == 0x1227 || device.productId in setOf(0x1280, 0x1281, 0x1282, 0x1283)) {
            status.text = "Устройство уже находится в специальном режиме"
            deviceInfo.text = "Текущий USB PID: 0x" + device.productId.toString(16).uppercase() +
                ". Для выхода используй физические кнопки устройства."
            return
        }

        val actionName = when (action) {
            "restart" -> "перезагрузку"
            "shutdown" -> "выключение"
            "recovery" -> "переход в Recovery"
            else -> "команду"
        }
        status.text = "Подготавливаю " + actionName + "…"
        deviceInfo.text = "Проверяю USBMux, читаю ключ устройства и проверяю сохранённое сопряжение."
        showOperationProgress("Управление устройством", "Проверяю USB-соединение и сохранённое сопряжение. Не отключай кабель.")
        setProbeEnabled(false)

        ioExecutor.execute {
            val result = try {
                val prepareOutput = runNativeUsbMuxProbe(device, action = "prepare")
                val devicePublicKey = Regex("(?m)^LOCKDOWN_DEVICE_PUBLIC_KEY_BASE64=([A-Za-z0-9+/=]+)$")
                    .find(prepareOutput)?.groupValues?.get(1)
                    ?: throw IllegalStateException("Устройство не передало DevicePublicKey. Команда не отправлена.\n" + prepareOutput)
                val prepared = PairRecordStore.prepare(this, devicePublicKey)
                updateOperationProgress(
                    if (prepared.reusedExistingRecord) {
                        "Использую сохранённое сопряжение. Повторно подтверждать доверие не нужно, если iPhone сам не покажет системный запрос."
                    } else {
                        "Создана новая пара. Разблокируй iPhone и подтверди доверие только если на его экране появится системное окно."
                    }
                )
                val actionOutput = runNativeUsbMuxProbe(
                    device,
                    prepared.pairRecordXml,
                    prepared.tlsCredentialsPem,
                    action
                )
                "Подготовка:\n" + prepareOutput + "\n\nКоманда:\n" + actionOutput
            } catch (e: Exception) {
                "DEVICE_ACTION_EXCEPTION " + e.javaClass.simpleName + ": " + (e.message ?: "нет подробностей")
            }
            runOnUiThread {
                dismissOperationProgress()
                if (!isFinishing && currentAppleDevice?.deviceId == device.deviceId) {
                    deviceInfo.text = result
                    when {
                        result.contains("DEVICE_ACTION_SUCCESS action=" + action) -> {
                            status.text = when (action) {
                                "restart" -> "iPhone принял команду перезагрузки"
                                "shutdown" -> "iPhone принял команду выключения"
                                "recovery" -> "iPhone принял команду перехода в Recovery"
                                else -> "Команда устройства выполнена"
                            }
                        }
                        result.contains("LOCKDOWN_PAIR_WAITING_FOR_USER") -> {
                            status.text = "Нужно подтвердить доверие на устройстве Apple"
                        }
                        result.contains("LOCKDOWN_AUTHENTICATION_FAILED_NO_PAIR_FALLBACK") -> {
                            status.text = "Не удалось открыть Lockdown-сессию"
                        }
                        result.contains("stage=lockdown_tls") ||
                            result.contains("LOCKDOWN_TLS_HANDSHAKE_FAILED") -> {
                            status.text = "Не удалось создать защищённый TLS-канал"
                        }
                        result.contains("stage=start_diagnostics_service") -> {
                            status.text = "iOS отклонила запуск службы управления"
                        }
                        result.contains("stage=service_tcp") ||
                            result.contains("stage=service_tls_exchange") ||
                            result.contains("stage=service_exchange") -> {
                            status.text = "Сбой связи со службой управления iOS"
                        }
                        result.contains("DEVICE_ACTION_EXCEPTION") -> {
                            status.text = "Ошибка запуска команды: смотри технический отчёт"
                        }
                        else -> status.text = "Команда не выполнена · причина указана в журнале"
                    }
                    setProbeEnabled(true)
                }
            }
        }
    }

    private fun readIphoneInfo() {
        val device = currentAppleDevice
        if (device == null || !usbManager.hasPermission(device)) {
            status.text = "Сначала подключи iPhone и разреши USB-доступ"
            scanUsb()
            return
        }
        if (infoProbeInProgress) {
            status.text = "Проверка USB/Lockdown уже выполняется…"
            return
        }
        infoProbeInProgress = true
        // Keep this connection wait non-modal: iOS may wait for the user to
        // accept the Trust prompt, and the old non-cancelable dialog blocked
        // every app touch while the worker was waiting. Progress stays inline.

        status.text = "Запускаю нативный USBMux через KernelSU…"
        deviceTitle.text = "Устройство Apple обнаружено"
        deviceSubtitle.text = "Получаю доступные характеристики через Lockdown…"
        deviceInfo.text = "Ожидаю ответ USBMux / Lockdown…"
        deviceSummary.text = "Устройство Apple обнаружено. Получаю доступные характеристики…\nЗащищённые сведения появятся после pairing и TLS."
        renderDeviceFactsFromReport(deviceSummary.text.toString())
        setProbeEnabled(false)

        secureSessionReady = false
        ioExecutor.execute {
            // Stage 1 is intentionally preparation-only: obtain this device's
            // public key without running the full unpaired information sweep.
            // The complete sweep is performed once, after the saved PairRecord
            // has opened an authenticated Lockdown session.
            val liveIdentityLines = StringBuilder()
            var result = try {
                runNativeUsbMuxProbeWithRetry(
                    device,
                    action = "prepare",
                    onOutputLine = { line ->
                        val displayLine = safeNativeProbeLine(line)
                        val snapshot = synchronized(liveIdentityLines) {
                            if (liveIdentityLines.isNotEmpty()) liveIdentityLines.append('\n')
                            liveIdentityLines.append(displayLine)
                            liveIdentityLines.toString()
                        }
                        runOnUiThread {
                            if (!isFinishing && currentAppleDevice?.deviceId == device.deviceId) {
                                deviceInfo.text = "Нативная диагностика выполняется · строки добавляются по мере поступления\n\n$snapshot"
                                if (line.startsWith("LOCKDOWN_GETVALUE key=ProductType value=") ||
                                    line.startsWith("LOCKDOWN_GETVALUE key=ProductVersion value=")) {
                                    renderDeviceSummary(snapshot)
                                    status.text = "Получены базовые сведения · продолжаю диагностику"
                                }
                            }
                        }
                    }
                )
            } catch (e: Exception) {
                e.javaClass.simpleName + ": " + (e.message ?: "нет подробностей")
            }

            // Keep the UDID only in memory for Apple Personal Team registration.
            // It is never appended to the technical journal by this signing bridge.
            lastDeviceUdid = Regex("(?m)^DROIDTOOLS_PRIVATE_UDID=([A-Za-z0-9-]{16,128})$")
                .find(result)?.groupValues?.get(1)
            result = redactPrivateProbeOutput(result)
            lastDeviceName = Regex("(?m)^LOCKDOWN_GETVALUE key=DeviceName value=(.+)$")
                .find(result)?.groupValues?.get(1)?.trim()?.take(80)
                ?.takeIf { it.isNotEmpty() }
                ?: lastProductType
                ?: "iPhone"

            // Render unpaired identity as soon as the first USBMux/Lockdown
            // pass returns. Keep the probe guard active: Pair/StartSession/TLS
            // still use the same USB transport and must not be overlapped by a
            // second manual refresh.
            runOnUiThread {
                if (!isFinishing && currentAppleDevice?.deviceId == device.deviceId) {
                    safeRenderDeviceSummary(result)
                    updateIpaSignButton()
                    val gotModel = result.contains("LOCKDOWN_GETVALUE key=ProductType value=")
                    val gotVersion = result.contains("LOCKDOWN_GETVALUE key=ProductVersion value=")
                    status.text = if (gotModel || gotVersion) {
                        "Базовые сведения получены · проверяю защищённую сессию"
                    } else {
                        "USBMux на связи · получаю базовые сведения"
                    }
                    deviceInfo.text =
                        "Первичный опрос завершён. Модель и версия отображаются независимо от pairing/TLS.\n\n$result"
                }
            }

            val devicePublicKey = Regex("(?m)^LOCKDOWN_DEVICE_PUBLIC_KEY_BASE64=([A-Za-z0-9+/=]+)$")
                .find(result)?.groupValues?.get(1)

            if (devicePublicKey != null && result.contains("LOCKDOWN_QUERYTYPE_REPLY")) {
                try {
                    updateOperationProgress("Проверяю сохранённое сопряжение. Подтверждать доверие нужно только в том случае, если iPhone сам покажет системное окно.")
                    val prepared = PairRecordStore.prepare(this, devicePublicKey)
                    updateOperationProgress(
                        if (prepared.reusedExistingRecord) {
                            "Найдено сохранённое сопряжение. Повторный запрос доверия не требуется, если iPhone сам его не покажет. Проверяю TLS…"
                        } else {
                            "Сохранённой пары нет: подготовлена новая. Подтверди доверие на iPhone только при появлении системного окна."
                        }
                    )
                    result += "\nPAIR_RECORD_PREPARED encrypted=AndroidKeystore record=" +
                        (if (prepared.reusedExistingRecord) "reused" else "created") +
                        " hostId=hidden systemBuid=hidden"

                    runOnUiThread {
                        if (!isFinishing && currentAppleDevice?.deviceId == device.deviceId) {
                            status.text = "Открываю защищённую Lockdown-сессию"
                            deviceInfo.text = "Базовые сведения уже сохранены на экране. Теперь проверяю PairRecord, StartSession и TLS.\n\n$result"
                        }
                    }

                    val pairingLiveLines = StringBuilder()
                    val pairingResultRaw = runNativeUsbMuxProbeWithRetry(
                        device,
                        prepared.pairRecordXml,
                        prepared.tlsCredentialsPem,
                        onOutputLine = { line ->
                            val displayLine = safeNativeProbeLine(line)
                            val snapshot = synchronized(pairingLiveLines) {
                                if (pairingLiveLines.isNotEmpty()) pairingLiveLines.append('\n')
                                pairingLiveLines.append(displayLine)
                                pairingLiveLines.toString()
                            }
                            runOnUiThread {
                                if (!isFinishing && currentAppleDevice?.deviceId == device.deviceId) {
                                    deviceInfo.text = "Проверка PairRecord / StartSession / TLS выполняется…\n\n$result\n\nPAIRING / TLS LIVE LOG\n$snapshot"
                                    when {
                                        line.startsWith("LOCKDOWN_TLS_HANDSHAKE_OK") ->
                                            status.text = "Защищённый TLS-канал установлен"
                                        line.startsWith("LOCKDOWN_TLS_HANDSHAKE_FAILED") ->
                                            status.text = "TLS не установлен · причина записана в журнал"
                                    }
                                }
                            }
                        }
                    )
                    val pairingResult = redactPrivateProbeOutput(pairingResultRaw)
                    secureSessionReady = pairingResult.contains("LOCKDOWN_TLS_HANDSHAKE_OK")
                    result += "\nPAIRING_ATTEMPT_BEGIN\n" + pairingResult + "\nPAIRING_ATTEMPT_END"

                    val targetProductType = Regex("(?m)^LOCKDOWN_GETVALUE key=ProductType value=([^\\s]+)$")
                        .find(result)?.groupValues?.get(1)
                    val targetProductVersion = Regex("(?m)^LOCKDOWN_GETVALUE key=ProductVersion value=([^\\s]+)$")
                        .find(result)?.groupValues?.get(1)

                    // This is a read-only service handshake, limited to the iPhone SE 2020
                    // on the user's known iOS 18.7.8 target. It explicitly excludes iPad 10.
                    if (targetProductType == "iPhone12,8" &&
                        targetProductVersion == "18.7.8" &&
                        pairingResult.contains("LOCKDOWN_TLS_HANDSHAKE_OK")
                    ) {
                        var proxy: NativeMobileBackup2Proxy? = null
                        try {
                            proxy = startNativeMobileBackup2Proxy(
                                device = device,
                                targetProductType = targetProductType,
                                targetProductVersion = targetProductVersion,
                                pairRecordXml = prepared.pairRecordXml,
                                tlsCredentialsPem = prepared.tlsCredentialsPem
                            )
                            val serviceLine = proxy.stderrLines.firstOrNull {
                                it.contains("MOBILEBACKUP2_PROXY_SERVICE_STARTED")
                            } ?: throw IllegalStateException(
                                "В журнале native proxy нет подтверждения StartService."
                            )
                            val servicePort = Regex("port=(\\d+)")
                                .find(serviceLine)?.groupValues?.get(1)?.toIntOrNull()
                                ?: throw IllegalStateException("Не удалось прочитать порт MobileBackup2.")
                            val service = LockdownServiceProtocol.ServiceDescriptor(
                                identifier = LockdownServiceProtocol.MOBILE_BACKUP2_SERVICE,
                                port = servicePort,
                                sslEnabled = true
                            )
                            val handshake = MobileBackup2ReadOnlyHandshakeProbe.probe(
                                channel = proxy.channel,
                                service = service,
                                serviceTlsEstablished = true
                            )
                            result += "\nMOBILEBACKUP2_READONLY_HANDSHAKE_OK " +
                                "protocol=${handshake.negotiatedProtocolVersion} " +
                                "service=${handshake.serviceIdentifier} restore_sent=false files_sent=0"
                        } catch (error: Exception) {
                            result += "\nMOBILEBACKUP2_READONLY_HANDSHAKE_FAILED " +
                                "${error.javaClass.simpleName}: ${error.message ?: "ошибка"}"
                        } finally {
                            try { proxy?.close() } catch (_: Exception) {}
                        }
                    } else {
                        result += "\nMOBILEBACKUP2_SERVICE_PROBE_SKIPPED reason=TARGET_OR_TLS_NOT_MATCHED"
                    }
                } catch (e: Exception) {
                    result += "\nPAIR_RECORD_OR_PAIR_FAILED ${e.javaClass.simpleName}: ${e.message ?: "no details"}"
                }
            } else {
                result += "\nPAIRING_SKIPPED_DEVICE_PUBLIC_KEY_UNAVAILABLE"
            }
            runOnUiThread {
                dismissOperationProgress()
                if (!isFinishing && currentAppleDevice?.deviceId == device.deviceId) {
                    safeRenderDeviceSummary(result)
                    if (result.contains("USBMUX_HANDSHAKE_OK")) {
                        if (result.contains("LOCKDOWN_QUERYTYPE_REPLY")) {
                            when {
                                result.contains("MOBILEBACKUP2_READONLY_HANDSHAKE_OK") -> {
                                    status.text = "MobileBackup2 · DeviceLink handshake подтверждён"
                                    deviceInfo.text = "Lockdown открыл MobileBackup2, service TLS и DeviceLink version exchange/Hello подтверждены. Команда Restore не отправлялась, файлы не передавались, перезагрузки не было.\n$result"
                                }
                                result.contains("MOBILEBACKUP2_READONLY_HANDSHAKE_FAILED") -> {
                                    status.text = "MobileBackup2 handshake пока не подтверждён"
                                    deviceInfo.text = "PairRecord/Lockdown доступны, но read-only DeviceLink handshake не завершился. iPhone не восстанавливался и не перезагружался.\n$result"
                                }
                                result.contains("MOBILEBACKUP2_PROBE_FAILED") -> {
                                    status.text = "Служба MobileBackup2 пока не прошла проверку"
                                    deviceInfo.text = "PairRecord и Lockdown проверены, но отдельная служба MobileBackup2 не подтвердила DeviceLink.\n$result"
                                }
                                result.contains("LOCKDOWN_TLS_HANDSHAKE_FAILED") -> {
                                    status.text = "Lockdown-сессия открыта, но TLS не установлен"
                                    deviceInfo.text = "Базовая информация сохранена. Устройство приняло StartSession, но защищённое рукопожатие завершилось ошибкой. Подробный код TLS находится ниже в журнале.\n$result"
                                }
                                result.contains("LOCKDOWN_START_SESSION_REJECTED") ||
                                    result.contains("LOCKDOWN_AUTHENTICATION_FAILED_NO_PAIR_FALLBACK") -> {
                                    status.text = "iOS отклонила Lockdown-сессию"
                                    deviceInfo.text = "Базовые сведения сохранены. Устройство отклонило StartSession; повторно запрашивать доверие без анализа причины не будем.\n$result"
                                }
                                result.contains("LOCKDOWN_PAIRING_TRUSTED") ||
                                    result.contains("LOCKDOWN_PAIRING_ALREADY_VALID") -> {
                                    status.text = if (result.contains("LOCKDOWN_TLS_HANDSHAKE_OK")) {
                                        "Сопряжение и защищённый TLS-канал установлены"
                                    } else {
                                        "Сопряжение и Lockdown-сессия подтверждены"
                                    }
                                    deviceInfo.text = if (result.contains("LOCKDOWN_TLS_HANDSHAKE_OK")) {
                                        "StartSession и TLS-рукопожатие завершились успешно. Запрошены расширенные сведения внутри защищённого канала.\n$result"
                                    } else {
                                        "Lockdown-сессия открыта. Защищённые поля зависят от ответа iOS и доступных сервисов.\n$result"
                                    }
                                }
                                result.contains("LOCKDOWN_PAIR_WAIT_TIMEOUT") -> {
                                    status.text = "iPad не подтвердил запрос доверия за 90 секунд"
                                    deviceInfo.text = "Запрос Pair был отправлен, но iPad продолжал ожидать решения или окно доверия не было подтверждено. Разблокируй iPad, проверь появление системного окна «Доверять этому компьютеру» и повтори проверку.\n$result"
                                }
                                result.contains("LOCKDOWN_PAIR_USER_DENIED") -> {
                                    status.text = "На устройстве Apple отклонено доверие"
                                    deviceInfo.text = "iPad сообщил UserDeniedPairing. Подключи устройство снова и при запросе выбери «Доверять».\n$result"
                                }
                                result.contains("LOCKDOWN_PAIR_PASSWORD_PROTECTED") -> {
                                    status.text = "iPad требует ввода код-пароля"
                                    deviceInfo.text = "Разблокируй iPad код-паролем, оставь его разблокированным и повтори подключение.\n$result"
                                }
                                result.contains("LOCKDOWN_PAIR_REJECTED") ||
                                    result.contains("LOCKDOWN_VALIDATEPAIR_FAILED") -> {
                                    status.text = "Устройство Apple отклонило Pair/ValidatePair"
                                    deviceInfo.text = "Lockdown вернул отказ при сопряжении. Точная ошибка находится в техническом отчёте; по ней можно отличить неверный PairRecord, ограничения устройства и прочие причины.\n$result"
                                }
                                result.contains("LOCKDOWN_PAIR_WAITING_FOR_USER") -> {
                                    status.text = "Ожидание решения на устройстве Apple"
                                    deviceInfo.text = "iPad показал запрос доверия, но ещё не подтвердил его. Подтверди «Доверять этому компьютеру» на iPad.\n$result"
                                }
                                result.contains("LOCKDOWN_PAIR_REQUEST_SENT") -> {
                                    status.text = "Запрос Pair отправлен · проверяю ответ устройства Apple"
                                    deviceInfo.text = "Запрос сопряжения отправлен. Если устройство показывает окно доверия, подтверди его. Результат Pair/ValidatePair будет в журнале.\n$result"
                                }
                                else -> {
                                    status.text = "Lockdown отвечает · устройство Apple на связи"
                                    deviceInfo.text = "USBMux и TCP Lockdown работают. PairRecord подготовлен; проверка Pair/ValidatePair выполнена неуспешно или не завершена. TLS и защищённые сведения — следующий этап.\n$result"
                                }
                            }
                        } else if (result.contains("LOCKDOWN_TCP_CONNECTED")) {
                            status.text = "USB и TCP Lockdown доступны"
                            deviceInfo.text = "Нативный USBMux и TCP-подключение к службе Lockdown подтверждены, но ответ QueryType пока не получен.\n$result\n\nСледующий этап — проверить обмен plist и причину задержки."
                        } else {
                            status.text = "USBMux отвечает · проверка Lockdown"
                            deviceInfo.text = "USBMux handshake прошёл успешно.\n$result\n\nTCP-подключение к Lockdown пока не подтверждено. На следующем этапе проверим ответ службы и причину отказа."
                        }
                    } else if (result.contains("LIBUSB_ERROR_BUSY") && result.contains("libusb_set_configuration")) {
                        status.text = "USB-конфигурация занята системой Android"
                        deviceInfo.text = "DroidTools остановился до обмена USBMux и Lockdown: Android удерживает один из USB-интерфейсов и не разрешает переключить конфигурацию iPhone. Запрос Pair не отправлялся, поэтому окно доверия сейчас не вызывается. В журнале ниже показаны попытки отсоединить драйверы и повторить переключение.\n\n$result"
                    } else {
                        status.text = "Не удалось согласовать usbmux"
                        deviceInfo.text = "Нативная проверка libusb/KernelSU не завершилась успешно.\n\n$result\n\nПроверь, что KernelSU выдал DroidTools постоянное Root-разрешение. iPhone должен оставаться разблокированным."
                    }
                    // Release only after the full identity + pairing + TLS
                    // pipeline has completed, not after the preliminary read.
                    infoProbeInProgress = false
                    setProbeEnabled(true)
                } else {
                    infoProbeInProgress = false
                }
            }
        }
    }



    private fun renderDeviceFactsFromReport(report: String) {
        if (!::deviceFactsContainer.isInitialized) return
        val dashboard = DeviceInfoDashboard.parse(report)
        deviceFactsContainer.removeAllViews()

        if (dashboard.fieldCount == 0) {
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(24), dp(18), dp(24))
                background = glassSurface(22, if (darkTheme) Color.rgb(52, 65, 104) else Color.rgb(238, 242, 255))
            }
            empty.addView(TextView(this).apply {
                text = "◉"
                textSize = 28f
                gravity = Gravity.CENTER
                setTextColor(if (darkTheme) Color.rgb(174, 193, 255) else Color.rgb(91, 112, 204))
            })
            empty.addView(TextView(this).apply {
                text = "Данные iPhone появятся здесь"
                textSize = 15f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(if (darkTheme) Color.rgb(239, 242, 255) else Color.rgb(39, 49, 78))
                setPadding(0, dp(7), 0, dp(4))
            })
            empty.addView(TextView(this).apply {
                text = "Разблокируй устройство и подтверди «Доверять этому компьютеру». Недоступные поля не будут заполнены догадками."
                textSize = 12f
                gravity = Gravity.CENTER
                setLineSpacing(dp(3).toFloat(), 1f)
                setTextColor(if (darkTheme) Color.rgb(172, 183, 213) else Color.rgb(104, 113, 143))
            })
            deviceFactsContainer.addView(empty, matchWrap())
            return
        }

        val allEntries = dashboard.sections.flatMap { it.entries }.associateBy { it.label }
        val quickFacts = listOfNotNull(
            allEntries["iOS"]?.let { DeviceInfoDashboard.Entry("Версия iOS", it.value) },
            allEntries["Заряд"]?.let { DeviceInfoDashboard.Entry("Заряд батареи", it.value) },
            allEntries["Состояние / максимальная ёмкость АКБ"]?.let { DeviceInfoDashboard.Entry("Состояние батареи", it.value) },
            allEntries["Доступно данных"]?.let { DeviceInfoDashboard.Entry("Свободное место", it.value) }
        )
        if (quickFacts.isNotEmpty()) {
            quickFacts.chunked(2).forEachIndexed { rowIndex, rowItems ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                rowItems.forEachIndexed { itemIndex, entry ->
                    val tint = if ((rowIndex * 2 + itemIndex) % 2 == 0) {
                        Color.rgb(70, 111, 226)
                    } else {
                        Color.rgb(134, 91, 210)
                    }
                    val cell = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(14), dp(13), dp(14), dp(13))
                        background = glassSurface(18, tint)
                        elevation = dp(2).toFloat()
                        addView(TextView(this@MainActivity).apply {
                            text = entry.label.uppercase()
                            textSize = 9f
                            letterSpacing = 0.08f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(if (darkTheme) Color.rgb(190, 204, 245) else Color.rgb(84, 99, 145))
                        })
                        addView(TextView(this@MainActivity).apply {
                            text = entry.value
                            textSize = 17f
                            maxLines = 2
                            typeface = Typeface.create("sans-serif", Typeface.BOLD)
                            setTextColor(if (darkTheme) Color.WHITE else Color.rgb(35, 44, 76))
                            setPadding(0, dp(5), 0, 0)
                        })
                    }
                    row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (itemIndex == 0) marginEnd = dp(5) else marginStart = dp(5)
                    })
                }
                if (rowItems.size == 1) {
                    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                }
                deviceFactsContainer.addView(row, matchWrap().apply {
                    bottomMargin = dp(8)
                })
            }
        }

        val countLabel = TextView(this).apply {
            text = "ПОЛУЧЕНО ПОЛЕЙ: ${dashboard.fieldCount}  ·  ПОКАЗАНО ПО ГРУППАМ"
            textSize = 9f
            letterSpacing = 0.08f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (darkTheme) Color.rgb(145, 159, 201) else Color.rgb(119, 130, 162))
            setPadding(dp(3), dp(5), dp(3), dp(10))
        }
        deviceFactsContainer.addView(countLabel)

        val sectionTints = listOf(
            Color.rgb(76, 110, 211), Color.rgb(125, 91, 203),
            Color.rgb(50, 145, 163), Color.rgb(65, 151, 119),
            Color.rgb(197, 130, 65), Color.rgb(89, 122, 176)
        )
        dashboard.sections.forEachIndexed { sectionIndex, section ->
            val accent = sectionTints[sectionIndex % sectionTints.size]
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(15), dp(15), dp(15), dp(15))
                background = glassSurface(23, accent)
                elevation = dp(3).toFloat()
            }
            val heading = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            heading.addView(TextView(this).apply {
                text = (sectionIndex + 1).toString().padStart(2, '0')
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = rounded(accent, 12)
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(34))
            })
            val titleBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(11), 0, 0, 0)
                addView(TextView(this@MainActivity).apply {
                    text = section.title
                    textSize = 16f
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                    setTextColor(if (darkTheme) Color.rgb(244, 246, 255) else Color.rgb(35, 43, 69))
                })
                addView(TextView(this@MainActivity).apply {
                    text = "${section.entries.size} параметров"
                    textSize = 10f
                    setTextColor(if (darkTheme) Color.rgb(167, 180, 214) else Color.rgb(113, 124, 153))
                    setPadding(0, dp(2), 0, 0)
                })
            }
            heading.addView(titleBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(heading)
            card.addView(View(this).apply {
                setBackgroundColor(if (darkTheme) Color.argb(75, 186, 198, 232) else Color.argb(110, 125, 145, 194))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(13)
                bottomMargin = dp(12)
            })

            section.entries.chunked(2).forEach { rowItems ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                rowItems.forEachIndexed { itemIndex, entry ->
                    val cell = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(11), dp(10), dp(11), dp(10))
                        background = rounded(
                            if (darkTheme) Color.argb(105, 20, 28, 54) else Color.argb(145, 255, 255, 255),
                            15
                        )
                        addView(TextView(this@MainActivity).apply {
                            text = entry.label
                            textSize = 10f
                            maxLines = 2
                            setTextColor(if (darkTheme) Color.rgb(156, 169, 202) else Color.rgb(111, 121, 148))
                        })
                        addView(TextView(this@MainActivity).apply {
                            text = entry.value
                            textSize = 13f
                            maxLines = 3
                            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                            setTextColor(if (darkTheme) Color.rgb(241, 244, 255) else Color.rgb(40, 48, 73))
                            setPadding(0, dp(4), 0, 0)
                        })
                    }
                    val params = LinearLayout.LayoutParams(
                        if (rowItems.size == 1) ViewGroup.LayoutParams.MATCH_PARENT else 0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        if (rowItems.size == 1) 0f else 1f
                    ).apply {
                        if (itemIndex == 0) marginEnd = if (rowItems.size == 1) 0 else dp(5)
                        else marginStart = dp(5)
                    }
                    row.addView(cell, params)
                }
                card.addView(row, matchWrap().apply { bottomMargin = dp(7) })
            }
            deviceFactsContainer.addView(card, matchWrap().apply {
                bottomMargin = dp(11)
            })
        }

        deviceFactsContainer.addView(TextView(this).apply {
            text = "Показываются только значения, которые действительно вернула iOS. IMEI, цвет, состояние Find My и сведения об аккумуляторе могут быть скрыты самой системой или не поддерживаться текущей Lockdown-сессией."
            textSize = 11f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(if (darkTheme) Color.rgb(145, 157, 189) else Color.rgb(119, 128, 153))
            setPadding(dp(3), dp(2), dp(3), dp(4))
        }, matchWrap())
    }


    private fun safeRenderDeviceSummary(result: String) {
        try {
            renderDeviceSummary(result)
        } catch (error: Exception) {
            deviceTitle.text = "Устройство Apple обнаружено"
            deviceSummary.text = "Не удалось обработать ответ iPhone. USB-соединение не закрыто.\nПричина: ${error.javaClass.simpleName}: ${error.message ?: "без подробностей"}"
            renderDeviceFactsFromReport(deviceSummary.text.toString())
            deviceInfo.text = "Ошибка обработки ответа Lockdown. Полный ответ оставлен в журнале ниже.\n\n$result"
            status.text = "Ошибка чтения характеристик · смотри журнал"
        }
    }

    private fun renderDeviceSummary(result: String) {
        val normalized = result
            .replace("\\r\n", "\n")
            .replace("\n", "\n")
            .replace('\r', '\n')

        fun value(key: String, domain: String? = null): String? {
            val prefix = if (domain == null) "LOCKDOWN_GETVALUE"
                else "LOCKDOWN_GETVALUE_DOMAIN domain=" + Regex.escape(domain)
            val pattern = "(?m)^" + prefix + " key=" + Regex.escape(key) +
                " (?:type=[^ ]+ )?value=([^\\r\n]*)$"
            val found = Regex(pattern).findAll(normalized).lastOrNull()?.groupValues?.get(1)
                ?.trim()?.takeIf { it.isNotEmpty() }
            if (found != null) return found

            // Never borrow a value from a different Lockdown domain. For example,
            // CurrentCapacity in the default domain must not be mistaken for the
            // battery service's value, and disk usage must stay domain-scoped.
            if (domain != null) return null

            // Some iOS builds include the full default QueryType dictionary but omit
            // individual GetValue lines. Use that plist only for unscoped values.
            val plist = Regex("(?m)^LOCKDOWN_PLIST=(.*)$").find(normalized)?.groupValues?.get(1)
                ?: return null
            val plistPattern = "<key>" + Regex.escape(key) +
                "</key>\\s*(?:<string>([^<]*)</string>|<integer>([^<]*)</integer>|<(true|false)\\s*/>)"
            val match = Regex(plistPattern, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(plist) ?: return null
            return match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
        }

        fun shown(key: String, fallback: String = "Не получено"): String =
            value(key) ?: fallback

        fun colour(raw: String?, side: String): String {
            val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return "Не получен"
            val lower = text.lowercase()
            val named = mapOf(
                "black" to "Чёрный", "white" to "Белый", "red" to "Красный",
                "silver" to "Серебристый", "gold" to "Золотой",
                "space gray" to "Серый космос", "space grey" to "Серый космос",
                "midnight" to "Полночный", "starlight" to "Сияющая звезда",
                "purple" to "Фиолетовый", "blue" to "Синий", "green" to "Зелёный",
                "pink" to "Розовый", "yellow" to "Жёлтый", "coral" to "Коралловый"
            )
            if (named.containsKey(lower)) return named.getValue(lower)
            if (Regex("^#?[0-9a-fA-F]{6}$").matches(text)) {
                return "HEX #" + text.removePrefix("#").uppercase()
            }
            if (text.toLongOrNull() != null) {
                return "код Apple $text — $side (внутреннее значение, не название цвета)"
            }
            return text
        }

        fun rgbColour(raw: String?): String? {
            val numeric = raw?.trim()?.toLongOrNull() ?: return null
            if (numeric !in 0L..0xFFFFFFL) return null
            return "#%06X".format(numeric)
        }

        fun byteSize(raw: String?): String {
            val bytes = raw?.trim()?.toLongOrNull() ?: return raw ?: "Не получено"
            if (bytes < 0L) return raw ?: "Не получено"
            val units = arrayOf("Б", "КБ", "МБ", "ГБ", "ТБ")
            var amount = bytes.toDouble()
            var unit = 0
            while (amount >= 1024.0 && unit < units.lastIndex) {
                amount /= 1024.0
                unit++
            }
            return if (unit == 0) bytes.toString() + " " + units[unit]
                else String.format(java.util.Locale.US, "%.1f %s", amount, units[unit])
        }

        val productType = value("ProductType")
        updateDevicePhotoTargets(productType)
        val hardwareModel = value("HardwareModel") ?: value("ModelNumber")
        lastProductType = productType
        lastProductVersion = value("ProductVersion")
        val model = when (productType?.substringBefore('-')) {
            "iPad13,18" -> "iPad (10-го поколения, Wi-Fi)"
            "iPad13,19" -> "iPad (10-го поколения, Wi-Fi + Cellular)"
            "iPhone12,8" -> "iPhone SE (2-го поколения)"
            "iPhone14,6" -> "iPhone SE (3-го поколения)"
            else -> AppleModelDatabase.marketingName(productType)
                ?: productType
                ?: hardwareModel?.let { "Аппаратная модель $it" }
                ?: "Модель не получена"
        }
        val appleModelNumber = AppleModelDatabase.regulatoryModelNumbers(productType)

        val name = shown("DeviceName")
        val version = shown("ProductVersion")
        val build = shown("BuildVersion")
        val osName = if (productType?.startsWith("iPad") == true) "iPadOS" else "iOS"
        val serial = shown("SerialNumber", "Недоступен в текущей сессии")
        val imei = shown("InternationalMobileEquipmentIdentity")
        val imei2 = shown("InternationalMobileEquipmentIdentity2")
        val imei3 = shown("InternationalMobileEquipmentIdentity3")
        val battery = value("BatteryCurrentCapacity")
            ?: value("BatteryPercent")
            ?: value("CurrentCapacity", "com.apple.mobile.battery")
        val batteryVoltage = value("BatteryVoltage")
        val batteryTemperature = value("BatteryTemperature")
        val batterySerial = value("BatterySerialNumber")
        val batteryManufactureDate = value("BatteryManufactureDate")
        val charging = value("BatteryIsCharging")
            ?: value("IsCharging", "com.apple.mobile.battery")
        val batteryHealth = value("BatteryHealth")
            ?: value("MaximumCapacityPercent")
            ?: value("BatteryHealth", "com.apple.mobile.battery")
            ?: value("MaximumCapacityPercent", "com.apple.mobile.battery")
        val batteryCycles = value("CycleCount")
            ?: value("BatteryCycleCount")
            ?: value("CycleCount", "com.apple.mobile.battery")
        val batteryDesignCapacity = value("DesignCapacity")
            ?: value("NominalChargeCapacity")
            ?: value("DesignCapacity", "com.apple.mobile.battery")
        val batteryMaximumCapacity = value("MaximumCapacity")
            ?: value("AppleRawMaxCapacity")
            ?: value("MaximumCapacity", "com.apple.mobile.battery")
        val frontColour = colour(value("DeviceColor"), "передняя сторона")
        val enclosureColour = colour(value("DeviceEnclosureColor"), "корпус")
        val enclosureRgb = rgbColour(value("DeviceEnclosureRGBColor"))
        val frontRgb = rgbColour(value("DeviceRGBColor"))
        fun yesNo(raw: String?, unknown: String = "Не получено"): String =
            when (raw?.trim()?.lowercase()) {
                "true", "1", "yes" -> "Да"
                "false", "0", "no" -> "Нет"
                else -> raw?.takeIf { it.isNotBlank() } ?: unknown
            }
        val fmiRaw = value("FMMEnabled")
        val fmi = when (fmiRaw?.trim()?.lowercase()) {
            "true", "1", "yes" -> "Включено"
            "false", "0", "no" -> "Выключено"
            else -> "Не проверено — iOS не предоставила достоверное значение"
        }
        val activationRaw = value("ActivationState")
        val activation = when (activationRaw?.lowercase()) {
            "activated" -> "Активировано"
            "unactivated" -> "Не активировано"
            else -> activationRaw ?: "Не предоставлено Lockdown"
        }
        val chargingLabel = yesNo(charging)
        val passwordProtected = yesNo(value("PasswordProtected"))
        val totalStorage = value("TotalDataCapacity", "com.apple.disk_usage")
            ?: value("TotalDiskCapacity")
            ?: value("DeviceCapacity")
        val freeStorage = value("TotalDataAvailable", "com.apple.disk_usage")
            ?: value("TotalDiskAvailable")
            ?: value("AvailableCapacity")
        val carrierBundleVersion = value("CarrierBundleVersion")
        val carrierBundleIdentifier = value("CarrierBundleIdentifier")
        val simStatus = value("SIMStatus")
        val simTrayStatus = value("SIMTrayStatus")

        heroDeviceLabel.text = when {
            productType?.startsWith("iPad") == true -> "iPad"
            productType?.startsWith("iPhone") == true -> "iPhone"
            productType?.startsWith("iPod") == true -> "iPod touch"
            else -> "Apple device"
        }
        deviceTitle.text = model
        deviceSubtitle.text = listOfNotNull(
            name.takeIf { it != "Не получено" },
            version.takeIf { it != "Не получено" }?.let { "$osName $it" },
            build.takeIf { it != "Не получено" }?.let { "сборка $it" }
        ).joinToString(" · ").ifBlank { "Устройство Apple обнаружено · часть сведений ограничена" }

        deviceSummary.text = buildString {
            append("Модель: ").append(model)
            if (productType != null) append(" (").append(productType).append(')')
            append("\nИмя устройства: ").append(name)
            append("\n").append(osName).append(": ").append(version)
            append("\nСборка ").append(osName).append(": ").append(build)
            append("\nКласс устройства: ").append(shown("DeviceClass"))
            append("\nАппаратная модель: ").append(shown("HardwareModel"))
            append("\nАппаратная платформа: ").append(shown("HardwarePlatform"))
            append("\nНомер модели корпуса (Axxxx): ").append(appleModelNumber ?: "Не определён по ProductType")
            append("\nАртикул / номер из Lockdown (ModelNumber): ").append(shown("ModelNumber"))
            append("\nВнутренний идентификатор Apple: ").append(productType ?: "Не получен")
            append("\nРегиональная версия: ").append(shown("RegionInfo"))
            append("\nАрхитектура CPU: ").append(shown("CPUArchitecture"))
            append("\nBoard ID: ").append(shown("BoardId"))
            append("\nChip ID: ").append(shown("ChipID"))
            append("\nUnique Chip ID: ").append(shown("UniqueChipID"))
            append("\nСерийный номер: ").append(serial)
            append("\nIMEI: ").append(imei)
            if (imei2 != "Не получено") append("\nIMEI 2: ").append(imei2)
            if (imei3 != "Не получено") append("\nIMEI 3: ").append(imei3)
            append("\nMEID: ").append(shown("MobileEquipmentIdentifier"))
            append("\nUDID: ").append(shown("UniqueDeviceID"))
            append("\n\nЦВЕТ И КОРПУС")
            append("\nПередняя сторона (DeviceColor): ").append(frontColour)
            append("\nКорпус (DeviceEnclosureColor): ").append(enclosureColour)
            append("\nRGB-код устройства (DeviceRGBColor): ").append(frontRgb ?: shown("DeviceRGBColor"))
            append("\nRGB корпуса: ").append(enclosureRgb ?: shown("DeviceEnclosureRGBColor"))
            append("\nЦвет задней панели (DeviceBackingColor): ").append(shown("DeviceBackingColor"))
            append("\nЦвет стекла (DeviceCoverGlassColor): ").append(shown("DeviceCoverGlassColor"))
            append("\nЦвет корпуса (DeviceHousingColor): ").append(shown("DeviceHousingColor"))
            append("\nМатериал корпуса: ").append(shown("DeviceEnclosureMaterial"))
            append("\nМатериал заднего стекла: ").append(shown("DeviceBackGlassMaterial"))
            append("\nМатериал переднего стекла: ").append(shown("DeviceCoverGlassMaterial"))
            append("\nНеобработанный цвет корпуса: ").append(shown("DeviceHousingColorUncooked"))
            append("\nПолитика цветового профиля: ").append(shown("DeviceColorMapPolicy"))
            append("\n\nАККУМУЛЯТОР")
            append("\nЗаряд: ").append(battery?.let { "$it%" } ?: "Не предоставлен")
            append("\nЗаряжается: ").append(chargingLabel)
            append("\nСостояние / максимальная ёмкость АКБ: ").append(batteryHealth ?: "Не предоставлено")
            append("\nКоличество циклов: ").append(batteryCycles ?: "Не предоставлено")
            append("\nРасчётная ёмкость: ").append(batteryDesignCapacity ?: "Не предоставлено")
            append("\nМаксимальная ёмкость (сырое значение): ").append(batteryMaximumCapacity ?: "Не предоставлено")
            if (batteryVoltage != null) append("\nНапряжение аккумулятора: ").append(batteryVoltage)
            if (batteryTemperature != null) append("\nТемпература аккумулятора: ").append(batteryTemperature)
            if (batterySerial != null) append("\nСерийный номер аккумулятора: ").append(batterySerial)
            if (batteryManufactureDate != null) append("\nДата изготовления аккумулятора: ").append(batteryManufactureDate)
            append("\n\nСЕТЬ И МОДЕМ")
            append("\nВерсия модема: ").append(shown("BasebandVersion"))
            append("\nСерийный номер модема: ").append(shown("BasebandSerialNumber"))
            append("\nWi‑Fi MAC: ").append(shown("WiFiAddress"))
            append("\nBluetooth MAC: ").append(shown("BluetoothAddress"))
            append("\nEthernet MAC: ").append(shown("EthernetAddress"))
            append("\nПоддержка сотовой связи: ").append(shown("TelephonyCapability"))
            if (carrierBundleVersion != null) append("\nВерсия настроек оператора: ").append(carrierBundleVersion)
            if (carrierBundleIdentifier != null) append("\nПакет оператора: ").append(carrierBundleIdentifier)
            if (simStatus != null) append("\nСостояние SIM: ").append(simStatus)
            if (simTrayStatus != null) append("\nСостояние лотка SIM: ").append(simTrayStatus)
            append("\n\nПАМЯТЬ")
            append("\nОбщий объём данных: ").append(totalStorage?.let { byteSize(it) } ?: "Не получено")
            append("\nДоступно данных: ").append(freeStorage?.let { byteSize(it) } ?: "Не получено")
            append("\n\nАКТИВАЦИЯ И БЕЗОПАСНОСТЬ")
            append("\nАктивация: ").append(activation)
            append("\nFMI / Activation Lock: ").append(fmi)
            append("\nЗащита паролем: ").append(passwordProtected)
            append("\n\nСОСТОЯНИЕ ДОСТУПА")
            val pairingState = when {
                normalized.contains("LOCKDOWN_PAIRING_TRUSTED") -> "Сопряжение подтверждено"
                normalized.contains("LOCKDOWN_PAIRING_ALREADY_VALID") -> "Сопряжение уже было подтверждено"
                normalized.contains("LOCKDOWN_PAIR_WAIT_TIMEOUT") -> "Ожидание подтверждения истекло"
                normalized.contains("LOCKDOWN_PAIR_WAITING_FOR_USER") -> "Ожидание решения на устройстве Apple"
                normalized.contains("LOCKDOWN_PAIR_USER_DENIED") -> "Пользователь отклонил запрос"
                normalized.contains("LOCKDOWN_PAIR_PASSWORD_PROTECTED") -> "Требуется код-пароль устройства"
                normalized.contains("LOCKDOWN_PAIR_REJECTED") ||
                    normalized.contains("LOCKDOWN_VALIDATEPAIR_FAILED") -> "iOS отклонила запрос сопряжения"
                else -> "Не подтверждено"
            }
            val sessionState = when {
                normalized.contains("LOCKDOWN_START_SESSION_OK") ->
                    if (normalized.contains("LOCKDOWN_START_SESSION_REJECTED")) "Сессия создана после проверки PairRecord" else "Сессия создана"
                normalized.contains("LOCKDOWN_START_SESSION_REJECTED") -> "iOS отклонила StartSession"
                normalized.contains("LOCKDOWN_START_SESSION_FAILED") -> "StartSession не завершён"
                else -> "Не получен ответ"
            }
            val tlsState = when {
                normalized.contains("LOCKDOWN_TLS_HANDSHAKE_OK") -> "TLS установлен · защищённый обмен подтверждён"
                normalized.contains("LOCKDOWN_TLS_HANDSHAKE_FAILED") -> "TLS не установлен · смотри техническую причину"
                normalized.contains("LOCKDOWN_START_SESSION_TLS_REQUIRED") -> "Требуется TLS — защищённый обмен пока не завершён"
                normalized.contains("LOCKDOWN_START_SESSION_PLAINTEXT_ALLOWED") -> "TLS не требуется для этой сессии"
                else -> "Не определено"
            }
            append("\nСопряжение: ").append(pairingState)
            append("\nLockdown-сессия: ").append(sessionState)
            append("\nЗащищённый канал: ").append(tlsState)
            val probeResult = Regex("LOCKDOWN_KNOWN_VALUE_PROBE_RESULT success=(\\d+) total=(\\d+)")
                .findAll(normalized).lastOrNull()
            val tlsProbeResult = Regex("LOCKDOWN_TLS_PROBE_COMPLETE success=(\\d+) total=(\\d+)")
                .findAll(normalized).lastOrNull()
            append("\nДополнительные индивидуальные запросы: ")
                .append(
                    probeResult?.let { "${it.groupValues[1]} из ${it.groupValues[2]} получено" }
                        ?: tlsProbeResult?.let { "${it.groupValues[1]} из ${it.groupValues[2]} получено через TLS" }
                        ?: "не выполнялись"
                )
            append("\n\n«Не получено» означает, что iOS не вернула поле в текущем сеансе; это не доказывает отсутствие функции или блокировки.")
        }
        renderDeviceFactsFromReport(deviceSummary.text.toString())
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
        append("\n\nDroidTools ${BuildConfig.VERSION_NAME} · iOS-inspired interface.")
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
        usbPollingActive = false
        usbPollHandler.removeCallbacks(usbPollTask)
        if (upstreamMuxdActive || upstreamMuxdStarting) {
            Thread({
                try { upstreamMuxdController.stop() } catch (_: Exception) { }
            }, "DroidTools-upstream-usbmuxd-cleanup").apply { isDaemon = true; start() }
        }
        appleSigningBridge?.close()
        appleSigningBridge = null
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) { }
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
