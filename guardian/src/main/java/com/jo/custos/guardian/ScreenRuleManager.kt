package com.jo.custos.guardian

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.max

/**
 * Rules that close *part* of an app rather than the whole app, and the learning session that writes
 * them.
 *
 * The Instagram restriction this generalises was hand-written: I read view ids off the device over
 * adb, guessed which ones marked which screen, and got it wrong five times. None of those mistakes
 * needed a developer to fix — they needed someone who could see the screen. So the rules are learned
 * from the person using the phone instead: they open the screen to close, confirm, open the screen to
 * be sent back to, confirm, and [deriveMarkers] works out which ids distinguish the two.
 *
 * The differential is the part that matters. Presence alone is meaningless in modern apps — Instagram
 * keeps every tab's fragment alive in one pager, so `direct_inbox_action_bar` exists while you are
 * looking at the feed. Only ids that are **visible on the target and on none of the allowed screens**
 * can be trusted, and that is exactly the mistake a human eye does not catch but a set difference
 * does.
 *
 * Stored in its own file rather than in `limits.json`: threading a new section through the
 * `ConfigManager`/`DelayManager` parse/serialise/diff paths would be a bigger change, so removal
 * reuses the delay *values* from [DelayManager] while keeping the rules self-contained. Adding a rule
 * is a hardening and applies immediately; **removing one is gated by the personal and general delays**
 * on commercial flavors, and refused outright on `me` (see [PERMANENT_ON_THIS_FLAVOR] and
 * [requestRemoval]).
 */
object ScreenRuleManager {

    private const val TAG = "SelfControl.ScreenRule"
    private const val RULES_FILE = "screen_rules.json"

    /** Ids shared by every item of a Material `BottomNavigationView`, so never discriminating. */
    private val GENERIC_ID_SUFFIXES = listOf(
        "navigation_bar_item_icon_view",
        "navigation_bar_item_icon_container",
        "navigation_bar_item_labels_group",
        "navigation_bar_item_small_label_view",
        "navigation_bar_item_large_label_view",
        "navigation_bar_item_active_indicator_view"
    )

    /**
     * Words that name a *kind* of view rather than a screen. An id made only of these says nothing
     * about where the user is.
     *
     * This exists because the first WhatsApp rule learned `overlay` and `button_view` alongside the two
     * ids that actually meant something, `status_list` and `updates_list`. Both were genuinely visible
     * on the Updates tab and genuinely absent from Chats, so the set difference could not reject them —
     * they were simply views that happened to be on screen at capture time. A rule keyed on `overlay`
     * would fire wherever any overlay appears.
     */
    private val GENERIC_WORDS = setOf(
        "overlay", "button", "view", "container", "content", "root", "main", "pager", "holder",
        "icon", "title", "text", "image", "label", "divider", "progress", "toolbar", "bar",
        "layout", "list", "recycler", "item", "group", "stub", "frame", "wrapper", "panel",
        "coordinator", "host", "window", "size", "calculator", "background", "placeholder"
    )

    /** Common text markers that appear across many tabs/carousels (ads, recommendations, navigation). */
    private val GENERIC_TEXT_PHRASES = setOf(
        "sponsorisé", "sponsorise", "sponsored",
        "recommandé pour vous", "recommande pour vous", "recommended for you",
        "recommandations", "recommendations",
        "outils et utilitaires", "suggestions", "suggestions pour vous",
        "nouveautés", "nouveautes", "nouveautés et mises à jour", "news",
        "en savoir plus", "learn more", "plus d'infos", "plus", "more",
        "voir plus", "see more", "afficher plus",
        "ok", "annuler", "cancel", "suivant", "next", "terminer", "finish",
        "retour", "back", "oui", "non", "yes", "no",
        "accueil", "home", "recherche", "rechercher", "recherchez", "search", "searching",
        "recherche et découverte", "explorer", "explore",
        "chargement", "loading", "filtre", "filtres", "filter", "filters",
        // Personal pronouns & references that appear in avatars, headers, or member lists
        "vous", "moi", "toi", "lui", "elle", "nous", "eux",
        "you", "me", "us", "him", "her", "them",
        // Generic status & dynamic chat markers
        "statut", "statuts", "status",
        "en ligne", "online", "vu à", "last seen",
        "message", "messages", "chat", "chats", "nouveau message", "new message", "direct",
        "photo", "photos", "vidéo", "video", "vidéos", "videos",
        "audio", "vocal", "document", "documents",
        "contact", "contacts", "profil", "profile", "compte", "account",
        "options", "plus d'options", "more options", "menu", "paramètres", "settings",
        "fermer", "close", "recharger", "refresh", "actualiser"
    )

    /** Patterns matching ephemeral or dynamic content (message counts, unread counters, timestamps). */
    private val EPHEMERAL_PATTERNS = listOf(
        Regex("""\b\d+\s*(statut|message|notification|appel|vue|abonné|like|commentaire|membre)s?\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(non lu|non lus|unread)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(il y a|ago)\s+\d+""", RegexOption.IGNORE_CASE),
        Regex("""\b\d{1,2}:\d{2}\b"""),
        Regex("""\b(hier|aujourd'hui|demain|yesterday|today|tomorrow)\b""", RegexOption.IGNORE_CASE)
    )

    /**
     * Specific IDs from known apps that appear across multiple or all tabs,
     * such as global top headers or bottom navigation bar containers.
     */
    private val PACKAGE_GENERIC_IDS = setOf(
        "com.snapchat.android:id/neon_header_avatar",
        "com.snapchat.android:id/hova_header_search_icon",
        "com.snapchat.android:id/neon_add_friend_button_container",
        "com.snapchat.android:id/base_open_view",
        "com.snapchat.android:id/ptr_container",
        "com.snapchat.android:id/ngs_map_icon_container",
        "com.snapchat.android:id/ngs_chat_icon_container",
        "com.snapchat.android:id/ngs_camera_icon_container",
        "com.snapchat.android:id/ngs_community_icon_container",
        "com.snapchat.android:id/ngs_spotlight_icon_container",
        "com.snapchat.android:id/opera_viewer",
        "com.snapchat.android:id/base_image_layer_container"
    )

    /**
     * How many words of an id carry screen-specific meaning — `updates_list` scores 1 ("updates"),
     * `button_view` scores 0. Zero means the id is pure furniture and must not become a marker.
     */
    fun normalizeText(s: CharSequence?): String {
        if (s == null) return ""
        return s.toString()
            .replace('\u00A0', ' ')
            .replace('\u202F', ' ')
            .replace('\u200E', ' ')
            .replace('\u200F', ' ')
            .replace('\u202A', ' ')
            .replace('\u202B', ' ')
            .replace('\u202C', ' ')
            .replace('\u202D', ' ')
            .replace('\u202E', ' ')
            .replace('\uFEFF', ' ')
            .replace('«', '"')
            .replace('»', '"')
            .replace('“', '"')
            .replace('”', '"')
            .replace('’', '\'')
            .trim()
    }

    fun specificity(id: String): Int {
        if (id.startsWith("text:") || id.startsWith("desc:")) {
            val raw = normalizeText(id.substringAfter(':')).lowercase()
            if (raw.length < 3) return 0
            if (raw in GENERIC_TEXT_PHRASES) return 0
            if (raw.contains("meta ai") || raw.contains("recherch") || raw.contains("search")) return 0
            if (raw.split(' ', '_', '-').all { it.lowercase() in GENERIC_WORDS }) return 0
            if (EPHEMERAL_PATTERNS.any { it.containsMatchIn(raw) }) return 0
            return 1
        }
        return id.substringAfter(":id/")
            .split('_')
            .count { it.isNotBlank() && it.lowercase() !in GENERIC_WORDS } * 10
    }

    /**
     * True when a text/desc marker is a known generic label (e.g. bare "text:Statut", "desc:Vous")
     * that causes false positives in Settings, media viewers, or overlays, and must be pruned from
     * existing rules whenever more specific markers exist alongside it.
     */
    fun isAmbiguousBlockedMarker(id: String): Boolean {
        if (!id.startsWith("text:") && !id.startsWith("desc:")) return false
        val raw = normalizeText(id.substringAfter(':')).lowercase()
        if (raw.length < 3) return true
        if (raw in GENERIC_TEXT_PHRASES) return true
        if (raw.split(' ', '_', '-').all { it.lowercase() in GENERIC_WORDS }) return true
        if (EPHEMERAL_PATTERNS.any { it.containsMatchIn(raw) }) return true
        return false
    }

    // ──────────────────────────────────────
    //  Model
    // ──────────────────────────────────────

    /**
     * One learned restriction.
     *
     * [escapeTapId] plus [escapeTapIndex] describe the button that returns to the allowed screen.
     * The index is not redundant: WhatsApp's bottom bar is a Material `BottomNavigationView` whose
     * five items all carry the *same* view id, so "the third node with this id" is the only way to
     * name the tab the user chose. Instagram gives each tab its own id and the index is simply 0.
     */
    data class ScreenRule(
        val name: String,
        val packageName: String,
        val blockedIds: List<String>,
        val allowedIds: List<String>,
        val escapeTapId: String? = null,
        val escapeTapIndex: Int = 0,
        val escapeDeeplink: String? = null,
        /**
         * Per-rule removal delay, mirroring a curfew's `protection_delay_sec`. When higher than the
         * global delay it wins, and it outranks the settings unlock — a long-committed restriction
         * must not be defusable through a short unlock. Only relevant on non-`me` flavors; on `me`
         * removal is refused outright regardless of this value.
         */
        val protectionDelaySec: Int? = null,
        val blockedHours: String? = null,
        /** Counters kept by the enforcement side, so a rule that quietly stopped working is visible. */
        val successes: Int = 0,
        val failures: Int = 0
    )

    /**
     * Whether, on this build, a screen rule can never be removed once created.
     *
     * True only for the `me` flavor (LEVEL 3). It is a compile-time constant, not a setting, on
     * purpose: a switch that exists is a switch temptation goes looking for — the same reasoning
     * that removed the tolerance window from the watchdog rather than zeroing it. On every other
     * (commercial) flavor removal is allowed but gated by the personal and general delays.
     */
    val PERMANENT_ON_THIS_FLAVOR: Boolean = BuildConfig.PERMANENT_SCREEN_RULES

    /** Outcome of a removal request, so the UI can explain what happened. */
    sealed class RemovalOutcome {
        /** `me` flavor: rules are permanent, nothing was queued. */
        object Permanent : RemovalOutcome()
        /** No delay applied (or settings unlocked): the rule is already gone. */
        object Immediate : RemovalOutcome()
        /** Queued; [seconds] to wait. [fromRuleTimer] true when the rule's own timer won over global. */
        data class Deferred(val seconds: Int, val fromRuleTimer: Boolean) : RemovalOutcome()
        /** A removal for this rule was already queued; [remainingMs] until it fires. */
        data class AlreadyPending(val remainingMs: Long) : RemovalOutcome()
        object NotFound : RemovalOutcome()
    }

    /** Outcome of a timer change request. */
    sealed class TimerChangeOutcome {
        object Permanent : TimerChangeOutcome()
        object Immediate : TimerChangeOutcome()
        data class Deferred(val seconds: Int) : TimerChangeOutcome()
        data class AlreadyPending(val remainingMs: Long) : TimerChangeOutcome()
        object NotFound : TimerChangeOutcome()
    }

    data class PendingTimerChange(
        val name: String,
        val targetDelaySec: Int?,
        val executeAt: Long
    )

    // ──────────────────────────────────────
    //  Marker derivation
    // ──────────────────────────────────────

    /**
     * Choose the ids that identify [targetVisible] and appear on none of [allowedVisibleSets].
     *
     * Only *visible* ids should be passed in — the caller captures them with a visibility filter,
     * because an id present but off-screen says nothing about which screen is up.
     *
     * Returns an empty list when the screens cannot be told apart, which is a real outcome and must
     * be reported to the user rather than papered over: two tabs of the same app sometimes share
     * every id, and a rule built on that would fire on both.
     */
    fun deriveMarkers(
        targetVisible: Set<String>,
        allowedVisibleSets: List<Set<String>>
    ): List<String> {
        val onAllowed = allowedVisibleSets.flatten().toSet()
        return targetVisible
            .asSequence()
            .filter { id -> id !in onAllowed }
            .filter { id -> id !in PACKAGE_GENERIC_IDS }
            .filter { id -> GENERIC_ID_SUFFIXES.none { id.endsWith(it) } }
            // Reject furniture outright: an id whose every word names a kind of view was on screen by
            // coincidence, not because of where the user was.
            .filter { specificity(it) > 0 }
            // Most meaningful first, so the strongest marker leads the rule.
            .sortedByDescending { specificity(it) }
            .toList()
    }

    // ──────────────────────────────────────
    //  Persistence
    // ──────────────────────────────────────

    /** The whole file as a JSON object, or an empty one — the single reader both keys go through. */
    private fun readRoot(ctx: Context): JSONObject {
        val file = File(ctx.filesDir, RULES_FILE)
        if (!file.exists()) return JSONObject()
        return try {
            JSONObject(file.readText())
        } catch (e: Exception) {
            Log.e(TAG, "Cannot read $RULES_FILE: ${e.message}")
            JSONObject()
        }
    }

    private fun writeRoot(ctx: Context, root: JSONObject): Boolean = try {
        File(ctx.filesDir, RULES_FILE).writeText(root.toString(2))
        true
    } catch (e: Exception) {
        Log.e(TAG, "Cannot write $RULES_FILE: ${e.message}")
        false
    }

    fun load(ctx: Context): List<ScreenRule> {
        ConfigManager.applyGitHubReleaseRevocations(ctx)
        val arr = readRoot(ctx).optJSONArray("rules") ?: return emptyList()
        val parsed = (0 until arr.length()).mapNotNull { i -> parseRule(arr.getJSONObject(i)) }
        val revoked = ConfigManager.GITHUB_RELEASE_REVOKED_SCREEN_RULES
        if (revoked.isEmpty()) return parsed
        val filtered = parsed.filterNot { it.name in revoked || it.packageName in revoked }
        if (filtered.size != parsed.size) {
            save(ctx, filtered)
            Log.w(TAG, "Applied targeted GitHub Release screen rule revocations")
        }
        return filtered
    }

    /**
     * Persist [rules], **preserving** the pending-removals list that shares this file. Rewriting the
     * whole object with only "rules" — as the first version did — would silently drop any queued
     * removal, so both keys are always carried through [readRoot]/[writeRoot].
     */
    fun save(ctx: Context, rules: List<ScreenRule>): Boolean {
        val arr = JSONArray()
        for (r in rules) {
            arr.put(
                JSONObject().apply {
                    put("name", r.name)
                    put("package", r.packageName)
                    put("blocked_ids", JSONArray(r.blockedIds))
                    put("allowed_ids", JSONArray(r.allowedIds))
                    r.escapeTapId?.let { put("escape_tap_id", it) }
                    put("escape_tap_index", r.escapeTapIndex)
                    r.escapeDeeplink?.let { put("escape_deeplink", it) }
                    r.protectionDelaySec?.let { put("protection_delay_sec", it) }
                    r.blockedHours?.let { put("blocked_hours", it) }
                    put("successes", r.successes)
                    put("failures", r.failures)
                }
            )
        }
        val root = readRoot(ctx).put("rules", arr)
        return writeRoot(ctx, root)
    }

    /** Add or replace by [ScreenRule.name]. A new block is a hardening, so it applies at once. */
    fun upsert(ctx: Context, rule: ScreenRule, allowOverwrite: Boolean = false): Boolean {
        val currentRules = load(ctx)
        val ruleToSave = if (!allowOverwrite && currentRules.any { it.name.equals(rule.name, ignoreCase = true) }) {
            var suffix = 2
            var uniqueName = "${rule.name} ($suffix)"
            while (currentRules.any { it.name.equals(uniqueName, ignoreCase = true) }) {
                suffix++
                uniqueName = "${rule.name} ($suffix)"
            }
            rule.copy(name = uniqueName)
        } else {
            rule
        }
        val others = currentRules.filterNot { it.name.equals(ruleToSave.name, ignoreCase = true) }
        val ok = save(ctx, others + ruleToSave)
        if (ok) {
            Log.w(TAG, "Rule saved: ${ruleToSave.name} (${ruleToSave.blockedIds.size} marker(s))")
            EventLog.log(
                ctx, "SCREEN_RULE",
                "saved '${ruleToSave.name}' pkg=${ruleToSave.packageName} markers=${ruleToSave.blockedIds.size}"
            )
        }
        return ok
    }

    /** Record whether a redirect actually reached the allowed screen, for rule-health reporting. */
    fun recordOutcome(ctx: Context, name: String, reached: Boolean) {
        val rules = load(ctx)
        val rule = rules.firstOrNull { it.name == name } ?: return
        val updated = if (reached) {
            rule.copy(successes = rule.successes + 1)
        } else {
            rule.copy(failures = rule.failures + 1)
        }
        save(ctx, rules.map { if (it.name == name) updated else it })
    }

    // ──────────────────────────────────────
    //  Removal — gated by delay, or refused on `me`
    // ──────────────────────────────────────

    private var lastRemovalSweep = 0L

    /**
     * Ask to remove the rule named [name].
     *
     * On `me` this always returns [RemovalOutcome.Permanent] and changes nothing — the point of that
     * flavor is that a restriction, once set, cannot be walked back. On every other flavor removal is
     * allowed but passes the same gate as a curfew relaxation: it waits for the larger of the rule's
     * own `protectionDelaySec` and the current global effective delay, and a rule-timer delay outranks
     * the settings unlock exactly as `ConfigManager.requiredDefer` decides for curfews. The rule keeps
     * enforcing throughout the wait, and the queued removal can be cancelled (a hardening) until it
     * fires.
     */
    fun requestRemoval(ctx: Context, name: String): RemovalOutcome {
        val rule = load(ctx).firstOrNull { it.name == name } ?: return RemovalOutcome.NotFound

        if (PERMANENT_ON_THIS_FLAVOR) {
            Log.w(TAG, "Removal refused (permanent flavor): ${rule.name}")
            EventLog.log(ctx, "SCREEN_RULE", "removal refused (permanent): ${rule.name}")
            return RemovalOutcome.Permanent
        }

        pendingRemovalRemainingMs(ctx, name)?.let { return RemovalOutcome.AlreadyPending(it) }

        val perRule = rule.protectionDelaySec ?: 0
        val global = DelayManager.getCurrentEffectiveDelaySeconds(ctx)
        val waitSec = max(perRule, global)
        val fromRuleTimer = perRule > 0 && perRule >= global
        val unlockApplies = !fromRuleTimer && DelayManager.isSettingsUnlocked(ctx)

        if (waitSec == 0 || unlockApplies) {
            removeNow(ctx, name)
            return RemovalOutcome.Immediate
        }

        val executeAt = System.currentTimeMillis() + waitSec * 1000L
        val pending = loadPending(ctx).filterNot { it.first == name } + (name to executeAt)
        savePending(ctx, pending)
        Log.w(TAG, "Removal queued for $name in ${waitSec}s (ruleTimer=$fromRuleTimer)")
        EventLog.log(ctx, "SCREEN_RULE", "removal queued '${rule.name}' in ${waitSec}s")
        return RemovalOutcome.Deferred(waitSec, fromRuleTimer)
    }

    /** Cancel a queued removal — a hardening (the block stays), so always allowed and immediate. */
    fun cancelRemoval(ctx: Context, name: String): Boolean {
        val pending = loadPending(ctx)
        if (pending.none { it.first == name }) return false
        savePending(ctx, pending.filterNot { it.first == name })
        Log.w(TAG, "Removal cancelled for $name")
        EventLog.log(ctx, "SCREEN_RULE", "removal cancelled '$name'")
        return true
    }

    /** Millis left before the queued removal of [name] fires, or null if none is queued. */
    fun pendingRemovalRemainingMs(ctx: Context, name: String): Long? {
        val at = loadPending(ctx).firstOrNull { it.first == name }?.second ?: return null
        val left = at - System.currentTimeMillis()
        return if (left > 0) left else 0L
    }

    /**
     * Apply every queued removal and timer change whose timer has elapsed. Called from the service
     * tick, so it is throttled to a few seconds and is a no-op on the permanent flavor.
     */
    fun applyPendingRemovalsIfReady(ctx: Context, force: Boolean = false) {
        if (PERMANENT_ON_THIS_FLAVOR) return
        val now = System.currentTimeMillis()
        if (!force && now - lastRemovalSweep < 5_000L) return
        lastRemovalSweep = now

        // 1. Pending removals
        val pending = loadPending(ctx)
        if (pending.isNotEmpty()) {
            val due = pending.filter { it.second <= now }
            if (due.isNotEmpty()) {
                for ((name, _) in due) removeNow(ctx, name)
                savePending(ctx, pending.filterNot { p -> due.any { it.first == p.first } })
            }
        }

        // 2. Pending timer changes
        val pendingTimers = loadPendingTimerChanges(ctx)
        if (pendingTimers.isNotEmpty()) {
            val dueTimers = pendingTimers.filter { it.executeAt <= now }
            if (dueTimers.isNotEmpty()) {
                val rules = load(ctx).toMutableList()
                var changed = false
                for (timerChange in dueTimers) {
                    val idx = rules.indexOfFirst { it.name == timerChange.name }
                    if (idx != -1) {
                        rules[idx] = rules[idx].copy(protectionDelaySec = timerChange.targetDelaySec)
                        changed = true
                        Log.i(TAG, "Applied due timer change for ${timerChange.name} -> ${timerChange.targetDelaySec}")
                        EventLog.log(ctx, "SCREEN_RULE", "applied due timer '${timerChange.name}' -> ${timerChange.targetDelaySec}")
                    }
                }
                if (changed) {
                    save(ctx, rules)
                }
                savePendingTimerChanges(ctx, pendingTimers.filterNot { t -> dueTimers.any { it.name == t.name } })
            }
        }
    }

    /**
     * Remove a rule unconditionally — the developer escape hatch, reached only over adb (the
     * `REMOVE_SCREEN_RULE` command lives in the deviceAdmin/me manifest, which are the debuggable
     * flavors). This is deliberately outside the flavor gate: on `me` the phone UI treats a rule as
     * permanent, but someone with a PC and adb can still lift it. That matches the threat model —
     * close the weak-moment breach, not the deliberate technical one — and it is the clean path so a
     * bad rule never has to be fixed by hand-editing the JSON file (which has vided a config before).
     * Returns true if a rule was actually removed.
     */
    fun removeImmediate(ctx: Context, name: String): Boolean {
        if (PERMANENT_ON_THIS_FLAVOR) {
            Log.w(TAG, "Immediate removal refused (permanent flavor): $name")
            return false
        }
        if (load(ctx).none { it.name == name }) return false
        cancelRemoval(ctx, name)
        cancelTimerChange(ctx, name)
        removeNow(ctx, name)
        return true
    }

    private fun removeNow(ctx: Context, name: String) {
        val remaining = load(ctx).filterNot { it.name == name }
        save(ctx, remaining)
        cancelTimerChange(ctx, name)
        Log.w(TAG, "Rule removed: $name")
        EventLog.log(ctx, "SCREEN_RULE", "removed '$name'")
    }

    private fun loadPending(ctx: Context): List<Pair<String, Long>> {
        val arr = readRoot(ctx).optJSONArray("pending_removals") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val n = o.optString("name").ifBlank { return@mapNotNull null }
            n to o.optLong("execute_at", 0L)
        }
    }

    private fun savePending(ctx: Context, pending: List<Pair<String, Long>>) {
        val arr = JSONArray()
        for ((n, at) in pending) {
            arr.put(JSONObject().put("name", n).put("execute_at", at))
        }
        writeRoot(ctx, readRoot(ctx).put("pending_removals", arr))
    }

    fun loadPendingTimerChanges(ctx: Context): List<PendingTimerChange> {
        val arr = readRoot(ctx).optJSONArray("pending_timer_changes") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val n = o.optString("name").ifBlank { return@mapNotNull null }
            val target = if (o.has("target_delay_sec") && !o.isNull("target_delay_sec")) o.getInt("target_delay_sec") else null
            val executeAt = o.optLong("execute_at", 0L)
            PendingTimerChange(n, target, executeAt)
        }
    }

    private fun savePendingTimerChanges(ctx: Context, pending: List<PendingTimerChange>) {
        val arr = JSONArray()
        for (c in pending) {
            arr.put(JSONObject().apply {
                put("name", c.name)
                if (c.targetDelaySec != null) put("target_delay_sec", c.targetDelaySec)
                else put("target_delay_sec", JSONObject.NULL)
                put("execute_at", c.executeAt)
            })
        }
        val root = readRoot(ctx).put("pending_timer_changes", arr)
        writeRoot(ctx, root)
    }

    fun pendingTimerChange(ctx: Context, name: String): PendingTimerChange? {
        val change = loadPendingTimerChanges(ctx).firstOrNull { it.name == name } ?: return null
        val left = change.executeAt - System.currentTimeMillis()
        return if (left > 0) change else null
    }

    fun cancelTimerChange(ctx: Context, name: String): Boolean {
        val pending = loadPendingTimerChanges(ctx)
        if (pending.none { it.name == name }) return false
        savePendingTimerChanges(ctx, pending.filterNot { it.name == name })
        Log.w(TAG, "Timer change cancelled for $name")
        EventLog.log(ctx, "SCREEN_RULE", "timer change cancelled '$name'")
        return true
    }

    fun requestUpdateProtectionDelay(ctx: Context, name: String, newDelaySec: Int?): TimerChangeOutcome {
        val rule = load(ctx).firstOrNull { it.name == name } ?: return TimerChangeOutcome.NotFound
        if (PERMANENT_ON_THIS_FLAVOR) {
            return TimerChangeOutcome.Permanent
        }

        val currentSec = rule.protectionDelaySec
        val globalSec = DelayManager.getCurrentEffectiveDelaySeconds(ctx).toInt()

        val effectiveCurrent = currentSec ?: globalSec
        val effectiveNew = newDelaySec ?: globalSec

        // If identical, nothing to do
        if (newDelaySec == currentSec) {
            cancelTimerChange(ctx, name)
            return TimerChangeOutcome.Immediate
        }

        // Hardening or equal: increase or keep same -> applies immediately
        if (effectiveNew >= effectiveCurrent) {
            cancelTimerChange(ctx, name)
            val updated = rule.copy(protectionDelaySec = newDelaySec)
            save(ctx, load(ctx).map { if (it.name == name) updated else it })
            Log.w(TAG, "Protection timer hardened immediately for $name: $currentSec -> $newDelaySec")
            EventLog.log(ctx, "SCREEN_RULE", "timer hardened '$name' -> $newDelaySec")
            return TimerChangeOutcome.Immediate
        }

        // Relaxation: new timer is lower than current timer -> must wait!
        val waitSec = max(effectiveCurrent, globalSec)
        val unlockApplies = currentSec == null && DelayManager.isSettingsUnlocked(ctx)

        if (waitSec <= 0 || unlockApplies) {
            cancelTimerChange(ctx, name)
            val updated = rule.copy(protectionDelaySec = newDelaySec)
            save(ctx, load(ctx).map { if (it.name == name) updated else it })
            Log.w(TAG, "Protection timer updated immediately (unlocked/no wait) for $name -> $newDelaySec")
            EventLog.log(ctx, "SCREEN_RULE", "timer relaxed immediately '$name' -> $newDelaySec")
            return TimerChangeOutcome.Immediate
        }

        // Queue pending timer change
        val executeAt = System.currentTimeMillis() + waitSec * 1000L
        val pending = loadPendingTimerChanges(ctx).filterNot { it.name == name } +
                PendingTimerChange(name, newDelaySec, executeAt)
        savePendingTimerChanges(ctx, pending)
        Log.w(TAG, "Timer lowering queued for $name in ${waitSec}s: $currentSec -> $newDelaySec")
        EventLog.log(ctx, "SCREEN_RULE", "timer lowering queued '$name' in ${waitSec}s -> $newDelaySec")
        return TimerChangeOutcome.Deferred(waitSec)
    }

    private fun parseRule(o: JSONObject): ScreenRule? = try {
        val blocked = o.optJSONArray("blocked_ids")?.let { a ->
            (0 until a.length()).map { a.getString(it) }
        } ?: emptyList()
        if (blocked.isEmpty()) {
            Log.w(TAG, "Ignoring rule '${o.optString("name")}' — no blocked ids")
            null
        } else {
            val cleanedBlocked = blocked.filterNot { isAmbiguousBlockedMarker(it) }.ifEmpty { blocked }
            val rawAllowed = o.optJSONArray("allowed_ids")?.let { a ->
                (0 until a.length()).map { a.getString(it) }
            } ?: emptyList()
            val cleanedAllowed = rawAllowed.filter { specificity(it) > 0 }
            ScreenRule(
                name = o.getString("name"),
                packageName = o.getString("package"),
                blockedIds = cleanedBlocked,
                allowedIds = cleanedAllowed,
                escapeTapId = o.optString("escape_tap_id").ifBlank { null },
                escapeTapIndex = o.optInt("escape_tap_index", 0),
                escapeDeeplink = o.optString("escape_deeplink").ifBlank { null },
                protectionDelaySec = if (o.has("protection_delay_sec")) o.getInt("protection_delay_sec") else null,
                blockedHours = if (o.has("blocked_hours")) o.getString("blocked_hours").ifBlank { null } else null,
                successes = o.optInt("successes", 0),
                failures = o.optInt("failures", 0)
            )
        }
    } catch (e: Exception) {
        Log.e(TAG, "Malformed rule skipped: ${e.message}")
        null
    }

    /**
     * Update the per-rule protection delay on non-`me` flavors.
     * On `me`, rules are strictly permanent (ADB only).
     */
    fun updateProtectionDelay(ctx: Context, name: String, newDelaySec: Int?): Boolean {
        return requestUpdateProtectionDelay(ctx, name, newDelaySec) !is TimerChangeOutcome.NotFound
    }

    /**
     * Constitutional transition validator for Screen Rules JSON received via AIDL from Custos UI.
     * Allows immediate hardenings (adding rules, increasing protection delays, cancelling pending removals),
     * blocks immediate deletion or weakening of protected rules, and clamps pending removal/timer timestamps.
     */
    @Synchronized
    fun saveValidatedScreenRulesJson(ctx: Context, candidateJson: String): Boolean {
        applyPendingRemovalsIfReady(ctx, force = true)
        val candRoot = try {
            JSONObject(candidateJson)
        } catch (e: Exception) {
            Log.e(TAG, "Invalid JSON in saveValidatedScreenRulesJson: ${e.message}")
            return false
        }

        val oldRules = load(ctx)
        val oldPending = loadPending(ctx)
        val oldTimers = loadPendingTimerChanges(ctx)

        val candRulesArr = candRoot.optJSONArray("rules")
        val candRules = if (candRulesArr != null) {
            (0 until candRulesArr.length()).mapNotNull { i ->
                candRulesArr.optJSONObject(i)?.let { parseRule(it) }
            }
        } else emptyList()

        val candPendingArr = candRoot.optJSONArray("pending_removals")
        val candPending = if (candPendingArr != null) {
            (0 until candPendingArr.length()).mapNotNull { i ->
                val o = candPendingArr.optJSONObject(i) ?: return@mapNotNull null
                val n = o.optString("name").ifBlank { return@mapNotNull null }
                n to o.optLong("execute_at", 0L)
            }
        } else emptyList()

        val candTimersArr = candRoot.optJSONArray("pending_timer_changes")
        val candTimers = if (candTimersArr != null) {
            (0 until candTimersArr.length()).mapNotNull { i ->
                val o = candTimersArr.optJSONObject(i) ?: return@mapNotNull null
                val n = o.optString("name").ifBlank { return@mapNotNull null }
                val target = if (o.has("target_delay_sec") && !o.isNull("target_delay_sec")) o.getInt("target_delay_sec") else null
                val executeAt = o.optLong("execute_at", 0L)
                PendingTimerChange(n, target, executeAt)
            }
        } else emptyList()

        val globalSec = DelayManager.getCurrentEffectiveDelaySeconds(ctx)
        val unlocked = DelayManager.isSettingsUnlocked(ctx)
        val now = System.currentTimeMillis()
        val toleranceMs = 5_000L

        val finalRulesMap = LinkedHashMap<String, ScreenRule>()
        for (r in candRules) {
            finalRulesMap[r.name] = r
        }

        for (oldRule in oldRules) {
            val perRule = oldRule.protectionDelaySec ?: 0
            val waitSec = max(perRule, globalSec)
            val fromRuleTimer = perRule > 0 && perRule >= globalSec
            val isProtected = PERMANENT_ON_THIS_FLAVOR || (waitSec > 0 && (fromRuleTimer || !unlocked))

            if (!isProtected) continue

            val candRule = finalRulesMap[oldRule.name]
            if (candRule == null) {
                Log.w(TAG, "Constitutional Guard: Blocked unscheduled deletion of protected screen rule '${oldRule.name}'")
                finalRulesMap[oldRule.name] = oldRule
            } else {
                val oldEffDelay = oldRule.protectionDelaySec ?: globalSec
                val candEffDelay = candRule.protectionDelaySec ?: globalSec
                val safeProtectionDelay = if (candEffDelay >= oldEffDelay) candRule.protectionDelaySec else oldRule.protectionDelaySec
                val safeBlockedIds = (oldRule.blockedIds + candRule.blockedIds).distinct()

                finalRulesMap[oldRule.name] = oldRule.copy(
                    blockedIds = safeBlockedIds,
                    protectionDelaySec = safeProtectionDelay
                )
            }
        }

        val finalPending = if (PERMANENT_ON_THIS_FLAVOR) {
            emptyList()
        } else {
            candPending.mapNotNull { (name, candExecAt) ->
                val oldRule = oldRules.firstOrNull { it.name == name }
                val oldExecAt = oldPending.firstOrNull { it.first == name }?.second
                val minExecAt = when {
                    oldExecAt != null -> oldExecAt
                    oldRule != null -> {
                        val perRule = oldRule.protectionDelaySec ?: 0
                        val waitSec = max(perRule, globalSec)
                        val fromRuleTimer = perRule > 0 && perRule >= globalSec
                        val unlockApplies = !fromRuleTimer && unlocked
                        if (waitSec <= 0 || unlockApplies) 0L else (now + waitSec * 1000L - toleranceMs)
                    }
                    else -> candExecAt
                }
                name to max(candExecAt, minExecAt)
            }
        }

        val finalTimers = if (PERMANENT_ON_THIS_FLAVOR) {
            emptyList()
        } else {
            candTimers.map { candTimer ->
                val oldRule = oldRules.firstOrNull { it.name == candTimer.name }
                val oldTimer = oldTimers.firstOrNull { it.name == candTimer.name }
                val candTargetEff = candTimer.targetDelaySec ?: globalSec
                val oldTargetEff = oldTimer?.targetDelaySec ?: globalSec
                val canReuseOldTimer = oldTimer != null && candTargetEff >= oldTargetEff
                val minExecAt = when {
                    canReuseOldTimer -> oldTimer!!.executeAt
                    oldRule != null -> {
                        val effectiveCurrent = oldRule.protectionDelaySec ?: globalSec
                        val waitSec = max(effectiveCurrent, globalSec)
                        val unlockApplies = oldRule.protectionDelaySec == null && unlocked
                        if (waitSec <= 0 || unlockApplies) 0L else (now + waitSec * 1000L - toleranceMs)
                    }
                    else -> candTimer.executeAt
                }
                candTimer.copy(executeAt = max(candTimer.executeAt, minExecAt))
            }
        }

        save(ctx, finalRulesMap.values.toList())
        savePending(ctx, finalPending)
        savePendingTimerChanges(ctx, finalTimers)
        applyPendingRemovalsIfReady(ctx, force = true)
        return true
    }
}
