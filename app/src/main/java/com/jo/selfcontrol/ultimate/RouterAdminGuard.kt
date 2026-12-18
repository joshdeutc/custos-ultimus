package com.jo.selfcontrol.ultimate

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Blocks access to local ISP router / box admin pages (e.g. Freebox, Livebox, Bbox, SFR)
 * inside Android's CaptivePortalLogin ("Se connecter au réseau") and browsers, WITHOUT
 * disabling captive_portal_mode so public Wi-Fi login portals (hotels, trains, cafes)
 * continue to work normally.
 */
object RouterAdminGuard {

    private const val TAG = "SelfControl.RouterGuard"
    private const val SCAN_INTERVAL_MS = 150L
    private const val ACTION_COOLDOWN_MS = 500L
    private const val MAX_SCAN_NODES = 150

    private val CAPTIVE_PORTAL_PACKAGES = setOf(
        "com.google.android.captiveportallogin",
        "com.android.captiveportallogin"
    )

    private val BROWSER_PACKAGES = setOf(
        "com.sec.android.app.sbrowser",
        "com.android.chrome",
        "org.mozilla.firefox",
        "com.opera.browser",
        "com.brave.browser",
        "com.microsoft.emmx",
        "com.duckduckgo.mobile.android",
        "com.android.browser",
        "com.vivaldi.browser"
    )

    private val ROUTER_IP_REGEX = Regex(
        """(?<!\d)(192\.168\.1\.254|192\.168\.1\.1|192\.168\.0\.1)(?!\d)"""
    )

    private val ROUTER_DOMAIN_MARKERS = listOf(
        "mafreebox.freebox.fr",
        "freebox os",
        "livebox.home",
        "gestionbbox.lan",
        "mabbox.bytel.fr",
        "bbox - page de connexion",
        "box.sfr.fr",
        "monmodem",
        "routerlogin.net",
        "tplinkwifi.net",
        "asusrouter.com"
    )

    @Volatile
    private var lastScanAt = 0L

    @Volatile
    private var lastActionAt = 0L

    fun isTargetPackage(pkg: String): Boolean =
        pkg in CAPTIVE_PORTAL_PACKAGES || pkg in BROWSER_PACKAGES

    fun matchesRouterAdminText(rawText: CharSequence?): String? {
        if (rawText.isNullOrBlank()) return null
        val text = rawText.toString().trim().lowercase()
        if (text.length < 7) return null
        ROUTER_IP_REGEX.find(text)?.let { return it.value }
        return ROUTER_DOMAIN_MARKERS.firstOrNull { text.contains(it) }
    }

    fun checkAndBlock(
        service: AccessibilityService,
        pkg: String,
        eventType: Int
    ): Boolean {
        if (!isTargetPackage(pkg)) return false
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return false
        }

        val now = System.currentTimeMillis()
        if (now - lastActionAt < ACTION_COOLDOWN_MS) return false
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            now - lastScanAt < SCAN_INTERVAL_MS
        ) {
            return false
        }
        lastScanAt = now

        val root = service.rootInActiveWindow ?: return false
        val isCaptivePortal = pkg in CAPTIVE_PORTAL_PACKAGES
        val match = try {
            findRouterMatch(root, inspectAllVisibleText = isCaptivePortal)
        } finally {
            root.recycle()
        } ?: return false

        lastActionAt = now
        Log.w(TAG, "Blocked router/box admin page ($match) inside $pkg")
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        return true
    }

    private fun isBrowserUrlBarNode(node: AccessibilityNodeInfo): Boolean {
        val id = node.viewIdResourceName?.lowercase() ?: return false
        return id.contains("url") ||
            id.contains("omnibox") ||
            id.contains("address") ||
            id.contains("location") ||
            id.contains("search_box") ||
            id.contains("title") ||
            id.contains("toolbar")
    }

    private fun findRouterMatch(
        root: AccessibilityNodeInfo,
        inspectAllVisibleText: Boolean
    ): String? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(AccessibilityNodeInfo.obtain(root))
        var visited = 0
        var matched: String? = null

        try {
            while (queue.isNotEmpty() && visited < MAX_SCAN_NODES && matched == null) {
                val node = queue.removeFirst()
                visited++
                try {
                    if (node.isVisibleToUser &&
                        (inspectAllVisibleText || isBrowserUrlBarNode(node))
                    ) {
                        matched = matchesRouterAdminText(node.text)
                            ?: matchesRouterAdminText(node.contentDescription)
                    }
                    if (matched == null) {
                        for (i in 0 until node.childCount) {
                            node.getChild(i)?.let { queue.add(it) }
                        }
                    }
                } finally {
                    node.recycle()
                }
            }
        } finally {
            while (queue.isNotEmpty()) {
                queue.removeFirst().recycle()
            }
        }
        return matched
    }
}
