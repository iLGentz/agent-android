package com.aiandroid.agent.analyzer

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.aiandroid.agent.core.Guardrails
import org.json.JSONArray
import org.json.JSONObject

/**
 * Scanner deterministico offline delle app launcher visibili tramite `<queries>` (zero QUERY_ALL_PACKAGES):
 * - Filtra via `Guardrails.checkPackageAndWindow`.
 * - Estrae metadata (`versionCode`, `lastUpdateTime`), activity esportate e capability L0.
 * - Calcola stato `NEW` / `UP_TO_DATE` / `UPDATED` rispetto alle mappe locali in `files/app_maps/`.
 */
class AppScanner(
    private val context: Context,
    private val repo: AppMapRepository,
) {
    data class L0Capabilities(
        val exportedActivities: List<String>,
        val uriSchemes: List<String>,
        val intentActions: List<String>,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("exported_activities", JSONArray(exportedActivities))
            put("uri_schemes", JSONArray(uriSchemes))
            put("intent_actions", JSONArray(intentActions))
        }
    }

    data class ScannedApp(
        val packageName: String,
        val appLabel: String,
        val versionCode: Long,
        val lastUpdateTime: Long,
        val status: String, // NEW | UP_TO_DATE | UPDATED
        val l0Capabilities: L0Capabilities,
        val mappedAt: String?,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("package_name", packageName)
            put("app_label", appLabel)
            put("version_code", versionCode)
            put("last_update_time", lastUpdateTime)
            put("status", status)
            put("l0_capabilities", l0Capabilities.toJson())
            put("mapped_at", mappedAt ?: JSONObject.NULL)
        }
    }

    fun scanInstalledLauncherApps(): List<ScannedApp> {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = queryActivitiesCompat(pm, launcherIntent, matchDefaultOnly = false)

        // Probe capability L0 dichiarate in <queries> (offline, solo query intent)
        val probeMap = probeL0CapabilitiesByPackage(pm)

        val seen = HashSet<String>()
        val results = ArrayList<ScannedApp>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (!seen.add(pkg)) continue
            if (pkg == context.packageName) continue
            if (!Guardrails.checkPackageAndWindow(pkg).allowed) continue

            val pkgInfo = getPackageInfoCompat(pm, pkg, PackageManager.GET_ACTIVITIES) ?: continue
            val label = runCatching {
                ri.loadLabel(pm)?.toString()?.trim()
            }.getOrNull()?.takeIf { it.isNotEmpty() }
                ?: runCatching {
                    val ai = pm.getApplicationInfo(pkg, 0)
                    pm.getApplicationLabel(ai).toString().trim()
                }.getOrNull()?.takeIf { it.isNotEmpty() }
                ?: pkg

            val versionCode = pkgInfo.longVersionCode
            val lastUpdateTime = pkgInfo.lastUpdateTime
            val exportedActs = pkgInfo.activities
                ?.filter { it.exported && it.enabled }
                ?.map { it.name }
                ?.distinct()
                ?.sorted()
                ?.take(20)
                ?: emptyList()

            val probed = probeMap[pkg]
            val caps = L0Capabilities(
                exportedActivities = exportedActs,
                uriSchemes = probed?.first?.toList()?.sorted() ?: emptyList(),
                intentActions = probed?.second?.toList()?.sorted() ?: emptyList(),
            )

            val meta = repo.readMapMeta(pkg)
            val status = computeAppStatus(
                versionCode = versionCode,
                lastUpdateTime = lastUpdateTime,
                existingVersionCode = meta?.versionCode,
                existingLastUpdateTime = meta?.lastUpdateTime,
            )
            results.add(
                ScannedApp(
                    packageName = pkg,
                    appLabel = label,
                    versionCode = versionCode,
                    lastUpdateTime = lastUpdateTime,
                    status = status,
                    l0Capabilities = caps,
                    mappedAt = meta?.capturedAt?.takeIf { it.isNotEmpty() },
                )
            )
        }

        val sorted = results.sortedBy { it.appLabel.lowercase() }
        val indexJson = JSONObject().apply {
            put("schema_version", 1)
            put("generated_at", AppMapRepository.isoUtcNow())
            put("apps", JSONArray().apply {
                for (app in sorted) put(app.toJson())
            })
        }
        val file = repo.saveIndex(indexJson)
        Log.i(TAG, "Scanned ${sorted.size} launcher apps -> ${file.absolutePath}")
        return sorted
    }

    fun getAppInfoForMap(pkg: String): Pair<ScannedApp?, L0Capabilities> {
        val pm = context.packageManager
        val pkgInfo = getPackageInfoCompat(pm, pkg, PackageManager.GET_ACTIVITIES)
        val probeMap = probeL0CapabilitiesByPackage(pm)
        val probed = probeMap[pkg]
        val exportedActs = pkgInfo?.activities
            ?.filter { it.exported && it.enabled }
            ?.map { it.name }
            ?.distinct()
            ?.sorted()
            ?.take(20)
            ?: emptyList()
        val caps = L0Capabilities(
            exportedActivities = exportedActs,
            uriSchemes = probed?.first?.toList()?.sorted() ?: emptyList(),
            intentActions = probed?.second?.toList()?.sorted() ?: emptyList(),
        )
        if (pkgInfo == null) return null to caps
        val label = runCatching {
            val ai = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(ai).toString().trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: pkg
        val meta = repo.readMapMeta(pkg)
        val status = computeAppStatus(
            versionCode = pkgInfo.longVersionCode,
            lastUpdateTime = pkgInfo.lastUpdateTime,
            existingVersionCode = meta?.versionCode,
            existingLastUpdateTime = meta?.lastUpdateTime,
        )
        return ScannedApp(
            packageName = pkg,
            appLabel = label,
            versionCode = pkgInfo.longVersionCode,
            lastUpdateTime = pkgInfo.lastUpdateTime,
            status = status,
            l0Capabilities = caps,
            mappedAt = meta?.capturedAt?.takeIf { it.isNotEmpty() },
        ) to caps
    }

    private fun probeL0CapabilitiesByPackage(
        pm: PackageManager,
    ): Map<String, Pair<MutableSet<String>, MutableSet<String>>> {
        val out = HashMap<String, Pair<MutableSet<String>, MutableSet<String>>>()
        val probes = listOf(
            Triple(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=test")), "geo", Intent.ACTION_VIEW),
            Triple(Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?domain=test")), "tg", Intent.ACTION_VIEW),
            Triple(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("file:///test.mp3"), "audio/*"), "audio", Intent.ACTION_VIEW),
            Triple(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")), "smsto", Intent.ACTION_SENDTO),
            Triple(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC), "", "CATEGORY_APP_MUSIC"),
            Triple(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING), "", "CATEGORY_APP_MESSAGING"),
            Triple(Intent(Settings.ACTION_SETTINGS), "", Settings.ACTION_SETTINGS),
        )
        for ((intent, scheme, actionLabel) in probes) {
            val matches = queryActivitiesCompat(pm, intent)
            for (ri in matches) {
                val pkg = ri.activityInfo?.packageName ?: continue
                val entry = out.getOrPut(pkg) { LinkedHashSet<String>() to LinkedHashSet<String>() }
                if (scheme.isNotEmpty()) entry.first.add(scheme)
                entry.second.add(actionLabel)
            }
        }
        return out
    }

    private fun queryActivitiesCompat(pm: PackageManager, intent: Intent, matchDefaultOnly: Boolean = true) =
        runCatching {
            val flags = if (matchDefaultOnly) PackageManager.MATCH_DEFAULT_ONLY else 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, flags)
            }
        }.getOrDefault(emptyList())

    private fun getPackageInfoCompat(pm: PackageManager, pkg: String, flags: Int): PackageInfo? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, flags)
            }
        }.getOrNull()

    companion object {
        private const val TAG = "AppScanner"

        fun computeAppStatus(
            versionCode: Long,
            lastUpdateTime: Long,
            existingVersionCode: Long?,
            existingLastUpdateTime: Long?,
        ): String {
            if (existingVersionCode == null || existingLastUpdateTime == null) return "NEW"
            return if (existingVersionCode == versionCode && existingLastUpdateTime == lastUpdateTime) {
                "UP_TO_DATE"
            } else {
                "UPDATED"
            }
        }
    }
}
