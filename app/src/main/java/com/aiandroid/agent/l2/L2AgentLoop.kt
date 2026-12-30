package com.aiandroid.agent.l2

import android.util.Log
import com.aiandroid.agent.accessibility.AgentAccessibilityService
import com.aiandroid.agent.core.ConfirmationBridge
import com.aiandroid.agent.core.Guardrails
import com.aiandroid.agent.core.JsonlLogger
import com.aiandroid.agent.core.KillSwitch
import com.aiandroid.agent.core.PreferredAppsStore
import com.aiandroid.agent.core.SystemHealthMonitor
import com.aiandroid.agent.l0.L0SystemRouter
import com.aiandroid.agent.l1.PlaybookEngine
import com.aiandroid.agent.perception.SnapshotRegistry
import com.aiandroid.agent.perception.UiPruner
import com.aiandroid.agent.perception.UiSnapshot
import com.aiandroid.agent.shell.PrivilegedExecutor
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Loop di esecuzione L2 (Process 1 <-> Process 2 su Unix Domain Socket):
 * - Gestione `parse_intent` per goal ambigui da Home/Launcher.
 * - Loop stateless <= MAX_STEPS (8) con snapshot_id, invalidazione e cancel out-of-band su cambio finestra.
 * - Protezione loop (`ui_hash` / azioni ripetute), surface opache, thermal throttling dinamico e crash/lmkd recovery.
 * - Logging JSONL dettagliato di ogni step L2 (per promozione futura a Playbook L1).
 */
class L2AgentLoop(
    private val workerManager: WorkerProcessManager,
    private val l0Router: L0SystemRouter,
    private val privileged: PrivilegedExecutor,
    private val healthMonitor: SystemHealthMonitor,
    private val jsonlLogger: JsonlLogger,
    private val preferredApps: PreferredAppsStore,
) {
    data class L2RunResult(
        val status: String, // OK | FAILED | BLOCKED | CANCELLED | LOOP_ABORT | THERMAL_ABORT | LOW_MEMORY
        val detail: String,
        val stepsExecuted: Int,
        val lastSnapshot: UiSnapshot? = null,
    )

    private val reqSeq = AtomicLong(1L)

    suspend fun execute(
        goal: String,
        fromL1Fallback: Boolean,
        stepsAlreadyUsed: Int,
        onSmartNavIntent: (suspend (dest: String) -> PlaybookEngine.PlaybookRunResult?)? = null,
        onStepLog: (String) -> Unit,
    ): L2RunResult {
        val startHealth = healthMonitor.sample()
        if (startHealth.thermalLevel == SystemHealthMonitor.ThermalLevel.SUSPEND_L2) {
            workerManager.unloadModel()
            return L2RunResult("THERMAL_ABORT", "BIG=${startHealth.bigCpuTempC}°C BAT=${startHealth.batteryTempC}°C", 0)
        }
        if (!startHealth.l2MemoryOk && !workerManager.isProcessAlive()) {
            return L2RunResult("LOW_MEMORY", "MemAvailable=${startHealth.memAvailableMb}MiB SwapFree=${startHealth.swapFreeMb}MiB", 0)
        }

        val bootRes = workerManager.ensureStarted()
        if (bootRes.isFailure) {
            return L2RunResult("FAILED", "WORKER_START_FAIL:${bootRes.exceptionOrNull()?.message}", 0)
        }

        val a11y = AgentAccessibilityService.getInstance()
        val history = ArrayList<JSONObject>(8)
        val loopDetector = Guardrails.LoopDetector()
        var stepsDone = 0
        val budgetSteps = (Guardrails.MAX_STEPS - stepsAlreadyUsed).coerceAtLeast(1)
        var lastSnapshot: UiSnapshot? = null

        // Fase A: controlla il package REALE in foreground (mai solo lo stato cached)
        val livePkg = a11y?.currentActivePackage() ?: SnapshotRegistry.currentForegroundPackage()
        val onOwnConsole = livePkg == "com.aiandroid.agent"
        val onNeutralScreen = onOwnConsole || livePkg.contains("launcher") || livePkg == "unknown"
        if (!fromL1Fallback && onNeutralScreen) {
            if (KillSwitch.isStopped()) {
                return L2RunResult("CANCELLED", KillSwitch.lastStopReason(), 0)
            }
            val piHealth = healthMonitor.sample()
            val reqId = "pi-${reqSeq.getAndIncrement()}"
            onStepLog("L2 parse_intent($reqId) [fg=$livePkg domain=parse_intent] t=${piHealth.recommendedThreads} mask=${piHealth.recommendedCpuMask}...")
            val piResp = callInferWithRecovery(
                reqId = reqId,
                snapshotId = 0L,
                mode = "parse_intent",
                domain = "parse_intent",
                goal = goal,
                uiTree = "",
                history = emptyList(),
                health = piHealth,
                timeoutMs = 45_000,
                cancelOnWindowChange = false,
            )
            logL2Step(goal, "parse_intent", null, piResp, piHealth, execOk = piResp.ok)

            if (!piResp.ok) {
                if (piResp.errorCode == "ERR_CANCELLED") {
                    return L2RunResult("CANCELLED", KillSwitch.lastStopReason().ifEmpty { "ERR_CANCELLED" }, 0)
                }
                if (piResp.errorCode == "ERR_LOW_MEMORY") {
                    return L2RunResult("LOW_MEMORY", piResp.errorMessage, 0)
                }
                if (onOwnConsole) {
                    postTaskMemoryHygiene()
                    return L2RunResult("FAILED", "PARSE_INTENT_ERR:${piResp.errorCode}", 0)
                }
                onStepLog("L2 parse_intent fallito (${piResp.errorCode}): proseguo con loop UI")
            } else if (piResp.action == "intent" && !piResp.text.isNullOrBlank()) {
                val uri = piResp.text
                onStepLog(
                    "L2 parse_intent -> intent($uri) [domain=${piResp.metrics.domain} load=${piResp.metrics.loadMs}ms " +
                        "pp=${piResp.metrics.prefillMs}ms tg=${piResp.metrics.decodeMs}ms " +
                        "cache=${piResp.metrics.prefixCacheHit}(${piResp.metrics.prefixCacheSource})]"
                )
                if (uri.startsWith("nav:")) {
                    val dest = L0SystemRouter.cleanNavigationDestination(uri.removePrefix("nav:"))
                    val navPkg = l0Router.resolveNavPackage(goal)
                    if (dest.isNotEmpty() && navPkg == "com.here.app.maps" && onSmartNavIntent != null) {
                        onStepLog("L2 nav:$dest -> delega a L1 saved-first")
                        val navRes = onSmartNavIntent.invoke(dest)
                        if (navRes != null && navRes.status != "FALLBACK_L2") {
                            postTaskMemoryHygiene()
                            return L2RunResult(
                                status = navRes.status,
                                detail = "L2_NAV_TO_L1:$dest (${navRes.playbookId}: ${navRes.detail})",
                                stepsExecuted = 1 + navRes.stepsExecuted,
                                lastSnapshot = navRes.lastSnapshot,
                            )
                        }
                        if (navRes != null) {
                            stepsDone += navRes.stepsExecuted
                            onStepLog("L1 nav fallback L2 (${navRes.detail}): continuo su schermata corrente")
                        }
                    } else {
                        val l0Res = l0Router.executeIntentUri(uri)
                        stepsDone++
                        postTaskMemoryHygiene()
                        return L2RunResult(if (l0Res.ok) "OK" else "FAILED", "L2_PARSE_INTENT:$uri (${l0Res.detail})", stepsDone)
                    }
                } else {
                    val l0Res = l0Router.executeIntentUri(uri)
                    stepsDone++
                    history.add(stepHistoryJson(stepsDone, "intent", null, uri, l0Res.ok))
                    if (l0Res.ok && (uri.startsWith("geo:") || uri.startsWith("settings:") || uri.startsWith("media:"))) {
                        postTaskMemoryHygiene()
                        return L2RunResult("OK", "L2_PARSE_INTENT:$uri (${l0Res.detail})", stepsDone)
                    }
                    if (l0Res.ok && uri.startsWith("app:") && a11y != null) {
                        a11y.awaitUiChange(timeoutMs = 2500L, settleMs = 350L)
                    }
                }
            } else {
                onStepLog(
                    "L2 parse_intent -> ${piResp.action} (${piResp.reasonCode}) " +
                        "[load=${piResp.metrics.loadMs}ms pp=${piResp.metrics.prefillMs}ms " +
                        "cache=${piResp.metrics.prefixCacheHit}(${piResp.metrics.prefixCacheSource})]"
                )
                // Non eseguire MAI tap L2 sulla console stessa di Offline Agent
                if (onOwnConsole) {
                    postTaskMemoryHygiene()
                    return L2RunResult("FAILED", "UNMAPPED_FROM_CONSOLE:${piResp.reasonCode}", 0)
                }
            }
        }

        if (a11y == null) {
            postTaskMemoryHygiene()
            return L2RunResult("FAILED", "ACCESSIBILITY_SERVICE_NOT_CONNECTED", stepsDone)
        }

        // Fase B: Loop UI stateless (max_steps <= 8) con stale-node protection e cancel out-of-band
        var staleRetries = 0
        var opaqueNoProgress = 0
        var prevOpaqueHash = ""

        while (stepsDone < budgetSteps) {
            if (KillSwitch.isStopped()) {
                workerManager.cancelActive()
                return L2RunResult("CANCELLED", KillSwitch.lastStopReason(), stepsDone, lastSnapshot)
            }

            val health = healthMonitor.sample()
            if (health.thermalLevel == SystemHealthMonitor.ThermalLevel.SUSPEND_L2) {
                workerManager.unloadModel()
                return L2RunResult("THERMAL_ABORT", "BIG=${health.bigCpuTempC}°C BAT=${health.batteryTempC}°C", stepsDone, lastSnapshot)
            }
            if (!health.l2MemoryOk && !workerManager.isProcessAlive()) {
                return L2RunResult("LOW_MEMORY", "MemAvail=${health.memAvailableMb}MiB SwapFree=${health.swapFreeMb}MiB", stepsDone, lastSnapshot)
            }

            // Cattura snapshot fresco (Accessibility primaria, uiautomator fallback)
            val snap = captureFreshSnapshot(a11y, goal)
                ?: return L2RunResult("FAILED", "SNAPSHOT_UNAVAILABLE", stepsDone, lastSnapshot)
            lastSnapshot = snap

            val pkgCheck = Guardrails.checkPackageAndWindow(snap.packageName, snap.windowTitle)
            if (!pkgCheck.allowed) {
                return L2RunResult("BLOCKED", pkgCheck.reason, stepsDone, snap)
            }
            if (snap.packageName == "com.aiandroid.agent") {
                postTaskMemoryHygiene()
                return L2RunResult("CANCELLED", "RETURNED_TO_AGENT_CONSOLE", stepsDone, snap)
            }

            // Protezione loop su surface opache (WebView/mappe/canvas)
            if (snap.opaqueMarkers.isNotEmpty() && snap.nodeMap.size <= 2) {
                if (snap.uiHash == prevOpaqueHash) {
                    opaqueNoProgress++
                } else {
                    prevOpaqueHash = snap.uiHash
                    opaqueNoProgress = 1
                }
                if (opaqueNoProgress >= 2) {
                    return L2RunResult("LOOP_ABORT", "OPAQUE_SURFACE_STUCK:${snap.opaqueMarkers.first()}", stepsDone, snap)
                }
            } else {
                opaqueNoProgress = 0
            }

            val stepDomain = inferDomainForPackage(snap.packageName)
            val reqId = "r-${reqSeq.getAndIncrement()}"
            onStepLog(
                "L2 step ${stepsDone + 1}/$budgetSteps [$reqId] snap=#${snap.snapshotId} " +
                    "pkg=${snap.packageName} domain=$stepDomain bytes=${snap.prunedText.toByteArray().size} nodes=${snap.nodeMap.size} " +
                    "t=${health.recommendedThreads}/${health.recommendedCpuMask}"
            )

            val resp = callInferWithRecovery(
                reqId = reqId,
                snapshotId = snap.snapshotId,
                mode = "step",
                domain = stepDomain,
                goal = goal,
                uiTree = snap.prunedText,
                history = history,
                health = health,
                timeoutMs = 45_000,
                cancelOnWindowChange = true,
            )

            // Verifica staleness: se nel frattempo la finestra è cambiata, SCARTA la risposta LLM e rigenera snapshot!
            val becameStale = SnapshotRegistry.isStale(snap.snapshotId) || (resp.ok && resp.snapshotId != snap.snapshotId)
            if (becameStale && !KillSwitch.isStopped()) {
                staleRetries++
                onStepLog("L2 snapshot #${snap.snapshotId} STALE durante inferenza (retry $staleRetries/2): scarto risposta e rigenero")
                logL2Step(goal, "step_stale_discarded", snap, resp, health, execOk = false)
                if (staleRetries <= 2) {
                    delay(200L)
                    continue
                }
                return L2RunResult("FAILED", "STALE_SNAPSHOT_LIMIT", stepsDone, snap)
            }

            if (!resp.ok) {
                logL2Step(goal, "step_error", snap, resp, health, execOk = false)
                return when (resp.errorCode) {
                    "ERR_CANCELLED" -> L2RunResult("CANCELLED", KillSwitch.lastStopReason().ifEmpty { "ERR_CANCELLED" }, stepsDone, snap)
                    "ERR_LOW_MEMORY" -> L2RunResult("LOW_MEMORY", resp.errorMessage, stepsDone, snap)
                    else -> L2RunResult("FAILED", "${resp.errorCode}:${resp.errorMessage}", stepsDone, snap)
                }
            }

            onStepLog(
                "L2 -> ${resp.action}(id=${resp.targetId}, text=${resp.text}, rc=${resp.reasonCode}) " +
                    "[domain=${resp.metrics.domain} load=${resp.metrics.loadMs}ms pp=${resp.metrics.prefillMs}ms(${resp.metrics.promptTokens}t) " +
                    "tg=${resp.metrics.decodeMs}ms(${resp.metrics.genTokens}t) cache=${resp.metrics.prefixCacheHit}(${resp.metrics.prefixCacheSource}) rss=${resp.metrics.rssKb / 1024}MiB]"
            )

            // Azioni terminali
            if (resp.action == "done") {
                logL2Step(goal, "step", snap, resp, health, execOk = true)
                postTaskMemoryHygiene()
                return L2RunResult("OK", "L2_DONE:${resp.reasonCode}", stepsDone, snap)
            }
            if (resp.action == "fail") {
                logL2Step(goal, "step", snap, resp, health, execOk = false)
                postTaskMemoryHygiene()
                return L2RunResult("FAILED", "L2_FAIL:${resp.reasonCode}", stepsDone, snap)
            }

            // Loop detection prima dell'esecuzione
            val actionSig = "${resp.action}:${resp.targetId ?: -1}:${resp.text.orEmpty()}"
            val loopReason = loopDetector.recordAndCheck(snap.uiHash, actionSig)
            if (loopReason != null) {
                logL2Step(goal, "step_loop_abort", snap, resp, health, execOk = false)
                postTaskMemoryHygiene()
                return L2RunResult("LOOP_ABORT", loopReason, stepsDone, snap)
            }

            // Esecuzione azione con guardrails
            var execOk = false
            when (resp.action) {
                "tap" -> {
                    val entry = resp.targetId?.let { snap.getNode(it) }
                    if (entry == null) {
                        onStepLog("L2 tap: target_id=${resp.targetId} assente in snapshot #${snap.snapshotId}")
                    } else {
                        if (preferredApps.isMessagingDraftOnly() && Guardrails.isSendButtonLabel(entry.label)) {
                            onStepLog("L2 modalità bozza: tap su '${entry.label}' bloccato (premi tu Invia)")
                            logL2Step(goal, "step_draft_send_blocked", snap, resp, health, execOk = true)
                            postTaskMemoryHygiene()
                            return L2RunResult("OK", "DRAFT_READY_SEND_BLOCKED:${entry.label}", stepsDone, snap)
                        }
                        if (Guardrails.requiresManualConfirmationForTap(entry.label)) {
                            val approved = ConfirmationBridge.requestConfirmation(
                                title = "Conferma tap sensibile (L2)",
                                message = "Confermi tap su \"${entry.label}\" in ${snap.packageName}?",
                            )
                            if (!approved) {
                                logL2Step(goal, "step_confirm_denied", snap, resp, health, execOk = false)
                                return L2RunResult("CANCELLED", "USER_DENIED_TAP:${entry.label}", stepsDone, snap)
                            }
                        }
                        val r = a11y.actionExecutor.tapEntry(entry)
                        execOk = r.ok
                        onStepLog("L2 exec tap([${entry.id}] '${entry.label}') -> ok=${r.ok} via=${r.method}")
                    }
                }
                "type" -> {
                    val entry = resp.targetId?.let { snap.getNode(it) }
                    val txt = resp.text.orEmpty()
                    if (entry != null && txt.isNotEmpty()) {
                        val submitEnter = !(stepDomain == "messaging" && preferredApps.isMessagingDraftOnly())
                        val r = a11y.actionExecutor.typeText(entry.handle, entry.bounds, txt, submitEnter = submitEnter)
                        execOk = r.ok
                        onStepLog("L2 exec type([${entry.id}] '$txt') -> ok=${r.ok} via=${r.method} submit=$submitEnter")
                    }
                }
                "scroll" -> {
                    val dir = resp.text ?: "down"
                    val entry = if (resp.targetId != null && resp.targetId > 0) snap.getNode(resp.targetId) else null
                    val r = a11y.actionExecutor.scroll(entry?.handle, dir, snap.screenWidth, snap.screenHeight)
                    execOk = r.ok
                    onStepLog("L2 exec scroll(id=${resp.targetId ?: 0} $dir) -> ok=${r.ok} via=${r.method}")
                }
                "intent" -> {
                    val uri = resp.text.orEmpty()
                    val r = l0Router.executeIntentUri(uri)
                    execOk = r.ok
                    onStepLog("L2 exec intent('$uri') -> ok=${r.ok} ${r.detail}")
                }
                "back" -> {
                    val r = a11y.actionExecutor.pressBack()
                    execOk = r.ok
                    onStepLog("L2 exec back -> ok=${r.ok}")
                }
            }

            stepsDone++
            history.add(stepHistoryJson(stepsDone, resp.action, resp.targetId, resp.text, execOk))
            logL2Step(goal, "step", snap, resp, health, execOk = execOk)

            a11y.awaitUiChange(timeoutMs = 1700L, settleMs = 250L)
        }

        postTaskMemoryHygiene()
        return L2RunResult("FAILED", "MAX_STEPS_REACHED($budgetSteps)", stepsDone, lastSnapshot)
    }

    /**
     * Esegue inferenza su Process 2 con:
     * - cancel out-of-band automatico se arriva TYPE_WINDOW_STATE_CHANGED durante il decode/prefill
     * - recovery 1 volta se Process 2 viene terminato da `lmkd` o crasha (Process 1 sopravvive sempre)
     */
    private fun callInferWithRecovery(
        reqId: String,
        snapshotId: Long,
        mode: String,
        domain: String,
        goal: String,
        uiTree: String,
        history: List<JSONObject>,
        health: SystemHealthMonitor.HealthSnapshot,
        timeoutMs: Int,
        cancelOnWindowChange: Boolean,
    ): UdsIpcClient.InferResponse {
        val windowChangedFlag = AtomicBoolean(false)
        val listener: (Long, String, String) -> Unit = { _, _, _ ->
            if (cancelOnWindowChange && windowChangedFlag.compareAndSet(false, true)) {
                Log.w(TAG, "Window changed mid-inference ($reqId, snap=#$snapshotId) -> sending out-of-band cancel")
                Thread { workerManager.cancelActive(reqId) }.start()
            }
        }

        if (cancelOnWindowChange) {
            SnapshotRegistry.addWindowChangeListener(listener)
        }
        try {
            var lastErr = ""
            for (attempt in 1..2) {
                try {
                    return workerManager.client.infer(
                        reqId = reqId,
                        snapshotId = snapshotId,
                        mode = mode,
                        goal = goal,
                        uiTree = uiTree,
                        history = history,
                        threads = health.recommendedThreads,
                        cpuMask = health.recommendedCpuMask,
                        timeoutMs = timeoutMs,
                        domain = domain,
                    )
                } catch (e: IOException) {
                    lastErr = e.message ?: "IOException"
                    Log.w(TAG, "Process 2 IPC failure (attempt $attempt/2, possible lmkd kill): $lastErr")
                    if (attempt == 1 && !KillSwitch.isStopped() && !windowChangedFlag.get()) {
                        val restart = workerManager.ensureStarted()
                        if (restart.isSuccess) continue
                        lastErr = "WORKER_RESTART_FAIL:${restart.exceptionOrNull()?.message}"
                    }
                    break
                }
            }
            return UdsIpcClient.InferResponse(
                ok = false,
                reqId = reqId,
                snapshotId = snapshotId,
                errorCode = if (windowChangedFlag.get()) "ERR_CANCELLED" else "ERR_WORKER_DEAD",
                errorMessage = lastErr,
            )
        } finally {
            if (cancelOnWindowChange) {
                SnapshotRegistry.removeWindowChangeListener(listener)
            }
        }
    }

    private suspend fun captureFreshSnapshot(a11y: AgentAccessibilityService, goal: String): UiSnapshot? {
        repeat(4) { attempt ->
            a11y.captureSnapshot(goal = goal)?.let { snap ->
                if (snap.rawRoots.isNotEmpty()) return snap
            }
            if (attempt < 3) delay(250L)
        }
        val xmlRes = privileged.dumpUiXmlFallback()
        if (xmlRes.exitCode == 0 && xmlRes.output.contains("<hierarchy")) {
            val (sw, sh) = a11y.getScreenMetrics()
            val snap = UiPruner.fromUiAutomatorXml(xmlRes.output, sw, sh, goal = goal)
            SnapshotRegistry.publish(snap)
            return snap
        }
        return null
    }

    private fun postTaskMemoryHygiene() {
        val h = healthMonitor.sample()
        if (h.memAvailableMb in 1..1049) {
            Log.i(TAG, "Post-task MemAvailable=${h.memAvailableMb} MiB < 1050 MiB -> proactive worker unload")
            workerManager.unloadModel()
        }
    }

    private fun stepHistoryJson(step: Int, action: String, targetId: Int?, text: String?, ok: Boolean): JSONObject =
        JSONObject().apply {
            put("step", step)
            put("action", action)
            put("target_id", targetId ?: JSONObject.NULL)
            put("text", text ?: JSONObject.NULL)
            put("ok", ok)
        }

    private fun logL2Step(
        goal: String,
        kind: String,
        snap: UiSnapshot?,
        resp: UdsIpcClient.InferResponse,
        health: SystemHealthMonitor.HealthSnapshot,
        execOk: Boolean,
    ) {
        val rec = JSONObject().apply {
            put("ts", System.currentTimeMillis())
            put("tier", "L2")
            put("kind", kind)
            put("goal", goal)
            put("req_id", resp.reqId)
            put("snapshot_id", snap?.snapshotId ?: 0L)
            put("package", snap?.packageName ?: "")
            put("ui_hash", snap?.uiHash ?: "")
            put("ui_tree", snap?.prunedText ?: "")
            put("llm_ok", resp.ok)
            put("action", resp.action)
            put("target_id", resp.targetId ?: JSONObject.NULL)
            put("text", resp.text ?: JSONObject.NULL)
            put("reason_code", resp.reasonCode)
            put("error_code", resp.errorCode)
            put("exec_ok", execOk)
            put("load_ms", resp.metrics.loadMs)
            put("prefill_ms", resp.metrics.prefillMs)
            put("decode_ms", resp.metrics.decodeMs)
            put("prompt_tokens", resp.metrics.promptTokens)
            put("gen_tokens", resp.metrics.genTokens)
            put("prefix_cache_hit", resp.metrics.prefixCacheHit)
            put("prefix_cache_source", resp.metrics.prefixCacheSource)
            put("domain", resp.metrics.domain)
            put("threads", resp.metrics.threads)
            put("worker_rss_kb", resp.metrics.rssKb)
            put("worker_hwm_kb", resp.metrics.hwmKb)
            put("mem_avail_mb", health.memAvailableMb)
            put("big_c", health.bigCpuTempC)
            put("bat_c", health.batteryTempC)
        }
        jsonlLogger.append(rec)
    }

    companion object {
        private const val TAG = "L2AgentLoop"

        fun inferDomainForPackage(packageName: String): String = when (packageName.lowercase()) {
            "com.here.app.maps",
            "app.organicmaps",
            "net.osmand.plus",
            "net.osmand",
            "com.generalmagic.magicearth",
            "com.google.android.apps.maps",
            "com.waze" -> "nav"
            "com.spotify.music",
            "com.google.android.apps.youtube.music",
            "org.videolan.vlc",
            "org.lineageos.twelve",
            "com.maxmpz.audioplayer" -> "music"
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "org.thunderdog.challegram",
            "tw.nekomimi.nekogram",
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.thoughtcrime.securesms",
            "com.android.messaging",
            "com.google.android.apps.messaging",
            "org.fossify.messages" -> "messaging"
            "com.android.settings" -> "settings"
            else -> "general"
        }
    }
}
