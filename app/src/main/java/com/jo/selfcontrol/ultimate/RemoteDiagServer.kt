package com.jo.selfcontrol.ultimate

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, strictly READ-ONLY HTTP diagnostic server accessible exclusively over
 * Tailscale (CGNAT 100.64.0.0/10 and ULA fd7a:115c:a1e0::/48) or loopback (127.0.0.1 / ::1).
 *
 * Allows remote inspection of Custos logs, whitelist, quotas, sessions, packages and Guardian
 * status over 4G/5G after a reboot without needing ADB, Shizuku or Wi-Fi.
 *
 * Security invariants:
 * - Strictly GET-only (no write endpoints, no config changes, no bypasses).
 * - Non-Tailscale / non-loopback sockets are dropped immediately before reading headers.
 * - Zero external dependencies (pure java.net.ServerSocket).
 */
object RemoteDiagServer {

    private const val TAG = "Custos.RemoteDiag"
    const val PORT = 18766
    private const val APP_EDITION = "Custos Ultimus"
    private const val CLIENT_TIMEOUT_MS = 5_000

    private val running = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var workers: ExecutorService? = null
    @Volatile private var startedAtMs: Long = 0L

    fun start(context: Context) {
        val appCtx = context.applicationContext
        if (!running.compareAndSet(false, true)) return
        startedAtMs = System.currentTimeMillis()
        workers = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "RemoteDiag-Worker").apply { isDaemon = true }
        }
        acceptThread = Thread({
            var retries = 0
            while (running.get()) {
                try {
                    val ss = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(PORT))
                    }
                    serverSocket = ss
                    retries = 0
                    Log.i(TAG, "ðŸ©º RemoteDiagServer listening on port $PORT (Tailscale-only read-only)")
                    while (running.get() && !ss.isClosed) {
                        val client = try {
                            ss.accept()
                        } catch (e: Exception) {
                            if (running.get()) Log.w(TAG, "Accept error: ${e.message}")
                            break
                        }
                        workers?.execute { handleClient(appCtx, client) }
                    }
                } catch (e: Exception) {
                    if (!running.get()) break
                    retries++
                    Log.w(TAG, "Bind/listen failed on port $PORT (attempt $retries): ${e.message}")
                    try {
                        Thread.sleep(minOf(30_000L, 2_000L * retries))
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "RemoteDiag-Accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { acceptThread?.interrupt() }
        acceptThread = null
        runCatching { workers?.shutdownNow() }
        workers = null
        Log.i(TAG, "RemoteDiagServer stopped")
    }

    fun isTailscaleOrLoopback(addr: InetAddress?): Boolean {
        if (addr == null) return false
        if (addr.isLoopbackAddress) return true
        return when (addr) {
            is Inet4Address -> {
                val b = addr.address
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                // Tailscale IPv4 CGNAT range: 100.64.0.0/10 (100.64.0.0 - 100.127.255.255)
                b0 == 100 && (b1 and 0xC0) == 64
            }
            is Inet6Address -> {
                val b = addr.address
                // Tailscale IPv6 ULA prefix: fd7a:115c:a1e0::/48
                (b[0].toInt() and 0xFF) == 0xFD &&
                    (b[1].toInt() and 0xFF) == 0x7A &&
                    (b[2].toInt() and 0xFF) == 0x11 &&
                    (b[3].toInt() and 0xFF) == 0x5C &&
                    (b[4].toInt() and 0xFF) == 0xA1 &&
                    (b[5].toInt() and 0xFF) == 0xE0
            }
            else -> false
        }
    }

    private fun handleClient(ctx: Context, socket: Socket) {
        socket.use { sock ->
            val remote = sock.inetAddress
            if (!isTailscaleOrLoopback(remote)) {
                Log.w(TAG, "ðŸ›¡ï¸ Rejected non-Tailscale diagnostic connection from ${remote?.hostAddress}")
                return
            }
            sock.soTimeout = CLIENT_TIMEOUT_MS
            try {
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                if (requestLine.length > 2048) {
                    writeResponse(sock, 414, "application/json", """{"error":"URI too long"}""")
                    return
                }
                // Drain remaining request headers (bounded)
                var headerCount = 0
                while (headerCount < 64) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    headerCount++
                }

                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeResponse(sock, 400, "application/json", """{"error":"Bad request"}""")
                    return
                }
                val method = parts[0].uppercase(Locale.US)
                if (method != "GET" && method != "HEAD") {
                    writeResponse(sock, 405, "application/json", """{"error":"Read-only diagnostic server (GET only)"}""")
                    return
                }

                val rawTarget = parts[1]
                val path = rawTarget.substringBefore('?')
                val queryMap = parseQuery(rawTarget.substringAfter('?', ""))

                val (code, contentType, body) = route(ctx, path, queryMap)
                writeResponse(sock, code, contentType, if (method == "HEAD") "" else body)
            } catch (e: Exception) {
                runCatching {
                    val err = JSONObject().put("error", e.message ?: e.javaClass.simpleName).toString(2)
                    writeResponse(sock, 500, "application/json", err)
                }
            }
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx))
                val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault(pair.substring(idx + 1))
                map[k] = v
            }
        }
        return map
    }

    private fun route(ctx: Context, path: String, query: Map<String, String>): Triple<Int, String, String> {
        return when (path) {
            "/", "" -> Triple(200, "application/json", buildIndexJson(ctx).toString(2))
            "/status" -> Triple(200, "application/json", buildStatusJson(ctx).toString(2))
            "/all" -> Triple(200, "application/json", buildAllJson(ctx).toString(2))
            "/limits" -> Triple(200, "application/json", getEffectiveLimitsJson(ctx))
            "/whitelist" -> Triple(200, "application/json", buildWhitelistJson(ctx).toString(2))
            "/usage" -> Triple(200, "application/json", buildUsageJson(ctx).toString(2))
            "/sessions" -> Triple(200, "application/json", getEffectiveSessionsJson(ctx))
            "/delay" -> Triple(200, "application/json", getEffectiveDelayJson(ctx))
            "/screen-rules" -> Triple(200, "application/json", getEffectiveScreenRulesJson(ctx))
            "/requests" -> {
                val fmt = query["format"]?.trim()?.lowercase(Locale.US)
                if (fmt == "json") {
                    Triple(200, "application/json", AppRequestStore.getRequestsJsonString(ctx))
                } else {
                    Triple(200, "text/plain; charset=utf-8", AppRequestStore.getRequestsText(ctx))
                }
            }
            "/events" -> {
                val n = (query["n"]?.toIntOrNull() ?: 200).coerceIn(1, 2000)
                Triple(200, "text/plain", readFileTail(File(ctx.filesDir, "events.log"), n))
            }
            "/logcat" -> {
                val n = (query["n"]?.toIntOrNull() ?: 200).coerceIn(1, 1000)
                Triple(200, "text/plain", readOwnLogcat(n))
            }
            "/packages" -> {
                val filter = query["q"]?.trim()?.lowercase(Locale.US).orEmpty()
                Triple(200, "application/json", buildPackagesJson(ctx, filter).toString(2))
            }
            else -> Triple(
                404,
                "application/json",
                JSONObject().put("error", "Not found: $path").put("endpoints", endpointsArray()).toString(2)
            )
        }
    }

    private fun endpointsArray(): JSONArray = JSONArray(
        listOf(
            "/",
            "/status",
            "/all",
            "/limits",
            "/whitelist",
            "/usage",
            "/sessions",
            "/delay",
            "/screen-rules",
            "/requests",
            "/events?n=200",
            "/logcat?n=200",
            "/packages?q="
        )
    )

    private fun buildIndexJson(ctx: Context): JSONObject {
        return JSONObject().apply {
            put("edition", APP_EDITION)
            put("package", ctx.packageName)
            put("version_name", BuildConfig.VERSION_NAME)
            put("version_code", BuildConfig.VERSION_CODE)
            put("flavor", BuildConfig.LEVEL_NAME)
            put("port", PORT)
            put("read_only", true)
            put("tailscale_ips", JSONArray(getLocalTailscaleIps()))
            put("endpoints", endpointsArray())
        }
    }

    private fun buildStatusJson(ctx: Context): JSONObject {
        val now = System.currentTimeMillis()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US)
        val a11yEnabled = runCatching {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull() ?: ""
        val guardianConnected = GuardianClient.isAvailable
        val guardianDo = if (guardianConnected) GuardianClient.isGuardianDeviceOwner() else false
        val guardianBlocked = if (guardianConnected) GuardianClient.getBlockedApps() else emptyList()
        val wlState = runCatching { WhitelistManager.loadState(ctx) }.getOrNull()

        return JSONObject().apply {
            put("timestamp_ms", now)
            put("timestamp_local", fmt.format(Date(now)))
            put("uptime_sec", ((now - startedAtMs) / 1000L).coerceAtLeast(0L))
            put("app", JSONObject().apply {
                put("edition", APP_EDITION)
                put("package", ctx.packageName)
                put("version_name", BuildConfig.VERSION_NAME)
                put("version_code", BuildConfig.VERSION_CODE)
                put("flavor", BuildConfig.LEVEL_NAME)
                put("pid", Process.myPid())
                put("diag_port", PORT)
            })
            put("device", JSONObject().apply {
                put("manufacturer", Build.MANUFACTURER)
                put("model", Build.MODEL)
                put("android_release", Build.VERSION.RELEASE)
                put("sdk_int", Build.VERSION.SDK_INT)
                put("tailscale_ips", JSONArray(getLocalTailscaleIps()))
            })
            put("service", JSONObject().apply {
                put("limit_service_running", LimitService.isRunning)
                put("accessibility_ui_bound", AppWatcherService.isBound)
                put("notification_listener_connected", SelfControlNotificationListener.instance != null)
                put("ui_is_device_owner", DeviceOwnerHelper.isDeviceOwner(ctx))
                put("current_foreground_app", AppWatcherService.currentForegroundApp)
                put("ui_blocked_apps", JSONArray(AppWatcherService.blockedApps.toList().sorted()))
                put("enabled_accessibility_services", a11yEnabled)
            })
            put("guardian", JSONObject().apply {
                put("ipc_connected", guardianConnected)
                put("is_device_owner", guardianDo)
                put("blocked_apps", JSONArray(guardianBlocked.sorted()))
                put("private_dns", if (guardianConnected) GuardianClient.getPrivateDnsHost() else JSONObject.NULL)
                put("quarantine_delay_sec", if (guardianConnected) GuardianClient.getQuarantineDelaySeconds() else JSONObject.NULL)
            })
            if (wlState != null) {
                put("whitelist_summary", JSONObject().apply {
                    put("enabled", wlState.enabled)
                    put("quarantine_delay_hours", wlState.quarantineDelayHours)
                    put("allowed_count", wlState.allowedPackages.size)
                    put("pending_count", wlState.pendingRequests.size)
                    put("pre_approved_count", wlState.preApprovedUntil.size)
                })
            }
        }
    }

    private fun buildAllJson(ctx: Context): JSONObject {
        return JSONObject().apply {
            put("status", buildStatusJson(ctx))
            put("limits", parseJsonSafe(getEffectiveLimitsJson(ctx)))
            put("whitelist", buildWhitelistJson(ctx))
            put("usage", buildUsageJson(ctx))
            put("sessions", parseJsonSafe(getEffectiveSessionsJson(ctx)))
            put("delay", parseJsonSafe(getEffectiveDelayJson(ctx)))
            put("screen_rules", parseJsonSafe(getEffectiveScreenRulesJson(ctx)))
            put("app_requests", runCatching { JSONArray(AppRequestStore.getRequestsJsonString(ctx)) }.getOrElse { JSONArray() })
            put("recent_events", readFileTail(File(ctx.filesDir, "events.log"), 80))
            put("recent_logcat", readOwnLogcat(100))
        }
    }

    private fun getEffectiveLimitsJson(ctx: Context): String {
        if (GuardianClient.isAvailable) {
            val remote = GuardianClient.getConfigJson()
            if (!remote.isNullOrBlank() && remote != "{}") return remote
        }
        return readFileOrEmptyJson(File(ctx.filesDir, "limits.json"))
    }

    private fun buildWhitelistJson(ctx: Context): JSONObject {
        val raw = if (GuardianClient.isAvailable && GuardianClient.isGuardianDeviceOwner()) {
            GuardianClient.getWhitelistStateJson() ?: "{}"
        } else {
            readFileOrEmptyJson(File(ctx.filesDir, "whitelist_state.json"))
        }
        val obj = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
        obj.put("ui_hidden_packages", JSONArray(WhitelistManager.loadHiddenState(ctx).sorted()))
        if (GuardianClient.isAvailable) {
            obj.put("guardian_hidden_packages", JSONArray(GuardianClient.getHiddenPackages().sorted()))
        }
        return obj
    }

    private fun buildUsageJson(ctx: Context): JSONObject {
        val dayStart = logicalDayStartMillis()
        val now = System.currentTimeMillis()
        val liveUsage = runCatching { UsageQuery.foregroundSecondsByPackage(ctx, dayStart, now) }.getOrElse { emptyMap() }
        val liveObj = JSONObject()
        for ((k, v) in liveUsage.toSortedMap()) {
            liveObj.put(k, v)
        }
        return JSONObject().apply {
            put("logical_day_start_ms", dayStart)
            put("now_ms", now)
            put("live_usage_stats_sec", liveObj)
            put("ui_usage_state", parseJsonSafe(readFileOrEmptyJson(File(ctx.filesDir, "usage_state.json"))))
            if (GuardianClient.isAvailable) {
                put("guardian_usage_stats", parseJsonSafe(GuardianClient.getUsageStatsJson() ?: "{}"))
            }
        }
    }

    private fun getEffectiveSessionsJson(ctx: Context): String {
        if (GuardianClient.isAvailable) {
            val remote = GuardianClient.getSessionStateJson()
            if (!remote.isNullOrBlank() && remote != "{}") return remote
        }
        return readFileOrEmptyJson(File(ctx.filesDir, "session_state.json"))
    }

    private fun getEffectiveDelayJson(ctx: Context): String {
        if (GuardianClient.isAvailable) {
            val remote = GuardianClient.getDelayStateJson()
            if (!remote.isNullOrBlank() && remote != "{}") return remote
        }
        return readFileOrEmptyJson(File(ctx.filesDir, "delay_config.json"))
    }

    private fun getEffectiveScreenRulesJson(ctx: Context): String {
        if (GuardianClient.isAvailable) {
            val remote = GuardianClient.getScreenRulesJson()
            if (!remote.isNullOrBlank() && remote != "{}") return remote
        }
        return readFileOrEmptyJson(File(ctx.filesDir, "screen_rules.json"))
    }

    private fun buildPackagesJson(ctx: Context, filter: String): JSONObject {
        val pm = ctx.packageManager
        val wlState = runCatching { WhitelistManager.loadState(ctx) }.getOrNull()
        val pendingPkgs = wlState?.pendingRequests?.map { it.packageName }?.toSet() ?: emptySet()
        val guardianBlocked = if (GuardianClient.isAvailable) GuardianClient.getBlockedApps().toSet() else emptySet()
        val dayStart = logicalDayStartMillis()
        val liveUsage = runCatching {
            UsageQuery.foregroundSecondsByPackage(ctx, dayStart, System.currentTimeMillis())
        }.getOrElse { emptyMap() }

        val installed = runCatching {
            pm.getInstalledPackages(PackageManager.MATCH_UNINSTALLED_PACKAGES)
        }.getOrElse { emptyList() }

        val arr = JSONArray()
        for (info in installed.sortedBy { it.packageName }) {
            val pkg = info.packageName
            val ai = info.applicationInfo ?: continue
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            if (isSystem && filter.isEmpty()) continue
            val label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(pkg)
            if (filter.isNotEmpty() && !pkg.lowercase(Locale.US).contains(filter) && !label.lowercase(Locale.US).contains(filter)) {
                continue
            }
            val isSuspended = (ai.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
            val isInstalledFlag = (ai.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            val installer = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    pm.getInstallSourceInfo(pkg).installingPackageName
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstallerPackageName(pkg)
                }
            }.getOrNull()

            arr.put(JSONObject().apply {
                put("package", pkg)
                put("label", label)
                put("system", isSystem)
                put("installed_flag", isInstalledFlag)
                put("suspended_os", isSuspended)
                put("allowed_whitelist", wlState?.allowedPackages?.contains(pkg) == true)
                put("pending_whitelist", pkg in pendingPkgs)
                put("pre_approved_until", wlState?.preApprovedUntil?.get(pkg) ?: 0L)
                put("blocked_guardian", pkg in guardianBlocked)
                put("blocked_ui_watcher", pkg in AppWatcherService.blockedApps)
                put("installer", installer ?: JSONObject.NULL)
                put("usage_today_sec", liveUsage[pkg] ?: 0)
            })
        }
        return JSONObject().apply {
            put("filter", filter)
            put("count", arr.length())
            put("packages", arr)
        }
    }

    private fun getLocalTailscaleIps(): List<String> {
        val result = mutableListOf<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && isTailscaleOrLoopback(addr)) {
                        result.add(addr.hostAddress?.substringBefore('%') ?: continue)
                    }
                }
            }
        }
        return result.sorted()
    }

    private fun logicalDayStartMillis(): Long {
        val cal = Calendar.getInstance()
        if (cal.get(Calendar.HOUR_OF_DAY) < 2) {
            cal.add(Calendar.DAY_OF_YEAR, -1)
        }
        cal.set(Calendar.HOUR_OF_DAY, 2)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun readFileOrEmptyJson(file: File): String {
        return runCatching {
            if (file.exists()) file.readText().takeIf { it.isNotBlank() } ?: "{}" else "{}"
        }.getOrDefault("{}")
    }

    private fun parseJsonSafe(raw: String): Any {
        return runCatching { JSONObject(raw) }
            .recoverCatching { JSONArray(raw) }
            .getOrElse { raw }
    }

    private fun readFileTail(file: File, maxLines: Int): String {
        if (!file.exists()) return "(file not found: ${file.name})\n"
        return runCatching {
            val lines = file.readLines()
            if (lines.size <= maxLines) lines.joinToString("\n")
            else lines.takeLast(maxLines).joinToString("\n")
        }.getOrElse { "(error reading ${file.name}: ${it.message})\n" }
    }

    private fun readOwnLogcat(maxLines: Int): String {
        return runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "--pid=${Process.myPid()}", "-t", maxLines.toString()))
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor()
            out
        }.getOrElse { "(logcat unavailable: ${it.message})\n" }
    }

    private fun writeResponse(socket: Socket, statusCode: Int, contentType: String, body: String) {
        val reason = when (statusCode) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            414 -> "URI Too Long"
            else -> "Internal Server Error"
        }
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(Charsets.US_ASCII))
        if (bodyBytes.isNotEmpty()) {
            out.write(bodyBytes)
        }
        out.flush()
    }
}
