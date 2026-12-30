package com.aiandroid.agent.l15

import android.os.SystemClock
import java.text.Normalizer
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Classificatore lineare multinomiale sparso L1.5 (char_wb 3..5 + word 1..2 n-gram, TF-IDF sublinear + L2).
 * Replica 1:1 la pipeline di `tools/decision_model/train_router.py`.
 */
object IntentClassifier {

    private val NON_ALNUM_RE = Regex("[^a-z0-9]+")
    private val MULTI_SPACE_RE = Regex("\\s+")

    data class ClassificationResult(
        val norm: String,
        val top1Label: String,
        val top1Prob: Double,
        val margin: Double,
        val negationBlocked: Boolean,
        val accepted: Boolean,
        val finalLabel: String,
        val reason: String,
        val probs: DoubleArray,
        val latencyMs: Long,
    )

    /**
     * Identico a `normalize_text()` in Python: lowercase -> NFD -> strip Mn -> non-[a-z0-9] to space.
     */
    fun normalizeText(text: String): String {
        val low = text.lowercase(Locale.ROOT)
        val nfd = Normalizer.normalize(low, Normalizer.Form.NFD)
        val sb = StringBuilder(nfd.length)
        for (i in nfd.indices) {
            val ch = nfd[i]
            if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
                sb.append(ch)
            }
        }
        val cleaned = NON_ALNUM_RE.replace(sb.toString(), " ")
        return MULTI_SPACE_RE.replace(cleaned, " ").trim()
    }

    fun extractFeatureCounts(normText: String): HashMap<String, Int> {
        val counts = HashMap<String, Int>(64)
        if (normText.isEmpty()) return counts

        val tokens = normText.split(' ')
        for (t in tokens) {
            val k = "w:$t"
            counts[k] = (counts[k] ?: 0) + 1
        }
        for (i in 0 until tokens.size - 1) {
            val k = "w:${tokens[i]} ${tokens[i + 1]}"
            counts[k] = (counts[k] ?: 0) + 1
        }
        for (t in tokens) {
            if (t.length < 2) continue
            val padded = " $t "
            val pLen = padded.length
            for (n in 3..5) {
                if (pLen < n) continue
                for (j in 0..pLen - n) {
                    val k = "c:${padded.substring(j, j + n)}"
                    counts[k] = (counts[k] ?: 0) + 1
                }
            }
        }
        return counts
    }

    fun classify(bundle: DecisionModelBundle, rawText: String): ClassificationResult {
        val t0 = System.nanoTime()
        val norm = normalizeText(rawText)
        val negBlocked = bundle.negationGuardRegex.containsMatchIn(norm)

        val counts = extractFeatureCounts(norm)
        val vec = HashMap<Int, Double>(counts.size)
        var sqSum = 0.0
        for ((term, cnt) in counts) {
            val idx = bundle.termToIndex[term] ?: continue
            val v = (1.0 + ln(cnt.toDouble())) * bundle.idf[idx].toDouble()
            vec[idx] = v
            sqSum += v * v
        }
        if (sqSum > 0.0) {
            val invNorm = 1.0 / sqrt(sqSum)
            val entries = vec.entries.iterator()
            while (entries.hasNext()) {
                val e = entries.next()
                e.setValue(e.value * invNorm)
            }
        }

        val nClasses = bundle.labels.size
        val logits = DoubleArray(nClasses)
        for (c in 0 until nClasses) {
            var acc = bundle.bias[c].toDouble()
            val idxs = bundle.weightIndices[c]
            val vals = bundle.weightValues[c]
            for (j in idxs.indices) {
                val xv = vec[idxs[j]]
                if (xv != null) {
                    acc += xv * vals[j].toDouble()
                }
            }
            logits[c] = acc / bundle.temperature
        }

        var maxLogit = logits[0]
        for (c in 1 until nClasses) {
            if (logits[c] > maxLogit) maxLogit = logits[c]
        }
        val probs = DoubleArray(nClasses)
        var expSum = 0.0
        for (c in 0 until nClasses) {
            val e = exp(logits[c] - maxLogit)
            probs[c] = e
            expSum += e
        }
        for (c in 0 until nClasses) {
            probs[c] = probs[c] / expSum
        }

        var top1Idx = 0
        var top2Idx = 1
        if (probs[1] > probs[0]) {
            top1Idx = 1
            top2Idx = 0
        }
        for (c in 2 until nClasses) {
            if (probs[c] > probs[top1Idx]) {
                top2Idx = top1Idx
                top1Idx = c
            } else if (probs[c] > probs[top2Idx]) {
                top2Idx = c
            }
        }

        val top1Label = bundle.labels[top1Idx]
        val top1Prob = probs[top1Idx]
        val margin = top1Prob - probs[top2Idx]

        val accepted: Boolean
        val finalLabel: String
        val reason: String
        when {
            negBlocked -> {
                accepted = false
                finalLabel = "UNKNOWN"
                reason = "NEGATION_GUARD"
            }
            top1Label == "UNKNOWN" -> {
                accepted = false
                finalLabel = "UNKNOWN"
                reason = "PREDICTED_UNKNOWN"
            }
            else -> {
                val thr = bundle.thresholds[top1Label]
                if (thr != null && top1Prob >= thr.minProb && margin >= thr.minMargin) {
                    accepted = true
                    finalLabel = top1Label
                    reason = "ACCEPTED"
                } else {
                    accepted = false
                    finalLabel = "UNKNOWN"
                    reason = if (thr == null || top1Prob < thr.minProb) "LOW_CONFIDENCE" else "LOW_MARGIN"
                }
            }
        }

        val latencyMs = (System.nanoTime() - t0) / 1_000_000L
        return ClassificationResult(
            norm = norm,
            top1Label = top1Label,
            top1Prob = top1Prob,
            margin = margin,
            negationBlocked = negBlocked,
            accepted = accepted,
            finalLabel = finalLabel,
            reason = reason,
            probs = probs,
            latencyMs = latencyMs,
        )
    }
}
