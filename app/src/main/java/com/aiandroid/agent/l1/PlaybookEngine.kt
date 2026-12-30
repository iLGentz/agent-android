package com.aiandroid.agent.l1

import android.util.Log
import com.aiandroid.agent.accessibility.AgentAccessibilityService
import com.aiandroid.agent.core.ConfirmationBridge
import com.aiandroid.agent.core.Guardrails
import com.aiandroid.agent.core.KillSwitch
import com.aiandroid.agent.core.PreferredAppsStore
import com.aiandroid.agent.l0.L0SystemRouter
import com.aiandroid.agent.perception.RawUiNode
import com.aiandroid.agent.perception.SnapshotRegistry
import com.aiandroid.agent.perception.UiSnapshot
import com.aiandroid.agent.perception.UiPruner
import com.aiandroid.agent.shell.PrivilegedExecutor
import kotlinx.coroutines.delay
import java.net.URLEncoder
import java.text.Normalizer
import kotlin.math.abs

/**
 * Motore di esecuzione L1 (Static Playbooks JSON esterni):
 * - Catena di fallback selettori: resource_id -> desc_or_text (incl. fuzzy_tokens) -> class_context -> relative_bounds.
 * - Supporta branching dichiarativo (`on_fail: "goto:<step_id>"`, `on_ok: "done" | "goto:<step_id>"`).
 * - Esecuzione deterministica tramite AccessibilityService (handle in memoria), fallback gesture, sincronizzazione a eventi.
 * - Rispetta guardrails: blocklist, conferma manuale obbligatoria, max_steps <= 8, loop detection, KillSwitch.
 */
class PlaybookEngine(
    private val l0Router: L0SystemRouter,
    private val privileged: PrivilegedExecutor,
    private val preferredApps: PreferredAppsStore,
) {
    data class PlaybookRunResult(
        val status: String, // OK | FALLBACK_L2 | ABORTED | BLOCKED | CANCELLED | FAILED
        val playbookId: String,
        val stepsExecuted: Int,
        val detail: String,
        val lastSnapshot: UiSnapshot? = null,
    )

    suspend fun execute(
        match: PlaybookRepository.Match,
        goal: String,
        onStepLog: (String) -> Unit,
    ): PlaybookRunResult {
        val pb = match.playbook
        val slots = match.slots

        // Controllo blocklist sui package target
        for (pkg in pb.targetPackages) {
            val check = Guardrails.checkPackageAndWindow(pkg)
            if (!check.allowed) {
                return PlaybookRunResult("BLOCKED", pb.id, 0, check.reason)
            }
        }

        // Conferma manuale obbligatoria se richiesta dal playbook o dai guardrails (in bozza i messaggi non inviano)
        val draftOnly = preferredApps.isMessagingDraftOnly()
        if (pb.requiresConfirmation || Guardrails.requiresManualConfirmationForGoal(goal, messagingDraftOnly = draftOnly)) {
            val approved = ConfirmationBridge.requestConfirmation(
                title = "Conferma azione: ${pb.name}",
                message = "Vuoi eseguire:\n\"$goal\"?",
            )
            if (!approved) {
                return PlaybookRunResult("CANCELLED", pb.id, 0, "USER_DENIED_CONFIRMATION")
            }
        }

        val a11y = AgentAccessibilityService.getInstance()
            ?: return PlaybookRunResult("FAILED", pb.id, 0, "ACCESSIBILITY_SERVICE_NOT_CONNECTED")

        // Precondizione launch
        pb.launch?.let { launch ->
            if (KillSwitch.isStopped()) return PlaybookRunResult("CANCELLED", pb.id, 0, KillSwitch.lastStopReason())
            val launchRes = when (launch.type) {
                "package" -> launch.packageName?.let { l0Router.launchPackage(it) }
                "view_uri" -> launch.uriTemplate?.let {
                    l0Router.launchViewUri(renderTemplate(it, slots), launch.packageName)
                }
                "component" -> launch.component?.let { l0Router.launchComponent(it) }
                else -> null
            }
            if (launchRes != null) {
                onStepLog("L1[${pb.id}] launch(${launch.type}): ok=${launchRes.ok} ${launchRes.detail}")
                if (!launchRes.ok) {
                    return PlaybookRunResult("FAILED", pb.id, 0, "LAUNCH_FAILED:${launchRes.detail}")
                }
                val ready = a11y.awaitPackageReady(pb.targetPackages, timeoutMs = launch.waitReadyMs.coerceAtLeast(4500L))
                onStepLog("L1[${pb.id}] packageReady=$ready fg=${SnapshotRegistry.currentForegroundPackage()}")
            }
        }

        val stepIndexById = HashMap<String, Int>(pb.steps.size)
        pb.steps.forEachIndexed { idx, s -> stepIndexById[s.id] = idx }

        val loopDetector = Guardrails.LoopDetector()
        var stepsDone = 0
        var jumpsDone = 0
        var lastSnapshot: UiSnapshot? = null
        val maxSteps = pb.maxSteps.coerceAtMost(Guardrails.MAX_STEPS)

        var stepIdx = 0
        while (stepIdx in pb.steps.indices) {
            val step = pb.steps[stepIdx]
            if (KillSwitch.isStopped()) {
                return PlaybookRunResult("CANCELLED", pb.id, stepsDone, KillSwitch.lastStopReason(), lastSnapshot)
            }
            if (stepsDone >= maxSteps) {
                return PlaybookRunResult("ABORTED", pb.id, stepsDone, "MAX_STEPS_REACHED", lastSnapshot)
            }

            // Controllo blocklist sulla finestra corrente prima di ogni azione
            val fgPkg = SnapshotRegistry.currentForegroundPackage()
            val fgCls = SnapshotRegistry.currentForegroundWindowClass()
            val fgCheck = Guardrails.checkPackageAndWindow(fgPkg, fgCls)
            if (!fgCheck.allowed) {
                return PlaybookRunResult("BLOCKED", pb.id, stepsDone, fgCheck.reason, lastSnapshot)
            }

            fun resolveGoto(directive: String): Int? {
                if (!directive.startsWith("goto:")) return null
                val targetId = directive.removePrefix("goto:").trim()
                val targetIdx = stepIndexById[targetId] ?: return null
                if (++jumpsDone > MAX_BRANCH_JUMPS) return null
                onStepLog("L1[${pb.id}].${step.id} -> goto:$targetId")
                return targetIdx
            }

            fun advanceOnOk(): Int? {
                return when {
                    step.onOk == "done" -> -1
                    step.onOk.startsWith("goto:") -> resolveGoto(step.onOk) ?: (stepIdx + 1)
                    else -> stepIdx + 1
                }
            }

            // Azioni che non richiedono selettore UI
            when (step.action) {
                "back" -> {
                    val res = a11y.actionExecutor.pressBack()
                    stepsDone++
                    onStepLog("L1[${pb.id}].${step.id} back -> ok=${res.ok}")
                    a11y.awaitUiChange(step.waitEventMs)
                    val next = advanceOnOk()
                    if (next == -1) return PlaybookRunResult("OK", pb.id, stepsDone, "PLAYBOOK_COMPLETED", lastSnapshot)
                    stepIdx = next ?: (stepIdx + 1)
                    continue
                }
                "media_key" -> {
                    val key = step.mediaKey ?: "toggle"
                    val res = l0Router.dispatchMediaKey(key)
                    stepsDone++
                    onStepLog("L1[${pb.id}].${step.id} media_key($key) -> ok=${res.ok}")
                    val next = advanceOnOk()
                    if (next == -1) return PlaybookRunResult("OK", pb.id, stepsDone, "PLAYBOOK_COMPLETED", lastSnapshot)
                    stepIdx = next ?: (stepIdx + 1)
                    continue
                }
                "l0_intent" -> {
                    val uri = renderTemplate(step.textTemplate.orEmpty(), slots)
                    val res = l0Router.executeIntentUri(uri)
                    stepsDone++
                    onStepLog("L1[${pb.id}].${step.id} l0_intent($uri) -> ok=${res.ok} ${res.detail}")
                    delay(500L)
                    a11y.awaitUiChange(step.waitEventMs)
                    if (!res.ok && !step.optional) {
                        val jump = resolveGoto(step.onFail)
                        if (jump != null) {
                            stepIdx = jump
                            continue
                        }
                        return handleStepFailure(pb.id, step, stepsDone, "L0_INTENT_FAILED:${step.id}", lastSnapshot)
                    }
                    val next = advanceOnOk()
                    if (next == -1) return PlaybookRunResult("OK", pb.id, stepsDone, "PLAYBOOK_COMPLETED", lastSnapshot)
                    stepIdx = next ?: (stepIdx + 1)
                    continue
                }
                "wait_ui" -> {
                    a11y.awaitUiChange(step.waitEventMs)
                    stepIdx++
                    continue
                }
            }

            // Cattura snapshot fresco e risolve selettori con budget temporale wall-clock
            // (evita di esaurire i retry in 700ms su app Flutter che emettono eventi continui durante il caricamento)
            var snap: UiSnapshot? = null
            var resolved: ResolvedTarget? = null
            val resolveBudgetMs = when {
                step.optional && step.waitEventMs <= 600L -> 0L
                step.onFail.startsWith("goto:") -> step.waitEventMs.coerceIn(700L, 2200L)
                else -> step.waitEventMs + 2000L
            }
            val resolveDeadline = System.currentTimeMillis() + resolveBudgetMs
            var attempt = 0
            while (true) {
                attempt++
                if (KillSwitch.isStopped()) {
                    return PlaybookRunResult("CANCELLED", pb.id, stepsDone, KillSwitch.lastStopReason(), lastSnapshot)
                }
                snap = captureSnapshotWithFallback(a11y, goal)
                if (snap != null) {
                    lastSnapshot = snap
                    val snapPkgCheck = Guardrails.checkPackageAndWindow(snap.packageName)
                    if (!snapPkgCheck.allowed) {
                        return PlaybookRunResult("BLOCKED", pb.id, stepsDone, snapPkgCheck.reason, snap)
                    }
                    if (snap.packageName == "com.aiandroid.agent" && "com.aiandroid.agent" !in pb.targetPackages) {
                        return PlaybookRunResult("CANCELLED", pb.id, stepsDone, "RETURNED_TO_AGENT_CONSOLE", snap)
                    }
                    val now = System.currentTimeMillis()
                    val isFinalAttempt = (now >= resolveDeadline)
                    resolved = resolveSelectorChain(
                        snapshot = snap,
                        selectors = step.selectors,
                        slots = slots,
                        action = step.action,
                        allowRelativeBounds = isFinalAttempt,
                    )
                    if (resolved != null) break
                    if (isFinalAttempt) break
                } else if (System.currentTimeMillis() >= resolveDeadline) {
                    break
                }
                val rem = resolveDeadline - System.currentTimeMillis()
                if (rem <= 0L) break
                delay(minOf(350L, rem))
            }
            if (snap == null) {
                if (step.optional) {
                    stepIdx++
                    continue
                }
                val jump = resolveGoto(step.onFail)
                if (jump != null) {
                    stepIdx = jump
                    continue
                }
                return handleStepFailure(pb.id, step, stepsDone, "SNAPSHOT_UNAVAILABLE", lastSnapshot)
            }
            if (resolved == null) {
                onStepLog("L1[${pb.id}].${step.id} selector_miss (optional=${step.optional}, on_fail=${step.onFail})")
                if (step.optional) {
                    stepIdx++
                    continue
                }
                val jump = resolveGoto(step.onFail)
                if (jump != null) {
                    stepIdx = jump
                    continue
                }
                return handleStepFailure(pb.id, step, stepsDone, "SELECTOR_NOT_FOUND:${step.id}", snap)
            }

            val sig = "${step.action}:${step.id}:${resolved.strategy}"
            val loopReason = loopDetector.recordAndCheck(snap.uiHash, sig)
            if (loopReason != null) {
                return PlaybookRunResult("ABORTED", pb.id, stepsDone, loopReason, snap)
            }

            // Blocco rigido invio in modalità bozza; conferma manuale obbligatoria altrimenti
            if (step.action == "tap" && resolved.node != null) {
                val lbl = resolved.node.text.ifBlank { resolved.node.contentDesc }
                if (preferredApps.isMessagingDraftOnly() && Guardrails.isSendButtonLabel(lbl)) {
                    onStepLog("L1[${pb.id}] modalità bozza: tap su '$lbl' bloccato (premi tu Invia)")
                    return PlaybookRunResult("OK", pb.id, stepsDone, "DRAFT_READY_SEND_BLOCKED:$lbl", snap)
                }
                if (Guardrails.requiresManualConfirmationForTap(lbl)) {
                    val allowed = ConfirmationBridge.requestConfirmation(
                        title = "Conferma azione critica",
                        message = "Confermi tap su \"$lbl\" in ${snap.packageName}?",
                    )
                    if (!allowed) {
                        return PlaybookRunResult("ABORTED", pb.id, stepsDone, "USER_DENIED_TAP:$lbl", snap)
                    }
                }
            }

            val execOk = when (step.action) {
                "assert" -> true
                "tap" -> {
                    val targetLabel = resolved.node?.let { it.text.ifBlank { it.contentDesc } } ?: "(xy)"
                    val res = if (resolved.node != null) {
                        a11y.actionExecutor.tapRawNode(resolved.node)
                    } else {
                        a11y.actionExecutor.tapCoordinates(resolved.fallbackX, resolved.fallbackY)
                    }
                    onStepLog("L1[${pb.id}].${step.id} tap(${resolved.strategy}:'$targetLabel') -> ok=${res.ok} via=${res.method}")
                    res.ok
                }
                "type" -> {
                    val text = renderTemplate(step.textTemplate.orEmpty(), slots)
                    if (text.isBlank() || UNRESOLVED_SLOT_RE.containsMatchIn(text)) {
                        if (step.optional) {
                            onStepLog("L1[${pb.id}].${step.id} type skipped (empty/unresolved slot)")
                            val next = advanceOnOk()
                            if (next == -1) {
                                return PlaybookRunResult("OK", pb.id, stepsDone, "PLAYBOOK_COMPLETED", snap)
                            }
                            stepIdx = next ?: (stepIdx + 1)
                            continue
                        }
                        false
                    } else {
                        val node = resolved.node
                        if (node == null) {
                            false
                        } else {
                            val res = a11y.actionExecutor.typeText(node.handle, node.bounds, text, step.submitEnter)
                            onStepLog("L1[${pb.id}].${step.id} type(${resolved.strategy}) -> ok=${res.ok} via=${res.method}")
                            res.ok
                        }
                    }
                }
                "scroll" -> {
                    val dir = step.scrollDir ?: "down"
                    val res = a11y.actionExecutor.scroll(resolved.node?.handle, dir, snap.screenWidth, snap.screenHeight)
                    onStepLog("L1[${pb.id}].${step.id} scroll($dir) -> ok=${res.ok} via=${res.method}")
                    res.ok
                }
                else -> false
            }

            stepsDone++
            if (!execOk) {
                if (step.optional) {
                    stepIdx++
                    continue
                }
                val jump = resolveGoto(step.onFail)
                if (jump != null) {
                    stepIdx = jump
                    continue
                }
                return handleStepFailure(pb.id, step, stepsDone, "ACTION_EXEC_FAILED:${step.id}", snap)
            }
            a11y.awaitUiChange(step.waitEventMs)

            val next = advanceOnOk()
            if (next == -1) {
                return PlaybookRunResult("OK", pb.id, stepsDone, "PLAYBOOK_COMPLETED", lastSnapshot)
            }
            stepIdx = next ?: (stepIdx + 1)
        }

        return PlaybookRunResult("OK", pb.id, stepsDone, "PLAYBOOK_COMPLETED", lastSnapshot)
    }

    private fun handleStepFailure(
        pbId: String,
        step: PlaybookStep,
        stepsDone: Int,
        reason: String,
        snap: UiSnapshot?,
    ): PlaybookRunResult = when (step.onFail) {
        "fallback_l2" -> PlaybookRunResult("FALLBACK_L2", pbId, stepsDone, reason, snap)
        "skip" -> PlaybookRunResult("OK", pbId, stepsDone, "SKIPPED:$reason", snap)
        else -> PlaybookRunResult("ABORTED", pbId, stepsDone, reason, snap)
    }

    private suspend fun captureSnapshotWithFallback(a11y: AgentAccessibilityService, goal: String): UiSnapshot? {
        repeat(5) { attempt ->
            a11y.captureSnapshot(goal = goal)?.let { snap ->
                if (snap.rawRoots.isNotEmpty()) return snap
            }
            if (attempt < 4) delay(300L)
        }
        val xmlRes = privileged.dumpUiXmlFallback()
        if (xmlRes.exitCode == 0 && xmlRes.output.contains("<hierarchy")) {
            val (sw, sh) = a11y.getScreenMetrics()
            val snap = UiPruner.fromUiAutomatorXml(xmlRes.output, sw, sh, goal = goal)
            SnapshotRegistry.publish(snap)
            return snap
        }
        Log.w(TAG, "Both Accessibility and uiautomator fallback failed (fallback=${xmlRes.output})")
        return null
    }

    data class ResolvedTarget(
        val strategy: String,
        val node: RawUiNode?,
        val fallbackX: Int = 0,
        val fallbackY: Int = 0,
    )

    internal fun resolveSelectorChain(
        snapshot: UiSnapshot,
        selectors: List<PlaybookSelector>,
        slots: Map<String, String>,
        action: String = "tap",
        allowRelativeBounds: Boolean = true,
    ): ResolvedTarget? {
        val allNodes = flattenVisible(snapshot.rawRoots)
        val screenH = snapshot.screenHeight.coerceAtLeast(1)
        for (sel in selectors) {
            when (sel) {
                is PlaybookSelector.ResourceId -> {
                    val needle = renderTemplate(sel.value, slots)
                    val found = allNodes.firstOrNull { n ->
                        n.enabled && n.resourceId.isNotEmpty() && when (sel.match) {
                            "exact" -> n.resourceId == needle
                            "prefix" -> n.resourceId.startsWith(needle) ||
                                n.resourceId.substringAfter(":id/", "").startsWith(needle)
                            else -> n.resourceId == needle || n.resourceId.endsWith(":id/$needle") || n.resourceId.endsWith("/$needle")
                        }
                    }
                    if (found != null) return ResolvedTarget("resource_id:$needle", found)
                }

                is PlaybookSelector.DescOrText -> {
                    val tNeedle = sel.text?.let { renderTemplate(it, slots) }
                    val dNeedle = sel.desc?.let { renderTemplate(it, slots) }
                    val matches = allNodes.filter { n ->
                        if (!n.enabled) return@filter false
                        if (sel.resourceIdPrefix != null) {
                            val shortId = n.resourceId.substringAfter(":id/", n.resourceId)
                            if (!shortId.startsWith(sel.resourceIdPrefix)) return@filter false
                        }
                        if (sel.minYFrac != null || sel.maxYFrac != null) {
                            val cyFrac = n.bounds.centerY().toDouble() / screenH.toDouble()
                            if (sel.minYFrac != null && cyFrac < sel.minYFrac) return@filter false
                            if (sel.maxYFrac != null && cyFrac > sel.maxYFrac) return@filter false
                        }
                        if (sel.excludeTexts.isNotEmpty()) {
                            val combined = "${n.text} ${n.contentDesc}".trim()
                            if (sel.excludeTexts.any { ex -> combined.equals(ex, ignoreCase = true) || combined.contains(ex, ignoreCase = true) }) {
                                return@filter false
                            }
                        }
                        (tNeedle != null && matchString(n.text, tNeedle, sel.match, sel.ignoreCase)) ||
                            (dNeedle != null && matchString(n.contentDesc, dNeedle, sel.match, sel.ignoreCase)) ||
                            (tNeedle != null && matchString(n.contentDesc, tNeedle, sel.match, sel.ignoreCase))
                    }
                    // Su action=tap evita di matchare l'EditText stesso contenente la query appena digitata
                    val preferred = if (action == "tap") {
                        matches.firstOrNull { !it.editable && it.clickable } ?: matches.firstOrNull { !it.editable }
                    } else {
                        matches.firstOrNull()
                    }
                    if (preferred != null) return ResolvedTarget("desc_or_text(${sel.match})", preferred)
                }

                is PlaybookSelector.ClassContext -> {
                    val found = allNodes.firstOrNull { n -> matchesClassContext(n, sel, slots) }
                    if (found != null) return ResolvedTarget("class_context:${sel.className}", found)
                }

                is PlaybookSelector.RelativeBounds -> {
                    if (!allowRelativeBounds) continue
                    val tx = (sel.xFrac * snapshot.screenWidth).toInt()
                    val ty = (sel.yFrac * snapshot.screenHeight).toInt()
                    val tolX = (sel.tolerance * snapshot.screenWidth).toInt()
                    val tolY = (sel.tolerance * snapshot.screenHeight).toInt()
                    val nearest = allNodes
                        .filter { it.enabled && (it.clickable || it.editable) }
                        .filter { abs(it.bounds.centerX() - tx) <= tolX && abs(it.bounds.centerY() - ty) <= tolY }
                        .minByOrNull { abs(it.bounds.centerX() - tx) + abs(it.bounds.centerY() - ty) }
                    return if (nearest != null) {
                        ResolvedTarget("relative_bounds_node", nearest)
                    } else {
                        ResolvedTarget("relative_bounds_xy", null, tx, ty)
                    }
                }
            }
        }
        return null
    }

    private fun matchesClassContext(n: RawUiNode, sel: PlaybookSelector.ClassContext, slots: Map<String, String>): Boolean {
        if (!n.enabled) return false
        if (n.className != sel.className && !n.className.endsWith(".${sel.className}")) return false
        if (sel.clickable != null && n.clickable != sel.clickable) return false
        if (sel.editable != null && n.editable != sel.editable) return false
        if (sel.checkable != null && n.checkable != sel.checkable) return false
        if (sel.checked != null && n.checked != sel.checked) return false
        if (sel.selected != null && n.selected != sel.selected) return false
        if (sel.scrollable != null && n.scrollable != sel.scrollable) return false
        if (sel.indexInParent != null && n.indexInParent != sel.indexInParent) return false

        val parent = n.parent
        if (sel.parentResourceId != null) {
            if (parent == null || !parent.resourceId.endsWith(sel.parentResourceId)) return false
        }
        if (sel.parentClassName != null) {
            if (parent == null || (parent.className != sel.parentClassName && !parent.className.endsWith(".${sel.parentClassName}"))) {
                return false
            }
        }
        if (sel.siblingTextContains != null) {
            val sibNeedle = renderTemplate(sel.siblingTextContains, slots)
            val hasSib = parent?.children?.any { sib ->
                sib !== n && (
                    sib.text.contains(sibNeedle, ignoreCase = true) ||
                    sib.contentDesc.contains(sibNeedle, ignoreCase = true)
                )
            } == true
            if (!hasSib) return false
        }
        return true
    }

    private fun matchString(actual: String, needle: String, mode: String, ignoreCase: Boolean): Boolean {
        if (actual.isBlank() || needle.isBlank()) return false
        return when (mode) {
            "exact" -> actual.trim().equals(needle.trim(), ignoreCase = ignoreCase)
            "regex" -> runCatching {
                val opts = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
                Regex(needle, opts).containsMatchIn(actual)
            }.getOrDefault(false)
            "fuzzy_tokens" -> matchesFuzzyTokens(actual, needle)
            else -> actual.contains(needle, ignoreCase = ignoreCase)
        }
    }

    private fun flattenVisible(roots: List<RawUiNode>): List<RawUiNode> {
        val out = ArrayList<RawUiNode>(64)
        fun dfs(n: RawUiNode) {
            if (!n.visibleToUser) return
            out.add(n)
            for (c in n.children) dfs(c)
        }
        for (r in roots) dfs(r)
        return out
    }

    companion object {
        private const val TAG = "PlaybookEngine"
        private const val MAX_BRANCH_JUMPS = 4
        private val UNRESOLVED_SLOT_RE = Regex("""\{\{[^}]+\}\}""")

        private val FUZZY_STOP_WORDS = setOf(
            "di", "da", "del", "della", "dello", "dei", "degli", "delle",
            "a", "al", "alla", "allo", "ai", "agli", "alle",
            "in", "nel", "nella", "per", "verso", "su",
            "il", "lo", "la", "i", "gli", "le", "un", "uno", "una",
            "mia", "mio", "the", "to", "of", "my", "at",
        )

        private val SINGLE_TOKEN_SYNONYMS = mapOf(
            "casa" to setOf("casa", "home"),
            "home" to setOf("casa", "home"),
            "lavoro" to setOf("lavoro", "work", "ufficio", "office"),
            "work" to setOf("lavoro", "work", "ufficio", "office"),
            "ufficio" to setOf("lavoro", "work", "ufficio", "office"),
        )

        internal fun normalizeTokens(raw: String): List<String> {
            val noAccents = Normalizer.normalize(raw.lowercase(), Normalizer.Form.NFD)
                .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            val all = Regex("[a-z0-9]+").findAll(noAccents).map { it.value }.toList()
            val filtered = all.filter { it !in FUZZY_STOP_WORDS }
            return if (filtered.isNotEmpty()) filtered else all
        }

        /**
         * Match semantico token-based pensato per scorciatoie salvate IT/EN e risultati di ricerca:
         * - "casa" -> matcha "Home" o "Casa"
         * - "casa di teresa" -> token {"casa","teresa"} -> matcha "Casa Teresa" / "Casa di Teresa", NON matcha "Home"!
         * - "Piazza Unita Trieste" -> matcha "Piazza Unità d'Italia ... Trieste"
         */
        fun matchesFuzzyTokens(actual: String, needle: String): Boolean {
            val nTokens = normalizeTokens(needle)
            val aTokens = normalizeTokens(actual)
            if (nTokens.isEmpty() || aTokens.isEmpty()) return false

            if (nTokens.size == 1) {
                val single = nTokens[0]
                val syns = SINGLE_TOKEN_SYNONYMS[single]
                if (syns != null) {
                    // Evita falsi positivi: per shortcut singolo "casa"/"home", tutti i token di `actual` devono appartenere al sinonimo
                    // oppure `actual` ha esattamente 1 token nel set sinonimi (es. "Home" ok, "Casa Teresa" NO!)
                    return aTokens.size == 1 && aTokens[0] in syns
                }
            }

            return nTokens.all { nt ->
                aTokens.any { at ->
                    at == nt || (nt.length >= 4 && at.startsWith(nt)) || (at.length >= 4 && nt.startsWith(at))
                }
            }
        }

        fun renderTemplate(template: String, slots: Map<String, String>): String {
            var res = template
            for ((k, v) in slots) {
                res = res.replace("{{$k}}", v)
                val enc = runCatching { URLEncoder.encode(v, "UTF-8").replace("+", "%20") }.getOrDefault(v)
                res = res.replace("{{url:$k}}", enc)
            }
            return res
        }
    }
}
