package com.droidtools.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local process bridge to the ARM64 Apple signing engine.
 *
 * Commands and responses travel over the process pipes only. The Apple ID password
 * is sent once for the current login attempt and is never written to Android storage.
 */
internal class AppleSigningBridge(
    context: Context,
    private val listener: (JSONObject) -> Unit
) {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val closed = AtomicBoolean(false)
    @Volatile private var process: Process? = null
    @Volatile private var writer: OutputStreamWriter? = null
    private var outputThread: Thread? = null
    private var errorThread: Thread? = null

    fun start() {
        synchronized(lock) {
            if (process?.isAlive == true) return
            check(!closed.get()) { "Apple signing bridge was already closed." }

            val executable = File(
                appContext.applicationInfo.nativeLibraryDir,
                "libdroidtools_apple_bridge.so"
            )
            check(executable.isFile) {
                "В APK не найден ARM64-компонент Apple Signing. Проверь архитектуру устройства и пересобери APK."
            }
            if (!executable.canExecute()) {
                check(executable.setExecutable(true, true)) {
                    "Android не разрешил запуск локального компонента подписи."
                }
            }

            val dataDirectory = File(appContext.noBackupFilesDir, "apple-signing-bridge")
            check(dataDirectory.exists() || dataDirectory.mkdirs()) {
                "Не удалось создать приватное хранилище Apple Signing."
            }

            val tempDirectory = File(dataDirectory, "tmp")
            check(tempDirectory.exists() || tempDirectory.mkdirs()) {
                "Не удалось создать временную папку Apple Signing."
            }
            val started = ProcessBuilder(
                executable.absolutePath,
                dataDirectory.absolutePath
            ).apply {
                // isideload uses the OS temporary directory for the signed .app bundle.
                // Keep it inside this app's private no-backup sandbox on Android.
                environment()["TMPDIR"] = tempDirectory.absolutePath
            }.start()
            process = started
            writer = OutputStreamWriter(started.outputStream, Charsets.UTF_8)

            outputThread = Thread({
                try {
                    BufferedReader(InputStreamReader(started.inputStream, Charsets.UTF_8)).use { reader ->
                        while (!closed.get()) {
                            val line = reader.readLine() ?: break
                            if (line.length > 64 * 1024) continue
                            try {
                                listener(JSONObject(line))
                            } catch (_: Exception) {
                                // Malformed bridge output is ignored; secrets are never logged.
                            }
                        }
                    }
                } catch (_: Exception) {
                    if (!closed.get()) {
                        listener(JSONObject().put("event", "bridge_error")
                            .put("message", "Локальный компонент подписи неожиданно завершился."))
                    }
                }
            }, "DroidToolsAppleBridgeOutput").apply {
                isDaemon = true
                start()
            }

            errorThread = Thread({
                try {
                    started.errorStream.bufferedReader().useLines { lines ->
                        lines.forEach { /* Deliberately drain stderr without forwarding secrets. */ }
                    }
                } catch (_: Exception) { }
            }, "DroidToolsAppleBridgeStderr").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun send(command: JSONObject) {
        start()
        synchronized(lock) {
            val active = process
            check(active?.isAlive == true) { "Локальный компонент подписи не запущен." }
            writer?.apply {
                write(command.toString())
                write("\n")
                flush()
            } ?: error("Канал Apple Signing не готов.")
        }
    }

    fun login(appleId: String, password: String) {
        send(JSONObject()
            .put("command", "login")
            .put("appleId", appleId)
            .put("password", password))
    }

    fun submitTwoFactorCode(code: String) {
        send(JSONObject()
            .put("command", "two_factor_response")
            .put("action", "submit_code")
            .put("code", code))
    }

    fun sendToTrustedDevices() {
        send(JSONObject()
            .put("command", "two_factor_response")
            .put("action", "send_to_devices"))
    }

    fun resendTwoFactorCode() {
        send(JSONObject()
            .put("command", "two_factor_response")
            .put("action", "resend"))
    }

    fun sendSms(numberId: Int) {
        send(JSONObject()
            .put("command", "two_factor_response")
            .put("action", "send_sms")
            .put("numberId", numberId))
    }

    fun signIpa(ipa: File, udid: String, deviceName: String) {
        send(JSONObject()
            .put("command", "sign_ipa")
            .put("ipaPath", ipa.absolutePath)
            .put("udid", udid)
            .put("deviceName", deviceName))
    }

    fun logout() {
        send(JSONObject().put("command", "logout"))
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            try {
                writer?.apply {
                    write("{\"command\":\"shutdown\"}\n")
                    flush()
                    close()
                }
            } catch (_: Exception) { }
            try { process?.destroy() } catch (_: Exception) { }
            process = null
            writer = null
        }
    }
}
