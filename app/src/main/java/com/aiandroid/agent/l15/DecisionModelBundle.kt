package com.aiandroid.agent.l15

import org.json.JSONObject

data class ClassThreshold(
    val minProb: Double,
    val minMargin: Double,
)

/**
 * Bundle del modello lineare sparso L1.5 (`specs/decision_router_v1.schema.json`).
 * Zero feature hashing: vocabolario esplicito con array primitivi per basso footprint RAM in Process 1.
 */
class DecisionModelBundle(
    val schemaVersion: Int,
    val modelId: String,
    val labels: List<String>,
    val termToIndex: HashMap<String, Int>,
    val idf: FloatArray,
    val bias: FloatArray,
    val weightIndices: Array<IntArray>,
    val weightValues: Array<FloatArray>,
    val temperature: Double,
    val negationGuardRegex: Regex,
    val thresholds: Map<String, ClassThreshold>,
    val vocabSize: Int,
    val nonzeroWeights: Int,
) {
    val unknownIndex: Int = labels.indexOf("UNKNOWN")
}

object DecisionModelParser {

    fun parse(jsonText: String): DecisionModelBundle {
        val root = JSONObject(jsonText)
        val schemaVersion = root.getInt("schema_version")
        require(schemaVersion == 1) { "Unsupported decision model schema_version: $schemaVersion" }

        val modelId = root.getString("model_id")
        val temperature = root.getDouble("temperature")
        require(temperature > 0.0) { "Decision model temperature must be > 0, got $temperature" }

        val labelsArr = root.getJSONArray("labels")
        val labels = List(labelsArr.length()) { i -> labelsArr.getString(i) }
        val nClasses = labels.size
        require(nClasses >= 2 && "UNKNOWN" in labels) { "Invalid labels array in $modelId" }

        val negRegexStr = root.getString("negation_guard_regex")
        val negRegex = Regex(negRegexStr, setOf(RegexOption.IGNORE_CASE))

        val thresholdsObj = root.getJSONObject("thresholds")
        val thresholds = HashMap<String, ClassThreshold>()
        for (lbl in labels) {
            if (lbl == "UNKNOWN") continue
            val tObj = thresholdsObj.getJSONObject(lbl)
            thresholds[lbl] = ClassThreshold(
                minProb = tObj.getDouble("min_prob"),
                minMargin = tObj.getDouble("min_margin"),
            )
        }

        val termsArr = root.getJSONArray("terms")
        val vocabSize = termsArr.length()
        val termToIndex = HashMap<String, Int>(vocabSize * 2)
        for (i in 0 until vocabSize) {
            termToIndex[termsArr.getString(i)] = i
        }

        val idfArr = root.getJSONArray("idf")
        require(idfArr.length() == vocabSize) { "idf length (${idfArr.length()}) != terms length ($vocabSize)" }
        val idf = FloatArray(vocabSize) { i -> idfArr.getDouble(i).toFloat() }

        val biasArr = root.getJSONArray("bias")
        require(biasArr.length() == nClasses) { "bias length (${biasArr.length()}) != labels length ($nClasses)" }
        val bias = FloatArray(nClasses) { i -> biasArr.getDouble(i).toFloat() }

        val swArr = root.getJSONArray("sparse_weights")
        require(swArr.length() == nClasses) { "sparse_weights length (${swArr.length()}) != labels length ($nClasses)" }

        var totalNz = 0
        val weightIndices = Array(nClasses) { c ->
            val clsArr = swArr.getJSONArray(c)
            totalNz += clsArr.length()
            IntArray(clsArr.length()) { j ->
                val idx = clsArr.getJSONArray(j).getInt(0)
                require(idx in 0 until vocabSize) { "Weight term index out of bounds: $idx" }
                idx
            }
        }
        val weightValues = Array(nClasses) { c ->
            val clsArr = swArr.getJSONArray(c)
            FloatArray(clsArr.length()) { j ->
                clsArr.getJSONArray(j).getDouble(1).toFloat()
            }
        }

        return DecisionModelBundle(
            schemaVersion = schemaVersion,
            modelId = modelId,
            labels = labels,
            termToIndex = termToIndex,
            idf = idf,
            bias = bias,
            weightIndices = weightIndices,
            weightValues = weightValues,
            temperature = temperature,
            negationGuardRegex = negRegex,
            thresholds = thresholds,
            vocabSize = vocabSize,
            nonzeroWeights = totalNz,
        )
    }
}
