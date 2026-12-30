package com.aiandroid.agent.analyzer

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Persistenza locale offline per mappe app deterministiche (`files/app_maps/`):
 * - `_index.json`: elenco app launcher con stato NEW / UP_TO_DATE / UPDATED
 * - `_status.json`: stato live del crawl (RUNNING / DONE / STOPPED / ERROR / BLOCKED / THERMAL_ABORT)
 * - `<pkg>.json`: grafo schermate/nodi/archi/capability L0 conforme a `specs/app_map_v1.schema.json`
 */
class AppMapRepository(private val context: Context) {

    data class MapMeta(
        val packageName: String,
        val versionCode: Long,
        val lastUpdateTime: Long,
        val capturedAt: String,
    )

    fun appMapsDir(): File {
        val dir = context.getExternalFilesDir("app_maps") ?: File(context.filesDir, "app_maps")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun indexFile(): File = File(appMapsDir(), "_index.json")

    fun statusFile(): File = File(appMapsDir(), "_status.json")

    fun mapFile(packageName: String): File = File(appMapsDir(), "${sanitizePkg(packageName)}.json")

    fun readMapMeta(packageName: String): MapMeta? {
        val f = mapFile(packageName)
        if (!f.isFile || !f.canRead()) return null
        return runCatching {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            MapMeta(
                packageName = root.optString("package_name", packageName),
                versionCode = root.optLong("version_code", -1L),
                lastUpdateTime = root.optLong("last_update_time", -1L),
                capturedAt = root.optString("captured_at", ""),
            )
        }.getOrNull()
    }

    fun saveIndex(json: JSONObject): File {
        val f = indexFile()
        writeAtomic(f, json.toString(2))
        return f
    }

    fun saveStatus(
        status: String,
        packageName: String,
        screensCount: Int,
        note: String = "",
    ): File {
        val obj = JSONObject().apply {
            put("schema_version", 1)
            put("status", status)
            put("pkg", packageName)
            put("screens_count", screensCount)
            put("note", note)
            put("updated_at", isoUtcNow())
        }
        val f = statusFile()
        writeAtomic(f, obj.toString(2))
        return f
    }

    fun saveAppMap(packageName: String, json: JSONObject): File {
        val f = mapFile(packageName)
        writeAtomic(f, json.toString(2))
        return f
    }

    private fun writeAtomic(target: File, content: String) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        runCatching {
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure {
            runCatching { target.writeText(content, Charsets.UTF_8) }
                .onFailure { e -> Log.e(TAG, "Failed to write ${target.absolutePath}: ${e.message}") }
            runCatching { tmp.delete() }
        }
    }

    companion object {
        private const val TAG = "AppMapRepository"

        private fun sanitizePkg(pkg: String): String =
            pkg.replace(Regex("[^a-zA-Z0-9._-]"), "_")

        fun isoUtcNow(): String {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            return sdf.format(Date())
        }
    }
}
