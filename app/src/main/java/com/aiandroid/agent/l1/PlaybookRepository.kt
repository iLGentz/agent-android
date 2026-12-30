package com.aiandroid.agent.l1

import android.content.Context
import android.util.Log
import com.aiandroid.agent.core.PreferredAppsStore
import java.io.File
import java.security.MessageDigest

/**
 * Carica playbook L1 JSON esterni da `getExternalFilesDir("playbooks")` (aggiornabili via adb push
 * senza ricompilare l'APK). Al primo avvio copia i playbook predefiniti dagli assets se assenti.
 */
class PlaybookRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var playbooks: List<Playbook> = emptyList()
    @Volatile
    private var lastDirFingerprint: String = ""

    fun externalDir(): File {
        val dir = context.getExternalFilesDir("playbooks") ?: File(context.filesDir, "playbooks")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun computeDirFingerprint(dir: File): String {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return ""
        return files.sortedBy { it.name }.joinToString("|") { "${it.name}:${it.length()}:${it.lastModified()}" }
    }

    fun seedDefaultsIfEmpty() {
        val dir = externalDir()
        val assetNames = runCatching { context.assets.list("playbooks") }.getOrNull() ?: return
        for (name in assetNames) {
            if (!name.endsWith(".json")) continue
            val dest = File(dir, name)
            runCatching {
                val assetBytes = context.assets.open("playbooks/$name").use { it.readBytes() }
                val assetSha = sha256Hex(assetBytes)
                val shaKey = "sha_$name"
                val prevSha = prefs.getString(shaKey, null)
                if (!dest.exists()) {
                    dest.writeBytes(assetBytes)
                    prefs.edit().putString(shaKey, assetSha).apply()
                    Log.i(TAG, "Seeded playbook $name (${assetBytes.size} B)")
                } else {
                    val destSha = sha256Hex(dest.readBytes())
                    if (assetSha != prevSha && (prevSha == null || destSha == prevSha)) {
                        dest.writeBytes(assetBytes)
                        prefs.edit().putString(shaKey, assetSha).apply()
                        Log.i(TAG, "Updated bundled playbook $name (${assetBytes.size} B)")
                    }
                }
            }.onFailure {
                Log.w(TAG, "Failed to seed/sync asset playbook $name: ${it.message}")
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun reload(): Int {
        seedDefaultsIfEmpty()
        val dir = externalDir()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name } ?: emptyList()
        val loaded = ArrayList<Playbook>(files.size)
        for (f in files) {
            runCatching {
                loaded.add(PlaybookParser.parse(f.readText(Charsets.UTF_8)))
            }.onFailure {
                Log.e(TAG, "Invalid playbook ${f.name}: ${it.message}")
            }
        }
        playbooks = loaded.sortedByDescending { it.priority }
        lastDirFingerprint = computeDirFingerprint(dir)
        Log.i(TAG, "Loaded ${playbooks.size} L1 playbooks from ${dir.absolutePath}")
        return playbooks.size
    }

    fun all(): List<Playbook> = playbooks

    fun findById(id: String): Playbook? {
        val fp = computeDirFingerprint(externalDir())
        if (playbooks.isEmpty() || fp != lastDirFingerprint) reload()
        return playbooks.firstOrNull { it.id == id }
    }

    data class Match(val playbook: Playbook, val slots: Map<String, String>)

    fun matchGoal(goal: String, preferredApps: PreferredAppsStore? = null): Match? {
        val fp = computeDirFingerprint(externalDir())
        if (playbooks.isEmpty() || fp != lastDirFingerprint) reload()
        val trimmed = goal.trim()

        val candidates = ArrayList<Match>()
        for (pb in playbooks) {
            for (trigger in pb.triggers) {
                val m = trigger.regex.find(trimmed) ?: continue
                val extracted = HashMap<String, String>()
                for ((slotName, groupIdx) in trigger.slots) {
                    val v = m.groupValues.getOrNull(groupIdx)?.trim()?.trim('"', '\'', '«', '»', '“', '”')?.trim()
                    if (!v.isNullOrEmpty()) extracted[slotName] = v
                }
                candidates.add(Match(pb, extracted))
                break
            }
        }
        if (candidates.isEmpty()) return null

        val explicit = PreferredAppsStore.detectExplicitAppInGoal(trimmed) { pkg ->
            preferredApps?.isPackageInstalled(pkg) == true
        }
        val filtered = candidates.filter { match ->
            val pb = match.playbook
            val cat = pb.targetPackages.firstNotNullOfOrNull { PreferredAppsStore.categoryForPackage(it) }
                ?: return@filter true
            if (explicit != null && explicit.first == cat) {
                return@filter explicit.second in pb.targetPackages
            }
            val prefPkg = preferredApps?.getPackage(cat)
            if (prefPkg != null) {
                return@filter prefPkg in pb.targetPackages
            }
            true
        }

        return filtered.firstOrNull()
    }

    companion object {
        private const val TAG = "PlaybookRepository"
        private const val PREFS_NAME = "playbook_repo_prefs"
    }
}
