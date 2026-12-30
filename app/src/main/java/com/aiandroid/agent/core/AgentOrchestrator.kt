package com.aiandroid.agent.core

import android.content.Context
import android.util.Log
import com.aiandroid.agent.accessibility.AgentAccessibilityService
import com.aiandroid.agent.analyzer.AppCrawler
import com.aiandroid.agent.analyzer.AppMapRepository
import com.aiandroid.agent.analyzer.AppScanner
import com.aiandroid.agent.l0.L0SystemRouter
import com.aiandroid.agent.l1.PlaybookEngine
import com.aiandroid.agent.l1.PlaybookRepository
import com.aiandroid.agent.l15.DecisionRouter
import com.aiandroid.agent.l2.L2AgentLoop
import com.aiandroid.agent.l2.WorkerProcessManager
import com.aiandroid.agent.perception.UiSnapshot
import com.aiandroid.agent.shell.PrivilegedExecutor
import com.aiandroid.agent.voice.OfflineAsrEngine
import com.aiandroid.agent.voice.VoiceCommandCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Orchestrator centrale di Process 1 (Fase 1: L0 + L1 + Guardrails + Telemetry; hook pronto per L2 Fase 3).
 */
class AgentOrchestrator(private val context: Context) {

    data class RunSummary(
        val goal: String,
        val tier: String, // L0 | L1 | L1.5 | L2 | GUARDRAIL | CANCELLED
        val status: String,
        val detail: String,
        val steps: Int,
        val durationMs: Long,
        val health: SystemHealthMonitor.HealthSnapshot,
        val l15Outcome: DecisionRouter.DecisionOutcome? = null,
        val resolvedAction: String = "",
        val resolvedSlots: Map<String, String> = emptyMap(),
        val lastSnapshot: UiSnapshot? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val healthMonitor = SystemHealthMonitor(context)
    val preferredApps = PreferredAppsStore(context)
    val privileged = PrivilegedExecutor(context)
    val l0Router = L0SystemRouter(context, privileged, preferredApps)
    val playbooks = PlaybookRepository(context)
    val playbookEngine = PlaybookEngine(l0Router, privileged, preferredApps)
    val decisionRouter = DecisionRouter(context)
    val jsonlLogger = JsonlLogger(context)
    val workerManager = WorkerProcessManager(context)
    val l2Loop = L2AgentLoop(workerManager, l0Router, privileged, healthMonitor, jsonlLogger, preferredApps)
    val appMapRepo = AppMapRepository(context)
    val appScanner = AppScanner(context, appMapRepo)
    val appCrawler = AppCrawler(l0Router, healthMonitor, appScanner, appMapRepo)
    val asrEngine = OfflineAsrEngine(context)
    val voiceCoordinator = VoiceCommandCoordinator(context, this)

    private val lastState = AtomicReference("IDLE")
    private val logBuffer = ArrayDeque<String>()
    private val stateListeners = CopyOnWriteArrayList<(String, String) -> Unit>()
    private val logListeners = CopyOnWriteArrayList<() -> Unit>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun init() {
        ConfirmationBridge.init(context)
        preferredApps.initDefaultsIfNeeded()
        val pbCount = playbooks.reload()
        decisionRouter.reload()
        // Crea subito files/models con UID dell'app così adb push/cp è sempre leggibile su FUSE Android 11-16
        workerManager.modelsExternalDir()
        scope.launch {
            privileged.init()
            appendLog("Init: playbooks=$pbCount | ${privileged.statusSummary()} | ${preferredApps.summaryLine()} | ${decisionRouter.statusSummary()}")
            notifyState("IDLE", "Ready (L1=$pbCount)")
        }
        KillSwitch.addListener { reason ->
            ConfirmationBridge.resolve(false)
            scope.launch { workerManager.cancelActive() }
            appendLog("KILL SWITCH triggered: $reason")
            notifyState("STOPPED", "Stopped ($reason)")
        }
    }

    fun currentState(): String = lastState.get()

    fun recentLogs(): String = synchronized(logBuffer) { logBuffer.joinToString("\n") }

    fun addStateListener(listener: (state: String, detail: String) -> Unit) {
        stateListeners.add(listener)
    }

    fun removeStateListener(listener: (state: String, detail: String) -> Unit) {
        stateListeners.remove(listener)
    }

    fun addLogListener(listener: () -> Unit) {
        logListeners.add(listener)
    }

    fun removeLogListener(listener: () -> Unit) {
        logListeners.remove(listener)
    }

    fun runAppListScan(onDone: ((List<AppScanner.ScannedApp>) -> Unit)? = null) {
        scope.launch {
            val apps = runCatching { appScanner.scanInstalledLauncherApps() }
                .onFailure { appendLog("AppScanner error: ${it.message}") }
                .getOrDefault(emptyList())
            val up = apps.count { it.status == "UP_TO_DATE" }
            val nw = apps.count { it.status == "NEW" }
            val upd = apps.count { it.status == "UPDATED" }
            appendLog("AppScanner: tot=${apps.size} (NEW=$nw, OK=$up, UPDATED=$upd) -> ${appMapRepo.indexFile().absolutePath}")
            onDone?.invoke(apps)
        }
    }

    fun submitAppAnalysis(
        targetPackage: String,
        maxScreens: Int = AppCrawler.DEFAULT_MAX_SCREENS,
        onDone: ((AppCrawler.CrawlResult) -> Unit)? = null,
    ) {
        val pkg = targetPackage.trim()
        if (pkg.isEmpty()) return
        if (KillSwitch.isTaskActive()) {
            appendLog("Ignorata analisi '$pkg': task già attivo")
            return
        }
        KillSwitch.reset()
        val job = scope.launch {
            notifyState("ANALYZING", pkg)
            appendLog("=== ANALYZE APP: $pkg (maxScreens=$maxScreens) ===")
            val result = try {
                appCrawler.crawl(pkg, maxScreens) { line -> appendLog(line) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                appMapRepo.saveStatus("STOPPED", pkg, 0, KillSwitch.lastStopReason())
                AppCrawler.CrawlResult("STOPPED", pkg, 0, 0, 0, "", listOf("STOPPED_BY_USER"), "CANCELLED")
            } catch (e: Exception) {
                Log.e(TAG, "Analyzer exception", e)
                appMapRepo.saveStatus("ERROR", pkg, 0, e.message ?: e.javaClass.simpleName)
                AppCrawler.CrawlResult("ERROR", pkg, 0, 0, 0, "", emptyList(), e.message ?: e.javaClass.simpleName)
            } finally {
                KillSwitch.endTask()
            }
            appendLog("ANALYZE RESULT [${result.status}] pkg=$pkg screens=${result.screensCount} edges=${result.edgesCount} blocked=${result.blockedCount}")
            notifyState(if (result.status == "STOPPED") "STOPPED" else "IDLE", "ANALYZE:${result.status}")
            onDone?.invoke(result)
        }
        KillSwitch.beginTask(job)
    }

    fun submitGoal(rawGoal: String, onDone: ((RunSummary) -> Unit)? = null) {
        val goal = rawGoal.trim()
        if (goal.isEmpty()) return
        if (KillSwitch.isTaskActive()) {
            appendLog("Ignorato goal '$goal': task già attivo")
            return
        }

        KillSwitch.reset()
        val job = scope.launch {
            val t0 = System.currentTimeMillis()
            val health = healthMonitor.sample()
            notifyState("RUNNING", goal)
            appendLog("=== GOAL: $goal ===")
            appendLog("Health: MemAvail=${health.memAvailableMb}MiB/${health.memTotalMb}MiB BIG=${health.bigCpuTempC}°C BAT=${health.batteryTempC}°C thr=${health.thermalLevel}")

            var summary: RunSummary
            try {
                summary = executePipeline(goal, health, t0)
            } catch (e: kotlinx.coroutines.CancellationException) {
                summary = RunSummary(
                    goal = goal,
                    tier = "CANCELLED",
                    status = "CANCELLED",
                    detail = KillSwitch.lastStopReason().ifEmpty { "COROUTINE_CANCELLED" },
                    steps = 0,
                    durationMs = System.currentTimeMillis() - t0,
                    health = health,
                )
            } catch (e: Exception) {
                Log.e(TAG, "Orchestrator error", e)
                summary = RunSummary(
                    goal = goal,
                    tier = "ERROR",
                    status = "EXCEPTION",
                    detail = e.message ?: e.javaClass.simpleName,
                    steps = 0,
                    durationMs = System.currentTimeMillis() - t0,
                    health = health,
                )
            } finally {
                KillSwitch.endTask()
            }

            appendLog("RESULT [${summary.tier}/${summary.status}] ${summary.detail} (${summary.durationMs}ms, steps=${summary.steps})")
            writeJsonl(summary, summary.lastSnapshot)
            val nextState = if (summary.status == "CANCELLED") "STOPPED" else "IDLE"
            notifyState(nextState, "${summary.tier}:${summary.status}")
            onDone?.invoke(summary)
        }
        KillSwitch.beginTask(job)
    }

    private suspend fun executePipeline(
        goal: String,
        health: SystemHealthMonitor.HealthSnapshot,
        t0: Long,
    ): RunSummary {
        // 0. Guardrail conferma manuale obbligatoria (sempre per chiamate; per messaggi solo se bozza disattivata)
        val draftOnly = preferredApps.isMessagingDraftOnly()
        var manualConfirmedAtStep0 = false
        if (Guardrails.requiresManualConfirmationForGoal(goal, messagingDraftOnly = draftOnly)) {
            appendLog("Guardrail: richiesta conferma manuale per '$goal'")
            val approved = ConfirmationBridge.requestConfirmation(
                title = "Conferma azione sensibile",
                message = "Il comando richiede invio messaggio o chiamata:\n\"$goal\"\n\nConfermi l'esecuzione?",
            )
            if (!approved) {
                return RunSummary(goal, "GUARDRAIL", "DENIED", "MANUAL_CONFIRM_DENIED", 0, System.currentTimeMillis() - t0, health)
            }
            manualConfirmedAtStep0 = true
        }

        if (KillSwitch.isStopped()) {
            return RunSummary(goal, "CANCELLED", "CANCELLED", KillSwitch.lastStopReason(), 0, System.currentTimeMillis() - t0, health)
        }

        // 0b. L1.5 Decision Model (Fase 3: ACTIVE di default, osserva/classifica in ~2-5 ms)
        val l15Outcome = decisionRouter.evaluate(goal) { pkg -> preferredApps.isPackageInstalled(pkg) }
        if (l15Outcome != null) {
            val c = l15Outcome.classification
            val slotsStr = l15Outcome.slots?.slots?.entries?.joinToString(",") { "${it.key}=${it.value}" }.orEmpty()
            appendLog(
                "L1.5[${l15Outcome.mode}] -> ${l15Outcome.effectiveLabel} (top1=${c.top1Label} " +
                    "p=${"%.3f".format(Locale.US, c.top1Prob)} m=${"%.3f".format(Locale.US, c.margin)} " +
                    "${l15Outcome.effectiveReason} slots={$slotsStr} ${l15Outcome.totalLatencyMs}ms)"
            )
        }

        // 1. Livello L0 — System / Intent / Media / Root (priorità massima, salta Perception Layer)
        val l0 = l0Router.tryHandleGoal(goal)
        if (l0.handled) {
            return RunSummary(
                goal = goal,
                tier = "L0",
                status = if (l0.ok) "OK" else "FAILED",
                detail = "${l0.action}: ${l0.detail}",
                steps = 1,
                durationMs = System.currentTimeMillis() - t0,
                health = health,
                l15Outcome = l15Outcome,
                resolvedAction = l0.action,
            )
        }

        // 2. Livello L1 — Static Playbooks JSON esterni (filtra per app esplicita o predefinita)
        var l1Fallback = false
        var stepsFromL1 = 0
        val match = playbooks.matchGoal(goal, preferredApps)
        if (match != null) {
            appendLog("L1 match: playbook=${match.playbook.id} slots=${match.slots}")
            val res = playbookEngine.execute(match, goal) { stepLine -> appendLog(stepLine) }
            if (res.status != "FALLBACK_L2") {
                return RunSummary(
                    goal = goal,
                    tier = "L1",
                    status = res.status,
                    detail = "${res.playbookId}: ${res.detail}",
                    steps = res.stepsExecuted,
                    durationMs = System.currentTimeMillis() - t0,
                    health = health,
                    l15Outcome = l15Outcome,
                    resolvedAction = res.playbookId,
                    resolvedSlots = match.slots,
                    lastSnapshot = res.lastSnapshot,
                )
            }
            l1Fallback = true
            stepsFromL1 = res.stepsExecuted
            appendLog("L1 richiede fallback L2: ${res.detail}")
        }

        // 2.5. Livello L1.5 — Decision Model ACTIVE (gestisce typo/parafrasi senza avviare Process 2)
        if (!l1Fallback && l15Outcome != null &&
            l15Outcome.mode == DecisionRouter.Mode.ACTIVE && l15Outcome.effectiveAccepted
        ) {
            val slots = l15Outcome.slots?.slots.orEmpty()
            when (l15Outcome.effectiveLabel) {
                "NAVIGATE" -> {
                    val dest = slots["dest"].orEmpty()
                    val navPkg = slots["app_override"]?.takeIf { preferredApps.isPackageInstalled(it) }
                        ?: l0Router.resolveNavPackage(goal)
                    if (navPkg == "com.here.app.maps") {
                        val navPb = playbooks.findById("here_wego_navigate")
                        if (navPb != null) {
                            appendLog("L1.5 dispatch -> here_wego_navigate(dest='$dest')")
                            val navMatch = PlaybookRepository.Match(navPb, mapOf("dest" to dest))
                            val res = playbookEngine.execute(navMatch, goal) { stepLine -> appendLog(stepLine) }
                            if (res.status != "FALLBACK_L2") {
                                return RunSummary(
                                    goal = goal,
                                    tier = "L1.5",
                                    status = res.status,
                                    detail = "L1.5_NAV:${res.playbookId}: ${res.detail}",
                                    steps = res.stepsExecuted,
                                    durationMs = System.currentTimeMillis() - t0,
                                    health = health,
                                    l15Outcome = l15Outcome,
                                    resolvedAction = "l15_navigate",
                                    resolvedSlots = slots,
                                    lastSnapshot = res.lastSnapshot,
                                )
                            }
                            l1Fallback = true
                            stepsFromL1 += res.stepsExecuted
                            appendLog("L1.5 nav richiede fallback L2: ${res.detail}")
                        }
                    } else {
                        val l0Res = l0Router.launchViewUri("geo:0,0?q=$dest", targetPackage = navPkg)
                        return RunSummary(
                            goal = goal,
                            tier = "L1.5",
                            status = if (l0Res.ok) "OK" else "FAILED",
                            detail = "L1.5_GEO: ${l0Res.detail}",
                            steps = 1,
                            durationMs = System.currentTimeMillis() - t0,
                            health = health,
                            l15Outcome = l15Outcome,
                            resolvedAction = "l15_geo",
                            resolvedSlots = slots,
                        )
                    }
                }
                "APP_OPEN" -> {
                    val pkg = slots["package"]
                    val alias = slots["app_alias"]
                    val l0Res = if (!pkg.isNullOrBlank()) {
                        l0Router.launchPackage(pkg)
                    } else {
                        l0Router.executeIntentUri("app:${alias.orEmpty()}")
                    }
                    return RunSummary(
                        goal = goal,
                        tier = "L1.5",
                        status = if (l0Res.ok) "OK" else "FAILED",
                        detail = "L1.5_APP_OPEN: ${l0Res.action}: ${l0Res.detail}",
                        steps = 1,
                        durationMs = System.currentTimeMillis() - t0,
                        health = health,
                        l15Outcome = l15Outcome,
                        resolvedAction = "l15_app_open",
                        resolvedSlots = slots,
                    )
                }
                "SETTINGS_OPEN" -> {
                    val key = slots["settings_key"] ?: "main"
                    val l0Res = l0Router.executeIntentUri("settings:$key")
                    return RunSummary(
                        goal = goal,
                        tier = "L1.5",
                        status = if (l0Res.ok) "OK" else "FAILED",
                        detail = "L1.5_SETTINGS_OPEN($key): ${l0Res.detail}",
                        steps = 1,
                        durationMs = System.currentTimeMillis() - t0,
                        health = health,
                        l15Outcome = l15Outcome,
                        resolvedAction = "l15_settings_open",
                        resolvedSlots = slots,
                    )
                }
                "SETTINGS_TOGGLE" -> {
                    val target = slots["target"].orEmpty()
                    val enable = slots["enable"] == "true"
                    val l0Res = when (target) {
                        "wifi" -> l0Router.toggleWifi(enable)
                        "bluetooth" -> l0Router.toggleBluetooth(enable)
                        else -> L0SystemRouter.L0Result(true, false, "unknown_toggle_target", target)
                    }
                    return RunSummary(
                        goal = goal,
                        tier = "L1.5",
                        status = if (l0Res.ok) "OK" else "FAILED",
                        detail = "L1.5_TOGGLE($target=$enable): ${l0Res.action}: ${l0Res.detail}",
                        steps = 1,
                        durationMs = System.currentTimeMillis() - t0,
                        health = health,
                        l15Outcome = l15Outcome,
                        resolvedAction = "l15_settings_toggle",
                        resolvedSlots = slots,
                    )
                }
                "MEDIA_CTRL" -> {
                    val key = slots["media_key"].orEmpty()
                    val l0Res = l0Router.dispatchMediaKey(key)
                    return RunSummary(
                        goal = goal,
                        tier = "L1.5",
                        status = if (l0Res.ok) "OK" else "FAILED",
                        detail = "L1.5_MEDIA($key): ${l0Res.detail}",
                        steps = 1,
                        durationMs = System.currentTimeMillis() - t0,
                        health = health,
                        l15Outcome = l15Outcome,
                        resolvedAction = "l15_media_ctrl",
                        resolvedSlots = slots,
                    )
                }
                "VOLUME_CTRL" -> {
                    val dir = slots["dir"].orEmpty()
                    val l0Res = l0Router.adjustVolumeByName(dir)
                    return RunSummary(
                        goal = goal,
                        tier = "L1.5",
                        status = if (l0Res.ok) "OK" else "FAILED",
                        detail = "L1.5_VOLUME($dir): ${l0Res.detail}",
                        steps = 1,
                        durationMs = System.currentTimeMillis() - t0,
                        health = health,
                        l15Outcome = l15Outcome,
                        resolvedAction = "l15_volume_ctrl",
                        resolvedSlots = slots,
                    )
                }
                "MUSIC_PLAY" -> {
                    val query = slots["query"].orEmpty()
                    val musicPkg = slots["app_override"]?.takeIf { preferredApps.isPackageInstalled(it) }
                        ?: l0Router.resolveMusicPackage(goal)
                    if (musicPkg == "com.spotify.music") {
                        val spPb = playbooks.findById("spotify_search_and_play")
                        if (spPb != null) {
                            appendLog("L1.5 dispatch -> spotify_search_and_play(query='$query')")
                            val spMatch = PlaybookRepository.Match(spPb, mapOf("query" to query))
                            val res = playbookEngine.execute(spMatch, goal) { stepLine -> appendLog(stepLine) }
                            if (res.status != "FALLBACK_L2") {
                                return RunSummary(
                                    goal = goal,
                                    tier = "L1.5",
                                    status = res.status,
                                    detail = "L1.5_MUSIC:${res.playbookId}: ${res.detail}",
                                    steps = res.stepsExecuted,
                                    durationMs = System.currentTimeMillis() - t0,
                                    health = health,
                                    l15Outcome = l15Outcome,
                                    resolvedAction = "l15_music_play",
                                    resolvedSlots = slots,
                                    lastSnapshot = res.lastSnapshot,
                                )
                            }
                            l1Fallback = true
                            stepsFromL1 += res.stepsExecuted
                        }
                    } else if (musicPkg != null) {
                        val launchRes = l0Router.launchPackage(musicPkg)
                        appendLog("L1.5 Music launch($musicPkg): ok=${launchRes.ok}")
                        if (launchRes.ok) {
                            AgentAccessibilityService.getInstance()?.awaitPackageReady(listOf(musicPkg), timeoutMs = 4500L)
                            l1Fallback = true
                            stepsFromL1++
                        }
                    }
                }
                "MSG_DRAFT" -> {
                    // Doppio guardrail typo-safe (se "scrvi un messagio" ha saltato la regex Step 0)
                    if (!preferredApps.isMessagingDraftOnly() && !manualConfirmedAtStep0) {
                        appendLog("Guardrail L1.5: richiesta conferma manuale per '$goal'")
                        val approved = ConfirmationBridge.requestConfirmation(
                            title = "Conferma azione sensibile",
                            message = "Il comando richiede invio messaggio:\n\"$goal\"\n\nConfermi l'esecuzione?",
                        )
                        if (!approved) {
                            return RunSummary(goal, "GUARDRAIL", "DENIED", "MANUAL_CONFIRM_DENIED", 0, System.currentTimeMillis() - t0, health, l15Outcome = l15Outcome)
                        }
                        manualConfirmedAtStep0 = true
                    }
                    val msgPkg = slots["app_override"]?.takeIf { preferredApps.isPackageInstalled(it) }
                        ?: l0Router.resolveMessagingPackage(goal)
                    if (msgPkg == null) {
                        return RunSummary(
                            goal = goal,
                            tier = "L1.5",
                            status = "FAILED",
                            detail = "no_default_messaging_app: Nessuna app Messaggi predefinita: sceglila in 'App predefinite' o specifica l'app (es. su Telegram)",
                            steps = 1,
                            durationMs = System.currentTimeMillis() - t0,
                            health = health,
                            l15Outcome = l15Outcome,
                            resolvedAction = "no_default_messaging_app",
                            resolvedSlots = slots,
                        )
                    }
                    if (msgPkg == "org.telegram.messenger") {
                        val tgPb = playbooks.findById("telegram_draft_message")
                        if (tgPb != null) {
                            appendLog("L1.5 dispatch -> telegram_draft_message(slots=$slots)")
                            val tgMatch = PlaybookRepository.Match(tgPb, slots)
                            val res = playbookEngine.execute(tgMatch, goal) { stepLine -> appendLog(stepLine) }
                            if (res.status != "FALLBACK_L2") {
                                return RunSummary(
                                    goal = goal,
                                    tier = "L1.5",
                                    status = res.status,
                                    detail = "L1.5_MSG:${res.playbookId}: ${res.detail}",
                                    steps = res.stepsExecuted,
                                    durationMs = System.currentTimeMillis() - t0,
                                    health = health,
                                    l15Outcome = l15Outcome,
                                    resolvedAction = "l15_msg_draft",
                                    resolvedSlots = slots,
                                    lastSnapshot = res.lastSnapshot,
                                )
                            }
                            l1Fallback = true
                            stepsFromL1 += res.stepsExecuted
                            appendLog("L1.5 msg richiede fallback L2: ${res.detail}")
                        } else {
                            val launchRes = l0Router.launchPackage(msgPkg)
                            appendLog("L1.5 Msg launch($msgPkg): ok=${launchRes.ok} (draftOnly=${preferredApps.isMessagingDraftOnly()})")
                            if (launchRes.ok) {
                                AgentAccessibilityService.getInstance()?.awaitPackageReady(listOf(msgPkg), timeoutMs = 5500L)
                                l1Fallback = true
                                stepsFromL1++
                            }
                        }
                    } else {
                        val launchRes = l0Router.launchPackage(msgPkg)
                        appendLog("L1.5 Msg launch($msgPkg): ok=${launchRes.ok} (draftOnly=${preferredApps.isMessagingDraftOnly()})")
                        if (launchRes.ok) {
                            AgentAccessibilityService.getInstance()?.awaitPackageReady(listOf(msgPkg), timeoutMs = 5500L)
                            l1Fallback = true
                            stepsFromL1++
                        }
                    }
                }
            }
        }

        // 2b. Se è un goal di messaggio senza playbook L1, apre prima l'app scelta/predefinita
        // così L2 parte già dentro l'app con domain="messaging" e modalità bozza attiva.
        if (!l1Fallback && Guardrails.isMessageGoal(goal) && !Guardrails.isCallGoal(goal)) {
            val msgPkg = l0Router.resolveMessagingPackage(goal)
            if (msgPkg != null) {
                val launchRes = l0Router.launchPackage(msgPkg)
                appendLog("Msg launch($msgPkg): ok=${launchRes.ok} (draftOnly=${preferredApps.isMessagingDraftOnly()})")
                if (launchRes.ok) {
                    AgentAccessibilityService.getInstance()?.awaitPackageReady(listOf(msgPkg), timeoutMs = 4500L)
                    l1Fallback = true
                    stepsFromL1++
                }
            }
        }

        // 3. Livello L2 — Native Worker C++ (Process 2 su Unix Domain Socket 0600)
        val l2Res = l2Loop.execute(
            goal = goal,
            fromL1Fallback = l1Fallback,
            stepsAlreadyUsed = stepsFromL1,
            onSmartNavIntent = { dest ->
                val navPb = playbooks.findById("here_wego_navigate")
                if (navPb != null) {
                    val navMatch = PlaybookRepository.Match(navPb, mapOf("dest" to dest))
                    playbookEngine.execute(navMatch, goal) { stepLine -> appendLog(stepLine) }
                } else {
                    null
                }
            },
        ) { stepLine -> appendLog(stepLine) }

        return RunSummary(
            goal = goal,
            tier = "L2",
            status = l2Res.status,
            detail = l2Res.detail,
            steps = stepsFromL1 + l2Res.stepsExecuted,
            durationMs = System.currentTimeMillis() - t0,
            health = healthMonitor.sample(),
            l15Outcome = l15Outcome,
            resolvedAction = l2Res.detail.substringBefore(':'),
            lastSnapshot = l2Res.lastSnapshot,
        )
    }

    fun dumpCurrentUi(goalHint: String = ""): UiSnapshot? {
        val a11y = AgentAccessibilityService.getInstance()
        if (a11y == null) {
            appendLog("UI SNAP fallito: AccessibilityService non connesso")
            return null
        }
        val snap = a11y.captureSnapshot(goal = goalHint)
        if (snap != null) {
            val bytes = snap.prunedText.toByteArray(Charsets.UTF_8).size
            appendLog("UI SNAP #${snap.snapshotId} [${snap.source}] pkg=${snap.packageName} bytes=$bytes nodes=${snap.nodeMap.size} hash=${snap.uiHash}\n${snap.prunedText}")
            return snap
        }
        appendLog("UI SNAP fallito: rootInActiveWindow nullo (finestra in transizione)")
        return null
    }

    fun statusReport(): String {
        if (playbooks.all().isEmpty()) playbooks.reload()
        val h = healthMonitor.sample()
        val a11y = if (AgentAccessibilityService.isConnected()) "A11Y:ON" else "A11Y:OFF"
        return buildString {
            appendLine("STATE=${lastState.get()} | $a11y | ${privileged.statusSummary()}")
            appendLine("RAM: avail=${h.memAvailableMb} MiB | swapFree=${h.swapFreeMb} MiB / total=${h.memTotalMb} MiB (L2: ${if (h.l2MemoryOk) "OK" else "LOW"})")
            appendLine("THERMAL: BIG=${h.bigCpuTempC ?: "?"}°C | LITTLE=${h.littleCpuTempC ?: "?"}°C | BAT=${h.batteryTempC ?: "?"}°C -> ${h.thermalLevel} (t=${h.recommendedThreads} ${h.recommendedCpuMask})")
            appendLine("L2 WORKER: ${workerManager.statusSummary()}")
            appendLine(preferredApps.summaryLine())
            appendLine(decisionRouter.statusSummary())
            val ov = AgentAccessibilityService.getInstance()?.voiceOverlayController?.isEnabled() ?: false
            val mic = if (voiceCoordinator.hasMicPermission()) "OK" else "NO"
            appendLine("VOICE: overlay=${if (ov) "ON" else "OFF"} | mic=$mic | ${asrEngine.statusSummary()}")
            append("L1 PLAYBOOKS: ${playbooks.all().size} (${playbooks.all().joinToString(", ") { it.id }})")
        }
    }

    fun appendLog(msg: String) {
        val ts = timeFmt.format(Date())
        val line = "[$ts] $msg"
        Log.i(TAG, msg)
        synchronized(logBuffer) {
            logBuffer.addLast(line)
            while (logBuffer.size > 80) logBuffer.removeFirst()
        }
        for (l in logListeners) {
            runCatching { l() }
        }
    }

    private fun notifyState(state: String, detail: String) {
        lastState.set(state)
        for (l in stateListeners) {
            runCatching { l(state, detail) }
        }
    }

    private fun writeJsonl(summary: RunSummary, lastSnapshot: UiSnapshot?) {
        val obj = JSONObject().apply {
            put("ts", System.currentTimeMillis())
            put("goal", summary.goal)
            put("tier", summary.tier)
            put("status", summary.status)
            put("detail", summary.detail)
            put("resolved_action", summary.resolvedAction)
            if (summary.resolvedSlots.isNotEmpty()) {
                put("resolved_slots", JSONObject(summary.resolvedSlots))
            }
            summary.l15Outcome?.let { l15 ->
                put("l15_mode", l15.mode.name)
                put("l15_intent", l15.effectiveLabel)
                put("l15_top1", l15.classification.top1Label)
                put("l15_conf", l15.classification.top1Prob)
                put("l15_margin", l15.classification.margin)
                put("l15_accepted", l15.effectiveAccepted)
                put("l15_reason", l15.effectiveReason)
                put("l15_latency_ms", l15.totalLatencyMs)
                if (l15.slots != null && l15.slots.slots.isNotEmpty()) {
                    put("l15_slots", JSONObject(l15.slots.slots))
                }
            }
            put("steps", summary.steps)
            put("duration_ms", summary.durationMs)
            put("mem_avail_mb", summary.health.memAvailableMb)
            put("big_c", summary.health.bigCpuTempC)
            put("bat_c", summary.health.batteryTempC)
            if (lastSnapshot != null) {
                put("ui_hash", lastSnapshot.uiHash)
                put("pruned_bytes", lastSnapshot.prunedText.toByteArray(Charsets.UTF_8).size)
            }
        }
        jsonlLogger.append(obj)
    }

    fun onLowMemoryPressure() {
        scope.launch {
            val unloaded = workerManager.unloadModel()
            appendLog("onTrimMemory: worker unload=$unloaded")
        }
    }

    fun shutdown() {
        KillSwitch.trigger("APP_SHUTDOWN")
        workerManager.shutdown()
        privileged.close()
    }

    companion object {
        private const val TAG = "AgentOrchestrator"
    }
}
