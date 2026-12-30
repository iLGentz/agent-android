package com.aiandroid.agent.l1

import com.aiandroid.agent.core.Guardrails
import org.json.JSONArray
import org.json.JSONObject

/**
 * Modelli e parser JSON nativo (org.json, zero dipendenze esterne) per specs/playbook_l1.schema.json (v1.1).
 * Supporta branching dichiarativo (`on_fail: "goto:<step_id>"`, `on_ok: "done" | "goto:<step_id>"`),
 * matching `prefix` su `resource_id`, e matching `fuzzy_tokens` (stop-word IT/EN + sinonimi casa/home)
 * con filtri opzionali (`resource_id_prefix`, `exclude_texts`, `min_y_frac`, `max_y_frac`).
 */
data class PlaybookTrigger(
    val regex: Regex,
    val slots: Map<String, Int>,
)

data class PlaybookLaunch(
    val type: String, // none | package | view_uri | component
    val packageName: String?,
    val uriTemplate: String?,
    val component: String?,
    val waitReadyMs: Long,
)

sealed class PlaybookSelector {
    data class ResourceId(val value: String, val match: String) : PlaybookSelector() // exact | suffix | prefix
    data class DescOrText(
        val text: String?,
        val desc: String?,
        val match: String, // exact | contains | regex | fuzzy_tokens
        val ignoreCase: Boolean,
        val resourceIdPrefix: String? = null,
        val excludeTexts: List<String> = emptyList(),
        val minYFrac: Double? = null,
        val maxYFrac: Double? = null,
    ) : PlaybookSelector()
    data class ClassContext(
        val className: String,
        val clickable: Boolean?,
        val editable: Boolean?,
        val checkable: Boolean?,
        val checked: Boolean?,
        val selected: Boolean?,
        val scrollable: Boolean?,
        val parentResourceId: String?,
        val parentClassName: String?,
        val siblingTextContains: String?,
        val indexInParent: Int?,
    ) : PlaybookSelector()
    data class RelativeBounds(val xFrac: Double, val yFrac: Double, val tolerance: Double) : PlaybookSelector()
}

data class PlaybookStep(
    val id: String,
    val action: String, // tap | type | scroll | back | wait_ui | l0_intent | media_key | assert
    val selectors: List<PlaybookSelector>,
    val textTemplate: String?,
    val submitEnter: Boolean,
    val scrollDir: String?,
    val mediaKey: String?,
    val waitEventMs: Long,
    val optional: Boolean,
    val onOk: String,   // next | done | goto:<step_id>
    val onFail: String, // abort | fallback_l2 | skip | goto:<step_id>
)

data class Playbook(
    val schemaVersion: Int,
    val id: String,
    val name: String,
    val description: String,
    val priority: Int,
    val targetPackages: List<String>,
    val triggers: List<PlaybookTrigger>,
    val requiresConfirmation: Boolean,
    val maxSteps: Int,
    val launch: PlaybookLaunch?,
    val steps: List<PlaybookStep>,
)

object PlaybookParser {

    // Limite definizioni statiche (con rami goto mutuamente esclusivi); a runtime vige sempre Guardrails.MAX_STEPS (8)
    private const val MAX_STATIC_STEP_DEFS = 16

    fun parse(jsonText: String): Playbook {
        val root = JSONObject(jsonText)
        val schemaVersion = root.getInt("schema_version")
        require(schemaVersion == 1) { "Unsupported playbook schema_version: $schemaVersion" }

        val id = root.getString("id")
        val name = root.getString("name")
        val description = root.optString("description", "")
        val priority = root.optInt("priority", 100)
        val targetPackages = root.getJSONArray("target_packages").toStringList()
        require(targetPackages.isNotEmpty()) { "Playbook $id: target_packages empty" }

        val triggers = parseTriggers(root.getJSONArray("triggers"))
        val requiresConfirmation = root.getBoolean("requires_confirmation")
        val maxSteps = root.getInt("max_steps").coerceIn(1, Guardrails.MAX_STEPS)
        val launch = root.optJSONObject("launch")?.let { parseLaunch(it) }
        val steps = parseSteps(root.getJSONArray("steps"))
        require(steps.size <= MAX_STATIC_STEP_DEFS) { "Playbook $id exceeds max step definitions ($MAX_STATIC_STEP_DEFS)" }

        return Playbook(
            schemaVersion = schemaVersion,
            id = id,
            name = name,
            description = description,
            priority = priority,
            targetPackages = targetPackages,
            triggers = triggers,
            requiresConfirmation = requiresConfirmation,
            maxSteps = maxSteps,
            launch = launch,
            steps = steps,
        )
    }

    private fun parseTriggers(arr: JSONArray): List<PlaybookTrigger> {
        val out = ArrayList<PlaybookTrigger>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val re = Regex(obj.getString("regex"), setOf(RegexOption.IGNORE_CASE))
            val slotsMap = HashMap<String, Int>()
            val slotsObj = obj.optJSONObject("slots")
            if (slotsObj != null) {
                val keys = slotsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    slotsMap[k] = slotsObj.getInt(k)
                }
            }
            out.add(PlaybookTrigger(re, slotsMap))
        }
        return out
    }

    private fun parseLaunch(obj: JSONObject): PlaybookLaunch = PlaybookLaunch(
        type = obj.getString("type"),
        packageName = obj.optString("package", "").takeIf { it.isNotEmpty() },
        uriTemplate = obj.optString("uri_template", "").takeIf { it.isNotEmpty() },
        component = obj.optString("component", "").takeIf { it.isNotEmpty() },
        waitReadyMs = obj.optLong("wait_ready_ms", 2000L).coerceIn(200L, 5000L),
    )

    private fun parseSteps(arr: JSONArray): List<PlaybookStep> {
        val out = ArrayList<PlaybookStep>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val selectorsArr = obj.optJSONArray("selectors")
            val selectors = if (selectorsArr != null) parseSelectors(selectorsArr) else emptyList()
            out.add(
                PlaybookStep(
                    id = obj.getString("id"),
                    action = obj.getString("action"),
                    selectors = selectors,
                    textTemplate = obj.optString("text_template", "").takeIf { it.isNotEmpty() },
                    submitEnter = obj.optBoolean("submit_enter", false),
                    scrollDir = obj.optString("scroll_dir", "").takeIf { it.isNotEmpty() },
                    mediaKey = obj.optString("media_key", "").takeIf { it.isNotEmpty() },
                    waitEventMs = obj.optLong("wait_event_ms", 1500L).coerceIn(200L, 3500L),
                    optional = obj.optBoolean("optional", false),
                    onOk = obj.optString("on_ok", "next"),
                    onFail = obj.optString("on_fail", "fallback_l2"),
                )
            )
        }
        return out
    }

    private fun parseSelectors(arr: JSONArray): List<PlaybookSelector> {
        val out = ArrayList<PlaybookSelector>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val sel = when (val strat = obj.getString("strategy")) {
                "resource_id" -> PlaybookSelector.ResourceId(
                    value = obj.getString("value"),
                    match = obj.optString("match", "suffix"),
                )
                "desc_or_text" -> PlaybookSelector.DescOrText(
                    text = obj.optString("text", "").takeIf { it.isNotEmpty() },
                    desc = obj.optString("desc", "").takeIf { it.isNotEmpty() },
                    match = obj.optString("match", "contains"),
                    ignoreCase = obj.optBoolean("ignore_case", true),
                    resourceIdPrefix = obj.optString("resource_id_prefix", "").takeIf { it.isNotEmpty() },
                    excludeTexts = obj.optJSONArray("exclude_texts")?.toStringList().orEmpty(),
                    minYFrac = obj.optNullableDouble("min_y_frac"),
                    maxYFrac = obj.optNullableDouble("max_y_frac"),
                )
                "class_context" -> PlaybookSelector.ClassContext(
                    className = obj.getString("class_name"),
                    clickable = obj.optNullableBoolean("clickable"),
                    editable = obj.optNullableBoolean("editable"),
                    checkable = obj.optNullableBoolean("checkable"),
                    checked = obj.optNullableBoolean("checked"),
                    selected = obj.optNullableBoolean("selected"),
                    scrollable = obj.optNullableBoolean("scrollable"),
                    parentResourceId = obj.optString("parent_resource_id", "").takeIf { it.isNotEmpty() },
                    parentClassName = obj.optString("parent_class_name", "").takeIf { it.isNotEmpty() },
                    siblingTextContains = obj.optString("sibling_text_contains", "").takeIf { it.isNotEmpty() },
                    indexInParent = if (obj.has("index_in_parent")) obj.getInt("index_in_parent") else null,
                )
                "relative_bounds" -> PlaybookSelector.RelativeBounds(
                    xFrac = obj.getDouble("x_frac"),
                    yFrac = obj.getDouble("y_frac"),
                    tolerance = obj.optDouble("tolerance", 0.08),
                )
                else -> throw IllegalArgumentException("Unknown selector strategy: $strat")
            }
            out.add(sel)
        }
        return out
    }

    private fun JSONArray.toStringList(): List<String> =
        List(length()) { idx -> getString(idx) }

    private fun JSONObject.optNullableBoolean(key: String): Boolean? =
        if (has(key) && !isNull(key)) getBoolean(key) else null

    private fun JSONObject.optNullableDouble(key: String): Double? =
        if (has(key) && !isNull(key)) getDouble(key) else null
}
