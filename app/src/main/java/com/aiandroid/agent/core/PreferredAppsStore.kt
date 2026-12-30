package com.aiandroid.agent.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Gestione offline delle app predefinite per categoria (Navigazione, Musica, Messaggi)
 * e della modalità bozza per i messaggi.
 *
 * Stato iniziale al primo avvio (su richiesta):
 * - Navigazione: `com.here.app.maps` (se installato, per test immediato)
 * - Musica: vuota ("Non impostata")
 * - Messaggi: vuota ("Non impostata")
 * - Messaggi in bozza: `true` (scrive il testo nel campo chat senza premere Invia)
 */
class PreferredAppsStore(private val context: Context) {

    enum class AppCategory(val key: String, val labelIt: String) {
        NAV("nav", "Navigazione / Mappe"),
        MUSIC("music", "Musica"),
        MESSAGING("messaging", "Messaggi"),
    }

    data class AppOption(
        val packageName: String,
        val label: String,
    ) {
        override fun toString(): String = if (packageName.isEmpty()) label else "$label ($packageName)"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun initDefaultsIfNeeded() {
        if (prefs.getBoolean(KEY_INITIALIZED_V1, false)) {
            syncJsonMirror()
            return
        }
        val defaultNav = if (isPackageInstalled("com.here.app.maps")) "com.here.app.maps" else ""
        prefs.edit()
            .putString(AppCategory.NAV.key, defaultNav)
            .putString(AppCategory.MUSIC.key, "")
            .putString(AppCategory.MESSAGING.key, "")
            .putBoolean(KEY_MESSAGING_DRAFT_ONLY, true)
            .putBoolean(KEY_INITIALIZED_V1, true)
            .apply()
        syncJsonMirror()
    }

    fun getPackage(category: AppCategory): String? =
        prefs.getString(category.key, "")?.trim()?.takeIf { it.isNotEmpty() }

    fun setPackage(category: AppCategory, packageName: String?) {
        val clean = packageName?.trim().orEmpty()
        prefs.edit().putString(category.key, clean).apply()
        syncJsonMirror()
    }

    fun isMessagingDraftOnly(): Boolean =
        prefs.getBoolean(KEY_MESSAGING_DRAFT_ONLY, true)

    fun setMessagingDraftOnly(draftOnly: Boolean) {
        prefs.edit().putBoolean(KEY_MESSAGING_DRAFT_ONLY, draftOnly).apply()
        syncJsonMirror()
    }

    fun resolveShortLabel(packageName: String?): String {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return "-"
        return runCatching {
            val ai = context.packageManager.getApplicationInfo(pkg, 0)
            context.packageManager.getApplicationLabel(ai).toString()
        }.getOrElse { pkg.substringAfterLast('.') }
    }

    fun summaryLine(): String {
        val nav = resolveShortLabel(getPackage(AppCategory.NAV))
        val music = resolveShortLabel(getPackage(AppCategory.MUSIC))
        val msg = resolveShortLabel(getPackage(AppCategory.MESSAGING))
        val msgMode = if (isMessagingDraftOnly()) "bozza" else "conferma"
        return "PREFS: nav=$nav | music=$music | msg=$msg ($msgMode)"
    }

    /**
     * Scopre localmente (offline, via PackageManager + <queries>) tutte le app installate
     * compatibili con la categoria richiesta, escludendo se stessa e la blocklist di sicurezza.
     */
    fun discoverInstalledApps(category: AppCategory): List<AppOption> {
        val pm = context.packageManager
        val found = LinkedHashMap<String, String>()

        fun tryAddPackage(pkg: String) {
            if (pkg.isBlank() || pkg == context.packageName) return
            if (!Guardrails.checkPackageAndWindow(pkg).allowed) return
            if (pkg in found) return
            val label = runCatching {
                val ai = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(ai).toString().trim()
            }.getOrNull() ?: return
            if (pm.getLaunchIntentForPackage(pkg) != null) {
                found[pkg] = label.ifEmpty { pkg }
            }
        }

        val known = when (category) {
            AppCategory.NAV -> KNOWN_NAV_PACKAGES
            AppCategory.MUSIC -> KNOWN_MUSIC_PACKAGES
            AppCategory.MESSAGING -> KNOWN_MESSAGING_PACKAGES
        }
        for (pkg in known) tryAddPackage(pkg)

        val probeIntents = when (category) {
            AppCategory.NAV -> listOf(
                Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=test")),
            )
            AppCategory.MUSIC -> listOf(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC),
                Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///test.mp3"), "audio/*"),
            )
            AppCategory.MESSAGING -> listOf(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING),
                Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")),
                Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?domain=test")),
            )
        }
        for (intent in probeIntents) {
            val resolved = runCatching {
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }.getOrDefault(emptyList())
            for (ri in resolved) {
                val pkg = ri.activityInfo?.packageName ?: continue
                tryAddPackage(pkg)
            }
        }

        getPackage(category)?.let { saved -> tryAddPackage(saved) }

        return found.entries
            .map { (pkg, lbl) -> AppOption(pkg, lbl) }
            .sortedBy { it.label.lowercase() }
    }

    fun isPackageInstalled(pkg: String): Boolean = runCatching {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    private fun syncJsonMirror() {
        runCatching {
            val dir = context.getExternalFilesDir("config") ?: File(context.filesDir, "config")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "preferred_apps.json")
            val obj = JSONObject().apply {
                put("nav", getPackage(AppCategory.NAV) ?: "")
                put("music", getPackage(AppCategory.MUSIC) ?: "")
                put("messaging", getPackage(AppCategory.MESSAGING) ?: "")
                put("messaging_draft_only", isMessagingDraftOnly())
            }
            file.writeText(obj.toString(2), Charsets.UTF_8)
        }.onFailure {
            Log.w(TAG, "Mirror preferred_apps.json fallito: ${it.message}")
        }
    }

    companion object {
        private const val TAG = "PreferredAppsStore"
        private const val PREFS_NAME = "preferred_apps_prefs"
        private const val KEY_INITIALIZED_V1 = "initialized_v1"
        private const val KEY_MESSAGING_DRAFT_ONLY = "messaging_draft_only"

        val KNOWN_NAV_PACKAGES = listOf(
            "com.here.app.maps",
            "app.organicmaps",
            "net.osmand.plus",
            "net.osmand",
            "com.generalmagic.magicearth",
            "com.google.android.apps.maps",
            "com.waze",
        )

        val KNOWN_MUSIC_PACKAGES = listOf(
            "com.spotify.music",
            "com.google.android.apps.youtube.music",
            "org.videolan.vlc",
            "org.lineageos.twelve",
            "com.maxmpz.audioplayer",
            "com.android.music",
        )

        val KNOWN_MESSAGING_PACKAGES = listOf(
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "org.thunderdog.challegram",
            "tw.nekomimi.nekogram",
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.thoughtcrime.securesms",
            "com.android.messaging",
            "com.google.android.apps.messaging",
            "org.fossify.messages",
            "com.simplemobiletools.smsmessenger",
        )

        fun categoryForPackage(pkg: String): AppCategory? {
            val low = pkg.lowercase()
            return when {
                low in KNOWN_NAV_PACKAGES -> AppCategory.NAV
                low in KNOWN_MUSIC_PACKAGES -> AppCategory.MUSIC
                low in KNOWN_MESSAGING_PACKAGES || "telegram" in low || "challegram" in low ||
                    "whatsapp" in low || "messaging" in low -> AppCategory.MESSAGING
                else -> null
            }
        }

        /**
         * Rileva se il comando dell'utente nomina esplicitamente un'app specifica (override sulla predefinita).
         */
        fun detectExplicitAppInGoal(goal: String, installedCheck: (String) -> Boolean): Pair<AppCategory, String>? {
            val low = goal.lowercase()
            // Navigazione
            if (Regex("""\bhere+\s*(?:we\s*go)?\b""").containsMatchIn(low)) {
                return AppCategory.NAV to "com.here.app.maps"
            }
            if (Regex("""\borganic\s*maps?\b""").containsMatchIn(low)) {
                return AppCategory.NAV to "app.organicmaps"
            }
            if (Regex("""\bosmand\b""").containsMatchIn(low)) {
                val pkg = if (installedCheck("net.osmand.plus")) "net.osmand.plus" else "net.osmand"
                return AppCategory.NAV to pkg
            }
            if (Regex("""\bmagic\s*earth\b""").containsMatchIn(low)) {
                return AppCategory.NAV to "com.generalmagic.magicearth"
            }
            if (Regex("""\bgoogle\s*maps\b""").containsMatchIn(low)) {
                return AppCategory.NAV to "com.google.android.apps.maps"
            }
            if (Regex("""\bwaze\b""").containsMatchIn(low)) {
                return AppCategory.NAV to "com.waze"
            }

            // Musica
            if (Regex("""\bspotif[iy]\b""").containsMatchIn(low)) {
                return AppCategory.MUSIC to "com.spotify.music"
            }
            if (Regex("""\bvlc\b""").containsMatchIn(low)) {
                return AppCategory.MUSIC to "org.videolan.vlc"
            }
            if (Regex("""\byoutube\s*music\b""").containsMatchIn(low)) {
                return AppCategory.MUSIC to "com.google.android.apps.youtube.music"
            }

            // Messaggi
            if (Regex("""\btelegr(?:am|ma)\b""").containsMatchIn(low)) {
                val pkg = listOf(
                    "org.telegram.messenger",
                    "org.telegram.messenger.web",
                    "org.thunderdog.challegram",
                    "tw.nekomimi.nekogram",
                ).firstOrNull { installedCheck(it) } ?: "org.telegram.messenger"
                return AppCategory.MESSAGING to pkg
            }
            if (Regex("""\bwhatsa+p+\b""").containsMatchIn(low)) {
                val pkg = if (installedCheck("com.whatsapp")) "com.whatsapp" else "com.whatsapp.w4b"
                return AppCategory.MESSAGING to pkg
            }
            if (Regex("""\bsignal\b""").containsMatchIn(low)) {
                return AppCategory.MESSAGING to "org.thoughtcrime.securesms"
            }
            if (Regex("""\bsms\b""").containsMatchIn(low)) {
                val pkg = listOf(
                    "com.android.messaging",
                    "com.google.android.apps.messaging",
                    "org.fossify.messages",
                ).firstOrNull { installedCheck(it) } ?: "com.android.messaging"
                return AppCategory.MESSAGING to pkg
            }

            return null
        }
    }
}
