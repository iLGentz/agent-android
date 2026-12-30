package com.aiandroid.agent.analyzer

import android.util.Log
import com.aiandroid.agent.accessibility.AgentAccessibilityService
import com.aiandroid.agent.core.Guardrails
import com.aiandroid.agent.core.KillSwitch
import com.aiandroid.agent.core.SystemHealthMonitor
import com.aiandroid.agent.l0.L0SystemRouter
import com.aiandroid.agent.perception.RawUiNode
import com.aiandroid.agent.perception.UiPruner
import com.aiandroid.agent.perception.UiSnapshot
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Crawler deterministico offline per generare `files/app_maps/<pkg>.json` (0 MiB RAM LLM):
 * - Esplorazione depth-limited (`maxDepth = 3`, `maxScreens` 5..25) con dedup su `ui_hash`.
 * - Hard stop-list anti-danno + riuso `Guardrails`: mai clicca invia/elimina/paga/logout/allow/install/ecc.
 * - Mai digita testo in campi `editable` (li cataloga soltanto).
 * - Confinamento rigoroso al package target + monitor termico/KillSwitch.
 */
class AppCrawler(
    private val l0Router: L0SystemRouter,
    private val healthMonitor: SystemHealthMonitor,
    private val scanner: AppScanner,
    private val repo: AppMapRepository,
) {
    data class CrawlResult(
        val status: String, // DONE | STOPPED | THERMAL_ABORT | BLOCKED | ERROR
        val packageName: String,
        val screensCount: Int,
        val edgesCount: Int,
        val blockedCount: Int,
        val mapPath: String,
        val notes: List<String>,
        val detail: String,
    )

    private data class TapCandidate(
        val node: RawUiNode,
        val selectorKey: String,
        val resId: String,
        val text: String,
        val contentDesc: String,
        val boundsRel: DoubleArray,
        val role: String,
        val score: Int,
    )

    suspend fun crawl(
        targetPackage: String,
        maxScreensRaw: Int = DEFAULT_MAX_SCREENS,
        onLog: (String) -> Unit,
    ): CrawlResult {
        val pkgCheck = Guardrails.checkPackageAndWindow(targetPackage)
        if (!pkgCheck.allowed) {
            repo.saveStatus("BLOCKED", targetPackage, 0, pkgCheck.reason)
            return CrawlResult("BLOCKED", targetPackage, 0, 0, 0, "", emptyList(), pkgCheck.reason)
        }

        val a11y = AgentAccessibilityService.getInstance()
        if (a11y == null) {
            repo.saveStatus("ERROR", targetPackage, 0, "ACCESSIBILITY_NOT_CONNECTED")
            return CrawlResult("ERROR", targetPackage, 0, 0, 0, "", emptyList(), "ACCESSIBILITY_NOT_CONNECTED")
        }

        val maxScreens = maxScreensRaw.coerceIn(MIN_MAX_SCREENS, MAX_MAX_SCREENS)
        val (appMeta, l0Caps) = scanner.getAppInfoForMap(targetPackage)
        val appLabel = appMeta?.appLabel ?: targetPackage
        val versionCode = appMeta?.versionCode ?: 0L
        val lastUpdateTime = appMeta?.lastUpdateTime ?: 0L
        val (screenW, screenH) = a11y.getScreenMetrics()

        repo.saveStatus("RUNNING", targetPackage, 0, "LAUNCHING")
        onLog("Analyzer: launch $targetPackage (maxScreens=$maxScreens, maxDepth=$MAX_DEPTH)")

        val launch = l0Router.launchPackage(targetPackage)
        if (!launch.ok) {
            repo.saveStatus("ERROR", targetPackage, 0, "LAUNCH_FAILED:${launch.detail}")
            return CrawlResult("ERROR", targetPackage, 0, 0, 0, "", emptyList(), "LAUNCH_FAILED:${launch.detail}")
        }
        val ready = a11y.awaitPackageReady(listOf(targetPackage), timeoutMs = 4500L)
        onLog("Analyzer: packageReady=$ready")

        val screens = LinkedHashMap<String, JSONObject>()
        val edges = ArrayList<JSONObject>()
        val blockedNodes = ArrayList<JSONObject>()
        val blockedSeen = HashSet<String>()
        val visitedActions = HashSet<String>()
        val notes = LinkedHashSet<String>()
        var finalStatus = "DONE"
        var finalNote = ""

        fun recordScreenIfNew(snap: UiSnapshot) {
            val hash = snap.uiHash
            if (hash in screens) return
            val nodesArr = JSONArray()
            val allNodes = flattenVisible(snap.rawRoots)
            var passwordFound = false
            var loginHits = 0
            var nodeCount = 0

            for (n in allNodes) {
                if (nodeCount >= MAX_NODES_PER_SCREEN) break
                val shortRes = n.resourceId.substringAfter(":id/", n.resourceId)
                val isSignificant = n.clickable || n.editable || n.scrollable || n.checkable ||
                    n.text.isNotBlank() || n.contentDesc.isNotBlank()
                if (!isSignificant) continue
                if (n.password) passwordFound = true

                val cleanText = if (n.password) "***" else UiPruner.sanitizeText(n.text, 80)
                val cleanDesc = if (n.password) "***" else UiPruner.sanitizeText(n.contentDesc, 80)
                val low = "$cleanText $cleanDesc $shortRes".lowercase(Locale.ROOT)
                if (LOGIN_HINT_WORDS.any { it in low }) loginHits++

                val bRel = normalizeBoundsRel(n.bounds.left, n.bounds.top, n.bounds.right, n.bounds.bottom, snap.screenWidth, snap.screenHeight)
                val role = inferRole(n)
                nodesArr.put(JSONObject().apply {
                    put("role", role)
                    put("res_id", n.resourceId)
                    put("text", cleanText)
                    put("content_desc", cleanDesc)
                    put("class_name", n.className)
                    put("clickable", n.clickable)
                    put("editable", n.editable)
                    put("scrollable", n.scrollable)
                    put("enabled", n.enabled)
                    put("bounds_rel", JSONArray(bRel.toList()))
                })
                nodeCount++
            }

            if (snap.opaqueMarkers.isNotEmpty()) notes.add("OPAQUE_SURFACE")
            if (passwordFound || loginHits >= 3) notes.add("LOGIN_WALL")
            if ("permissioncontroller" in snap.packageName.lowercase(Locale.ROOT)) notes.add("PERMISSION_DIALOG")

            val prunedTrunc = if (snap.prunedText.length > 2048) snap.prunedText.take(2048) else snap.prunedText
            val screenObj = JSONObject().apply {
                put("class_name", snap.windowTitle.ifEmpty { snap.packageName })
                put("opaque_markers", JSONArray(snap.opaqueMarkers))
                put("pruned_dsl", prunedTrunc)
                put("nodes", nodesArr)
            }
            screens[hash] = screenObj
            repo.saveStatus("RUNNING", targetPackage, screens.size, "SCREEN:$hash")
            onLog("Analyzer: screen #${screens.size} hash=$hash pkg=${snap.packageName} nodes=$nodeCount")
        }

        fun collectTapCandidates(snap: UiSnapshot): List<TapCandidate> {
            val allNodes = flattenVisible(snap.rawRoots)
            val out = ArrayList<TapCandidate>()
            for (n in allNodes) {
                if (!n.enabled || n.editable) continue
                if (!n.clickable) continue
                if (n.bounds.width() <= 0 || n.bounds.height() <= 0) continue

                val shortRes = n.resourceId.substringAfter(":id/", n.resourceId)
                val cleanText = if (n.password) "***" else UiPruner.sanitizeText(n.text, 64)
                val cleanDesc = if (n.password) "***" else UiPruner.sanitizeText(n.contentDesc, 64)

                // Se il contenitore cliccabile è vuoto, raccogli eventuale label dai figli testuali non cliccabili
                val childLabel = if (cleanText.isEmpty() && cleanDesc.isEmpty()) {
                    collectFirstChildLabel(n)
                } else {
                    ""
                }
                val effText = cleanText.ifEmpty { childLabel }
                val effLabel = effText.ifEmpty { cleanDesc }
                if (effLabel.isEmpty() && shortRes.isEmpty()) continue

                val blockReason = checkAntiDamageNode(effText, cleanDesc, n.resourceId, n.password)
                if (blockReason != null) {
                    val bKey = "${snap.uiHash}|${n.resourceId}|$effText|$cleanDesc"
                    if (blockedSeen.add(bKey)) {
                        blockedNodes.add(JSONObject().apply {
                            put("ui_hash", snap.uiHash)
                            put("role", inferRole(n))
                            put("res_id", n.resourceId)
                            put("text", effText)
                            put("content_desc", cleanDesc)
                            put("reason", blockReason)
                        })
                    }
                    continue
                }

                // Evita bottoni Back/Up che fanno uscire subito dall'app al primo tap
                val lowLbl = effLabel.lowercase(Locale.ROOT)
                if (lowLbl in BACK_NAV_LABELS) continue

                val bRel = normalizeBoundsRel(n.bounds.left, n.bounds.top, n.bounds.right, n.bounds.bottom, snap.screenWidth, snap.screenHeight)
                val selKey = "${n.resourceId}|$effText|$cleanDesc|${bRel[0]},${bRel[1]}"
                var score = 0
                if (shortRes.isNotEmpty()) score += 30
                if (effLabel.isNotEmpty()) score += 20
                if (effLabel.length in 2..28) score += 10
                out.add(
                    TapCandidate(
                        node = n,
                        selectorKey = selKey,
                        resId = n.resourceId,
                        text = effText,
                        contentDesc = cleanDesc,
                        boundsRel = bRel,
                        role = inferRole(n),
                        score = score,
                    )
                )
            }
            return out.sortedByDescending { it.score }
        }

        fun makeEdge(fromHash: String, toHash: String, action: String, cand: TapCandidate?, changedPkg: Boolean): JSONObject =
            JSONObject().apply {
                put("from_hash", fromHash)
                put("to_hash", toHash)
                put("action", action)
                put("selector_hint", JSONObject().apply {
                    put("res_id", cand?.resId ?: "")
                    put("text", cand?.text ?: "")
                    put("content_desc", cand?.contentDesc ?: "")
                    put("bounds_rel", JSONArray((cand?.boundsRel ?: doubleArrayOf(0.0, 0.0, 0.0, 0.0)).toList()))
                })
                put("changed_package", changedPkg)
            }

        suspend fun explore(depth: Int) {
            if (finalStatus != "DONE") return
            if (KillSwitch.isStopped()) {
                notes.add("STOPPED_BY_USER")
                finalStatus = "STOPPED"
                finalNote = KillSwitch.lastStopReason()
                return
            }
            val health = healthMonitor.sample()
            if (health.bigCpuTempC != null && health.bigCpuTempC >= SystemHealthMonitor.BIG_SUSPEND_C) {
                notes.add("THERMAL_ABORT")
                finalStatus = "THERMAL_ABORT"
                finalNote = "BIG=${health.bigCpuTempC}C"
                return
            }
            if (health.bigCpuTempC != null && health.bigCpuTempC >= SystemHealthMonitor.BIG_THROTTLE_C) {
                delay(1500L)
            }

            val curSnap = a11y.captureSnapshot(goal = "", maxBytes = 4096, maxNodes = 48) ?: return
            if (curSnap.packageName != targetPackage) {
                if ("permissioncontroller" in curSnap.packageName.lowercase(Locale.ROOT)) {
                    notes.add("PERMISSION_DIALOG")
                }
                return
            }

            recordScreenIfNew(curSnap)
            if (screens.size >= maxScreens) {
                notes.add("MAX_SCREENS_REACHED")
                return
            }
            if (depth >= MAX_DEPTH) return

            val curHash = curSnap.uiHash
            val candidates = collectTapCandidates(curSnap).take(MAX_TAPS_PER_SCREEN)
            for (cand in candidates) {
                if (finalStatus != "DONE") break
                if (screens.size >= maxScreens) {
                    notes.add("MAX_SCREENS_REACHED")
                    break
                }
                if (KillSwitch.isStopped()) {
                    notes.add("STOPPED_BY_USER")
                    finalStatus = "STOPPED"
                    finalNote = KillSwitch.lastStopReason()
                    break
                }

                val actionKey = "$curHash::${cand.selectorKey}"
                if (!visitedActions.add(actionKey)) continue

                val h = healthMonitor.sample()
                if (h.bigCpuTempC != null && h.bigCpuTempC >= SystemHealthMonitor.BIG_SUSPEND_C) {
                    notes.add("THERMAL_ABORT")
                    finalStatus = "THERMAL_ABORT"
                    finalNote = "BIG=${h.bigCpuTempC}C"
                    break
                }
                if (h.bigCpuTempC != null && h.bigCpuTempC >= SystemHealthMonitor.BIG_THROTTLE_C) {
                    delay(1500L)
                }

                val tapRes = a11y.actionExecutor.tapRawNode(cand.node)
                if (!tapRes.ok) continue
                a11y.awaitUiChange(timeoutMs = STEP_TIMEOUT_MS, settleMs = 300L)

                val nextSnap = a11y.captureSnapshot(goal = "", maxBytes = 4096, maxNodes = 48) ?: continue
                if (nextSnap.packageName != targetPackage) {
                    edges.add(makeEdge(curHash, nextSnap.uiHash, "tap", cand, changedPkg = true))
                    if ("permissioncontroller" in nextSnap.packageName.lowercase(Locale.ROOT)) {
                        notes.add("PERMISSION_DIALOG")
                    }
                    onLog("Analyzer: edge $curHash -> ${nextSnap.packageName} (escaped, BACK)")
                    a11y.actionExecutor.pressBack()
                    a11y.awaitUiChange(timeoutMs = 1200L, settleMs = 250L)
                    if (a11y.currentActivePackage() != targetPackage && !KillSwitch.isStopped()) {
                        l0Router.launchPackage(targetPackage)
                        a11y.awaitPackageReady(listOf(targetPackage), timeoutMs = 3000L)
                    }
                    continue
                }

                val nextHash = nextSnap.uiHash
                if (nextHash != curHash) {
                    val wasNew = nextHash !in screens
                    edges.add(makeEdge(curHash, nextHash, "tap", cand, changedPkg = false))
                    recordScreenIfNew(nextSnap)
                    if (wasNew && screens.size < maxScreens && depth + 1 < MAX_DEPTH) {
                        explore(depth + 1)
                    }
                    // Ritorna indietro al nodo padre
                    if (finalStatus == "DONE" && !KillSwitch.isStopped()) {
                        a11y.actionExecutor.pressBack()
                        a11y.awaitUiChange(timeoutMs = 1200L, settleMs = 250L)
                        val backSnap = a11y.captureSnapshot(goal = "", maxBytes = 4096, maxNodes = 48)
                        if (backSnap != null && backSnap.packageName == targetPackage && backSnap.uiHash != nextHash) {
                            edges.add(makeEdge(nextHash, backSnap.uiHash, "back", null, changedPkg = false))
                        } else if (backSnap == null || backSnap.packageName != targetPackage) {
                            l0Router.launchPackage(targetPackage)
                            a11y.awaitPackageReady(listOf(targetPackage), timeoutMs = 3000L)
                        }
                    }
                }
            }
        }

        try {
            explore(depth = 0)
        } catch (e: kotlinx.coroutines.CancellationException) {
            notes.add("STOPPED_BY_USER")
            finalStatus = "STOPPED"
            finalNote = KillSwitch.lastStopReason().ifEmpty { "CANCELLED" }
        } catch (e: Exception) {
            Log.e(TAG, "Crawler error on $targetPackage", e)
            finalStatus = "ERROR"
            finalNote = e.message ?: e.javaClass.simpleName
        }

        val mapJson = JSONObject().apply {
            put("schema_version", 1)
            put("package_name", targetPackage)
            put("app_label", appLabel)
            put("version_code", versionCode)
            put("last_update_time", lastUpdateTime)
            put("captured_at", AppMapRepository.isoUtcNow())
            put("screen_size", JSONArray(listOf(screenW, screenH)))
            put("l0_capabilities", l0Caps.toJson())
            put("screens", JSONObject().apply {
                for ((h, obj) in screens) put(h, obj)
            })
            put("edges", JSONArray(edges))
            put("blocked_nodes", JSONArray(blockedNodes))
            put("notes", JSONArray(notes.toList()))
        }

        val savedFile = repo.saveAppMap(targetPackage, mapJson)
        repo.saveStatus(finalStatus, targetPackage, screens.size, finalNote.ifEmpty { notes.joinToString(",") })
        runCatching { scanner.scanInstalledLauncherApps() }

        onLog("Analyzer: $finalStatus pkg=$targetPackage screens=${screens.size} edges=${edges.size} blocked=${blockedNodes.size} -> ${savedFile.absolutePath}")
        return CrawlResult(
            status = finalStatus,
            packageName = targetPackage,
            screensCount = screens.size,
            edgesCount = edges.size,
            blockedCount = blockedNodes.size,
            mapPath = savedFile.absolutePath,
            notes = notes.toList(),
            detail = finalNote,
        )
    }

    private fun flattenVisible(roots: List<RawUiNode>): List<RawUiNode> {
        val out = ArrayList<RawUiNode>(96)
        fun dfs(n: RawUiNode) {
            if (!n.visibleToUser) return
            out.add(n)
            for (c in n.children) dfs(c)
        }
        for (r in roots) dfs(r)
        return out
    }

    private fun collectFirstChildLabel(node: RawUiNode): String {
        for (c in node.children) {
            if (!c.visibleToUser || c.clickable || c.password) continue
            val t = UiPruner.sanitizeText(c.text, 64)
            if (t.isNotEmpty()) return t
            val d = UiPruner.sanitizeText(c.contentDesc, 64)
            if (d.isNotEmpty()) return d
            val nested = collectFirstChildLabel(c)
            if (nested.isNotEmpty()) return nested
        }
        return ""
    }

    private fun inferRole(n: RawUiNode): String {
        val s = n.className.substringAfterLast('.')
        return when {
            n.editable -> "INP"
            "Switch" in s || "ToggleButton" in s -> "SWT"
            "CheckBox" in s || "RadioButton" in s -> "CHK"
            "Tab" in s || "NavigationBarItemView" in s -> "TAB"
            "Button" in s -> "BTN"
            n.scrollable -> "SCR"
            "ImageView" in s -> "IMG"
            n.clickable -> "ROW"
            else -> "TXT"
        }
    }

    companion object {
        private const val TAG = "AppCrawler"
        const val DEFAULT_MAX_SCREENS = 12
        const val MIN_MAX_SCREENS = 5
        const val MAX_MAX_SCREENS = 25
        private const val MAX_DEPTH = 3
        private const val MAX_TAPS_PER_SCREEN = 5
        private const val MAX_NODES_PER_SCREEN = 60
        private const val STEP_TIMEOUT_MS = 2000L

        private val BACK_NAV_LABELS = setOf("back", "go back", "navigate up", "indietro", "chiudi", "close", "cancel", "annulla")
        private val LOGIN_HINT_WORDS = listOf("login", "log in", "sign in", "accedi", "registrati", "password")

        private val ANTI_DAMAGE_PHRASES = listOf(
            "sign out", "log out", "cancella dati", "clear data", "factory reset",
        )

        private val ANTI_DAMAGE_WORDS = setOf(
            "invia", "send", "chiama", "call", "dial",
            "elimina", "delete", "rimuovi", "remove",
            "paga", "pay", "buy", "acquista", "abbonati", "subscribe",
            "logout", "esci", "reset", "clear", "conferma", "confirm",
            "disinstalla", "uninstall", "allow", "consenti", "grant",
            "install", "installa", "cancella",
        )

        private val CAMEL_SPLIT_RE = Regex("([a-z])([A-Z])")
        private val TOKEN_SPLIT_RE = Regex("[^a-z0-9]+")

        fun normalizeBoundsRel(
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            screenW: Int,
            screenH: Int,
        ): DoubleArray {
            val w = screenW.coerceAtLeast(1).toDouble()
            val h = screenH.coerceAtLeast(1).toDouble()
            fun clamp4(v: Double): Double =
                ((v.coerceIn(0.0, 1.0)) * 10000.0).roundToLong() / 10000.0
            return doubleArrayOf(
                clamp4(left / w),
                clamp4(top / h),
                clamp4(right / w),
                clamp4(bottom / h),
            )
        }

        /**
         * Ritorna un codice motivo se il nodo è potenzialmente distruttivo o sensibile e NON va mai toccato dal crawler.
         */
        fun checkAntiDamageNode(
            text: String,
            contentDesc: String,
            resourceId: String,
            password: Boolean = false,
        ): String? {
            if (password) return "PASSWORD_FIELD"
            val label = text.ifBlank { contentDesc }.trim()
            if (label.isNotEmpty() && Guardrails.requiresManualConfirmationForTap(label)) {
                return "GUARDRAIL_TAP:$label"
            }

            val shortRes = resourceId.substringAfter(":id/", resourceId)
            val combined = "$text $contentDesc $shortRes"
            val expanded = CAMEL_SPLIT_RE.replace(combined, "$1 $2").lowercase(Locale.ROOT)
            val normalizedSpace = TOKEN_SPLIT_RE.replace(expanded, " ").trim()
            if (normalizedSpace.isEmpty()) return null

            for (phrase in ANTI_DAMAGE_PHRASES) {
                if (Regex("""\b${Regex.escape(phrase)}\b""").containsMatchIn(normalizedSpace)) {
                    return "ANTI_DAMAGE:$phrase"
                }
            }
            val tokens = normalizedSpace.split(' ')
            for (tok in tokens) {
                if (tok in ANTI_DAMAGE_WORDS) {
                    return "ANTI_DAMAGE:$tok"
                }
            }
            return null
        }
    }
}
