package com.droidtools.app

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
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
    private val iproxyPath = "$binDir/iproxy"
    private val proxyPidPath = "$rootDir/iproxy.pid"
    private val proxyLogPath = "$rootDir/iproxy.log"

    @Synchronized
    fun start(): StartResult {
        if (!File(rootDir).exists() && !File(rootDir).mkdirs()) {
            throw IllegalStateException("Не удалось создать приватный каталог USBMuxd в filesDir")
        }
        stageAssetDirectory("$assetRoot/bin", File(stagedRoot, "bin"))
        stageAssetDirectory("$assetRoot/lib", File(stagedRoot, "lib"))

        val daemonAsset = File(stagedRoot, "bin/usbmuxd").absolutePath
        val listClientAsset = File(stagedRoot, "bin/droidtools-usbmuxd-list").absolutePath
        val iproxyAsset = File(stagedRoot, "bin/iproxy").absolutePath
        val libraryAssetDir = File(stagedRoot, "lib").absolutePath
        val setup = """
            set -e
            mkdir -p '$binDir' '$libDir'
            test -s '$iproxyAsset'
            cp '$iproxyAsset' '$iproxyPath'
            chmod 755 '$iproxyPath'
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
            chmod 755 '$rootDir' '$binDir' '$daemonPath' '$listClientPath' '$iproxyPath'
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
                val lockdownProbe = if (count > 0) {
                    startLockdownProxyAndProbe()
                } else {
                    "UPSTREAM_LOCKDOWN_QUERYTYPE_SKIPPED reason=no_usb_device"
                }
                return StartResult(count, "$status\nSocket: $socketPath\n\n" +
                    clientResult.output + "\n\n" + lockdownProbe + "\n\n" +
                    lastLog.takeLast(4000))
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
                if [ -s '$proxyPidPath' ]; then
                  proxy_pid="$(cat '$proxyPidPath' 2>/dev/null || true)"
                  case "${'$'}proxy_pid" in
                    ''|*[!0-9]*) ;;
                    *) kill -TERM "${'$'}proxy_pid" 2>/dev/null || true
                       i=0
                       while kill -0 "${'$'}proxy_pid" 2>/dev/null && [ "${'$'}i" -lt 20 ]; do
                         sleep 0.1
                         i=$((i + 1))
                       done
                       kill -KILL "${'$'}proxy_pid" 2>/dev/null || true ;;
                  esac
                fi
                rm -f '$proxyPidPath'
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

    /**
     * Runs the real Lockdown Pair/StartSession/TLS handshake over iproxy's
     * ordinary TCP socket. The legacy direct USBMux TLS probe is not used.
     */
    @Synchronized
    fun runTlsProbe(pairRecordXml: String, tlsCredentialsPem: String): String {
        require(pairRecordXml.isNotBlank()) { "PairRecord обязателен для TLS-проверки." }
        require(tlsCredentialsPem.isNotBlank()) { "TLS credentials обязательны для TLS-проверки." }

        val pairFile = File.createTempFile("droidtools-upstream-pair-", ".xml", appContext.filesDir)
        val credentialsFile = File.createTempFile("droidtools-upstream-tls-", ".pem", appContext.filesDir)
        pairFile.writeText(pairRecordXml, Charsets.UTF_8)
        credentialsFile.writeText(tlsCredentialsPem, Charsets.US_ASCII)
        pairFile.setReadable(false, false)
        pairFile.setReadable(true, true)
        credentialsFile.setReadable(false, false)
        credentialsFile.setReadable(true, true)

        val nativeDir = File(appContext.filesDir, "native/arm64-v8a")
        if (!nativeDir.exists() && !nativeDir.mkdirs()) {
            pairFile.delete()
            credentialsFile.delete()
            throw IllegalStateException("Не удалось создать каталог native ARM64.")
        }
        val helper = File(nativeDir, "droidmux_probe")
        val libusb = File(nativeDir, "libusb1.0.so")
        try {
            appContext.assets.open("native/arm64-v8a/droidmux_probe").use { input ->
                helper.outputStream().use { output -> input.copyTo(output) }
            }
            appContext.assets.open("native/arm64-v8a/libusb1.0.so").use { input ->
                libusb.outputStream().use { output -> input.copyTo(output) }
            }

            val startup = start()
            val rootNative = "/data/local/tmp/droidtools"
            val rootHelper = "$rootNative/droidmux_probe"
            val rootLibusb = "$rootNative/libusb1.0.so"
            val rootPair = "$rootNative/upstream-tls-pair-record.xml"
            val rootCredentials = "$rootNative/upstream-tls-credentials.pem"
            val command = """
                set -e
                mkdir -p '$rootNative'
                cp '${helper.absolutePath}' '$rootHelper'
                cp '${libusb.absolutePath}' '$rootLibusb'
                cp '${pairFile.absolutePath}' '$rootPair'
                cp '${credentialsFile.absolutePath}' '$rootCredentials'
                chmod 755 '$rootHelper'
                chmod 644 '$rootLibusb'
                chmod 600 '$rootPair' '$rootCredentials'
                set +e
                export LD_LIBRARY_PATH='$rootNative'
                '$rootHelper' upstream_tls_probe 127.0.0.1 62178 '$rootPair' '$rootCredentials'
                probe_rc=$?
                rm -f '$rootPair' '$rootCredentials'
                exit ${'
            """.trimIndent()
            val result = runRoot(command, timeoutSeconds = 120)
            val details = startup.details + "\n\nUPSTREAM_TLS_PROBE_BEGIN\n" + result.output
            if (result.exitCode != 0) {
                throw IllegalStateException(
                    "Upstream TLS probe завершился с кодом ${result.exitCode}:\n${details.takeLast(12000)}"
                )
            }
            return details + "\nUPSTREAM_TLS_PROBE_EXIT_CODE=0"
        } finally {
            pairFile.delete()
            credentialsFile.delete()
            try {
                runRoot(
                    "rm -f '/data/local/tmp/droidtools/upstream-tls-pair-record.xml' " +
                        "'/data/local/tmp/droidtools/upstream-tls-credentials.pem'",
                    timeoutSeconds = 8
                )
            } catch (_: Exception) { }
            try { stop() } catch (_: Exception) { }
        }
    }

    private fun startLockdownProxyAndProbe(): String {
        val localPort = 62178
        val lockdownPort = 62078
        check(File(iproxyPath).isFile) {
            "В APK отсутствует upstream iproxy. Пересобери ARM64-пакет с tools/iproxy."
        }

        val launch = """
            set -e
            if [ -s '$proxyPidPath' ]; then
              old_pid="$(cat '$proxyPidPath' 2>/dev/null || true)"
              case "${'$'}old_pid" in
                ''|*[!0-9]*) ;;
                *) kill -TERM "${'$'}old_pid" 2>/dev/null || true ;;
              esac
            fi
            rm -f '$proxyPidPath'
            export LD_LIBRARY_PATH='$libDir'
            export USBMUXD_SOCKET_ADDRESS='UNIX:$socketPath'
            nohup '$iproxyPath' --local '$localPort:$lockdownPort' >'$proxyLogPath' 2>&1 </dev/null &
            proxy_pid="${'$'}!"
            echo "${'$'}proxy_pid" > '$proxyPidPath'
            echo "IPROXY_PID=${'$'}proxy_pid"
        """.trimIndent()
        val launchResult = runRoot(launch)
        if (launchResult.exitCode != 0) {
            throw IllegalStateException("Не удалось запустить upstream iproxy: ${launchResult.output}")
        }

        var lastFailure = "Lockdown QueryType did not respond"
        for (attempt in 0 until 8) {
            val alive = runRoot(
                "test -s '$proxyPidPath' && pid=\"$(cat '$proxyPidPath' 2>/dev/null)\" && " +
                    "case \"\$pid\" in ''|*[!0-9]*) exit 1 ;; esac && kill -0 \"\$pid\" 2>/dev/null"
            ).exitCode == 0
            if (!alive) break
            try {
                val response = queryLockdownType(localPort)
                return "UPSTREAM_IPROXY_READY local_port=$localPort device_port=$lockdownPort\n" +
                    "UPSTREAM_LOCKDOWN_QUERYTYPE_OK type=com.apple.mobile.lockdown response_chars=${response.length}"
            } catch (error: Exception) {
                lastFailure = error.message ?: error.javaClass.simpleName
            }
            Thread.sleep(500)
        }
        val proxyLog = runRoot("tail -c 4000 '$proxyLogPath' 2>/dev/null || true").output
        throw IllegalStateException(
            "Upstream iproxy запустился, но Lockdown QueryType не завершился: $lastFailure\n$proxyLog"
        )
    }

    private fun queryLockdownType(localPort: Int): String {
        val request = """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>Label</key><string>DroidTools</string><key>Request</key><string>QueryType</string></dict></plist>""".toByteArray(Charsets.UTF_8)
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.soTimeout = 3500
            socket.connect(InetSocketAddress("127.0.0.1", localPort), 3000)
            val output = DataOutputStream(socket.getOutputStream())
            output.writeInt(request.size)
            output.write(request)
            output.flush()

            val input = DataInputStream(socket.getInputStream())
            val responseLength = input.readInt()
            require(responseLength in 1..65536) {
                "Lockdown вернул некорректную длину plist: $responseLength"
            }
            val responseBytes = ByteArray(responseLength)
            input.readFully(responseBytes)
            val xml = String(responseBytes, Charsets.UTF_8)
            require(xml.contains("<key>Type</key>") && xml.contains("com.apple.mobile.lockdown")) {
                "Ответ Lockdown QueryType не содержит ожидаемый Type"
            }
            return xml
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

    private fun runRoot(command: String, timeoutSeconds: Long = 8): RootResult {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IllegalStateException("Команда root превысила лимит 8 секунд")
        }
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        return RootResult(process.exitValue(), output)
    }
}
}probe_rc
            """.trimIndent()
            val result = runRoot(command, timeoutSeconds = 120)
            val details = startup.details + "\n\nUPSTREAM_TLS_PROBE_BEGIN\n" + result.output
            if (result.exitCode != 0) {
                throw IllegalStateException(
                    "Upstream TLS probe завершился с кодом ${result.exitCode}:\n${details.takeLast(12000)}"
                )
            }
            return details + "\nUPSTREAM_TLS_PROBE_EXIT_CODE=0"
        } finally {
            pairFile.delete()
            credentialsFile.delete()
            try {
                runRoot(
                    "rm -f '/data/local/tmp/droidtools/upstream-tls-pair-record.xml' " +
                        "'/data/local/tmp/droidtools/upstream-tls-credentials.pem'",
                    timeoutSeconds = 8
                )
            } catch (_: Exception) { }
            try { stop() } catch (_: Exception) { }
        }
    }

    private fun startLockdownProxyAndProbe(): String {
        val localPort = 62178
        val lockdownPort = 62078
        check(File(iproxyPath).isFile) {
            "В APK отсутствует upstream iproxy. Пересобери ARM64-пакет с tools/iproxy."
        }

        val launch = """
            set -e
            if [ -s '$proxyPidPath' ]; then
              old_pid="$(cat '$proxyPidPath' 2>/dev/null || true)"
              case "${'$'}old_pid" in
                ''|*[!0-9]*) ;;
                *) kill -TERM "${'$'}old_pid" 2>/dev/null || true ;;
              esac
            fi
            rm -f '$proxyPidPath'
            export LD_LIBRARY_PATH='$libDir'
            export USBMUXD_SOCKET_ADDRESS='UNIX:$socketPath'
            nohup '$iproxyPath' --local '$localPort:$lockdownPort' >'$proxyLogPath' 2>&1 </dev/null &
            proxy_pid="${'$'}!"
            echo "${'$'}proxy_pid" > '$proxyPidPath'
            echo "IPROXY_PID=${'$'}proxy_pid"
        """.trimIndent()
        val launchResult = runRoot(launch)
        if (launchResult.exitCode != 0) {
            throw IllegalStateException("Не удалось запустить upstream iproxy: ${launchResult.output}")
        }

        var lastFailure = "Lockdown QueryType did not respond"
        for (attempt in 0 until 8) {
            val alive = runRoot(
                "test -s '$proxyPidPath' && pid=\"$(cat '$proxyPidPath' 2>/dev/null)\" && " +
                    "case \"\$pid\" in ''|*[!0-9]*) exit 1 ;; esac && kill -0 \"\$pid\" 2>/dev/null"
            ).exitCode == 0
            if (!alive) break
            try {
                val response = queryLockdownType(localPort)
                return "UPSTREAM_IPROXY_READY local_port=$localPort device_port=$lockdownPort\n" +
                    "UPSTREAM_LOCKDOWN_QUERYTYPE_OK type=com.apple.mobile.lockdown response_chars=${response.length}"
            } catch (error: Exception) {
                lastFailure = error.message ?: error.javaClass.simpleName
            }
            Thread.sleep(500)
        }
        val proxyLog = runRoot("tail -c 4000 '$proxyLogPath' 2>/dev/null || true").output
        throw IllegalStateException(
            "Upstream iproxy запустился, но Lockdown QueryType не завершился: $lastFailure\n$proxyLog"
        )
    }

    private fun queryLockdownType(localPort: Int): String {
        val request = """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>Label</key><string>DroidTools</string><key>Request</key><string>QueryType</string></dict></plist>""".toByteArray(Charsets.UTF_8)
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.soTimeout = 3500
            socket.connect(InetSocketAddress("127.0.0.1", localPort), 3000)
            val output = DataOutputStream(socket.getOutputStream())
            output.writeInt(request.size)
            output.write(request)
            output.flush()

            val input = DataInputStream(socket.getInputStream())
            val responseLength = input.readInt()
            require(responseLength in 1..65536) {
                "Lockdown вернул некорректную длину plist: $responseLength"
            }
            val responseBytes = ByteArray(responseLength)
            input.readFully(responseBytes)
            val xml = String(responseBytes, Charsets.UTF_8)
            require(xml.contains("<key>Type</key>") && xml.contains("com.apple.mobile.lockdown")) {
                "Ответ Lockdown QueryType не содержит ожидаемый Type"
            }
            return xml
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

    private fun runRoot(command: String, timeoutSeconds: Long = 8): RootResult {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IllegalStateException("Команда root превысила лимит 8 секунд")
        }
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        return RootResult(process.exitValue(), output)
    }
}
