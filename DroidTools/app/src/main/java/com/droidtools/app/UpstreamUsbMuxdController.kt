package com.droidtools.app

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runs upstream usbmuxd as an isolated, opt-in diagnostic.
 *
 * The existing droidmux_probe must not run at the same time because both
 * transports require exclusive ownership of Apple's usbmux USB interface.
 */
internal class UpstreamUsbMuxdController(context: Context) {
    data class StartResult(val deviceCount: Int?, val details: String)

    private val appContext = context.applicationContext
    private val assetRoot = "native/upstream/arm64-v8a"
    private val stagedRoot = File(appContext.filesDir, assetRoot)
    private val rootDir = File(appContext.filesDir, "upstream-usbmuxd").absolutePath
    private val binDir = "$rootDir/bin"
    private val libDir = "$rootDir/lib"
    private val daemonPath = "$binDir/usbmuxd"
    private val listClientPath = "$binDir/droidtools-usbmuxd-list"
    private val socketPath = "$rootDir/usbmuxd.sock"
    private val lockPath = "$rootDir/usbmuxd.lock"
    private val logPath = "$rootDir/usbmuxd.log"

    @Synchronized
    fun start(): StartResult {
        if (!File(rootDir).exists() && !File(rootDir).mkdirs()) {
            throw IllegalStateException("Не удалось создать приватный каталог USBMuxd в filesDir")
        }
        stageAssetDirectory("$assetRoot/bin", File(stagedRoot, "bin"))
        stageAssetDirectory("$assetRoot/lib", File(stagedRoot, "lib"))

        val daemonAsset = File(stagedRoot, "bin/usbmuxd").absolutePath
        val listClientAsset = File(stagedRoot, "bin/droidtools-usbmuxd-list").absolutePath
        val libraryAssetDir = File(stagedRoot, "lib").absolutePath
        val setup = """
            set -e
            mkdir -p '$binDir' '$libDir'
            if [ -s '$lockPath' ]; then
              old_pid="$(cat '$lockPath' 2>/dev/null || true)"
              case "${'$'}old_pid" in
                ''|*[!0-9]*) ;;
                *) if kill -0 "${'$'}old_pid" 2>/dev/null; then echo "ALREADY_RUNNING"; exit 0; fi ;;
              esac
            fi
            cp '$daemonAsset' '$daemonPath'
            cp '$listClientAsset' '$listClientPath'
            for f in '$libraryAssetDir'/*.so*; do
              [ -f "${'$'}f" ] || continue
              cp "${'$'}f" '$libDir/'
            done
            chmod 755 '$rootDir' '$binDir' '$daemonPath' '$listClientPath'
            chmod 755 '$binDir/iproxy' 2>/dev/null || true
            chmod 644 '$libDir'/*.so*
            rm -f '$socketPath' '$lockPath'
        """.trimIndent()
        val setupResult = runRoot(setup)
        if (setupResult.exitCode != 0 && !setupResult.output.contains("ALREADY_RUNNING")) {
            throw IllegalStateException("Не удалось подготовить ARM64 USBMuxd: ${setupResult.output}")
        }

        if (!setupResult.output.contains("ALREADY_RUNNING")) {
            val launch = """
                set -e
                export LD_LIBRARY_PATH='$libDir'
                export USBMUXD_SOCKET_PATH='$socketPath'
                export USBMUXD_LOCKFILE='$lockPath'
                '$daemonPath' --foreground --no-preflight --verbose --verbose --logfile='$logPath' >/dev/null 2>&1 &
            """.trimIndent()
            val launchResult = runRoot(launch)
            if (launchResult.exitCode != 0) {
                throw IllegalStateException("Не удалось запустить USBMuxd: ${launchResult.output}")
            }
        }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        var lastLog = ""
        while (System.nanoTime() < deadline) {
            val alive = runRoot(
                "test -s '$lockPath' && pid=\"$(cat '$lockPath' 2>/dev/null)\" && " +
                    "case \"\$pid\" in ''|*[!0-9]*) exit 1 ;; esac && kill -0 \"\$pid\" 2>/dev/null"
            ).exitCode == 0
            lastLog = readDaemonLog()
            if (!alive) {
                throw IllegalStateException(
                    "USBMuxd завершился при запуске. Журнал:\n${lastLog.takeLast(5000)}"
                )
            }
            if (canConnectToSocket() && lastLog.contains("Initialization complete")) {
                val clientResult = runRoot(
                    "export LD_LIBRARY_PATH='$libDir'; " +
                        "export USBMUXD_SOCKET_ADDRESS='UNIX:$socketPath'; " +
                        "exec '$listClientPath'"
                )
                if (clientResult.exitCode != 0) {
                    throw IllegalStateException(
                        "Демон создал сокет, но libusbmuxd не смог получить список устройств: ${clientResult.output}\n" +
                            lastLog.takeLast(4000)
                    )
                }
                val count = Regex("""USBMUXD_CLIENT_DEVICES=(\d+)""")
                    .find(clientResult.output)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: throw IllegalStateException(
                        "libusbmuxd не вернул число устройств. Ответ: ${clientResult.output}\n" +
                            lastLog.takeLast(4000)
                    )
                val status = when (count) {
                    0 -> "USBMuxd запущен, libusbmuxd подключился, но iPhone пока не найден."
                    1 -> "USBMuxd запущен; клиент libusbmuxd видит одно устройство."
                    else -> "USBMuxd запущен; клиент libusbmuxd видит устройств: $count."
                }
                return StartResult(count, "$status\nSocket: $socketPath\n\n" +
                    clientResult.output + "\n\n" + lastLog.takeLast(4000))
            }
            Thread.sleep(250)
        }
        throw IllegalStateException(
            "USBMuxd не создал доступный Unix-сокет за 12 секунд.\n${lastLog.takeLast(5000)}"
        )
    }

    @Synchronized
    fun stop(): String {
        val result = runRoot(
            """
                if [ -s '$lockPath' ]; then
                  pid="$(cat '$lockPath' 2>/dev/null || true)"
                  case "${'$'}pid" in
                    ''|*[!0-9]*) ;;
                    *) kill -TERM "${'$'}pid" 2>/dev/null || true
                       i=0
                       while kill -0 "${'$'}pid" 2>/dev/null && [ "${'$'}i" -lt 20 ]; do
                         sleep 0.1
                         i=$((i + 1))
                       done
                       kill -KILL "${'$'}pid" 2>/dev/null || true ;;
                  esac
                fi
                rm -f '$socketPath' '$lockPath'
                echo "USBMuxd stopped"
            """.trimIndent()
        )
        return if (result.exitCode == 0) result.output.ifBlank { "USBMuxd остановлен." }
        else "Команда остановки завершилась с кодом ${result.exitCode}: ${result.output}"
    }

    private fun stageAssetDirectory(assetPath: String, destination: File) {
        if (!destination.exists() && !destination.mkdirs()) {
            throw IllegalStateException("Не удалось создать ${destination.absolutePath}")
        }
        val entries = appContext.assets.list(assetPath)
            ?: throw IllegalStateException("В APK отсутствует каталог $assetPath")
        if (entries.isEmpty()) throw IllegalStateException("Каталог $assetPath в APK пуст")
        for (entry in entries) {
            val childAsset = "$assetPath/$entry"
            val childDestination = File(destination, entry)
            val children = appContext.assets.list(childAsset)
            if (children != null && children.isNotEmpty()) {
                stageAssetDirectory(childAsset, childDestination)
            } else {
                appContext.assets.open(childAsset).use { input ->
                    childDestination.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
    }

    private fun canConnectToSocket(): Boolean {
        val socket = LocalSocket()
        return try {
            socket.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            true
        } catch (_: Exception) {
            false
        } finally {
            try { socket.close() } catch (_: Exception) { }
        }
    }

    private fun readDaemonLog(): String = runRoot("tail -c 8000 '$logPath' 2>/dev/null || true").output

    private data class RootResult(val exitCode: Int, val output: String)

    private fun runRoot(command: String): RootResult {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        if (!process.waitFor(8, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IllegalStateException("Команда root превысила лимит 8 секунд")
        }
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        return RootResult(process.exitValue(), output)
    }
}
