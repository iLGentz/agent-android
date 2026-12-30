package com.aiandroid.agent.perception

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class RawUiNode(
    val packageName: String,
    val className: String,
    val text: String,
    val contentDesc: String,
    val resourceId: String,
    val bounds: Rect,
    val visibleToUser: Boolean,
    val enabled: Boolean,
    val clickable: Boolean,
    val longClickable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val scrollable: Boolean,
    val editable: Boolean,
    val password: Boolean,
    val parent: RawUiNode?,
    val indexInParent: Int,
    val children: MutableList<RawUiNode> = mutableListOf(),
    val handle: AccessibilityNodeInfo? = null,
)

data class SnapshotNodeEntry(
    val id: Int,
    val role: String,
    val label: String,
    val resourceId: String,
    val className: String,
    val bounds: Rect,
    val enabled: Boolean,
    val clickable: Boolean,
    val editable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val scrollable: Boolean,
    val score: Int,
    val handle: AccessibilityNodeInfo?,
)

class UiSnapshot(
    val snapshotId: Long,
    val windowEpoch: Long,
    val timestampMs: Long,
    val packageName: String,
    val windowTitle: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val prunedText: String,
    val uiHash: String,
    val opaqueMarkers: List<String>,
    val source: Source,
    val nodeMap: ConcurrentHashMap<Int, SnapshotNodeEntry>,
    val rawRoots: List<RawUiNode>,
) {
    enum class Source { ACCESSIBILITY, UIAUTOMATOR_FALLBACK }

    fun getNode(id: Int): SnapshotNodeEntry? = nodeMap[id]

    fun clearHandles() {
        nodeMap.clear()
    }
}

/**
 * Registro thread-safe per snapshot_id e invalidazione automatica su cambio finestra.
 */
object SnapshotRegistry {
    private val nextSnapshotId = AtomicLong(1L)
    private val windowEpoch = AtomicLong(1L)
    private val activeSnapshot = AtomicReference<UiSnapshot?>(null)
    private val foregroundPackage = AtomicReference("unknown")
    private val foregroundWindowClass = AtomicReference("")
    private val windowChangeListeners = CopyOnWriteArrayList<(Long, String, String) -> Unit>()

    fun allocateSnapshotId(): Long = nextSnapshotId.getAndIncrement()

    fun currentWindowEpoch(): Long = windowEpoch.get()

    fun currentForegroundPackage(): String = foregroundPackage.get()

    fun currentForegroundWindowClass(): String = foregroundWindowClass.get()

    fun addWindowChangeListener(listener: (epoch: Long, pkg: String, cls: String) -> Unit) {
        windowChangeListeners.add(listener)
    }

    fun removeWindowChangeListener(listener: (epoch: Long, pkg: String, cls: String) -> Unit) {
        windowChangeListeners.remove(listener)
    }

    private val NOISE_PACKAGES = setOf(
        "com.android.systemui",
        "android",
    )

    private fun isNoiseWindowPackage(pkg: String): Boolean {
        val low = pkg.lowercase()
        return low in NOISE_PACKAGES ||
            "inputmethod" in low ||
            "keyboard" in low ||
            "gboard" in low ||
            "latin" in low ||
            "swiftkey" in low
    }

    private fun isActivityOrDialogClass(cls: String): Boolean {
        if (cls.isBlank()) return false
        if (cls.startsWith("android.widget.") || cls.startsWith("android.view.")) return false
        return cls.contains("Activity") || cls.contains("Dialog") || cls.contains("SubSettings")
    }

    fun onWindowChanged(packageName: String?, className: String?) {
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: return
        if (isNoiseWindowPackage(pkg)) return
        val cls = className ?: ""
        val prevPkg = foregroundPackage.getAndSet(pkg)
        val prevCls = foregroundWindowClass.get()
        val isAct = isActivityOrDialogClass(cls)
        if (pkg != prevPkg || isAct) {
            foregroundWindowClass.set(cls)
        }
        // Invalida e notifica al cambio di package applicativo oppure al cambio di Activity/Dialog reale
        // (evita falsi cancel su IME/SystemUI/sub-view FrameLayout/View)
        val realWindowChange = (pkg != prevPkg) ||
            (isAct && cls != prevCls && isActivityOrDialogClass(prevCls))
        if (realWindowChange) {
            val epoch = windowEpoch.incrementAndGet()
            for (l in windowChangeListeners) {
                runCatching { l(epoch, pkg, cls) }
            }
        }
    }

    fun publish(snapshot: UiSnapshot) {
        val old = activeSnapshot.getAndSet(snapshot)
        if (old != null && old.snapshotId != snapshot.snapshotId) {
            old.clearHandles()
        }
    }

    fun current(): UiSnapshot? = activeSnapshot.get()

    fun isStale(snapshotId: Long): Boolean {
        val cur = activeSnapshot.get() ?: return true
        return cur.snapshotId != snapshotId || cur.windowEpoch != windowEpoch.get()
    }

    fun invalidateAll() {
        windowEpoch.incrementAndGet()
        activeSnapshot.getAndSet(null)?.clearHandles()
    }
}
