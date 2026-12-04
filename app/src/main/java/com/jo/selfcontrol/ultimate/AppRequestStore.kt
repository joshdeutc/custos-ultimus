package com.jo.selfcontrol.ultimate

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent wishlist of app-addition requests made on the device (Custos Ultimus Modèle A).
 *
 * Strictly informational: adding an app here NEVER authorizes, unblocks, unhides, or schedules
 * any countdown for that app. It only maintains a clean human- & AI-readable `.txt` summary
 * so the administrator can review and include approved packages in `GITHUB_RELEASE_ALLOWED_WHITELIST_PACKAGES`
 * in the next signed GitHub Release.
 */
object AppRequestStore {

    private const val TAG = "SelfControl.AppReq"
    private const val JSON_FILE = "app_requests.json"
    private const val TXT_FILE = "app_requests.txt"
    private const val EXT_TXT_FILE = "demandes_apps.txt"
    private const val PUBLIC_DOWNLOAD_NAME = "CustosUltimus_Demandes_Apps.txt"

    data class AppRequest(
        val key: String,
        val packageName: String?,
        val appLabel: String,
        val note: String,
        val installedOnDevice: Boolean,
        val requestedAtMs: Long
    )

    data class AddResult(
        val requests: List<AppRequest>,
        val updatedExisting: Boolean
    )

    private val lock = Any()

    private fun dateFmt(): SimpleDateFormat =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.FRANCE)

    fun isInstalled(ctx: Context, pkg: String): Boolean {
        return try {
            ctx.packageManager.getPackageInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun isLikelyPackageName(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.contains('.') &&
            !trimmed.contains(' ') &&
            WhitelistManager.sanitizePackageName(trimmed) == trimmed &&
            trimmed.length >= 3
    }

    fun loadRequests(ctx: Context): List<AppRequest> = synchronized(lock) {
        val raw = readJson(ctx)
        val allowed = runCatching { WhitelistManager.loadState(ctx).allowedPackages }.getOrDefault(emptySet())
        var changed = false
        val active = mutableListOf<AppRequest>()
        for (req in raw) {
            val pkg = req.packageName
            if (pkg != null && (pkg in allowed || WhitelistManager.isGuarded(ctx, pkg))) {
                changed = true
                continue
            }
            val nowInstalled = pkg != null && isInstalled(ctx, pkg)
            if (nowInstalled != req.installedOnDevice) {
                changed = true
                active.add(req.copy(installedOnDevice = nowInstalled))
            } else {
                active.add(req)
            }
        }
        val txtFile = File(ctx.filesDir, TXT_FILE)
        if (changed || !txtFile.exists()) {
            persistAndSync(ctx, active)
        }
        return active
    }

    fun addOrUpdateRequest(
        ctx: Context,
        rawPkgOrInput: String?,
        rawLabel: String,
        rawNote: String
    ): AddResult = synchronized(lock) {
        val current = loadRequests(ctx).toMutableList()
        val sanitizedPkg = rawPkgOrInput
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { WhitelistManager.sanitizePackageName(it) }
            ?.takeIf { isLikelyPackageName(it) }

        val cleanLabel = rawLabel.trim().ifBlank { sanitizedPkg ?: "Application" }
        val cleanNote = rawNote.trim()
        val key = if (sanitizedPkg != null) {
            "pkg:$sanitizedPkg"
        } else {
            "name:${cleanLabel.lowercase(Locale.ROOT)}"
        }

        val installed = sanitizedPkg != null && isInstalled(ctx, sanitizedPkg)
        val entry = AppRequest(
            key = key,
            packageName = sanitizedPkg,
            appLabel = cleanLabel,
            note = cleanNote,
            installedOnDevice = installed,
            requestedAtMs = System.currentTimeMillis()
        )

        val existingIdx = current.indexOfFirst { it.key == key }
        val updatedExisting = existingIdx >= 0
        if (updatedExisting) {
            current[existingIdx] = entry
        } else {
            current.add(entry)
        }

        persistAndSync(ctx, current)
        EventLog.log(
            ctx,
            "APP_REQUEST",
            "${if (updatedExisting) "Updated" else "Added"} whitelist wishlist request: $cleanLabel (${sanitizedPkg ?: "no-pkg"}) note='$cleanNote'"
        )
        return AddResult(current, updatedExisting)
    }

    fun removeRequest(ctx: Context, key: String): Boolean = synchronized(lock) {
        val current = loadRequests(ctx)
        val next = current.filterNot { it.key == key }
        if (next.size == current.size) return false
        persistAndSync(ctx, next)
        EventLog.log(ctx, "APP_REQUEST", "Removed wishlist request: $key")
        return true
    }

    fun clearRequests(ctx: Context): Int = synchronized(lock) {
        val count = loadRequests(ctx).size
        persistAndSync(ctx, emptyList())
        EventLog.log(ctx, "APP_REQUEST", "Cleared $count wishlist request(s)")
        return count
    }

    fun getRequestsText(ctx: Context): String = synchronized(lock) {
        val list = loadRequests(ctx)
        return renderPlainText(list)
    }

    fun getRequestsJsonString(ctx: Context): String = synchronized(lock) {
        val list = loadRequests(ctx)
        return toJsonArray(list).toString(2)
    }

    fun renderPlainText(requests: List<AppRequest>): String {
        val fmt = dateFmt()
        val sb = StringBuilder()
        sb.appendLine("=== CUSTOS ULTIMUS — DEMANDES D'AJOUT D'APPLICATIONS ===")
        sb.appendLine("Mise a jour : ${fmt.format(Date())}")
        sb.appendLine("Demandes en attente : ${requests.size}")
        sb.appendLine()

        if (requests.isEmpty()) {
            sb.appendLine("Aucune demande d'ajout d'application en attente.")
            return sb.toString().trimEnd() + "\n"
        }

        requests.forEachIndexed { idx, req ->
            sb.appendLine("[${idx + 1}] ${req.appLabel}")
            sb.appendLine("    Package : ${req.packageName ?: "(inconnu — saisie manuelle)"}")
            val status = when {
                req.packageName == null -> "Nom saisi manuellement (non resolu)"
                req.installedOnDevice -> "Installee sur l'appareil (bloquee hors Whitelist)"
                else -> "Non installee ou pre-approuvee"
            }
            sb.appendLine("    Statut  : $status")
            sb.appendLine("    Date    : ${fmt.format(Date(req.requestedAtMs))}")
            if (req.note.isNotBlank()) {
                sb.appendLine("    Note    : ${req.note}")
            }
            sb.appendLine()
        }

        val knownPkgs = requests.mapNotNull { it.packageName }.distinct()
        val unknownLabels = requests.filter { it.packageName == null }.map { it.appLabel }

        sb.appendLine("--- BLOC PRET POUR ConfigManager.kt (:guardian et :app) ---")
        sb.appendLine("val GITHUB_RELEASE_ALLOWED_WHITELIST_PACKAGES: Set<String> = setOf(")
        knownPkgs.forEachIndexed { i, pkg ->
            val comma = if (i < knownPkgs.lastIndex) "," else ""
            sb.appendLine("    \"$pkg\"$comma")
        }
        sb.appendLine(")")
        if (unknownLabels.isNotEmpty()) {
            sb.appendLine("// Apps sans nom de package exact : ${unknownLabels.joinToString(", ")}")
        }
        return sb.toString()
    }

    private fun readJson(ctx: Context): List<AppRequest> {
        val f = File(ctx.filesDir, JSON_FILE)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val key = obj.optString("key")
                val label = obj.optString("app_label")
                if (key.isBlank() || label.isBlank()) return@mapNotNull null
                val pkg = if (obj.has("package") && !obj.isNull("package")) {
                    obj.optString("package").takeIf { it.isNotBlank() }
                } else null
                AppRequest(
                    key = key,
                    packageName = pkg,
                    appLabel = label,
                    note = obj.optString("note", ""),
                    installedOnDevice = obj.optBoolean("installed_on_device", false),
                    requestedAtMs = obj.optLong("requested_at_ms", 0L)
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error reading $JSON_FILE: ${e.message}")
            emptyList()
        }
    }

    private fun toJsonArray(requests: List<AppRequest>): JSONArray {
        return JSONArray().apply {
            for (req in requests) {
                put(JSONObject().apply {
                    put("key", req.key)
                    put("package", req.packageName ?: JSONObject.NULL)
                    put("app_label", req.appLabel)
                    put("note", req.note)
                    put("installed_on_device", req.installedOnDevice)
                    put("requested_at_ms", req.requestedAtMs)
                })
            }
        }
    }

    private fun persistAndSync(ctx: Context, requests: List<AppRequest>) {
        val jsonText = toJsonArray(requests).toString(2)
        val plainText = renderPlainText(requests)

        runCatching {
            File(ctx.filesDir, JSON_FILE).writeText(jsonText)
            File(ctx.filesDir, TXT_FILE).writeText(plainText)
        }.onFailure {
            Log.e(TAG, "Failed writing internal request files: ${it.message}")
        }

        // Mirror to app-specific external files dir for easy `adb pull` (no root)
        runCatching {
            ctx.getExternalFilesDir(null)?.let { extDir ->
                if (!extDir.exists()) extDir.mkdirs()
                File(extDir, EXT_TXT_FILE).writeText(plainText)
            }
        }

        // Best-effort mirror to Downloads/CustosUltimus_Demandes_Apps.txt for direct file sharing/reading
        syncPublicDownloadsFile(ctx, plainText)
    }

    private fun syncPublicDownloadsFile(ctx: Context, plainText: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val resolver = ctx.contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
            val args = arrayOf(PUBLIC_DOWNLOAD_NAME)

            var existingUri: Uri? = null
            resolver.query(
                collection,
                arrayOf(MediaStore.Downloads._ID),
                selection,
                args,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    existingUri = Uri.withAppendedPath(collection, id.toString())
                }
            }

            val targetUri = existingUri ?: resolver.insert(
                collection,
                ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, PUBLIC_DOWNLOAD_NAME)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
            ) ?: return

            resolver.openOutputStream(targetUri, "wt")?.use { out ->
                out.write(plainText.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }.onFailure {
            Log.d(TAG, "Public Downloads mirror skipped: ${it.message}")
        }
    }
}
