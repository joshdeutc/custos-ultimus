package com.jo.selfcontrol.ultimate

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Receives adb commands.
 *
 * Status:
 *   adb shell am broadcast -a com.jo.selfcontrol.ultimate.STATUS
 *
 * Open a time-boxed install window. Defaults to InstallWindowManager.DEFAULT_MINUTES; the window
 * closes itself on the device's own clock, so adb dying in the meantime is a non-event:
 *   adb shell am broadcast -p com.jo.selfcontrol.ultimate \
 *     -a com.jo.selfcontrol.ultimate.ALLOW_INSTALL
 *   adb shell am broadcast -p com.jo.selfcontrol.ultimate \
 *     -a com.jo.selfcontrol.ultimate.ALLOW_INSTALL --ei minutes 30
 *
 * Close the window early. A hardening, so it always applies immediately:
 *   adb shell am broadcast -a com.jo.selfcontrol.ultimate.BLOCK_INSTALL
 *
 * Recovery — force-unsuspend every package suspended by our DO admin.
 * Useful when an app is stuck "App paused" after a daily reset bug or service kill.
 *   adb shell am broadcast -p com.jo.selfcontrol.ultimate -a com.jo.selfcontrol.ultimate.UNSUSPEND_ALL
 *
 * Import an install blocklist CSV (group,package) pushed to the device.
 * Add-only merge, so it is a hardening and applies immediately — no delay gate.
 *
 * The file MUST land in our own external files dir. Scoped storage (Android 11+) denies us
 * /sdcard with EACCES since we hold no storage permission, while `adb push` can still write
 * there — so this is the one path that works for both sides:
 *   adb push blocklist.csv /sdcard/Android/data/com.jo.selfcontrol.ultimate/files/blocklist.csv
 *   adb shell am broadcast -p com.jo.selfcontrol.ultimate \
 *     -a com.jo.selfcontrol.ultimate.IMPORT_INSTALL_BLOCKS \
 *     --es path /sdcard/Android/data/com.jo.selfcontrol.ultimate/files/blocklist.csv
 */
class CommandReceiver : BroadcastReceiver() {

    private fun isMeFlavor(): Boolean = BuildConfig.LEVEL_NAME == "me"

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (isMeFlavor() &&
            action != "com.jo.selfcontrol.ultimate.UNINSTALL_RESULT" &&
            action != "com.jo.selfcontrol.ultimate.CHECK_WHITELIST_EXPIRATION"
        ) {
            Log.e("SelfControl.Cmd", "🛡️ ADB broadcast rejected on 'me' flavor: $action")
            return
        }
        when (action) {
            "com.jo.selfcontrol.ultimate.STATUS" -> handleStatus(context)
            "com.jo.selfcontrol.ultimate.ALLOW_INSTALL" -> handleAllowInstall(context, intent)
            "com.jo.selfcontrol.ultimate.BLOCK_INSTALL" -> handleBlockInstall(context)
            "com.jo.selfcontrol.ultimate.UNSUSPEND_ALL" -> handleUnsuspendAll(context)
            "com.jo.selfcontrol.ultimate.LEARN_SCREEN" -> handleLearnScreen(
                intent.getStringExtra("pkg"), intent.getStringExtra("name")
            )
            "com.jo.selfcontrol.ultimate.REMOVE_SCREEN_RULE" ->
                handleRemoveScreenRule(context, intent.getStringExtra("name"))
            "com.jo.selfcontrol.ultimate.LIST_SCREEN_RULES" -> handleListScreenRules(context)
            "com.jo.selfcontrol.ultimate.EXPORT_LOG" -> handleExportLog(context)
            "com.jo.selfcontrol.ultimate.CLEAR_LOG" -> handleClearLog(context)
            "com.jo.selfcontrol.ultimate.IMPORT_INSTALL_BLOCKS" ->
                handleImportInstallBlocks(context, intent.getStringExtra("path"))
            "com.jo.selfcontrol.ultimate.UNINSTALL_RESULT" -> handleUninstallResult(context, intent)
            "com.jo.selfcontrol.ultimate.STATUS_WHITELIST" -> handleStatusWhitelist(context)
            "com.jo.selfcontrol.ultimate.SET_WHITELIST_ENABLED" -> handleSetWhitelistEnabled(context, intent)
            "com.jo.selfcontrol.ultimate.SET_WHITELIST_DELAY" -> handleSetWhitelistDelay(context, intent)
            "com.jo.selfcontrol.ultimate.ENFORCE_WHITELIST" -> handleEnforceWhitelist(context)
            "com.jo.selfcontrol.ultimate.REQUEST_WHITELIST_APP" -> handleRequestWhitelistApp(context, intent)
            "com.jo.selfcontrol.ultimate.LIST_APP_REQUESTS" -> handleListAppRequests(context)
            "com.jo.selfcontrol.ultimate.CLEAR_APP_REQUESTS" -> handleClearAppRequests(context)
            "com.jo.selfcontrol.ultimate.CANCEL_WHITELIST_APP" -> handleCancelWhitelistApp(context, intent)
            "com.jo.selfcontrol.ultimate.CANCEL_DISABLE_WHITELIST" -> handleCancelDisableWhitelist(context)
            "com.jo.selfcontrol.ultimate.REMOVE_WHITELIST_APP" -> handleRemoveWhitelistApp(context, intent)
            "com.jo.selfcontrol.ultimate.REMOVE_APP_LIMIT" -> handleRemoveAppLimit(context, intent)
            "com.jo.selfcontrol.ultimate.SET_APP_LIMIT" -> handleSetAppLimit(context, intent)
            "com.jo.selfcontrol.ultimate.REMOVE_CURFEW" -> handleRemoveCurfew(context, intent)
            "com.jo.selfcontrol.ultimate.SET_CURFEW" -> handleSetCurfew(context, intent)
            "com.jo.selfcontrol.ultimate.CANCEL_PENDING_CONFIG" -> handleCancelPendingConfig(context)
            "com.jo.selfcontrol.ultimate.FORCE_SET_CONFIG" -> handleForceSetConfig(context, intent)
            "com.jo.selfcontrol.ultimate.CHECK_WHITELIST_EXPIRATION" ->
                WhitelistManager.checkAndPromotePendingRequests(context)
            "com.jo.selfcontrol.ultimate.SET_PRIVATE_DNS" -> handleSetPrivateDns(context, intent)
            "com.jo.selfcontrol.ultimate.GET_PRIVATE_DNS" -> handleGetPrivateDns(context)
            "com.jo.selfcontrol.ultimate.TRANSFER_OWNERSHIP_TO_GUARDIAN" -> handleTransferOwnershipToGuardian(context)
            "com.jo.selfcontrol.ultimate.UNBLOCK_UNINSTALL_GUARDIAN" -> handleUnblockUninstallGuardian(context)
        }
    }

    private fun handleImportInstallBlocks(context: Context, path: String?) {
        if (path.isNullOrBlank()) {
            Log.e("SelfControl.Cmd", "IMPORT_INSTALL_BLOCKS: missing --es path")
            return
        }
        val text = InstallBlockManager.readCsvFile(path)
        if (text == null) {
            Log.e("SelfControl.Cmd", "IMPORT_INSTALL_BLOCKS: cannot read $path")
            return
        }
        val result = InstallBlockManager.parseCsv(text)
        if (result.entries.isEmpty()) {
            Log.e("SelfControl.Cmd", "IMPORT_INSTALL_BLOCKS: no valid row in $path")
            return
        }
        val current = ConfigManager.loadConfig(context)
        val merged = InstallBlockManager.mergeIntoConfig(current, result)
        ConfigManager.saveConfig(context, merged)
        val summary = "${result.packageCount} package(s) / ${result.groupCount} group(s)" +
            if (result.rejected.isEmpty()) "" else ", ${result.rejected.size} line(s) rejected"
        Log.w("SelfControl.Cmd", "=== IMPORT_INSTALL_BLOCKS → $summary ===")
        EventLog.log(context, "CMD", "IMPORT_INSTALL_BLOCKS $path → $summary")
    }

    private fun handleExportLog(context: Context) {
        val path = EventLog.exportToExternal(context)
        Log.w("SelfControl.Cmd", "=== EXPORT_LOG → $path ===")
        EventLog.log(context, "CMD", "EXPORT_LOG → $path")
    }

    private fun handleClearLog(context: Context) {
        Log.w("SelfControl.Cmd", "=== CLEAR_LOG ===")
        EventLog.clear(context)
        EventLog.log(context, "CMD", "log cleared")
    }

    /**
     * Start a guided screen-learning session. Driven from adb for now; the same entry point is what a
     * button in MainActivity would call, since everything after this happens on the floating overlay.
     */
    private fun handleLearnScreen(pkg: String?, name: String?) {
        if (pkg.isNullOrBlank()) {
            Log.e("SelfControl.Cmd", "LEARN_SCREEN: missing --es pkg")
            return
        }
        val svc = AppWatcherService.serviceInstance
        if (svc == null) {
            Log.e("SelfControl.Cmd", "LEARN_SCREEN: accessibility service not connected")
            return
        }
        Log.w("SelfControl.Cmd", "=== LEARN_SCREEN pkg=$pkg ===")
        ScreenLearnSession.start(svc, pkg, name?.takeIf { it.isNotBlank() } ?: "Rule $pkg")
    }

    /**
     * Developer escape hatch: remove a screen rule by name, bypassing the `me`-flavor permanence.
     * Reachable only over adb, which is the whole point — the phone UI keeps rules permanent while a
     * PC can still lift a bad one, without hand-editing the rules file.
     *   adb shell am broadcast -p com.jo.selfcontrol.ultimate \
     *     -a com.jo.selfcontrol.ultimate.REMOVE_SCREEN_RULE --es name "WhatsApp_Actus"
     */
    private fun handleRemoveScreenRule(context: Context, name: String?) {
        if (isMeFlavor()) {
            Log.e("SelfControl.Cmd", "🛡️ REMOVE_SCREEN_RULE REJECTED: Screen rules cannot be removed via ADB on 'me' flavor.")
            return
        }
        if (name.isNullOrBlank()) {
            Log.e("SelfControl.Cmd", "REMOVE_SCREEN_RULE: missing --es name")
            return
        }
        val removed = ScreenRuleManager.removeImmediate(context, name)
        Log.w("SelfControl.Cmd", "=== REMOVE_SCREEN_RULE '$name' → ${if (removed) "removed" else "not found"} ===")
    }

    /** List current screen rules to logcat, so the exact name for REMOVE_SCREEN_RULE is discoverable. */
    private fun handleListScreenRules(context: Context) {
        val rules = ScreenRuleManager.load(context)
        Log.w("SelfControl.Cmd", "=== SCREEN RULES (${rules.size}) ===")
        for (r in rules) {
            Log.w(
                "SelfControl.Cmd",
                "  '${r.name}' pkg=${r.packageName} markers=${r.blockedIds.size} " +
                    "ok=${r.successes} fail=${r.failures}"
            )
        }
    }

    private fun handleUnsuspendAll(context: Context) {
        if (isMeFlavor()) {
            Log.e("SelfControl.Cmd", "🛡️ UNSUSPEND_ALL REJECTED: Package unsuspend is forbidden via ADB on 'me' flavor.")
            return
        }
        Log.w("SelfControl.Cmd", "=== UNSUSPEND_ALL (manual) ===")
        DeviceOwnerHelper.clearAllStuckSuspensions(context)
        val hidden = WhitelistManager.loadHiddenState(context)
        for (pkg in hidden) {
            DeviceOwnerHelper.hideApp(context, pkg, false)
        }
        WhitelistManager.saveHiddenState(context, emptySet())
        WhitelistManager.enforce(context)
        Log.w("SelfControl.Cmd", "=== UNSUSPEND_ALL completed: un-hid ${hidden.size} apps ===")
    }

    private fun handleAllowInstall(context: Context, intent: Intent) {
        if (isMeFlavor()) {
            Log.e("SelfControl.Cmd", "🛡️ ALLOW_INSTALL REJECTED: Install window cannot be opened via ADB on 'me' flavor.")
            return
        }
        val minutes = intent.getIntExtra("minutes", InstallWindowManager.DEFAULT_MINUTES)
        Log.w("SelfControl.Cmd", "=== ALLOW_INSTALL ($minutes min requested) ===")
        InstallWindowManager.open(context, minutes)
    }

    private fun handleBlockInstall(context: Context) {
        Log.w("SelfControl.Cmd", "=== BLOCK_INSTALL ===")
        InstallWindowManager.close(context, "BLOCK_INSTALL")
    }

    private fun handleStatus(context: Context) {
        Log.i("SelfControl.Cmd", "=== STATUS REPORT ===")
        val fgsRunning = LimitService.isRunning
        Log.i("SelfControl.Cmd", "LimitService running: $fgsRunning")
        
        val a11yBound = AppWatcherService.isBound
        Log.i("SelfControl.Cmd", "AccessibilityService bound: $a11yBound")

        val currentForeground = AppWatcherService.currentForegroundApp
        Log.i("SelfControl.Cmd", "Current App: $currentForeground")

        val limits = LimitService.getLimits()
        Log.i("SelfControl.Cmd", "Monitored apps: ${limits.size}")
        
        val usage = LimitService.getUsageData()
        Log.i("SelfControl.Cmd", "Usage tracking details: ${usage.size} apps tracked today")
        
        val blocked = LimitService.getBlockedApps()
        Log.i("SelfControl.Cmd", "Blocked apps: $blocked")

        val nuclear = LimitService.getNuclearState()
        if (nuclear != null && nuclear.active) {
            Log.i("SelfControl.Cmd", "NUCLEAR MODE ACTIVE until ${nuclear.endTimestamp}")
        }
        Log.i("SelfControl.Cmd", "======================")
    }

    private fun handleUninstallResult(context: Context, intent: Intent) {
        val status = intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -999)
        val msg = intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE)
        val pkg = intent.getStringExtra("pkg") ?: intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_PACKAGE_NAME) ?: "unknown"
        Log.w("SelfControl.Cmd", "=== UNINSTALL_RESULT for $pkg: status=$status msg=$msg ===")
        EventLog.log(context, "WHITELIST", "Uninstall result $pkg -> status=$status msg=$msg")
    }

    private fun handleStatusWhitelist(context: Context) {
        val state = WhitelistManager.loadState(context)
        val effectiveHours = WhitelistManager.getEffectiveQuarantineDelayHours(context)
        Log.w("SelfControl.Cmd", "=== WHITELIST STATUS ===")
        Log.w("SelfControl.Cmd", "  Enabled: ${state.enabled}")
        Log.w("SelfControl.Cmd", "  Effective quarantine delay: ${effectiveHours}h (globalDelay=${state.useGlobalDelay}, dedicated=${state.quarantineDelayHours}h)")
        if (state.pendingDelayExecuteAt > 0L) {
            val remainSec = (state.pendingDelayExecuteAt - System.currentTimeMillis()) / 1000
            Log.w("SelfControl.Cmd", "  Pending delay change: ${state.pendingDelayHours}h (global=${state.pendingDelayUseGlobal}) executes in ${remainSec}s")
        }
        if (state.pendingDisableExecuteAt > 0L) {
            val remainSec = (state.pendingDisableExecuteAt - System.currentTimeMillis()) / 1000
            Log.w("SelfControl.Cmd", "  Pending deactivation: executes in ${remainSec}s at ${java.util.Date(state.pendingDisableExecuteAt)}")
        }
        Log.w("SelfControl.Cmd", "  Allowed apps count: ${state.allowedPackages.size}")
        Log.w("SelfControl.Cmd", "  Pending requests: ${state.pendingRequests.size}")
        for (req in state.pendingRequests) {
            val remainMin = (req.availableAt - System.currentTimeMillis()) / 60000
            Log.w("SelfControl.Cmd", "    - ${req.packageName} (unlocks in ${remainMin}m at ${java.util.Date(req.availableAt)})")
        }
    }

    private fun handleCancelDisableWhitelist(context: Context) {
        val ok = WhitelistManager.cancelPendingDisable(context)
        Log.w("SelfControl.Cmd", "=== CANCEL_DISABLE_WHITELIST → ${if (ok) "CANCELED" else "NO PENDING DISABLE"} ===")
    }

    private fun handleSetWhitelistEnabled(context: Context, intent: Intent) {
        val enabled = intent.getBooleanExtra("enabled", false)
        if (isMeFlavor() && !enabled) {
            Log.e("SelfControl.Cmd", "🛡️ SET_WHITELIST_ENABLED(false) REJECTED on 'me' flavor.")
            return
        }
        val res = WhitelistManager.setWhitelistEnabled(context, enabled, fromAdb = true)
        Log.w("SelfControl.Cmd", "=== SET_WHITELIST_ENABLED ($enabled): $res ===")
    }

    private fun handleSetWhitelistDelay(context: Context, intent: Intent) {
        Log.e("SelfControl.Cmd", "🛡️ SET_WHITELIST_DELAY REJECTED: Custos Ultimus Modèle A has no delay (GitHub Release only).")
    }

    private fun handleEnforceWhitelist(context: Context) {
        Log.w("SelfControl.Cmd", "=== ENFORCE_WHITELIST (manual) ===")
        WhitelistManager.enforce(context)
    }

    private fun handleRequestWhitelistApp(context: Context, intent: Intent) {
        val pkg = intent.getStringExtra("pkg")
        Log.e("SelfControl.Cmd", "🛡️ REQUEST_WHITELIST_APP REJECTED ($pkg): Whitelist additions require a signed GitHub Release on Custos Ultimus (GITHUB_RELEASE_ALLOWED_WHITELIST_PACKAGES).")
    }

    private fun handleListAppRequests(context: Context) {
        val txt = AppRequestStore.getRequestsText(context)
        Log.w("SelfControl.Requests", "\n$txt")
    }

    private fun handleClearAppRequests(context: Context) {
        val cleared = AppRequestStore.clearRequests(context)
        Log.w("SelfControl.Requests", "=== CLEAR_APP_REQUESTS: cleared $cleared pending wishlist request(s) ===")
    }

    private fun handleCancelWhitelistApp(context: Context, intent: Intent) {
        val pkg = intent.getStringExtra("pkg")
        if (pkg.isNullOrBlank()) {
            Log.e("SelfControl.Cmd", "CANCEL_WHITELIST_APP: missing --es pkg")
            return
        }
        val ok = WhitelistManager.cancelPendingRequest(context, pkg)
        Log.w("SelfControl.Cmd", "=== CANCEL_WHITELIST_APP $pkg → ${if (ok) "CANCELED" else "NOT FOUND"} ===")
    }

    private fun handleRemoveWhitelistApp(context: Context, intent: Intent) {
        val pkg = intent.getStringExtra("pkg")
        if (pkg.isNullOrBlank()) {
            Log.e("SelfControl.Cmd", "REMOVE_WHITELIST_APP: missing --es pkg")
            return
        }
        val ok = WhitelistManager.removePackageFromWhitelist(context, pkg)
        Log.w("SelfControl.Cmd", "=== REMOVE_WHITELIST_APP $pkg → ${if (ok) "REMOVED" else "NOT FOUND"} ===")
    }

    /**
     * Administrator escape hatch: remove an app limit by package name, bypassing UI permanence.
     *   adb shell am broadcast -p com.jo.selfcontrol.ultimate \
     *     -a com.jo.selfcontrol.ultimate.REMOVE_APP_LIMIT --es pkg "com.instagram.android"
     */
    private fun handleRemoveAppLimit(context: Context, intent: Intent) {
        if (isMeFlavor()) {
            Log.e("SelfControl.Cmd", "🛡️ REMOVE_APP_LIMIT REJECTED: App limits cannot be removed via ADB on 'me' flavor.")
            return
        }
        val pkg = intent.getStringExtra("pkg")
        if (pkg.isNullOrBlank()) {
            Log.e("SelfControl.Cmd", "REMOVE_APP_LIMIT: missing --es pkg")
            return
        }
        val cur = ConfigManager.loadConfig(context)
        val exists = cur.limits.any { it.packageName == pkg }
        if (!exists) {
            Log.w("SelfControl.Cmd", "=== REMOVE_APP_LIMIT '$pkg' → not found ===")
            return
        }
        val updatedLimits = cur.limits.filter { it.packageName != pkg }
        ConfigManager.saveConfig(context, cur.copy(limits = updatedLimits))
        DelayManager.cancelAppLimitUpdate(context, pkg)
        Log.w("SelfControl.Cmd", "=== REMOVE_APP_LIMIT '$pkg' → REMOVED ===")
        EventLog.log(context, "LIMIT", "App limit removed via ADB: $pkg")
    }

    /**
     * Administrator escape hatch: set or update an app limit by package name.
     *   adb shell am broadcast -p com.jo.selfcontrol.ultimate \
     *     -a com.jo.selfcontrol.ultimate.SET_APP_LIMIT --es pkg "com.instagram.android" --ei minutes 45
     */
    private fun handleSetAppLimit(context: Context, intent: Intent) {
        if (isMeFlavor()) {
            Log.e("SelfControl.Cmd", "🛡️ SET_APP_LIMIT REJECTED: App limits cannot be modified via ADB on 'me' flavor.")
            return
        }
        val pkg = intent.getStringExtra("pkg")
        if (pkg.isNullOrBlank()) {
            Log.e("SelfControl.Cmd", "SET_APP_LIMIT: missing --es pkg")
            return
        }
        val minutes = intent.getIntExtra("minutes", -1)
        if (minutes < 0) {
            Log.e("SelfControl.Cmd", "SET_APP_LIMIT: missing or invalid --ei minutes <X>")
            return
        }
        val cur = ConfigManager.loadConfig(context)
        val existing = cur.limits.find { it.packageName == pkg }

        val sessionMin = if (intent.hasExtra("sessionMinutes")) intent.getIntExtra("sessionMinutes", 0) else null
        val cooldownMin = if (intent.hasExtra("cooldownMinutes")) intent.getIntExtra("cooldownMinutes", 60) else null
        val session = if (sessionMin != null && sessionMin > 0) {
            ConfigManager.SessionConfig(
                sessionDurationSec = sessionMin * 60,
                cooldownSec = (cooldownMin ?: 60) * 60,
                maxSessionsPerDay = intent.getIntExtra("maxSessions", existing?.session?.maxSessionsPerDay ?: 5)
            )
        } else if (intent.getBooleanExtra("removeSession", false)) {
            null
        } else {
            existing?.session
        }

        val newLimit = ConfigManager.AppLimit(
            packageName = pkg,
            maxMinutesPerDay = minutes,
            maxSecondsPerDay = minutes * 60,
            allowedDays = existing?.allowedDays ?: listOf(0, 1, 2, 3, 4, 5, 6),
            allowedHoursStart = existing?.allowedHoursStart ?: 0,
            allowedHoursEnd = existing?.allowedHoursEnd ?: 24 * 60,
            allDay = existing?.allDay ?: true,
            session = session,
            protectionDelaySec = existing?.protectionDelaySec,
            channelBlocks = existing?.channelBlocks ?: emptyList()
        )
        val updatedLimits = cur.limits.filter { it.packageName != pkg }.toMutableList()
        updatedLimits.add(newLimit)
        ConfigManager.saveConfig(context, cur.copy(limits = updatedLimits))
        DelayManager.cancelAppLimitUpdate(context, pkg)
        Log.w("SelfControl.Cmd", "=== SET_APP_LIMIT '$pkg' -> $minutes min/day ===")
        EventLog.log(context, "LIMIT", "App limit set via ADB: $pkg -> $minutes min/day")
    }

    /**
     * Administrator escape hatch: remove a curfew rule by index, package, signature, or all.
     *   adb shell am broadcast -p com.jo.selfcontrol.ultimate \
     *     -a com.jo.selfcontrol.ultimate.REMOVE_CURFEW --ei index 0
     */
    private fun handleRemoveCurfew(context: Context, intent: Intent) {
        if (isMeFlavor()) {
            Log.e("SelfControl.Cmd", "🛡️ REMOVE_CURFEW REJECTED: Curfew rules cannot be removed via ADB on 'me' flavor.")
            return
        }
        val cur = ConfigManager.loadConfig(context)
        if (cur.periodBlocks.isEmpty()) {
            Log.w("SelfControl.Cmd", "=== REMOVE_CURFEW: no curfew rules active ===")
            return
        }
        val updatedRules: List<ConfigManager.PeriodBlockRule>
        if (intent.getBooleanExtra("all", false)) {
            updatedRules = emptyList()
            Log.w("SelfControl.Cmd", "=== REMOVE_CURFEW: all rules cleared ===")
        } else if (intent.hasExtra("index")) {
            val idx = intent.getIntExtra("index", -1)
            if (idx !in cur.periodBlocks.indices) {
                Log.e("SelfControl.Cmd", "REMOVE_CURFEW: invalid index $idx (total=${cur.periodBlocks.size})")
                return
            }
            val rule = cur.periodBlocks[idx]
            updatedRules = cur.periodBlocks.filterIndexed { i, _ -> i != idx }
            Log.w("SelfControl.Cmd", "=== REMOVE_CURFEW: rule at index $idx removed (${rule.packages}) ===")
        } else if (intent.hasExtra("pkg")) {
            val pkg = intent.getStringExtra("pkg") ?: ""
            updatedRules = cur.periodBlocks.filterNot { it.packages.contains(pkg) }
            Log.w("SelfControl.Cmd", "=== REMOVE_CURFEW: rules containing pkg '$pkg' removed ===")
        } else if (intent.hasExtra("signature")) {
            val sig = intent.getStringExtra("signature") ?: ""
            updatedRules = cur.periodBlocks.filterNot { it.scheduleSignature() == sig }
            Log.w("SelfControl.Cmd", "=== REMOVE_CURFEW: rule with signature '$sig' removed ===")
        } else {
            Log.e("SelfControl.Cmd", "REMOVE_CURFEW: specify --ei index <X>, --es pkg <pkg>, --es signature <sig>, or --ez all true")
            return
        }
        ConfigManager.saveConfig(context, cur.copy(periodBlocks = updatedRules))
        EventLog.log(context, "CURFEW", "Curfew rule removed via ADB")
    }

    /**
     * Administrator escape hatch: set or add a curfew rule via ADB.
     *   adb shell am broadcast -p com.jo.selfcontrol.ultimate \
     *     -a com.jo.selfcontrol.ultimate.SET_CURFEW --es pkgs "com.instagram.android" --ei startHour 22 --ei endHour 7
     */
    private fun handleSetCurfew(context: Context, intent: Intent) {
        if (isMeFlavor()) {
            Log.e("SelfControl.Cmd", "🛡️ SET_CURFEW REJECTED: Curfew rules cannot be modified via ADB on 'me' flavor.")
            return
        }
        val pkgsStr = intent.getStringExtra("pkgs") ?: intent.getStringExtra("pkg")
        if (pkgsStr.isNullOrBlank()) {
            Log.e("SelfControl.Cmd", "SET_CURFEW: missing --es pkgs <comma-separated pkgs>")
            return
        }
        val pkgs = pkgsStr.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val startMin = if (intent.hasExtra("startHour")) {
            intent.getIntExtra("startHour", 22) * 60 + intent.getIntExtra("startMin", 0)
        } else {
            intent.getIntExtra("start", 22 * 60)
        }
        val endMin = if (intent.hasExtra("endHour")) {
            intent.getIntExtra("endHour", 7) * 60 + intent.getIntExtra("endMin", 0)
        } else {
            intent.getIntExtra("end", 7 * 60)
        }
        val days = intent.getStringExtra("days")?.split(",")?.mapNotNull { it.trim().toIntOrNull() } ?: (0..6).toList()
        val mute = intent.getBooleanExtra("mute", false)

        val newRule = ConfigManager.PeriodBlockRule(
            packages = pkgs,
            blockedStartMinutes = startMin,
            blockedEndMinutes = endMin,
            allowedDays = days,
            muteNotifications = mute
        )
        val cur = ConfigManager.loadConfig(context)
        val updated = cur.periodBlocks + newRule
        ConfigManager.saveConfig(context, cur.copy(periodBlocks = updated))
        Log.w("SelfControl.Cmd", "=== SET_CURFEW: added curfew for $pkgs ($startMin -> $endMin) ===")
        EventLog.log(context, "CURFEW", "Curfew rule added via ADB: $pkgs")
    }

    private fun handleSetPrivateDns(context: Context, intent: Intent) {
        if (isMeFlavor()) {
            Log.e("SelfControl.Cmd", "🛡️ SET_PRIVATE_DNS REJECTED: Private DNS is immutable on 'me' flavor.")
            return
        }
        val host = intent.getStringExtra("host") ?: DeviceOwnerHelper.DEFAULT_PRIVATE_DNS
        val pendingResult = goAsync()
        Thread {
            try {
                val ok = DeviceOwnerHelper.setPrivateDns(context, host)
                Log.w("SelfControl.Cmd", "=== SET_PRIVATE_DNS host=$host -> success=$ok ===")
                EventLog.log(context, "DNS", "SET_PRIVATE_DNS host=$host ok=$ok")
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    private fun handleCancelPendingConfig(context: Context) {
        DelayManager.cancelConfigUpdates(context)
        Log.w("SelfControl.Cmd", "=== CANCEL_PENDING_CONFIG: all pending config updates cancelled ===")
        EventLog.log(context, "CMD", "Pending config updates cancelled via ADB")
    }

    private fun handleForceSetConfig(context: Context, intent: Intent) {
        if (isMeFlavor()) {
            Log.e("SelfControl.Cmd", "🛡️ FORCE_SET_CONFIG REJECTED on Custos Ultimus.")
            return
        }
        val path = intent.getStringExtra("path")
        val json = if (!path.isNullOrBlank()) {
            val f = java.io.File(path)
            if (f.exists()) f.readText() else null
        } else {
            intent.getStringExtra("config")
        }
        if (!json.isNullOrBlank()) {
            val parsed = ConfigManager.fromJsonString(json)
            if (parsed != null) {
                ConfigManager.saveConfig(context, parsed)
                DelayManager.cancelConfigUpdates(context)
                LimitService.notifyConfigChanged(context)
                Log.w("SelfControl.Cmd", "=== FORCE_SET_CONFIG: config applied via ADB ===")
                EventLog.log(context, "CMD", "Config force set via ADB")
            }
        }
    }

    private fun handleGetPrivateDns(context: Context) {
        val host = DeviceOwnerHelper.getPrivateDnsHost(context)
        Log.w("SelfControl.Cmd", "=== GET_PRIVATE_DNS host=$host ===")
        EventLog.log(context, "DNS", "GET_PRIVATE_DNS host=$host")
    }

    private fun handleTransferOwnershipToGuardian(context: Context) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
        if (dpm == null) {
            Log.e("SelfControl.Cmd", "TRANSFER_OWNERSHIP: DPM is null")
            return
        }
        if (!dpm.isDeviceOwnerApp(context.packageName)) {
            Log.e("SelfControl.Cmd", "TRANSFER_OWNERSHIP: Not Device Owner (isDO=${dpm.isDeviceOwnerApp(context.packageName)})")
            return
        }
        val currentAdmin = ComponentName(context, AdminReceiver::class.java)
        val targetAdmin = ComponentName("com.jo.custos.guardian", "com.jo.custos.guardian.GuardianAdminReceiver")
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                Log.w("SelfControl.Cmd", "=== INITIATING OWNERSHIP TRANSFER to $targetAdmin ===")
                dpm.transferOwnership(currentAdmin, targetAdmin, null)
                Log.w("SelfControl.Cmd", "=== OWNERSHIP TRANSFER SUCCESSFUL! ===")
            } else {
                Log.e("SelfControl.Cmd", "TRANSFER_OWNERSHIP requires Android 9 (API 28)+")
            }
        } catch (e: Exception) {
            Log.e("SelfControl.Cmd", "TRANSFER_OWNERSHIP failed with exception: ${e.message}", e)
        }
    }

    private fun handleUnblockUninstallGuardian(context: Context) {
        if (isMeFlavor()) {
            Log.e("SelfControl.Cmd", "🛡️ UNBLOCK_UNINSTALL_GUARDIAN REJECTED on Custos Ultimus.")
            return
        }
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager ?: return
        val currentAdmin = ComponentName(context, AdminReceiver::class.java)
        try {
            dpm.setUninstallBlocked(currentAdmin, "com.jo.custos.guardian", false)
            Log.w("SelfControl.Cmd", "setUninstallBlocked(false) on com.jo.custos.guardian succeeded!")
        } catch (e: Exception) {
            Log.e("SelfControl.Cmd", "Failed unblocking uninstall", e)
        }
    }
}
