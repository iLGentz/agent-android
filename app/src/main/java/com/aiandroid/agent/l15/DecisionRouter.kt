package com.aiandroid.agent.l15

import android.content.Context
import android.util.Log
import java.io.File
import java.security.MessageDigest

/**
 * Router L1.5 (Decision Model Kotlin puro):
 * - Carica `decision_router_v1.json` da `getExternalFilesDir("models")` (seeding automatico dagli assets al primo avvio).
 * - Hot-reload automatico su cambio dimensione/mtime del file esterno (senza ricompilare l'APK).
 * - Modalità: `OFF`, `SHADOW` (solo osservazione), `ACTIVE` (default Fase 3: dispatch L1.5 tra L1 e L2).
 */
class DecisionRouter(private val context: Context) {

    enum class Mode { OFF, SHADOW, ACTIVE }

    data class DecisionOutcome(
        val mode: Mode,
        val classification: IntentClassifier.ClassificationResult,
        val slots: SlotExtractor.ExtractedSlots?,
        val effectiveAccepted: Boolean,
        val effectiveLabel: String,
        val effectiveReason: String,
        val totalLatencyMs: Long,
    )

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var bundle: DecisionModelBundle? = null
    @Volatile
    private var lastFingerprint: String = ""

    fun getMode(): Mode {
        val raw = prefs.getString(KEY_MODE, Mode.ACTIVE.name) ?: Mode.ACTIVE.name
        return runCatching { Mode.valueOf(raw.uppercase()) }.getOrDefault(Mode.ACTIVE)
    }

    fun setMode(mode: Mode) {
        prefs.edit().putString(KEY_MODE, mode.name).apply()
        Log.i(TAG, "L1.5 mode set to ${mode.name}")
    }

    fun externalModelFile(): File {
        val dir = context.getExternalFilesDir("models") ?: File(context.filesDir, "models")
        return File(dir, MODEL_FILENAME)
    }

    private fun appOwnedModelFile(): File {
        val dir = context.getExternalFilesDir("decision_models") ?: File(context.filesDir, "decision_models")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, MODEL_FILENAME)
    }

    private fun resolveActiveFileOrNull(): File? {
        // 1. Override esterno via `adb push` in files/models/ (hot-reload senza rebuild)
        val ext = externalModelFile()
        if (ext.isFile && ext.canRead() && ext.length() > 100L) return ext

        // 2. Copia app-owned in files/decision_models/ (auto-sync se l'asset bundled è cambiato)
        val owned = appOwnedModelFile()
        runCatching {
            val assetBytes = context.assets.open("models/$MODEL_FILENAME").use { it.readBytes() }
            val assetSha = MessageDigest.getInstance("SHA-256").digest(assetBytes).joinToString("") { "%02x".format(it) }
            val prevSha = prefs.getString(KEY_LAST_ASSET_SHA256, null)
            if (!owned.isFile || owned.length() <= 100L || prevSha != assetSha) {
                owned.writeBytes(assetBytes)
                prefs.edit().putString(KEY_LAST_ASSET_SHA256, assetSha).apply()
                Log.i(TAG, "Synced bundled L1.5 model to ${owned.absolutePath} (${owned.length()} B)")
            }
            return owned
        }.onFailure {
            Log.w(TAG, "Sync to ${owned.absolutePath} skipped (${it.message}); will load existing or APK assets")
        }
        if (owned.isFile && owned.canRead() && owned.length() > 100L) return owned
        return null
    }

    private fun fingerprintOf(file: File?): String =
        if (file != null && file.isFile) "${file.absolutePath}:${file.length()}:${file.lastModified()}" else "asset:$MODEL_FILENAME"

    fun reload(): Boolean {
        val file = resolveActiveFileOrNull()
        return runCatching {
            val jsonText = if (file != null) {
                file.readText(Charsets.UTF_8)
            } else {
                context.assets.open("models/$MODEL_FILENAME").bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            val parsed = DecisionModelParser.parse(jsonText)
            bundle = parsed
            lastFingerprint = fingerprintOf(file)
            val src = file?.absolutePath ?: "assets/models/$MODEL_FILENAME"
            Log.i(TAG, "Loaded L1.5 model ${parsed.modelId} from $src: ${parsed.vocabSize} terms, ${parsed.nonzeroWeights} nz weights")
            true
        }.onFailure {
            Log.e(TAG, "Failed to parse L1.5 model: ${it.message}")
            bundle = null
            lastFingerprint = ""
        }.getOrDefault(false)
    }

    fun evaluate(goal: String, installedCheck: (String) -> Boolean): DecisionOutcome? {
        val mode = getMode()
        if (mode == Mode.OFF) return null

        val ext = externalModelFile()
        val candidate = if (ext.isFile && ext.canRead() && ext.length() > 100L) ext else {
            val owned = appOwnedModelFile()
            if (owned.isFile && owned.canRead() && owned.length() > 100L) owned else null
        }
        if (bundle == null || fingerprintOf(candidate) != lastFingerprint) {
            reload()
        }
        val active = bundle ?: return null

        val t0 = System.nanoTime()
        val cls = IntentClassifier.classify(active, goal)
        val slots = if (cls.accepted) {
            SlotExtractor.extract(cls.finalLabel, goal, installedCheck)
        } else {
            null
        }

        val effectiveAccepted = cls.accepted && (slots?.valid == true)
        val effectiveLabel = if (effectiveAccepted) cls.finalLabel else "UNKNOWN"
        val effectiveReason = when {
            !cls.accepted -> cls.reason
            slots == null || !slots.valid -> "SLOT_INVALID:${slots?.reason ?: "NULL"}"
            else -> "ACCEPTED"
        }
        val totalLatencyMs = (System.nanoTime() - t0) / 1_000_000L

        return DecisionOutcome(
            mode = mode,
            classification = cls,
            slots = slots,
            effectiveAccepted = effectiveAccepted,
            effectiveLabel = effectiveLabel,
            effectiveReason = effectiveReason,
            totalLatencyMs = totalLatencyMs,
        )
    }

    fun statusSummary(): String {
        val m = getMode()
        val b = bundle
        return if (b != null) {
            "L1.5:${m.name} ${b.modelId} (${b.vocabSize} terms)"
        } else {
            "L1.5:${m.name} NO_MODEL"
        }
    }

    companion object {
        private const val TAG = "DecisionRouter"
        private const val PREFS_NAME = "l15_router_prefs"
        private const val KEY_MODE = "mode"
        private const val KEY_LAST_ASSET_SHA256 = "last_asset_sha256"
        const val MODEL_FILENAME = "decision_router_v1.json"
    }
}
