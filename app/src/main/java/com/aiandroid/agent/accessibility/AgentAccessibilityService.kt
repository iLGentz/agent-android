package com.aiandroid.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.util.DisplayMetrics
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.aiandroid.agent.AgentApp
import com.aiandroid.agent.core.KillSwitch
import com.aiandroid.agent.perception.SnapshotRegistry
import com.aiandroid.agent.perception.UiPruner
import com.aiandroid.agent.perception.UiSnapshot
import com.aiandroid.agent.voice.VoiceOverlayController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * AccessibilityService primario:
 * - Cattura UI tree live (AccessibilityNodeInfo) e pubblica snapshot con snapshot_id monotono.
 * - Invalida snapshot su TYPE_WINDOW_STATE_CHANGED (protezione stale node).
 * - Sincronizzazione event-driven awaitUiChange() al posto di sleep fissi.
 * - Intercetta combo tasti Volume Up + Volume Down (o long-press Volume Down) come Kill Switch hardware.
 */
class AgentAccessibilityService : AccessibilityService() {

    private val pendingUiEvent = AtomicReference<CompletableDeferred<Boolean>?>(null)
    private val volUpPressed = AtomicBoolean(false)
    private val volDownPressed = AtomicBoolean(false)
    private val volDownDownAtMs = AtomicLong(0L)

    lateinit var actionExecutor: ActionExecutor
        private set

    var voiceOverlayController: VoiceOverlayController? = null
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        actionExecutor = ActionExecutor(this)
        instanceRef.set(this)
        val overlay = VoiceOverlayController(this) {
            AgentApp.instance.orchestrator.voiceCoordinator.onButtonTap()
        }
        voiceOverlayController = overlay
        if (overlay.isEnabled()) {
            overlay.show()
        }
        Log.i(TAG, "AgentAccessibilityService connected (overlayEnabled=${overlay.isEnabled()})")
    }

    fun setVoiceOverlayEnabled(enabled: Boolean) {
        voiceOverlayController?.setEnabled(enabled)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val pkg = event.packageName?.toString()
                val cls = event.className?.toString()
                SnapshotRegistry.onWindowChanged(pkg, cls)
                pendingUiEvent.getAndSet(null)?.complete(true)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                pendingUiEvent.getAndSet(null)?.complete(true)
            }
        }
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return false
        }
        val now = System.currentTimeMillis()
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (code == KeyEvent.KEYCODE_VOLUME_UP) volUpPressed.set(true)
                if (code == KeyEvent.KEYCODE_VOLUME_DOWN) {
                    if (volDownPressed.compareAndSet(false, true)) {
                        volDownDownAtMs.set(now)
                    } else if (KillSwitch.isTaskActive() && now - volDownDownAtMs.get() >= 900L) {
                        Log.w(TAG, "Kill Switch triggered via long-press VOLUME_DOWN")
                        KillSwitch.trigger("HARDWARE_VOL_DOWN_LONG")
                        return true
                    }
                }
                if (volUpPressed.get() && volDownPressed.get()) {
                    Log.w(TAG, "Kill Switch triggered via VOLUME_UP+VOLUME_DOWN combo")
                    KillSwitch.trigger("HARDWARE_VOL_COMBO")
                    return true
                }
            }
            KeyEvent.ACTION_UP -> {
                if (code == KeyEvent.KEYCODE_VOLUME_UP) volUpPressed.set(false)
                if (code == KeyEvent.KEYCODE_VOLUME_DOWN) {
                    volDownPressed.set(false)
                    volDownDownAtMs.set(0L)
                }
            }
        }
        return false
    }

    override fun onInterrupt() {
        Log.w(TAG, "AgentAccessibilityService interrupted")
    }

    override fun onDestroy() {
        voiceOverlayController?.hide()
        voiceOverlayController = null
        instanceRef.compareAndSet(this, null)
        SnapshotRegistry.invalidateAll()
        super.onDestroy()
    }

    fun getScreenMetrics(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        val bounds = wm?.currentWindowMetrics?.bounds
        if (bounds != null && bounds.width() >= 320 && bounds.height() >= 480) {
            return bounds.width() to bounds.height()
        }
        val dm: DisplayMetrics = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    fun currentActivePackage(): String {
        val livePkg = selectBestActiveRoot()?.packageName?.toString()
        if (!livePkg.isNullOrBlank()) return livePkg
        return SnapshotRegistry.currentForegroundPackage()
    }

    fun captureSnapshot(
        goal: String = "",
        maxBytes: Int = UiPruner.DEFAULT_MAX_BYTES_L2,
        maxNodes: Int = UiPruner.DEFAULT_MAX_NODES_L2,
    ): UiSnapshot? {
        val root = selectBestActiveRoot() ?: return null
        val (sw, sh) = getScreenMetrics()
        val winTitle = SnapshotRegistry.currentForegroundWindowClass().substringAfterLast('.')
        val snapshot = UiPruner.fromAccessibilityRoot(
            root = root,
            screenWidth = sw,
            screenHeight = sh,
            windowTitle = winTitle,
            goal = goal,
            maxBytes = maxBytes,
            maxNodes = maxNodes,
        )
        SnapshotRegistry.publish(snapshot)
        return snapshot
    }

    private fun selectBestActiveRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null && active.packageName?.toString() != "com.android.systemui") {
            return active
        }
        val winList = windows ?: emptyList()
        val appWindowRoot = winList
            .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION && it.root != null }
            .maxByOrNull { it.layer }
            ?.root
        if (appWindowRoot != null) return appWindowRoot
        if (active == null) {
            val summary = winList.joinToString(",") { "t=${it.type}:root=${it.root?.packageName}" }
            Log.w(TAG, "selectBestActiveRoot null; windows(${winList.size})=[$summary]")
        }
        return active
    }

    /**
     * Attende che uno dei package target sia effettivamente in foreground con UI tree popolato
     * (evita il risveglio prematuro dovuto a eventi della finestra precedente in chiusura).
     */
    suspend fun awaitPackageReady(targetPackages: List<String>, timeoutMs: Long = 4500L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val root = selectBestActiveRoot()
            val pkg = root?.packageName?.toString()
            if (root != null && root.childCount > 0 && (targetPackages.isEmpty() || pkg in targetPackages)) {
                // Verifica che il tree sia realmente idratato (evita frame Flutter/Compose ancora vuoti)
                val snap = captureSnapshot()
                if (snap != null && snap.nodeMap.size >= 2) {
                    delay(180L)
                    return true
                }
            }
            val remaining = (deadline - System.currentTimeMillis()).coerceAtMost(350L)
            if (remaining > 0L) {
                delay(150L)
                awaitUiChange(timeoutMs = remaining, settleMs = 0L)
            }
        }
        return false
    }

    /**
     * Attende il prossimo AccessibilityEvent di cambio finestra/contenuto con timeout breve (default 1.5s)
     * e un breve settle di 150ms per consentire il completamento del layout.
     */
    suspend fun awaitUiChange(timeoutMs: Long = 1500L, settleMs: Long = 150L): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingUiEvent.getAndSet(deferred)?.complete(false)
        val changed = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        if (changed && settleMs > 0L) {
            delay(settleMs)
        }
        return changed
    }

    companion object {
        private const val TAG = "AgentA11yService"
        private val instanceRef = AtomicReference<AgentAccessibilityService?>(null)

        fun getInstance(): AgentAccessibilityService? = instanceRef.get()
        fun isConnected(): Boolean = instanceRef.get() != null
    }
}
