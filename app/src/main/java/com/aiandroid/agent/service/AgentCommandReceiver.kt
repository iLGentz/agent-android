package com.aiandroid.agent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.aiandroid.agent.AgentApp
import com.aiandroid.agent.accessibility.AgentAccessibilityService
import com.aiandroid.agent.core.KillSwitch
import com.aiandroid.agent.l15.DecisionRouter
import java.util.Locale

/**
 * Receiver protetto da permesso signature|development `android.permission.DUMP`
 * (invocabile via `adb shell am broadcast`, bloccato alle app terze).
 */
class AgentCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val orch = AgentApp.instance.orchestrator
        when (intent.action) {
            ACTION_RUN_GOAL -> {
                val goal = intent.getStringExtra("goal").orEmpty()
                Log.i(TAG, "ADB RUN_GOAL: $goal")
                AgentForegroundService.runGoal(context, goal)
            }
            ACTION_STOP -> {
                Log.w(TAG, "ADB STOP")
                KillSwitch.trigger("ADB_BROADCAST_STOP")
            }
            ACTION_DUMP_STATUS -> {
                Log.i(TAG, "=== AGENT_STATUS ===\n${orch.statusReport()}")
            }
            ACTION_DUMP_UI -> {
                val goal = intent.getStringExtra("goal").orEmpty()
                val snap = orch.dumpCurrentUi(goal)
                Log.i(TAG, "=== AGENT_UI_DUMP ===\n${snap?.prunedText ?: "NULL"}")
            }
            ACTION_UNLOAD_WORKER -> {
                Thread {
                    val ok = orch.workerManager.unloadModel()
                    Log.i(TAG, "ADB UNLOAD_WORKER ok=$ok | ${orch.workerManager.statusSummary()}")
                }.start()
            }
            ACTION_WORKER_HEALTH -> {
                Thread {
                    val startRes = orch.workerManager.ensureStarted()
                    val summary = orch.workerManager.statusSummary()
                    Log.i(TAG, "ADB WORKER_HEALTH start=${startRes.isSuccess} err=${startRes.exceptionOrNull()?.message} | $summary")
                }.start()
            }
            ACTION_L15_SET_MODE -> {
                val raw = intent.getStringExtra("mode").orEmpty().uppercase()
                val mode = runCatching { DecisionRouter.Mode.valueOf(raw) }.getOrNull()
                if (mode != null) {
                    orch.decisionRouter.setMode(mode)
                    Log.i(TAG, "ADB L15_SET_MODE -> ${orch.decisionRouter.statusSummary()}")
                } else {
                    Log.w(TAG, "ADB L15_SET_MODE invalid mode: $raw")
                }
            }
            ACTION_L15_EVAL -> {
                val goal = intent.getStringExtra("goal").orEmpty()
                val out = orch.decisionRouter.evaluate(goal) { pkg -> orch.preferredApps.isPackageInstalled(pkg) }
                if (out == null) {
                    Log.i(TAG, "ADB L15_EVAL: OFF or NO_MODEL (goal='$goal')")
                } else {
                    val c = out.classification
                    val slots = out.slots?.slots?.entries?.joinToString(",") { "${it.key}=${it.value}" }.orEmpty()
                    Log.i(
                        TAG,
                        "ADB L15_EVAL goal='$goal' -> final=${out.effectiveLabel} acc=${out.effectiveAccepted} " +
                            "top1=${c.top1Label} p=${"%.4f".format(Locale.US, c.top1Prob)} " +
                            "m=${"%.4f".format(Locale.US, c.margin)} reason=${out.effectiveReason} " +
                            "slots={$slots} latency=${out.totalLatencyMs}ms (cls=${c.latencyMs}ms)",
                    )
                }
            }
            ACTION_LIST_APPS -> {
                Log.i(TAG, "ADB LIST_APPS")
                AgentForegroundService.listApps(context)
            }
            ACTION_ANALYZE_APP -> {
                val pkg = intent.getStringExtra("pkg").orEmpty()
                val maxScreens = intent.getIntExtra("max_screens", 12)
                Log.i(TAG, "ADB ANALYZE_APP pkg='$pkg' max_screens=$maxScreens")
                AgentForegroundService.analyzeApp(context, pkg, maxScreens)
            }
            ACTION_OVERLAY_TOGGLE -> {
                val enabled = intent.getBooleanExtra("enabled", true)
                Log.i(TAG, "ADB OVERLAY_TOGGLE enabled=$enabled")
                AgentAccessibilityService.getInstance()?.setVoiceOverlayEnabled(enabled)
            }
            ACTION_TEST_VOICE_WAV -> {
                val wavPath = intent.getStringExtra("wav").orEmpty()
                val dispatch = intent.getBooleanExtra("dispatch", false)
                Log.i(TAG, "ADB TEST_VOICE_WAV wav='$wavPath' dispatch=$dispatch")
                AgentForegroundService.testVoiceWav(context, wavPath, dispatch)
            }
        }
    }

    companion object {
        private const val TAG = "AgentCmdReceiver"
        const val ACTION_RUN_GOAL = "com.aiandroid.agent.ACTION_RUN_GOAL"
        const val ACTION_STOP = "com.aiandroid.agent.ACTION_STOP"
        const val ACTION_DUMP_STATUS = "com.aiandroid.agent.ACTION_DUMP_STATUS"
        const val ACTION_DUMP_UI = "com.aiandroid.agent.ACTION_DUMP_UI"
        const val ACTION_UNLOAD_WORKER = "com.aiandroid.agent.ACTION_UNLOAD_WORKER"
        const val ACTION_WORKER_HEALTH = "com.aiandroid.agent.ACTION_WORKER_HEALTH"
        const val ACTION_L15_SET_MODE = "com.aiandroid.agent.ACTION_L15_SET_MODE"
        const val ACTION_L15_EVAL = "com.aiandroid.agent.ACTION_L15_EVAL"
        const val ACTION_LIST_APPS = "com.aiandroid.agent.ACTION_LIST_APPS"
        const val ACTION_ANALYZE_APP = "com.aiandroid.agent.ACTION_ANALYZE_APP"
        const val ACTION_OVERLAY_TOGGLE = "com.aiandroid.agent.ACTION_OVERLAY_TOGGLE"
        const val ACTION_TEST_VOICE_WAV = "com.aiandroid.agent.ACTION_TEST_VOICE_WAV"
    }
}
